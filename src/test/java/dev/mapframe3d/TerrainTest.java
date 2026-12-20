package dev.mapframe3d;

import io.netty.buffer.Unpooled;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TerrainTest {
    @Test void panPipelinesReadsOverThePreviousTicksCompletions() {
        var work = new TerrainPush.Work<Integer>();
        for (int i = 0; i < 256; i++) work.queue.add(i);
        var finished = new LinkedHashSet<Integer>();
        for (int tick = 0; tick <= 16; tick++) {
            var ready = work.pending.stream().limit(16).toList();
            int start = work.motionStarts();
            for (int n = 0; n < start; n++) work.pending.add(work.queue.removeFirst());
            assertTrue(work.pending.size() <= 32);
            if (tick > 0) assertEquals(16, ready.size());
            for (var key : ready) assertTrue(finished.add(key));
            work.pending.removeAll(ready);
        }
        assertEquals(256, finished.size());
        assertTrue(work.queue.isEmpty());
        assertTrue(work.pending.isEmpty());
    }

    @Test void panPromotesOnlyNewWorkAndReversalDropsObsoleteReads() {
        var normal = new TerrainPush.Work<Integer>();
        var motion = new TerrainPush.Work<Integer>();
        for (int i = 0; i < 5; i++) normal.schedule(i, motion, false);
        normal.pending.add(normal.queue.removeFirst());
        normal.schedule(0, motion, true);
        normal.schedule(1, motion, true);
        motion.pending.add(motion.queue.removeFirst());
        normal.schedule(1, motion, false);
        normal.schedule(3, motion, true);
        normal.schedule(5, motion, true);
        normal.schedule(5, motion, false);
        assertEquals(List.of(2,4), List.copyOf(normal.queue));
        assertEquals(Set.of(0), normal.pending);
        assertEquals(Set.of(1), motion.pending);
        assertEquals(List.of(3,5), List.copyOf(motion.queue));
        var live = Set.of(0,2,4,5);
        normal.retain(live);
        motion.retain(live);
        assertTrue(motion.pending.isEmpty());
        assertEquals(Set.of(5), motion.queue);
        assertEquals(List.of(2,4), List.copyOf(normal.queue));
    }

    @Test void detachedLootContainerCannotDiscardTerrainOrOtherClientUpdates() {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            buf.writeInt(-64).writeInt(384);
            buf.writeVarInt(0);
            var first = new BlockPos(-1568, 70, 832);
            var tag = new CompoundTag();
            tag.putString("id", "test:display");
            ChunkCapture.appendUpdate(buf, first, "display", () -> tag);
            int end = buf.writerIndex();
            ChunkCapture.appendUpdate(buf, first.above(), "lootr", () -> {
                throw new NullPointerException("getLevel() is null");
            });
            ChunkCapture.appendUpdate(buf, first.below(), "large", () -> {
                var oversized = new CompoundTag();
                oversized.putByteArray("data", new byte[Terrain.LIMIT]);
                return oversized;
            });
            assertEquals(end, buf.writerIndex());
            ChunkCapture.appendUpdate(buf, first.east(), "display", () -> tag);
            assertEquals(-64, buf.readInt());
            assertEquals(384, buf.readInt());
            assertEquals(0, buf.readVarInt());
            for (var pos : List.of(first, first.east())) {
                assertEquals(pos, buf.readBlockPos());
                assertEquals(tag, buf.readNbt());
            }
            assertFalse(buf.isReadable());
        } finally { buf.release(); }
    }

    @Test void viewerBetweenDimensionsIsNotMarkedDelivered() {
        var delivery = new TerrainPush.Delivery<String>();
        var viewers = Set.of("here", "travelling");
        var sent = new ArrayList<String>();
        delivery.publish(viewers, 7, "here"::equals, sent::add);
        assertTrue(delivery.missing(viewers));
        delivery.publish(viewers, 7, sent::add);
        assertEquals(List.of("here", "travelling"), sent);
        assertFalse(delivery.missing(viewers));
    }

    @Test void twentyFiveMapsCoverFortyByFortyChunks() {
        var id = UUID.randomUUID();
        var keys = new HashSet<Terrain.Key>();
        Area base = new Area("minecraft:overworld", -128, 0, 0, -64, 384);
        for (int x = -2; x <= 2; x++) for (int z = -2; z <= 2; z++)
            TerrainPush.coverage(id, base.offset(x, z), key -> assertTrue(keys.add(key)));
        assertEquals(1600, keys.size());
        assertTrue(keys.contains(new Terrain.Key(id, base.dimension(), -28, -20)));
        TerrainPush.coverage(id, new Area("minecraft:the_nether", -192, 64, 1, 0, 256), keys::add);
        assertEquals(1856, keys.size());
    }

    @Test void chunksPerSideMatchesTheServerCoverage() {
        // Aligned areas cover exactly 8 chunks per side; non-16-aligned ones straddle into
        // 9. Negative coordinates floor the same way (arithmetic shift).
        assertEquals(8, new Area("minecraft:overworld", 4096, 4096, 0, -64, 384).chunksX());
        assertEquals(8, new Area("minecraft:overworld", 4096, 4096, 0, -64, 384).chunksZ());
        assertEquals(9, new Area("minecraft:overworld", 4101, 4096, 0, -64, 384).chunksX());
        assertEquals(8, new Area("minecraft:overworld", 4101, 4096, 0, -64, 384).chunksZ());
        assertEquals(8, new Area("minecraft:overworld", -4096, -4096, 0, -64, 384).chunksX());
        assertEquals(8, new Area("minecraft:overworld", -4096, -4096, 0, -64, 384).chunksZ());
        assertEquals(9, new Area("minecraft:overworld", -4091, -4096, 0, -64, 384).chunksX());
        assertEquals(8, new Area("minecraft:overworld", -4091, -4096, 0, -64, 384).chunksZ());
        assertEquals(16, new Area("minecraft:overworld", 4096, 4096, 1, -64, 384).chunksX());
        assertEquals(16, new Area("minecraft:overworld", 4096, 4096, 1, -64, 384).chunksZ());
        // Same-source check: the server streams exactly chunksX*chunksZ keys per area,
        // and the axes disagree when the origin's 16-alignment differs per axis.
        var id = UUID.randomUUID();
        var area = new Area("minecraft:overworld", 4101, 4096, 0, -64, 384);
        var streamed = new HashSet<Terrain.Key>();
        TerrainPush.coverage(id, area, streamed::add);
        assertEquals(area.chunksX() * area.chunksZ(), streamed.size());
    }

    @Test void twoViewersShareVersionsAndResubscribeIndependently() {
        var deliveries = new TerrainPush.Delivery<String>();
        List<String> sent = new ArrayList<>();
        var both = Set.of("a", "b");
        deliveries.publish(both, 0, sent::add);
        deliveries.publish(both, 0, sent::add);
        assertEquals(2, sent.size());
        List<String> departed = new ArrayList<>();
        deliveries.retain(Set.of("b"), departed::add);
        assertEquals(List.of("a"), departed);
        assertTrue(deliveries.missing(both));
        deliveries.publish(both, 0, sent::add);
        assertEquals("a", sent.get(2));
        deliveries.publish(both, -13, sent::add);
        assertEquals(5, sent.size());
        assertFalse(deliveries.missing(both));
    }

    @Test void evictionIsScopedToWorldAndDimension() {
        var id = UUID.randomUUID();
        var key = new Terrain.Key(id, "minecraft:the_end", -4, 2);
        var packet = new Terrain.Release(id, key.dimension(), new long[]{key.pos().toLong()});
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            Terrain.Release.CODEC.encode(buf, packet);
            var evicted = new ArrayList<Terrain.Key>();
            Terrain.Release.CODEC.decode(buf).forEach(evicted::add);
            assertEquals(List.of(key), evicted);
            assertFalse(buf.isReadable());
        } finally { buf.release(); }
    }

    @Test void generatedEmptyChunkIsDistinctFromFog() {
        var key = new Terrain.Key(UUID.randomUUID(), "minecraft:the_end", -1, 67);
        for (byte[] bytes : new byte[][]{new byte[0], new byte[9]}) {
            var buf = new FriendlyByteBuf(Unpooled.buffer());
            try {
                Terrain.CODEC.encode(buf, new Terrain(key, bytes));
                Terrain frame = Terrain.CODEC.decode(buf);
                assertEquals(key, frame.key());
                assertArrayEquals(bytes, frame.data());
                assertEquals(bytes.length == 0, frame.fog());
            } finally { buf.release(); }
        }
    }
}
