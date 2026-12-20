package dev.mapframe3d.client;

import dev.mapframe3d.Area;
import dev.mapframe3d.BoardMembers;
import java.util.*;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;
import static dev.mapframe3d.client.PanTransition.Action.*;
import static org.junit.jupiter.api.Assertions.*;

class PanTransitionTest {
    @Test void progressWaitsForBothDataAndMeshesAndReservesTheSwap() {
        assertEquals(0,new PanTransition.Progress(0,0,0,0).width(102));
        assertEquals(25,new PanTransition.Progress(32,64,0,2).width(102));
        assertEquals(75,new PanTransition.Progress(64,64,1,2).width(102));
        assertEquals(100,new PanTransition.Progress(64,64,2,2).width(102));
    }

    @Test void onlyPanPreviewWidensTheDiskWindow() {
        for (int level = 0; level <= 2; level++) {
            assertEquals(8,MeshBuild.readWindow(false,level));
            assertEquals(level == 2 ? 24 : 8,MeshBuild.readWindow(true,level));
        }
    }

    private final UUID board = UUID.randomUUID();
    private BoardMembers layout(int dz) {
        return new BoardMembers(board, 42, BlockPos.ZERO, 0, "source",0,-64,384,
            new long[]{11,22}, new int[]{0,128},new int[]{dz,dz});
    }
    private Area area(int x, int z) { return new Area("source",x,z,0,-64,384); }

    @Test void eitherNoticeCanArriveFirstAndUnloadedTilesDoNotBlock() {
        var a = layout(0);
        var b = layout(-128);
        var old = Map.of(11L,area(0,0),22L,area(128,0));
        var mixed = Map.of(11L,area(0,-128),22L,area(128,0));
        assertEquals(WAIT, PanTransition.resolve(a,b,old));
        assertEquals(WAIT, PanTransition.resolve(a,a,mixed));
        assertEquals(WAIT, PanTransition.resolve(a,b,mixed));
        assertEquals(MOVE, PanTransition.resolve(a,b,Map.of(11L,area(0,-128))));
        assertEquals(SAME, PanTransition.resolve(a,a,old));
    }

    @Test void reversalAndRepeatedPansUsePositionsEvenWhenHashesMatch() {
        var a = layout(0);
        assertEquals(MOVE, PanTransition.resolve(a,layout(-256),Map.of(11L,area(0,-256))));
        assertEquals(MOVE, PanTransition.resolve(layout(-128),a,Map.of(11L,area(0,0))));
        var reordered = layout(128);
        reordered.tiles()[0] = 22;
        reordered.tiles()[1] = 11;
        reordered.xs()[0] = 128;
        reordered.xs()[1] = 0;
        assertEquals(MOVE, PanTransition.resolve(a,reordered,Map.of(11L,area(0,128))));
    }

    @Test void topologyRemovalAndDifferentSourceDoNotBorrowTheFrontBuffer() {
        var a = layout(0);
        var loaded = Map.of(11L,area(0,0));
        assertEquals(RESET, PanTransition.resolve(a,null,loaded));
        assertEquals(RESET, PanTransition.resolve(a,BoardMembers.removed(board),loaded));
        assertEquals(RESET, PanTransition.resolve(a,new PanTransitionTest().layout(0),loaded));
        var bad = layout(128);
        bad.zs()[1] = 0;
        assertEquals(RESET, PanTransition.resolve(a,bad,loaded));
        assertEquals(RESET, PanTransition.resolve(a,a,Map.of(11L,new Area("other",0,0,0,-64,384))));
        assertEquals(RESET, PanTransition.resolve(a,a,Map.of(11L,new Area("source",0,0,1,-64,384))));
    }

    @Test void noPartialWrongSourceOrPreviewMayReplaceTheFront() {
        var area = area(0,0);
        var chunks = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<Snapshot>();
        var meshes = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<TerrainMesh>();
        var picture = new MeshBuild.Picture(2,new TileVolume(area,4,chunks),meshes);
        for (long i=0; i<64; i++) {
            assertFalse(PanTransition.ready(picture,area,4));
            chunks.put(i,Snapshot.FOG);
            meshes.put(i,TerrainMesh.restore(List.of(),List.of()));
        }
        assertTrue(PanTransition.ready(picture,area,4));
        var current = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>(chunks);
        assertTrue(PanTransition.current(picture,area,current));
        assertFalse(PanTransition.current(picture,area(0,128),current));
        current.put(10L, new Snapshot(1,0,new net.minecraft.world.level.chunk.LevelChunkSection[0],
            new BitSet(),Map.of(),new BitSet()));
        assertFalse(PanTransition.current(picture,area,current));
        current.remove(10L);
        assertFalse(PanTransition.current(picture,area,current));
        current.put(65L,Snapshot.FOG);
        assertFalse(PanTransition.current(picture,area,current));
        assertFalse(PanTransition.ready(null,area,4));
        assertFalse(PanTransition.ready(picture,area,8));
        assertFalse(PanTransition.ready(picture,area(0,-128),4));
        assertFalse(PanTransition.ready(new MeshBuild.Picture(3,picture.volume(),meshes),area,4));
    }
}
