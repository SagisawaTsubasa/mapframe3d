package dev.mapframe3d.client;

import dev.mapframe3d.Area;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MapPointerTest {
    private static final Area AREA = new Area("source", -192,64,1,-64,384);
    private static final BlockPos TILE = new BlockPos(-12,48,20);
    private static final double BASE = 1.0/16;
    private static final MapPointer.Owner PRESENT = (i,k) -> true;

    @Test void coarsePreviewFindsRealBlocksWithinTheDisplayedCellAndSkipsMissingOwners() {
        var eye = new Vec3(-11.5+3.25/256,50+BASE,20.25+3.5/256);
        var down = new Vec3(0,-1,0);
        MapPointer.Occupied blocks = (x,y,z) -> y == 20 || (y == 55 && x == -190 && z == 2);
        var hit = MapPointer.trace(AREA,TILE,0,BASE,eye,down,4,8,PRESENT,blocks);
        assertEquals(55,hit.y());
        assertEquals(-190,hit.x());
        assertEquals(2,hit.z());
        assertEquals(8/256.0,hit.bounds().getXsize());
        assertEquals(48+BASE+112/256.0,hit.bounds().minY);
        var flat = MapPointer.trace(AREA,TILE,0,BASE,eye,down,4,8,PRESENT,(x,y,z) -> y == 20);
        assertEquals(-189,flat.x());
        assertEquals(3,flat.z());
        assertNull(MapPointer.trace(AREA,TILE,0,BASE,eye,down,4,8,(i,k) -> false,blocks));
    }

    @Test void lookingDownUsesOriginalCoordinatesAndCurrentCutAtScaleOne() {
        var eye = new Vec3(-11.5, 50+BASE, 20.25);
        var down = new Vec3(0,-1,0);
        var hit = MapPointer.trace(AREA,TILE,32,BASE,eye,down,4,1,PRESENT,(x,y,z) -> y == 63);
        assertEquals("source", hit.dimension());
        assertEquals(-192,hit.x());
        assertEquals(63,hit.y());
        assertEquals(0,hit.z());
        assertEquals(2-96/256.0,hit.distance(),1e-9);
        assertEquals(-11.5,hit.bounds().minX);
        assertEquals(48+BASE+96/256.0,hit.bounds().maxY);
        assertEquals(1/256.0,hit.bounds().getZsize());
        assertNull(MapPointer.trace(AREA,TILE,128,BASE,eye,down,4,1,PRESENT,(x,y,z) -> y == 63));
        assertNull(MapPointer.trace(AREA,TILE,32,BASE,eye,down,1,1,PRESENT,(x,y,z) -> y == 63));
    }

    @Test void clippedSelectionUsesRealCutAndTileEdge() {
        var hit = MapPointer.trace(AREA,TILE,7,BASE,new Vec3(-11.001,50,20.999),new Vec3(0,-1,0),
            4,6,PRESENT,(x,y,z) -> y == -57);
        assertEquals(-11,hit.bounds().maxX);
        assertEquals(21,hit.bounds().maxZ);
        assertEquals(48+BASE,hit.bounds().minY);
        assertEquals(5/256.0,hit.bounds().getYsize());
    }

    @Test void multiplierAppliesAfterDistanceAdaptation() {
        assertEquals(1, MapPointer.magnification(.2,.5));
        assertEquals(3, MapPointer.magnification(1.5,1));
        assertEquals(12, MapPointer.magnification(3,2));
        assertEquals(40, MapPointer.magnification(7,4));
    }

    @Test void lensCopiesReticleWithoutOverlappingItsSourceAtAnyScale() {
        assertNull(PointerWindow.layout(0,0,2));
        for (int width : new int[]{320,855,1920,3840})
            for (int height : new int[]{240,481,1080,2160})
                for (double zoom : new double[]{1,2.3,10,40}) {
                    var lens = PointerWindow.layout(width,height,zoom);
                    assertTrue(lens.left()+lens.side() < lens.sourceX());
                    assertTrue(lens.left()+lens.side() <= width && lens.top()+lens.side() <= height);
                    assertEquals(width,2*lens.sourceX()+lens.span(),1);
                    assertEquals(height,2*lens.sourceY()+lens.span(),1);
                    assertEquals(lens.side()/zoom,lens.span(),.5);
                }
    }

    @Test void sideRayWalksThroughEmptyCellsAndStopsAtTileBoundary() {
        var eye = new Vec3(-10,48.5+BASE,20.5);
        var west = new Vec3(-1,0,0);
        var hit = MapPointer.trace(AREA,TILE,0,BASE,eye,west,4,1,PRESENT,(x,y,z) -> x <= -100);
        assertEquals(-100,hit.x());
        assertEquals(64,hit.y());
        assertEquals(64,hit.z());
        assertNull(MapPointer.trace(AREA,TILE,0,BASE,eye,west,4,1,PRESENT,(x,y,z) -> x < -320));
        assertNull(MapPointer.trace(AREA,TILE,0,BASE,eye.add(0,0,.5),west,4,1,PRESENT,(x,y,z) -> true));
    }
}
