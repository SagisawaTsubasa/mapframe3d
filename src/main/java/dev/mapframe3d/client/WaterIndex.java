package dev.mapframe3d.client;

import com.mojang.blaze3d.vertex.VertexFormat;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import org.joml.Vector3f;

/** Optional subsequence of a published transparent permutation. The full index
 * buffer remains available for movement, two-sided draws and Iris shadows. */
final class WaterIndex {
    record Input(Vector3f[] centers, int[] starts, int[] order, VertexFormat.IndexType type) {}
    record Selection(int quads, float[] min, float[] max) {
        // Facing is affine in plane depth. Both endpoints must remain back-facing,
        // even for a sub-threshold eye movement, a new FOV or a mirrored view.
        boolean valid(FaceRanges.Facing facing) {
            for (int i = 0; i < min.length; i++)
                if (min[i] <= max[i] && !facing.back(i-3, min[i], max[i])) return false;
            return true;
        }
    }
    record Result(Selection selection, byte[] bytes, int length) {}

    static Result filter(Input input, byte[] directions, FaceRanges.Facing facing) {
        float[] min = new float[7], max = new float[7];
        Arrays.fill(min, Float.POSITIVE_INFINITY);
        Arrays.fill(max, Float.NEGATIVE_INFINITY);
        var out = ByteBuffer.allocate(directions.length * 6 * input.type.bytes).order(ByteOrder.nativeOrder());
        for (int group : input.order) {
            int first = input.starts == null ? group : input.starts[group];
            int end = input.starts == null ? group+1 : input.starts[group+1];
            for (int q = first; q < end; q++) {
                int d = directions[q];
                if (d != 0) {
                    float plane = input.centers[group].get(Math.abs(d)-1);
                    if (facing.back(d, plane, plane)) {
                        min[d+3] = Math.min(min[d+3], plane);
                        max[d+3] = Math.max(max[d+3], plane);
                        continue;
                    }
                }
                QuadOrder.putQuad(out, input.type, 4*q);
            }
        }
        int quads = out.position() / (6 * input.type.bytes);
        return new Result(new Selection(quads, min, max), out.array(), out.position());
    }

    private final byte[] directions;
    private final Executor worker;
    private CompletableFuture<Result> pending;
    private Selection ready;
    private int stable, offset;

    WaterIndex(byte[] directions, Executor worker) {
        this.directions = directions;
        this.worker = worker;
    }

    void measure(MemoryUsage usage) {
        usage.bytes(directions);
        var selected = ready;
        if (pending != null && pending.state() == java.util.concurrent.Future.State.SUCCESS) {
            var result = pending.resultNow();
            usage.bytes(result.bytes);
            selected = result.selection;
        }
        if (selected != null) usage.mesh += 4L * (selected.min.length + selected.max.length);
    }

    void invalidate() {
        if (pending != null) pending.cancel(false);
        pending = null;
        ready = null;
        stable = offset = 0;
    }

    // Only called for a back-culled main pass. Do not allocate/re-upload a
    // second permutation during continuous motion or wait on a busy worker.
    int select(QuadOrder order, FaceRanges.Facing facing, QuadOrder.Upload upload) {
        int all = directions.length;
        if (ready != null) {
            if (ready.valid(facing)) return ready.quads;
            invalidate();
        }
        if (pending == null) {
            if (++stable < 3) return all;
            var input = order.snapshot();
            pending = CompletableFuture.supplyAsync(() -> filter(input, directions, facing), worker);
            return all;
        }
        if (!pending.isDone()) return all;
        if (pending.isCompletedExceptionally()) {
            com.mojang.logging.LogUtils.getLogger().warn("Using full transparent index", pending.exceptionNow());
            pending = null;
            ready = new Selection(all, new float[0], new float[0]);
            return all;
        }
        var result = pending.resultNow();
        if (!result.selection.valid(facing)) {
            invalidate();
            return all;
        }
        if (result.selection.quads < all && offset < result.length) {
            offset += upload.write(result.bytes, offset, result.length);
            if (offset != result.length) return all;
        }
        ready = result.selection;
        pending = null;
        return ready.quads;
    }
}
