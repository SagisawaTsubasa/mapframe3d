package dev.mapframe3d.client;

import com.mojang.blaze3d.vertex.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryUtil;

/** Centroids of one board's transparent quads in a shared frame, so a single index
 *  buffer orders every quad of every member chunk far to near (F15 raised board-wide). */
final class QuadOrder {
    private final Vector3f[] centroids;
    private final int[] bases;
    private final int[] starts;
    private final VertexFormat.IndexType indexType;
    private final Vector3f lastEye = new Vector3f();
    private final float thresholdSquared;
    private final int quads, indexBytes;
    private DistanceOrder sorter;
    private int[] sortedGroups;
    private record Prepared(int[] order, byte[] bytes) {}
    private java.util.concurrent.CompletableFuture<Prepared> firstOrder;
    private int uploaded;

    /** One member chunk's quads: centroids still in tile frame, the tile's offset in the
     *  board frame, and the vertex index of quad 0 inside the merged buffer. */
    record Piece(MeshData.SortState state, int base, float offsetX, float offsetZ) {}

    QuadOrder(Vector3f[] centers, int[] starts, VertexFormat.IndexType indexType, Vector3f eye, float scale) {
        this.indexType = indexType;
        centroids = centers;
        this.starts = starts;
        quads = starts == null ? centers.length : starts[centers.length];
        bases = null;
        indexBytes = quads * 6 * indexType.bytes;
        thresholdSquared = scale * scale;
        sortedAt(eye);
    }

    QuadOrder(List<Piece> pieces, VertexFormat.IndexType indexType, Vector3f eye, float scale) {
        this.indexType = indexType;
        starts = null;
        int total = 0;
        for (Piece piece : pieces) total += piece.state().centroids().length;
        centroids = new Vector3f[total];
        bases = new int[total];
        int i = 0, first = 0;
        for (Piece piece : pieces) {
            Vector3f[] local = piece.state().centroids();
            for (int q = 0; q < local.length; q++, i++)
                centroids[i] = new Vector3f(local[q].x() + piece.offsetX(), local[q].y(),
                    local[q].z() + piece.offsetZ());
            for (int q = 0; q < local.length; q++) bases[first + q] = piece.base() + 4 * q;
            first += local.length;
        }
        quads = total;
        indexBytes = total * 6 * indexType.bytes;
        thresholdSquared = scale * scale;
        sortedAt(eye);
    }

    int quads() { return quads; }
    int keys() { return centroids.length; }
    int indexBytes() { return indexBytes; }

    boolean moved(Vector3f eye) { return lastEye.distanceSquared(eye) >= thresholdSquared; }
    void sortedAt(Vector3f eye) { lastEye.set(eye); }

