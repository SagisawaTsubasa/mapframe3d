package dev.mapframe3d.client;

import dev.mapframe3d.Area;
import it.unimi.dsi.fastutil.longs.*;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.*;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;

/** The block renderer queries adjacent cells in the reduced lattice, not the live client level. */
final class TerrainView implements BlockAndTintGetter {
    final Area area;
    final int floor;
    final Sampling grid;
    private final Long2ObjectMap<Snapshot> chunks;
    private final Long2ObjectMap<BlockState> reduced = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectMap<BlockEntity> entities = new Long2ObjectOpenHashMap<>();
    private final ClientLevel level;
    private final Biome fallback;
    /** Absolute-coordinate fallback for seam culling; null keeps the single-area behavior. */
    private final Neighbor neighbor;

    interface Neighbor {
        Snapshot at(int absX, int absZ);
    }

    TerrainView(ClientLevel level, Area area, int floor, Sampling grid, Long2ObjectMap<Snapshot> chunks,
                Neighbor neighbor) {
        this.level = level;
        this.area = area;
        this.floor = floor;
        this.grid = grid;
        this.chunks = chunks;
        this.neighbor = neighbor;
        fallback = level.registryAccess().registryOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS);
    }

    private Snapshot chunk(int x, int z) {
        return chunk(chunks, area, neighbor, x, z);
    }

    /** Own snapshots are authoritative inside the area only; outside it the member gate
     *  (neighbor) decides. A non-16-aligned area keeps straddle chunks spanning the
     *  boundary, so the absolute coordinate routes the query. Static so headless tests
     *  can pin the routing table. */
    static Snapshot chunk(Long2ObjectMap<Snapshot> chunks, Area area, Neighbor neighbor, int x, int z) {
        boolean inside = x >= area.minX() && x < area.minX() + area.width()
            && z >= area.minZ() && z < area.minZ() + area.width();
        if (inside) {
            Snapshot snapshot = chunks.get(ChunkPos.asLong(x >> 4, z >> 4));
            if (snapshot != null) return snapshot;
        }
        return neighbor == null ? null : neighbor.at(x, z);
    }

    private BlockState source(int dx, int dy, int dz) {
        int x = area.minX() + dx, z = area.minZ() + dz;
        Snapshot snapshot = chunk(x, z);
        if (snapshot == null || snapshot == Snapshot.FOG) return null;
        BlockState state = snapshot.state(x, floor + dy, z);
        return state.isAir() ? null : state;
    }

    @Override public BlockState getBlockState(BlockPos pos) {
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        if (grid.step() == 1) {
            if (y < 0 || y >= grid.height()) return Blocks.AIR.defaultBlockState();
            BlockState value = source(x, y, z);
            return value == null ? Blocks.AIR.defaultBlockState() : value;
        }
        long key = pos.asLong();
        BlockState value = reduced.get(key);
        if (value == null) {
            if (grid.hasOwner(area, chunks, x, z)) value = grid.sample(x, y, z, this::source);
            if (value == null) value = Blocks.AIR.defaultBlockState();
            reduced.put(key, value);
        }
        return value;
    }

    BlockEntity entity(BlockPos real, Snapshot snapshot) {
        if (snapshot == null || snapshot == Snapshot.FOG) return null;
        var tag = snapshot.entities().get(real);
        if (tag == null) return null;
        long key = real.asLong();
        if (!entities.containsKey(key)) {
            var state = snapshot.state(real.getX(), real.getY(), real.getZ());
            var be = BlockEntity.loadStatic(real, state, tag.copy(), level.registryAccess());
            if (be != null) be.setLevel(level); // Detached, never added to a level or tick list.
            entities.put(key, be);
        }
        return entities.get(key);
    }

    @Override public BlockEntity getBlockEntity(BlockPos pos) {
        int x = area.minX() + pos.getX() * grid.step(), z = area.minZ() + pos.getZ() * grid.step();
        return entity(new BlockPos(x, floor + pos.getY() * grid.step(), z), chunk(x, z));
    }

    @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
    @Override public int getMinBuildHeight() { return 0; }
    @Override public int getHeight() { return grid.rows(); }
    @Override public float getShade(Direction direction, boolean shade) { return level.getShade(direction, shade); }
    @Override public LevelLightEngine getLightEngine() { return level.getLightEngine(); }
    @Override public int getBrightness(LightLayer layer, BlockPos pos) { return layer == LightLayer.SKY ? 15 : 0; }
    @Override public int getRawBrightness(BlockPos pos, int darkness) { return Math.max(0, 15 - darkness); }

    @Override public int getBlockTint(BlockPos pos, ColorResolver resolver) {
        int x = area.minX() + pos.getX() * grid.step(), z = area.minZ() + pos.getZ() * grid.step();
        Snapshot snapshot = chunk(x, z);
        Biome biome = snapshot == null ? null : snapshot.biome(x, floor + pos.getY() * grid.step(), z);
        return resolver.getColor(biome == null ? fallback : biome, x, z);
    }
}
