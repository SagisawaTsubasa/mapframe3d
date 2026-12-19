package dev.mapframe3d.client;

import dev.mapframe3d.Terrain;
import io.netty.buffer.Unpooled;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;

/** Detached palettes, never installed in ClientChunkCache. Immutable after publication. */
record Snapshot(long version, int bottom, LevelChunkSection[] sections, BitSet outline,
                Map<BlockPos, CompoundTag> entities, BitSet walls) {
    Snapshot(long version, int bottom, LevelChunkSection[] sections, BitSet outline, Map<BlockPos, CompoundTag> entities) {
        this(version, bottom, sections, outline, entities, new BitSet());
    }
    static final Snapshot FOG = new Snapshot(0, 0, new LevelChunkSection[0], new BitSet(), Map.of());

    static Snapshot decode(Terrain frame, Registry<Biome> biomes, SnapshotStore cache) {
        if (frame.fog()) return FOG;
        return decode(frame, biomes, cache, cache.load(frame));
    }

    static Snapshot decode(Terrain frame, Registry<Biome> biomes, SnapshotStore cache, BitSet outline) {
        var buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(frame.data()));
        try {
            int bottom = buf.readInt();
            int height = buf.readInt();
            if (height < 16 || height > 4096 || height % 16 != 0) throw new IllegalArgumentException("Bad map height");
            var sections = new LevelChunkSection[height / 16];
            for (int i = buf.readVarInt(); i != 0; i = buf.readVarInt()) {
                if (i < 1 || i > sections.length || sections[i-1] != null) throw new IllegalArgumentException("Bad section index");
                var section = new LevelChunkSection(biomes);
                section.read(buf);
                sections[i-1] = section;
            }
            Map<BlockPos, CompoundTag> entities = new HashMap<>();
            while (buf.isReadable()) {
                var pos = buf.readBlockPos();
                var tag = buf.readNbt();
                if (tag != null && (pos.getX() >> 4) == frame.key().x() && (pos.getZ() >> 4) == frame.key().z())
                    entities.put(pos, tag);
            }
            // Column-major occupancy for the exterior-air pass. Compute on the decode
            // worker, including cache hits: the outline alone cannot identify a wall.
            BitSet walls = new BitSet();
            byte[] cells = outline == null ? new byte[height << 8] : null;
            for (int i = 0; i < sections.length; i++) {
                LevelChunkSection s = sections[i];
                if (s == null || s.hasOnlyAir()) continue;
                for (int j = 0; j < 4096; j++) {
                    BlockState state = s.getBlockState(j & 15, j >> 8, (j >> 4) & 15);
                    if (state.isAir()) continue;
                    boolean solid = !state.hasBlockEntity() && state.getFluidState().isEmpty()
                        && state.isSolidRender(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
                    if (solid) walls.set((j & 255) * height + i * 16 + (j >> 8));
                    if (cells != null) cells[(i << 12) | j] = solid ? Outline.SOLID : Outline.DETAIL;
                }
            }
            if (outline == null) {
                outline = Outline.extract(cells);
                cache.save(frame, outline);
            }
            return new Snapshot(frame.version(), bottom, sections, outline, Map.copyOf(entities), walls);
        } finally { buf.release(); }
    }

    LevelChunkSection section(int y) {
        int index = (y - bottom) >> 4;
        return index < 0 || index >= sections.length ? null : sections[index];
    }

    BlockState state(int x, int y, int z) {
        var section = section(y);
        return section == null ? Blocks.AIR.defaultBlockState() : section.getBlockState(x & 15, y & 15, z & 15);
    }

    Biome biome(int x, int y, int z) {
        var section = section(y);
        return section == null ? null : section.getNoiseBiome((x & 15) >> 2, (y & 15) >> 2, (z & 15) >> 2).value();
    }
}
