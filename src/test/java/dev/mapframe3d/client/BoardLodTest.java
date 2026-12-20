package dev.mapframe3d.client;

import dev.mapframe3d.BoardMembers;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BoardLodTest {
    @Test void successiveRemovalsStayCoarseOnlyUntilTheReplacementIsOnScreen() {
        var lod = new BoardLod();
        assertEquals(0,lod.update(1,10,0));
        lod.removed();
        assertEquals(2,lod.update(1,10,1));
        assertEquals(0,lod.target());
        lod.removed();
        assertEquals(2,lod.update(7,10,2));
        assertTrue(lod.shrinking());
        lod.published();
        assertFalse(lod.shrinking());
        assertEquals(1,lod.update(7,10,3));
    }

    @Test void staggeredFirstImagesShareCoarseStageButMissingChunksCannotHoldOtherBoards() {
        var board = new BoardLod();
        var other = new BoardLod();
        board.arrived(100);
        assertTrue(board.waitForPreview(true, 500));
        assertFalse(other.waitForPreview(true, 500));
        board.arrived(1_000_000_000L);
        assertTrue(board.waitForPreview(true, 2_000_000_000L));
        assertFalse(board.waitForPreview(true, 2_500_000_000L));
        board.arrived(3_000_000_000L);
        assertFalse(board.waitForPreview(false, 3_000_000_001L));
        assertTrue(BoardLod.sameStage(1, 4, 1, 4, 64, 64));
        assertFalse(BoardLod.sameStage(1, 4, 1, 4, 63, 64));
        assertFalse(BoardLod.sameStage(1, 4, 2, 4, 64, 64));
        assertFalse(BoardLod.sameStage(1, 4, 1, 6, 64, 64));
    }

    private static BoardIndex index(BlockPos core, BlockPos extension) {
        var id = UUID.randomUUID();
        var list = new BoardMembers(id, 1, core, -64, "d", 0, -64, 384,
            new long[]{core.asLong(), extension.asLong()}, new int[]{0, 384}, new int[]{0, 256});
        return new BoardIndex(core.asLong(), "d", Map.of(id, list));
    }

    @Test void walkingAndJumpingAcrossLargeBoardsUseNearestMemberEvenWhenCoreIsFar() {
        var core = new BlockPos(-12, -40, 7);
        var other = core.offset(3, 0, 2);
        var board = index(core, other);
        var lod = new BoardLod();
        for (double jump : new double[]{0, .75, 1.25, .5, 0}) {
            var eye = Vec3.atCenterOf(other).add(.25, 1.12 + jump, 0);
            assertTrue(eye.distanceTo(Vec3.atCenterOf(core)) > 3);
            assertEquals(.25, board.distance(eye, core, 3));
            assertEquals(0, lod.update(board.distance(eye, core, 3), 6, 0));
        }
        var above = Vec3.atCenterOf(other).add(0, 10, 0);
        assertEquals(2, lod.update(board.distance(above, core, 3), 6, 1));
        assertEquals(2, lod.update(board.distance(Vec3.atCenterOf(core).subtract(0,8,0),core,3),6,2));
    }

    @Test void holesAndLateMembershipDoNotInventTilesOrShareDistance() {
        var at = new BlockPos(1, 60, 2);
        var remote = at.east(12);
        var camera = Vec3.atCenterOf(at);
        var late = new BoardIndex(remote.asLong(), "d", Map.of());
        assertEquals(0, late.distance(camera, at, 3));
        assertEquals(12, index(remote, remote.south()).distance(camera, at, 3));
        assertEquals(6, index(at, remote).distance(camera.add(6,0,0), at, 3));
    }

    @Test void shortExcursionsAreIgnoredButBothBoundariesAndLiveChangesConverge() {
        for (int from : new int[]{0, 1}) {
            double edge = from == 0 ? 3 : 6;
            var a = new BoardLod();
            var b = new BoardLod();
            assertEquals(from, a.update(edge-.01,6,0));
            assertEquals(from+1, b.update(edge+.01,6,0));
            assertEquals(from, a.update(edge,6,10));
            assertEquals(from, a.update(edge-.01,6,100_000_000));
            assertEquals(from, a.update(edge,6,150_000_010));
            assertEquals(from+1, a.update(edge,6,300_000_010));
            assertEquals(from+1, b.update(edge-.01,6,300_000_010));
            assertEquals(from, b.update(edge-.01,6,450_000_010));
            assertEquals(from, a.update(edge,7,450_000_010));
            assertEquals(2, a.update(12,7,450_000_011));
            assertEquals(0, a.update(0,7,450_000_012));
        }
    }

    @Test void reverseDuringAssemblyRejectsStaleGridAndRecoversEdits() {
        var steps = new int[]{1,4,8};
        assertFalse(BoardLod.usable(0,2,8,0,steps));
        assertFalse(BoardLod.usable(0,1,4,0,steps));
        assertFalse(BoardLod.usable(2,1,4,2,steps));
        assertFalse(BoardLod.usable(2,1,2,1,steps));
        assertTrue(BoardLod.usable(2,1,4,0,steps));
        assertTrue(BoardLod.usable(-1,2,8,0,steps));
        assertTrue(BoardLod.usable(0,1,4,1,steps));
        var changes = new TileUpdates();
        var keys = LongSet.of(1,2);
        changes.add(1);
        changes.begin(keys,false,true);
        changes.stage();
        changes.add(2);
        changes.discard();
        assertEquals(keys, changes.begin(keys,true,true));
        changes.stage();
        changes.published();
        changes.discard();
        assertEquals(0,changes.size());
    }
}
