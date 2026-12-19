package dev.mapframe3d.client;

import dev.mapframe3d.Area;
import java.util.Arrays;

/** The lattice starts at the map boundary, so a three-wide cell can cross a chunk edge. */
record Sampling(int width, int height, int step) {
    Sampling(Area area, int floor, int step) {
        this(area.width(), area.bottom() + area.height() - floor, step);
    }

    static int level(double distance, int range) {
        return distance < range / 2.0 ? 0 : distance < range ? 1 : 2;
    }

    static int select(double distance, int range, int base, int l1, int l2) {
        return switch (level(distance, range)) {
            case 0 -> 1;
            case 1 -> base * l1;
            default -> base * l2;
        };
    }

    /** The LOD stage ladder, coarsest first: the L2, L1 and L0 source steps deduplicated
     *  and sorted descending, so config values need not be ordered. */
    static int[] ladder(int base, int l1, int l2) {
        int[] steps = {base * l2, base * l1, 1};
        Arrays.sort(steps);
        int[] out = new int[3];
        int count = 0;
        for (int i = steps.length - 1; i >= 0; i--)
            if (count == 0 || steps[i] != out[count - 1]) out[count++] = steps[i];
        return Arrays.copyOf(out, count);
    }

    // Vanilla fog uses Position + ChunkOffset before the model-view transform.
    float scale() { return 1.0F / width; }

    int columns() { return Math.ceilDiv(width, step); }
    int rows() { return Math.ceilDiv(height, step); }
    int span(int cell) { return Math.min(step, width - cell * step); }
    int rise(int cell) { return Math.min(step, height - cell * step); }

    // The chunk containing the lower corner is the only one that emits this cell.
    // A fog owner emits no terrain even if the far end overlaps a generated chunk.
    boolean hasOwner(Area area, it.unimi.dsi.fastutil.longs.Long2ObjectMap<Snapshot> chunks, int i, int k) {
        if (i < 0 || k < 0 || i >= columns() || k >= columns()) return false;
        var owner = chunks.get(net.minecraft.world.level.ChunkPos.asLong(
            (area.minX() + i * step) >> 4, (area.minZ() + k * step) >> 4));
        return owner != null && owner != Snapshot.FOG;
    }

    @FunctionalInterface interface Source<T> {
        T at(int x, int y, int z);
    }

    /** Prefer the uppermost occupied voxel, preserving thin surfaces without inventing colors. */
    <T> T sample(int i, int j, int k, Source<T> source) {
        if (i < 0 || j < 0 || k < 0 || i >= columns() || k >= columns() || j >= rows()) return null;
        int x0 = i * step, y0 = j * step, z0 = k * step;
        for (int y = y0 + rise(j) - 1; y >= y0; y--)
            for (int z = z0; z < z0 + span(k); z++)
                for (int x = x0; x < x0 + span(i); x++) {
                    T value = source.at(x, y, z);
                    if (value != null) return value;
                }
        return null;
    }

    @FunctionalInterface interface CellConsumer {
        void visit(int i, int j, int k);
    }

    void visit(int localX, int localZ, int floor, Snapshot chunk, CellConsumer consumer) {
        if (step == 1) {
            // The bottom cut exposes cells that might have been surrounded when the snapshot was built.
            int start = (floor - chunk.bottom()) << 8;
            // A non-16-aligned area keeps straddle chunks: clip the emission to the map
            // while face culling still queries outside columns through TerrainView's gate.
            for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                int cx = localX + x, cz = localZ + z;
                if (cx >= 0 && cx < width && cz >= 0 && cz < width) consumer.visit(cx, 0, cz);
            }
            var mask = chunk.outline();
            for (int bit = mask.nextSetBit(Math.max(0, start + 256)); bit >= 0; bit = mask.nextSetBit(bit + 1)) {
                int cx = localX + (bit & 15), cz = localZ + ((bit >> 4) & 15);
                if (cx >= 0 && cx < width && cz >= 0 && cz < width)
                    consumer.visit(cx, (bit - start) >> 8, cz);
            }
        } else {
            // Only the chunk containing the lower corner owns a cube.
            for (int i = Math.max(0, Math.ceilDiv(localX, step)); i < columns() && i * step < localX + 16; i++)
                for (int k = Math.max(0, Math.ceilDiv(localZ, step)); k < columns() && k * step < localZ + 16; k++)
                    for (int j = 0; j < rows(); j++) consumer.visit(i, j, k);
        }
    }
}
