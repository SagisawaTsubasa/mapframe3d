package dev.mapframe3d;

import io.netty.buffer.Unpooled;
import java.util.*;
import net.minecraft.network.FriendlyByteBuf;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TerrainPreviewTest {
    private final Terrain.Key key = new Terrain.Key(UUID.randomUUID(), "source", -7, 14);
    private final Terrain frame = new Terrain(key, new byte[]{1, 2, 3});

    @Test void optionalModesChooseDensityFromConcurrentViewers() {
        assertEquals(0, TerrainPreview.Mode.OFF.level(5));
        assertEquals(0, TerrainPreview.Mode.AUTO.level(1));
        assertEquals(3, TerrainPreview.Mode.AUTO.level(2));
        assertEquals(3, TerrainPreview.Mode.AUTO.level(3));
        assertEquals(4, TerrainPreview.Mode.AUTO.level(4));
        assertEquals(3, TerrainPreview.Mode.LOD3.level(1));
        assertEquals(4, TerrainPreview.Mode.LOD4.level(1));
    }

    @Test void bothDensitiesAndReceiptsRoundTripWithoutTerrainPayloads() {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            for (int level : List.of(3,4)) {
                long[] samples = level == 3 ? new long[]{0,1L << 32 | 5,3L << 32 | 78,0}
                    : new long[]{4096L << 32 | 39012};
                var preview = new TerrainPreview(key, frame.version(), 123, level, samples);
                TerrainPreview.CODEC.encode(buf, preview);
                var read = TerrainPreview.CODEC.decode(buf);
                assertEquals(key, read.key());
                assertEquals(frame.version(), read.version());
                assertEquals(123, read.ticket());
                assertEquals(1 << level, read.step());
                assertArrayEquals(samples, read.samples());
                var ack = new TerrainPreview.Cached(key, read.ticket());
                TerrainPreview.Cached.CODEC.encode(buf, ack);
                assertEquals(ack, TerrainPreview.Cached.CODEC.decode(buf));
                assertFalse(buf.isReadable());
            }
        } finally { buf.release(); }
        assertThrows(IllegalArgumentException.class, () -> new TerrainPreview(key,1,2,2,new long[1]));
        assertThrows(IllegalArgumentException.class, () -> new TerrainPreview(key,1,2,3,new long[5]));
        assertThrows(IllegalArgumentException.class, () -> new TerrainPreview(key,1,2,4,new long[]{4097L << 32}));
    }

    @Test void onlyAnActiveViewersOwnReceiptSuppressesItsFullFrame() {
        var q = new PreviewQueue<String>();
        long ticket = q.defer(frame, 10, "cached");
        assertEquals(ticket, q.defer(frame, 10, "cold"));
        q.defer(frame, 10, "leaving");
        q.defer(frame, 10, "slow");
        q.remove(key, "leaving");
        q.cached("cached", new TerrainPreview.Cached(key, ticket));
        q.cached("stranger", new TerrainPreview.Cached(key, ticket));
        q.cached("cold", new TerrainPreview.Cached(key, ticket-1));
        q.drain(21, 1, (who, data) -> fail());
        var sent = new ArrayList<String>();
        q.drain(22, 1, (who, data) -> {
            assertSame(frame, data);
            sent.add(who);
        });
        assertEquals(List.of("cold"), sent);
        assertTrue(q.contains(key));
        q.drain(23, 4, (who, data) -> sent.add(who));
        assertEquals(List.of("cold","slow"), sent);
        assertFalse(q.contains(key));
        assertNotEquals(ticket, q.defer(frame, 30, "cold"));
        q.cached("cold", new TerrainPreview.Cached(key, ticket));
        assertTrue(q.contains(key));
    }

    @Test void panReceiptsAndTimeoutsDoNotWaitBehindOrdinaryPreviews() {
        var q = new PreviewQueue<String>();
        q.defer(frame,10,"ordinary");
        var pan = new Terrain(new Terrain.Key(key.world(),"d",2,1),new byte[12]);
        long ticket = q.defer(pan,11,"hit",true);
        q.defer(pan,11,"cold",true);
        q.defer(pan,11,"slow",true);
        q.cached("hit",new TerrainPreview.Cached(pan.key(),ticket));
        var sent = new ArrayList<String>();
        q.drain(14,4,(who,data) -> fail());
        q.drain(15,1,(who,data) -> sent.add(who));
        assertEquals(List.of("cold","slow"),sent);
        assertFalse(q.contains(pan.key()));
        assertTrue(q.contains(frame.key()));
        q.drain(22,1,(who,data) -> sent.add(who));
        assertEquals(List.of("cold","slow","ordinary"),sent);
    }

    @Test void smallPanMissesDrainOneCaptureGroupPerTickAcrossViewers() {
        var queue = new PreviewQueue<Integer>();
        for (int i = 0; i < 17; i++) queue.defer(frame, 1, i, true);
        var sent = new LinkedHashSet<Integer>();
        queue.drain(5, 0, (viewer, packet) -> assertTrue(sent.add(viewer)));
        assertEquals(16, sent.size());
        assertTrue(queue.contains(frame.key()));
        queue.drain(6, 0, (viewer, packet) -> assertTrue(sent.add(viewer)));
        assertEquals(17, sent.size());
        assertFalse(queue.contains(frame.key()));
    }

    @Test void largeMotionPacketsCannotConsumeExtraBandwidthOrStarveOrdinaryDelivery() {
        var q = new PreviewQueue<String>();
        var pan = new Terrain(new Terrain.Key(key.world(),"d",2,1),new byte[Terrain.LIMIT]);
        q.defer(pan,10,"a",true);
        q.defer(pan,10,"b",true);
        q.defer(frame,10,"ordinary");
        var sent = new ArrayList<String>();
        q.drain(22,1,(who,data) -> sent.add(who));
        assertEquals(List.of("a","ordinary"),sent);
        assertTrue(q.contains(pan.key()));
        q.drain(23,1,(who,data) -> sent.add(who));
        assertEquals(List.of("a","ordinary","b"),sent);
    }

    @Test void fullQueueUsesBackpressureAndReclaimsSharedBytesOnRelease() {
        var q = new PreviewQueue<String>();
        int count = 0;
        byte[] data = new byte[Terrain.LIMIT];
        while (q.hasRoom()) {
            assertTrue(count < 9);
            var k = new Terrain.Key(key.world(), "d", count++, 1);
            var next = new Terrain(k, data);
            q.defer(next, 10, "a");
            q.defer(next, 10, "b");
        }
        assertEquals(8, count);
        q.drain(100, 1, (who, packet) -> {});
        assertFalse(q.hasRoom());
        q.drain(100, 1, (who, packet) -> {});
        assertTrue(q.hasRoom());
    }
}
