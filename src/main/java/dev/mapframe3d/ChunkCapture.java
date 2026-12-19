package dev.mapframe3d;

import io.netty.buffer.Unpooled;
import java.util.*;
import java.util.function.Supplier;
import net.minecraft.core.*;
import net.minecraft.core.registries.*;
import net.minecraft.nbt.*;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/** Runs on the server thread. The storage worker only supplies a detached NBT document. */
record ChunkCapture(byte[] data, int highest, long[] samples) {
    private static final org.slf4j.Logger LOG = com.mojang.logging.LogUtils.getLogger();
    private static final Set<String> warned = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static void skipped(String type, BlockPos pos, RuntimeException failure) {
        if (warned.add(type))
            LOG.warn("MF3D_ENTITY_SKIPPED {} at {}. Keeping terrain, suppressing repeats for this type", type, pos, failure);
    }

    static ChunkCapture live(ServerLevel level, LevelChunk chunk) {
        return live(level, chunk, 0);
    }

    static ChunkCapture live(ServerLevel level, LevelChunk chunk, int preview) {
        return encode(level, chunk.getSections(), chunk.getBlockEntities().values(), preview);
    }

    static ChunkCapture stored(ServerLevel level, Terrain.Key key, Optional<CompoundTag> raw) {
        return stored(level, key, raw, 0);
    }

    static ChunkCapture stored(ServerLevel level, Terrain.Key key, Optional<CompoundTag> raw, int preview) {
        if (raw.isEmpty()) return new ChunkCapture(new byte[0], Integer.MIN_VALUE, null);
        var source = level.getChunkSource();
        CompoundTag tag = source.chunkMap.upgradeChunkTag(level.dimension(),
            () -> level.getServer().overworld().getDataStorage(), raw.get().copy(),
            source.getGenerator().getTypeNameForDataFixer());
        if (ChunkStatus.byName(tag.getString("Status")) != ChunkStatus.FULL)
            return new ChunkCapture(new byte[0], Integer.MIN_VALUE, null);
        if (tag.getInt("xPos") != key.x() || tag.getInt("zPos") != key.z())
            throw new IllegalArgumentException("Misplaced terrain chunk");
        var biomes = level.registryAccess().registryOrThrow(Registries.BIOME);
        var biomeCodec = PalettedContainer.codecRO(biomes.asHolderIdMap(), biomes.holderByNameCodec(),
            PalettedContainer.Strategy.SECTION_BIOMES, biomes.getHolderOrThrow(Biomes.PLAINS));
        var states = PalettedContainer.codecRW(Block.BLOCK_STATE_REGISTRY,
            net.minecraft.world.level.block.state.BlockState.CODEC, PalettedContainer.Strategy.SECTION_STATES,
            Blocks.AIR.defaultBlockState());
        LevelChunkSection[] sections = new LevelChunkSection[level.getSectionsCount()];
        for (Tag value : tag.getList("sections", Tag.TAG_COMPOUND)) {
            CompoundTag section = (CompoundTag) value;
            int index = level.getSectionIndexFromSectionY(section.getByte("Y"));
            if (index < 0 || index >= sections.length || !section.contains("block_states")) continue;
            sections[index] = new LevelChunkSection(states.parse(NbtOps.INSTANCE, section.get("block_states")).getOrThrow(),
                section.contains("biomes") ? biomeCodec.parse(NbtOps.INSTANCE, section.get("biomes")).getOrThrow()
                    : new LevelChunkSection(biomes).getBiomes());
        }
        var entities = new ArrayList<BlockEntity>();
        for (Tag value : tag.getList("block_entities", Tag.TAG_COMPOUND)) {
            CompoundTag be = (CompoundTag) value;
            BlockPos pos = new BlockPos(be.getInt("x"), be.getInt("y"), be.getInt("z"));
            int i = level.getSectionIndex(pos.getY());
            if (i < 0 || i >= sections.length || sections[i] == null || !key.pos().equals(new net.minecraft.world.level.ChunkPos(pos))) continue;
            var state = sections[i].getBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
            try {
                var entity = BlockEntity.loadStatic(pos, state, be, level.registryAccess());
                if (entity != null) entities.add(entity);
            } catch (RuntimeException failure) {
                skipped(be.getString("id"), pos, failure);
            }
        }
        return encode(level, sections, entities, preview);
    }

    private static ChunkCapture encode(ServerLevel level, LevelChunkSection[] sections,
                                       Collection<BlockEntity> entities, int preview) {
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            int highest = Integer.MIN_VALUE;
            buf.writeInt(level.getMinBuildHeight()).writeInt(level.getHeight());
            for (int i = sections.length - 1; i >= 0; i--) {
                LevelChunkSection s = sections[i];
                if (s == null || s.hasOnlyAir()) continue;
                if (highest == Integer.MIN_VALUE) highest = top(s) + level.getMinBuildHeight() + 16 * i;
                buf.writeVarInt(i + 1);
                s.write(buf);
            }
            buf.writeVarInt(0);
            // Do not send saved inventories or server-only data. Use the vanilla client update contract.
            for (BlockEntity be : entities.stream().sorted(Comparator.comparing(BlockEntity::getBlockPos)).toList()) {
                if (be instanceof TileEntity) continue;
                appendUpdate(buf, be.getBlockPos(), be.getClass().getName(), () -> {
                    CompoundTag update = be.getUpdateTag(level.registryAccess()).copy();
                    update.putString("id", BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType()).toString());
                    return update;
                });
            }
            if (buf.readableBytes() > Terrain.LIMIT) throw new IllegalStateException("Terrain payload too large");
            byte[] data = new byte[buf.readableBytes()];
            buf.readBytes(data);
            return new ChunkCapture(data, highest, preview == 0 ? null : sample(sections, preview));
        } finally {
            buf.release();
        }
    }

    // At most four columns from the already captured sections, with no extra chunk load.
    static long[] sample(LevelChunkSection[] sections, int level) {
        int step = 1 << level;
        long[] result = new long[(16 / step) * (16 / step)];
        int offset = 0;
        for (int z = step / 2; z < 16; z += step) for (int x = step / 2; x < 16; x += step) {
            search: for (int i = sections.length - 1; i >= 0; i--) {
                var section = sections[i];
                if (section == null || section.hasOnlyAir()) continue;
                for (int y = 15; y >= 0; y--) {
                    var state = section.getBlockState(x,y,z);
                    if (state.isAir()) continue;
                    result[offset] = ((long)(i * 16 + y + 1) << 32) | Block.getId(state);
                    break search;
                }
            }
            offset++;
        }
        return result;
    }

    // A stored entity is deliberately detached. Some mods require a ticking level
    // for getUpdateTag. Never attach it to the real world or send its save data.
    static void appendUpdate(FriendlyByteBuf buf, BlockPos pos, String type, Supplier<CompoundTag> tag) {
        int start = buf.writerIndex();
        try {
            CompoundTag update = Objects.requireNonNull(tag.get());
            buf.writeBlockPos(pos);
            buf.writeNbt(update);
            if (buf.writerIndex() > Terrain.LIMIT) throw new IllegalStateException("Update exceeds terrain budget");
        } catch (RuntimeException failure) {
            buf.writerIndex(start);
            skipped(type, pos, failure);
        }
    }

    private static int top(LevelChunkSection section) {
        for (int y = 15; y >= 0; y--) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++)
            if (!section.getBlockState(x, y, z).isAir()) return y;
        return 0;
    }
}
