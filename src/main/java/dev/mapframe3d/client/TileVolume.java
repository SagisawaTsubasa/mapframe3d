package dev.mapframe3d.client;

import dev.mapframe3d.Area;
import it.unimi.dsi.fastutil.longs.*;
import java.util.BitSet;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;

/** Worker-only preprocessing of a frozen set of chunk references. No level or GL access.
 * Positions always start at the dimension bottom, even after a scroll. */
final class TileVolume {
    final Area area;
    final Sampling grid;
    final Long2ObjectMap<Snapshot> chunks;
    private final Long2ObjectMap<BitSet> reduced = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectMap<LongArrayList> candidates = new Long2ObjectOpenHashMap<>();
    private volatile boolean cancelled;

    void cancelPreparation() { cancelled = true; }

    private void checkActive() {
        if (cancelled) throw new java.util.concurrent.CancellationException();
    }

    TileVolume(Area area, int step, Long2ObjectMap<Snapshot> chunks) {
        this.area = area;
        this.grid = new Sampling(area, area.bottom(), step);
        this.chunks = chunks;
    }

    TileVolume prepare() {
        checkActive();
        int step = grid.step();
        // Detailed walls are already part of the decoded snapshots. Build the
        // expensive outline candidate lists only for validated cache misses.
        if (step == 1) return this;
        for (var entry : chunks.long2ObjectEntrySet()) {
            Snapshot snapshot = entry.getValue();
            if (snapshot == Snapshot.FOG) continue;
            var chunk = new ChunkPos(entry.getLongKey());
            int x = chunk.getMinBlockX() - area.minX(), z = chunk.getMinBlockZ() - area.minZ();
            var cells = new LongArrayList();
            candidates.put(entry.getLongKey(), cells);
            // A coarse cell may straddle source chunks. Scan only rows that intersect
            // a populated section from one of its possible contributors.
            var rows = new BitSet();
            int reach = Math.ceilDiv(step - 1, 16);
            for (int dx = 0; dx <= reach; dx++) for (int dz = 0; dz <= reach; dz++) {
                Snapshot near = chunks.get(ChunkPos.asLong(chunk.x + dx, chunk.z + dz));
                if (near == null || near == Snapshot.FOG) continue;
                for (int n = 0; n < near.sections().length; n++) {
                    var section = near.sections()[n];
                    if (section != null && !section.hasOnlyAir())
                        rows.set(n * 16 / step, (n * 16 + 15) / step + 1);
                }
            }
            for (int i = Math.max(0, Math.ceilDiv(x, step)); i < grid.columns() && i * step < x + 16; i++)
                for (int k = Math.max(0, Math.ceilDiv(z, step)); k < grid.columns() && k * step < z + 16; k++) {
                    checkActive();
                    var walls = new BitSet();
                    for (int j = rows.nextSetBit(0); j >= 0; j = rows.nextSetBit(j + 1)) {
                        BlockState state = state(i,j,k);
                        if (state == null) continue;
                        cells.add(QuadCells.pack(i,j,k));
                        if (state.isSolidRender(net.minecraft.world.level.EmptyBlockGetter.INSTANCE,
                            net.minecraft.core.BlockPos.ZERO) && state.getFluidState().isEmpty()
                            && !state.hasBlockEntity()) walls.set(j);
                    }
                    reduced.put(ChunkPos.asLong(i,k), walls);
                }
        }
        for (var cells : candidates.values()) {
            checkActive();
            cells.removeIf((long cell) -> enclosed(QuadCells.x(cell), QuadCells.y(cell), QuadCells.z(cell)));
        }
        return this;
    }

    long[] take(long id) {
        var cells = candidates.remove(id);
        return cells == null ? LongArrays.EMPTY_ARRAY : cells.toLongArray();
    }

    long[] detailed(long id) {
        Snapshot snapshot = chunks.get(id);
        if (snapshot == Snapshot.FOG) return LongArrays.EMPTY_ARRAY;
        var chunk = new ChunkPos(id);
        var cells = new LongArrayList();
        grid.visit(chunk.getMinBlockX() - area.minX(), chunk.getMinBlockZ() - area.minZ(),
            area.bottom(), snapshot, (i,j,k) -> {
                if (!enclosed(i,j,k)) cells.add(QuadCells.pack(i,j,k));
            });
        return cells.toLongArray();
    }

    long payloadBytes() {
        long bytes = 0;
        for (var walls : reduced.values()) bytes += walls.size() / 8L;
        for (var cells : candidates.values()) bytes += cells.elements().length * 8L;
        return bytes;
    }

    void forgetCandidates() { candidates.clear(); }

    BlockState state(int i, int j, int k) {
        if (grid.step() > 1 && !grid.hasOwner(area, chunks, i, k)) return null;
        return grid.sample(i, j, k, this::source);
    }

    private BlockState source(int x, int y, int z) {
        x += area.minX();
        z += area.minZ();
        Snapshot s = chunks.get(ChunkPos.asLong(x >> 4, z >> 4));
        if (s == null || s == Snapshot.FOG) return null;
        var section = s.section(y + area.bottom());
        if (section == null) return null;
        var state = section.getBlockState(x & 15, (y + area.bottom()) & 15, z & 15);
        return state.isAir() ? null : state;
    }

    private boolean enclosed(int x, int y, int z) {
        return wall(x,y,z) && wall(x-1,y,z) && wall(x+1,y,z) && wall(x,y-1,z)
            && wall(x,y+1,z) && wall(x,y,z-1) && wall(x,y,z+1);
    }

    boolean wall(int x, int y, int z) {
        if (x < 0 || z < 0 || y < 0 || x >= grid.columns() || z >= grid.columns() || y >= grid.rows())
            return false;
        if (grid.step() != 1) {
            var walls = reduced.get(ChunkPos.asLong(x,z));
            return walls != null && walls.get(y);
        }
        x += area.minX();
        z += area.minZ();
        Snapshot s = chunks.get(ChunkPos.asLong(x >> 4, z >> 4));
        return s != null && s.walls().get(((z & 15) * 16 + (x & 15)) * grid.height() + y);
    }

    void addTo(BoardShell shell, int offsetX, int offsetZ) {
        if (grid.step() != 1) {
            for (var entry : reduced.long2ObjectEntrySet()) {
                long key = entry.getLongKey();
                shell.column(offsetX + ChunkPos.getX(key), offsetZ + ChunkPos.getZ(key), entry.getValue(), 0);
            }
            return;
        }
        for (var entry : chunks.long2ObjectEntrySet()) {
            if (entry.getValue() == Snapshot.FOG) continue;
            var chunk = new ChunkPos(entry.getLongKey());
            for (int column = 0; column < 256; column++) {
                int x = chunk.getMinBlockX() + (column & 15) - area.minX();
                int z = chunk.getMinBlockZ() + (column >> 4) - area.minZ();
                if (x >= 0 && z >= 0 && x < grid.width() && z < grid.width())
                    shell.column(offsetX + x, offsetZ + z, entry.getValue().walls(), column * grid.height());
            }
        }
    }
}
