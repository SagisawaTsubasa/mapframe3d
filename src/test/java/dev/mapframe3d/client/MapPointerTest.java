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
        assertEquals(TILE,hit.tile());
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

    @Test void opticalViewUsesTheWholeInsetWithoutChangingAngleDepthOrMainProjection() {
        var main = new org.joml.Matrix4f().perspective(1.2f, 2560f/1528, .05f, 100f);
        var original = new org.joml.Matrix4f(main);
        var eye = new org.joml.Vector3f(2,1,3);
        var lens = OpticalLens.projection(main,2560,1528,611,4,eye);
        var center = lens.transformProject(new org.joml.Vector3f(2,1,1));
        assertEquals(0,center.x,1e-5);
        assertEquals(0,center.y,1e-5);
        var screen = main.transformProject(new org.joml.Vector3f(.1f,.1f,-2));
        var inset = lens.transformProject(new org.joml.Vector3f(2.1f,1.1f,1));
        assertEquals(screen.x*2560*4, inset.x*611, .002);
        assertEquals(screen.y*1528*4, inset.y*611, .002);
        assertEquals(screen.z,inset.z,1e-5);
        assertEquals(original,main);
    }

    @Test void onlyIdenticalViewsOfTheSamePublicationCanReuseTheInset() {
        var hit = new MapPointer.Hit("source",1,2,3,3,null,TILE);
        var view = new OpticalLens.View(hit,Vec3.ZERO,new org.joml.Matrix4f());
        var token = new Object();
        var key = new OpticalLens.Frame(view,token,1920,1080,4);
        assertEquals(key,new OpticalLens.Frame(new OpticalLens.View(hit,Vec3.ZERO,new org.joml.Matrix4f()),
            token,1920,1080,4));
        assertNotEquals(key,new OpticalLens.Frame(view,new Object(),1920,1080,4));
        assertNotEquals(key,new OpticalLens.Frame(view,token,1920,1080,5));
        assertNotEquals(key,new OpticalLens.Frame(view,token,1921,1080,4));
        assertNotEquals(key,new OpticalLens.Frame(new OpticalLens.View(hit,new Vec3(1,0,0),view.clip()),
            token,1920,1080,4));
        assertNotEquals(key,new OpticalLens.Frame(new OpticalLens.View(hit,Vec3.ZERO,new org.joml.Matrix4f().rotateX(1)),
            token,1920,1080,4));
    }

    @Test void multiplierAppliesAfterDistanceAdaptation() {
        assertEquals(2, MapPointer.magnification(.2,.5));
        assertEquals(6, MapPointer.magnification(1.5,1));
        assertEquals(20, MapPointer.magnification(3,2));
        assertEquals(40, MapPointer.magnification(7,4));
    }

    @Test void holdingEitherHandNeedsNoTargetAndNeverReusesTheLastDistance() {
        var hit = new MapPointer.Hit("source",1,2,3,3,null,TILE);
        assertEquals(4, MapPointer.windowZoom(true,true,null,1));
        assertEquals(15, MapPointer.windowZoom(true,true,hit,1.5));
        assertEquals(6, MapPointer.windowZoom(true,true,null,1.5));
        assertEquals(0, MapPointer.windowZoom(false,true,hit,1));
        assertEquals(0, MapPointer.windowZoom(true,false,hit,1));
        assertEquals(new PointerWindow(852,432,216,43,43,432), PointerWindow.layout(1920,1080,2));
        assertNull(PointerWindow.layout(127,1080,2));
    }

    @Test void clockwiseCornersKeepTheSameWorldSampleAndMargins() {
        var original = PointerWindow.layout(855,481,3);
        for (int corner = 0; corner < 4; ++corner) {
            var lens = PointerWindow.layout(855,481,3,corner);
            assertEquals(original.sourceX(),lens.sourceX());
            assertEquals(original.sourceY(),lens.sourceY());
            assertEquals(original.span(),lens.span());
            assertEquals(corner == 1 || corner == 2 ? 644 : 19,lens.left());
            assertEquals(corner >= 2 ? 270 : 19,lens.top());
        }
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
