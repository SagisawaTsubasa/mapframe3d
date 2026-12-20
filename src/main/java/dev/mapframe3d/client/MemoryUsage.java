package dev.mapframe3d.client;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import org.joml.Vector3f;

/** A single render-thread census. Identity keys live only until export, so staged
 * and published pictures can share storage without extending its lifetime. */
final class MemoryUsage {
    record Report(long gpuGeometryBytes, long gpuTextureBytes, long cpuMeshBytes, long cpuSnapshotBytes,
                  long snapshotBitsetBytes, long snapshotEstimatedBytes, boolean snapshotEstimated,
                  long cpuPageBytes, String scope) {}

    private final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    long gpuGeometry, gpuTexture, mesh, pages;
    private long bitsets, estimated;

    Report report() {
        return new Report(gpuGeometry, gpuTexture, mesh, bitsets + estimated, bitsets, estimated, true, pages,
            "Client-owned GPU allocations and mesh payloads. Snapshots use bitset capacity plus serialized "
            + "section sizes and NBT sizeInBytes. CPU pages cover completed pending sheets only. Excludes "
            + "object/container overhead, live atlas, shared indices, worker scratch, caches on disk and driver overhead.");
    }

    static final class Geometry {
        private long vertices, indices, filtered;
        Geometry(int count, int stride) { vertices = (long) count * stride; }
        void allocateIndex(int bytes, boolean water) {
            if (water) filtered = bytes;
            else indices = bytes;
        }
        long bytes() { return vertices + indices + filtered; }
        void clear() { vertices = indices = filtered = 0; }
    }

    static long pageBytes(int width, int height, int mip) {
        long total = 0;
        for (int i = 0; i <= mip; i++)
            total += 4L * Math.max(1, width >> i) * Math.max(1, height >> i);
        return total;
    }

    // MC 1.21.1 ByteBufferBuilder has no public capacity getter. Mirror its growth
    // for our single-result buffers, each consumed and closed before the next reserve.
    static final class Buffer extends ByteBufferBuilder {
        private int capacity, used;
        Buffer() { super(32768); capacity = 32768; }
        @Override public long reserve(int bytes) {
            long address = super.reserve(bytes);
            used += bytes;
            if (used > capacity) capacity = Math.max(used, capacity + Math.min(capacity, 2 << 20));
            return address;
        }
        @Override public Result build() {
            var result = super.build();
            used = 0;
            return result;
        }
        int capacity() { return capacity; }
    }

    void snapshot(Snapshot value) {
        if (!seen.add(value)) return;
        bitsets += value.outline().size() / 8L + value.walls().size() / 8L;
        for (var section : value.sections()) if (section != null) estimated += section.getSerializedSize();
        for (var tag : value.entities().values()) estimated += tag.sizeInBytes();
    }

    void bytes(byte[] data) { if (data != null && seen.add(data)) mesh += data.length; }
    void ints(int[] data) { if (data != null && seen.add(data)) mesh += 4L * data.length; }
    void longs(long[] data) { if (data != null && seen.add(data)) mesh += 8L * data.length; }
    void centers(Vector3f[] data) { if (data != null && seen.add(data)) mesh += 12L * data.length; }
    void ranges(FaceRanges data) { if (data != null && seen.add(data)) mesh += data.payloadBytes(); }

    void layer(BoardGeometry.Layer layer) {
        bytes(layer.bytes());
        centers(layer.centers());
        ints(layer.materials());
        ints(layer.starts());
        bytes(layer.waterDirections());
        ranges(layer.ranges());
    }

    void raw(TerrainMesh.LayerData layer) {
        bytes(layer.vertices());
        longs(layer.owners());
    }

    void tile(TerrainMesh tile) {
        if (seen.add(tile)) tile.layers.forEach(this::raw);
    }

    void picture(MeshBuild.Picture picture) {
        if (picture == null || !seen.add(picture)) return;
        picture.volume().chunks.values().forEach(this::snapshot);
        mesh += picture.volume().payloadBytes();
        picture.meshes().values().forEach(this::tile);
    }
}
