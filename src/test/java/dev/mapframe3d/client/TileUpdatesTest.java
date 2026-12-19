package dev.mapframe3d.client;

import dev.mapframe3d.Area;
import dev.mapframe3d.BoardMembers;
import dev.mapframe3d.Terrain;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.*;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TileUpdatesTest {
    @Test void stalledTilePublishesOnlyOnceUntilAnotherChunkOrEditArrives() {
        var changes = new TileUpdates();
        changes.arrived(100);
        long later = 2_000_000_100L;
        assertFalse(changes.canStart(64, 0, 0, later));
        assertFalse(changes.canStart(64, 62, 0, 101));
        assertTrue(changes.canStart(64, 62, 0, later));
        assertFalse(TerrainRenderer.complete(64, 62, 62, 2, 2, false));
        assertFalse(changes.canStart(64, 62, 62, later));
        changes.add(7);
        assertTrue(changes.canStart(64, 62, 62, later));
        changes.arrived(later);
        assertFalse(changes.canStart(64, 63, 62, later));
        assertTrue(changes.canStart(64, 64, 62, later));
        assertFalse(TerrainRenderer.complete(64, 64, 62, 2, 2, false));
        assertTrue(TerrainRenderer.complete(64, 64, 64, 2, 2, false));
    }

    @Test void busySourcePublishesInOrderAndCoalescesOnlyQueuedVersions() {
        var key = new Terrain.Key(UUID.randomUUID(), "d", 0, 0);
        var a = new Terrain(key, new byte[]{1});
        var b = new Terrain(key, new byte[]{2});
        var fog = new Terrain(key, new byte[0]);
        var queue = new ClientTerrain.DecodeQueue();
        assertTrue(queue.offer(a));
        assertFalse(queue.offer(b));
        assertFalse(queue.offer(fog));
        assertSame(fog, queue.completed(true));
        assertNull(queue.completed(true));
        assertFalse(queue.offer(fog));
        assertTrue(queue.offer(a));
        assertNull(queue.completed(false));
        assertTrue(queue.offer(a));
        assertTrue(new ClientTerrain.DecodeQueue().offer(a));
    }

    @Test void liveChangesDoNotRestartTheCurrentGenerationOrDisappearOnCommit() {
        var changes = new TileUpdates();
        var all = LongSet.of(1, 2, 3);
        changes.add(1);
        var initial = changes.begin(all, false, true);
        for (int i = 0; i < 100; i++) changes.add(1);
        changes.add(2);
        assertEquals(all, initial);
        changes.committed();
        assertEquals(LongSet.of(1, 2), changes.begin(all, true, false));
        changes.committed(); // warming L2 must not eat the edits for L0
        assertEquals(LongSet.of(1, 2), changes.begin(all, true, true));
        changes.add(3);
        changes.abort();
        assertEquals(all, changes.begin(all, true, true));
        changes.committed();
        assertEquals(0, changes.size());
    }

    @Test void intermediateCoarseReadsCannotFlashOverFinerViews() {
        assertEquals(2, TileUpdates.firstStage(-1, 0, false));
        assertTrue(TileUpdates.publish(-1, 0, 2));
        assertTrue(TileUpdates.publish(2, 0, 1));
        assertEquals(2, TileUpdates.firstStage(0, 1, false));
        assertFalse(TileUpdates.publish(0, 1, 2));
        assertTrue(TileUpdates.publish(0, 1, 1));
        assertTrue(TileUpdates.publish(0, 2, 2));
        assertFalse(TileUpdates.publish(0, 0, 2));
        assertFalse(TileUpdates.publish(0, 0, 1));
        assertTrue(TileUpdates.publish(0, 0, 0));
    }

    private static BoardMembers board(BlockPos core, BlockPos tile, int x) {
        return new BoardMembers(UUID.randomUUID(), 1, core, -64, "d", 0, -64, 384,
            new long[]{tile.asLong()}, new int[]{x}, new int[]{0});
    }

    @Test void independentBoardsUsingTheSameSourceSelectFromTheirOwnCore() {
        var area = new Area("d", 0, 0, 0, -64, 384);
        var near = board(BlockPos.ZERO, new BlockPos(1,0,0), 0);
        var far = board(new BlockPos(12,0,0), new BlockPos(11,0,0), 0);
        var stale = board(far.core(), new BlockPos(1,0,0), 128);
        var registry = new LinkedHashMap<UUID,BoardMembers>();
        for (var entry : List.of(stale, near, far)) registry.put(entry.board(), entry);
        for (var entry : List.of(far, near)) {
            var index = new BoardIndex(entry.tiles()[0], area, registry);
            assertEquals(entry.board(), index.board());
            assertEquals(entry == near ? 0 : 2, Sampling.level(index.core(new BlockPos(6,0,0)).getX(), 10));
        }
    }
}
