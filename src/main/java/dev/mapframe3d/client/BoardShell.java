package dev.mapframe3d.client;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.BitSet;
import net.minecraft.world.level.ChunkPos;

/**
 * Six-connected exterior flood on vertical air runs. A 384-high empty column is one
 * node. Two runs share a face iff their half-open Y intervals overlap. Node zero is
 * the exterior. Sparse chunk coverage avoids filling holes in an L-shaped board.
 * Only the assembly worker builds and queries this graph.
 */
final class BoardShell {
    private final Long2ObjectOpenHashMap<int[]> columns = new Long2ObjectOpenHashMap<>();
    private final IntArrayList low = new IntArrayList(), high = new IntArrayList(), parent = new IntArrayList();
    private final int floor, height;
    private static final int ABSENT = 0;

    BoardShell(int floor, int height) {
        this.floor = floor;
        this.height = height;
        run(0, 0);
    }

    void column(int x, int z, BitSet walls, int start) {
        int[] page = columns.computeIfAbsent(ChunkPos.asLong(x >> 4, z >> 4), k -> new int[512]);
        int slot = ((z & 15) << 5) | ((x & 15) << 1);
        page[slot] = parent.size();
        int y = walls.nextClearBit(start + floor) - start;
        while (y < height) {
            int end = walls.nextSetBit(start + y);
            int top = end < 0 ? height : Math.min(end - start, height);
            int id = run(y, top);
            if (y == floor || top == height) join(0, id);
            if (top == height) break;
            y = walls.nextClearBit(start + top) - start;
        }
        page[slot + 1] = parent.size();
    }

    void connect() {
        connect(() -> {});
    }

    void connect(Runnable checkActive) {
        for (var entry : columns.long2ObjectEntrySet()) {
            checkActive.run();
            var pos = new ChunkPos(entry.getLongKey());
            int[] page = entry.getValue();
            for (int slot = 0; slot < 512; slot += 2) {
                int a = page[slot], end = page[slot + 1];
                if (a == ABSENT || a == end) continue;
                int x = pos.getMinBlockX() + (slot >> 1 & 15), z = pos.getMinBlockZ() + (slot >> 5);
                link(a, end, x - 1, z, true);
                link(a, end, x, z - 1, true);
                link(a, end, x + 1, z, false);
                link(a, end, x, z + 1, false);
            }
        }
    }

    private void link(int a, int end, int x, int z, boolean joinInterior) {
        int[] page = columns.get(ChunkPos.asLong(x >> 4, z >> 4));
        int slot = ((z & 15) << 5) | ((x & 15) << 1);
        if (page == null || page[slot] == ABSENT) {
            while (a < end) join(0, a++);
        } else if (joinInterior) {
            int b = page[slot], stop = page[slot + 1];
            while (a < end && b < stop) {
                int topA = high.getInt(a), topB = high.getInt(b);
                if (low.getInt(a) < topB && low.getInt(b) < topA) join(a, b);
                if (topA <= topB) a++;
                if (topB <= topA) b++;
            }
        }
    }

    /** Missing columns (including confirmed fog) cannot hide geometry. Full opaque
     * cubes are walls. Glass, water, leaves and other detail keep a line of sight. */
    boolean exterior(int x, int y, int z) {
        if (y < floor || y >= height) return true;
        int[] page = columns.get(ChunkPos.asLong(x >> 4, z >> 4));
        int slot = ((z & 15) << 5) | ((x & 15) << 1);
        if (page == null || page[slot] == ABSENT) return true;
        for (int a = page[slot]; a < page[slot + 1]; a++) {
            if (y < low.getInt(a)) return false;
            if (y < high.getInt(a)) return root(a) == 0;
        }
        return false;
    }

    private int run(int from, int to) {
        int id = parent.size();
        low.add(from);
        high.add(to);
        parent.add(id);
        return id;
    }

    private int root(int id) {
        while (parent.getInt(id) != id) {
            int p = parent.getInt(parent.getInt(id));
            parent.set(id, p);
            id = p;
        }
        return id;
    }

    private void join(int a, int b) {
        int left = root(a), right = root(b);
        if (left != right) parent.set(Math.max(left, right), Math.min(left, right));
    }
}