    // While the VBO is being uploaded, compute the first large permutation
    // on a worker. The staging layer cannot draw until the future completes.
    void prepare(java.util.concurrent.Executor executor) {
        if (quads < 8192) return;
        var camera = new Vector3f(lastEye);
        firstOrder = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            var order = sort(camera);
            var bytes = ByteBuffer.allocate(indexBytes).order(ByteOrder.nativeOrder());
            for (int group : order) {
                int first = starts == null ? group : starts[group];
                int end = starts == null ? group+1 : starts[group+1];
                for (int q = first; q < end; q++) putQuad(bytes, indexType, bases == null ? 4*q : bases[q]);
            }
            return new Prepared(order, bytes.array());
        }, executor);
    }

    void measure(MemoryUsage usage) {
        usage.centers(centroids);
        usage.ints(bases);
        usage.ints(starts);
        usage.ints(sortedGroups);
        // sort() initializes the reusable arrays on a worker. Observe them only
        // after the first permutation has crossed the completion boundary.
        if (firstOrder != null) {
            if (firstOrder.state() != java.util.concurrent.Future.State.SUCCESS) return;
            var result = firstOrder.resultNow();
            usage.ints(result.order);
            usage.bytes(result.bytes);
        }
        if (sorter != null) {
            usage.ints(sorter.keys);
            usage.ints(sorter.order);
            usage.ints(sorter.temp);
            usage.ints(sorter.counts);
        }
    }

    void cancel() {
        if (firstOrder != null) firstOrder.cancel(false);
    }

    boolean ready() { return firstOrder == null || firstOrder.isDone(); }

    static void putQuad(ByteBuffer out, VertexFormat.IndexType type, int v) {
        if (type == VertexFormat.IndexType.INT) {
            out.putInt(v).putInt(v+1).putInt(v+2).putInt(v+2).putInt(v+3).putInt(v);
        } else {
            out.putShort((short)v).putShort((short)(v+1)).putShort((short)(v+2))
                .putShort((short)(v+2)).putShort((short)(v+3)).putShort((short)v);
        }
    }

    interface Upload {
        int write(byte[] bytes, int offset, int length);
    }
    enum Initial { WAIT, STREAMED, SORT_NOW }

    // A partial buffer belongs to staging only. If the viewer moved, replace
    // the entire buffer at the current eye instead of publishing an old order
    // or starving the board during continuous motion.
    Initial uploadInitial(Vector3f eye, Upload upload) {
        if (!ready()) return Initial.WAIT;
        if (firstOrder == null || !lastEye.equals(eye)) return Initial.SORT_NOW;
        var prepared = firstOrder.resultNow();
        uploaded += upload.write(prepared.bytes, uploaded, indexBytes);
        if (uploaded < indexBytes) return Initial.WAIT;
        sortedGroups = prepared.order;
        firstOrder = null;
        return Initial.STREAMED;
    }

    /** A camera move does not necessarily change the stable permutation. Check
     * adjacent keys until the first inversion, including original-order ties. */
    boolean stillSorted(Vector3f eye) {
        if (sortedGroups == null) return false;
        int previous = -1;
        float distance = Float.POSITIVE_INFINITY;
        for (int group : sortedGroups) {
            float next = eye.distanceSquared(centroids[group]);
            if (next > distance || next == distance && group < previous || !Float.isFinite(next)) return false;
            distance = next;
            previous = group;
        }
        return true;
    }

    private int[] sort(Vector3f eye) {
        if (quads >= 8192 && sorter == null) sorter = new DistanceOrder(centroids.length);
        return sorter == null ? VertexSorting.byDistance(eye).sort(centroids) : sorter.sort(centroids, eye);
    }

    int[] permutation(Vector3f eye) {
        if (firstOrder != null) {
            var prepared = firstOrder.resultNow();
            firstOrder = null;
            if (lastEye.equals(eye)) return prepared.order;
        }
        return sort(eye);
    }

    /** Stable sort the keys and expand each contiguous run in its original order.
     * The board keeps every face, including the opposite winding for shadows. */
    ByteBufferBuilder.Result indices(ByteBufferBuilder indices, Vector3f eye) {
        int[] order = permutation(eye);
        sortedGroups = order;
        long pointer = indices.reserve(indexBytes);
        for (int group : order) {
            int first = starts == null ? group : starts[group];
            int end = starts == null ? group+1 : starts[group+1];
            for (int quad = first; quad < end; quad++) {
                int base = bases == null ? quad*4 : bases[quad];
                if (indexType == VertexFormat.IndexType.INT) {
                    MemoryUtil.memPutInt(pointer,base);
                    MemoryUtil.memPutInt(pointer+4,base+1);
                    MemoryUtil.memPutInt(pointer+8,base+2);
                    MemoryUtil.memPutInt(pointer+12,base+2);
                    MemoryUtil.memPutInt(pointer+16,base+3);
                    MemoryUtil.memPutInt(pointer+20,base);
                    pointer += 24;
                } else {
                    MemoryUtil.memPutShort(pointer,(short)base);
                    MemoryUtil.memPutShort(pointer+2,(short)(base+1));
                    MemoryUtil.memPutShort(pointer+4,(short)(base+2));
                    MemoryUtil.memPutShort(pointer+6,(short)(base+2));
                    MemoryUtil.memPutShort(pointer+8,(short)(base+3));
                    MemoryUtil.memPutShort(pointer+10,(short)base);
                    pointer += 12;
                }
            }
        }
        return indices.build();
    }

    WaterIndex.Input snapshot() {
        // DistanceOrder reuses its output at the next resort. Centroids and run
        // boundaries are immutable for the lifetime of the layer.
        return new WaterIndex.Input(centroids, starts, sortedGroups.clone(), indexType);
    }

    /** Stable, exact far-to-near order. Nonnegative squared floats have the same
     * ordering as their bit patterns. Three counting passes keep ties in mesh order,
     * without allocating new distance and sort arrays on every camera move. */
    static final class DistanceOrder {
        private static final int BITS = 11, SIZE = 1 << BITS, MASK = SIZE - 1;
        private final int[] keys, order, temp;
        private final int[] counts = new int[3 * SIZE];

        DistanceOrder(int size) {
            keys = new int[size];
            order = new int[size];
            temp = new int[size];
        }

        int[] sort(Vector3f[] centers, Vector3f eye) {
            java.util.Arrays.fill(counts, 0);
            for (int i = 0; i < centers.length; i++) {
                int key = keys[i] = Float.floatToIntBits(eye.distanceSquared(centers[i]));
                counts[key & MASK]++;
                counts[SIZE + ((key >>> BITS) & MASK)]++;
                counts[2 * SIZE + (key >>> (2 * BITS))]++;
            }
            for (int end = SIZE; end <= counts.length; end += SIZE) {
                int start = 0;
                for (int i = end - 1; i >= end - SIZE; i--) {
                    int n = counts[i];
                    counts[i] = start;
                    start += n;
                }
            }
            for (int i = 0; i < keys.length; i++) order[counts[keys[i] & MASK]++] = i;
            for (int i : order) temp[counts[SIZE + ((keys[i] >>> BITS) & MASK)]++] = i;
            for (int i : temp) order[counts[2 * SIZE + (keys[i] >>> (2 * BITS))]++] = i;
            return order;
        }
    }
}
