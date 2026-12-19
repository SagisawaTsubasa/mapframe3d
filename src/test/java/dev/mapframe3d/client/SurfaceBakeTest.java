package dev.mapframe3d.client;

import java.nio.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SurfaceBakeTest {
    private final ByteBuffer vertices = ByteBuffer.allocate(3 * 4 * 32).order(ByteOrder.nativeOrder());
    private final int[] types = new int[3];

    private void face(int x, int y, int z, int color, int state) {
        face(x,y,z,color,state,1);
    }

    private void face(int x, int y, int z, int color, int state, int step) {
        types[vertices.position() / 128] = state;
        for (int corner : new int[]{0, 1, 3, 2}) {
            int u = corner & 1, v = corner >> 1;
            vertices.putFloat((x+u*step) / 128F).putFloat((y+v*step) / 128F).putFloat(z / 128F);
            vertices.putInt(color).putFloat(u).putFloat(v).putInt(240).putInt(0x007f0000);
        }
    }

    @Test void coarseRectanglesUseActualSpansAndNeverSwallowAClippedNeighbor() {
        face(0,0,3,-1,1,3);
        face(3,0,3,-1,1,3);
        face(6,0,3,-1,1,2);
        var result = bake();
        assertEquals(1,result.saved());
        assertEquals(12,result.page().width());
        assertEquals(6,result.page().height());
        assertEquals(4,result.layers().getFirst().count());
        for (int x = 0; x < 6; x++)
            assertEquals(result.page().pixels()[x],result.page().pixels()[x+6]);
    }

    private SurfaceBake.Batch bake() {
        var layer = new BoardGeometry.Layer(0, 32, vertices.array(), null, types);
        var source = new FrozenAtlas.Sheet(2,2,new int[]{0xff0000ff,0xff00ff00,0xffff0000,-1},2);
        return new SurfaceBake(128, 2, source, new SurfaceBake.Layout(12,16,24,-1), layer).bake(List.of(layer));
    }

    @Test void pageAndUvsReloadTogetherAndRebakeAfterDamage(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root)
        throws Exception {
        face(0,0,0,-1,1);
        face(1,0,0,-1,1);
        var layer = new BoardGeometry.Layer(0, 32, vertices.array(), null, types);
        var source = new FrozenAtlas.Sheet(2,2,new int[]{0xff0000ff,0xff00ff00,0xffff0000,-1},2);
        var layout = new SurfaceBake.Layout(12,16,24,-1);
        var store = new SurfaceStore(root);
        var a = store.get(List.of(layer),layer,2,128,source,layout);
        var b = store.get(List.of(layer),layer,2,128,source,layout);
        assertFalse(a.disk());
        assertTrue(b.disk());
        assertArrayEquals(a.page().pixels(),b.page().pixels());
        assertArrayEquals(a.layers().getLast().bytes(),b.layers().getLast().bytes());
        try (var paths = java.nio.file.Files.list(root)) {
            java.nio.file.Files.write(paths.findFirst().orElseThrow(), new byte[]{1,2,3});
        }
        assertFalse(store.get(List.of(layer),layer,2,128,source,layout).disk());
        source.pixels()[0] = 0;
        assertFalse(store.get(List.of(layer),layer,2,128,source,layout).disk());
    }

    @Test void interiorGreedyRepeatsUvsAndKeepsTintAndStateBreaks() {
        face(0,0,1,-1,1);
        face(1,0,1,-1,1);
        face(2,0,1,0xff888888,1);
        var result = bake();
        assertEquals(1, result.saved());
        assertEquals(0, result.strips());
        assertArrayEquals(new int[]{0xff0000ff,0xff00ff00,0xff0000ff,0xff00ff00,
            0xffff0000,-1,0xffff0000,-1},result.page().pixels());
        assertEquals(2, result.layers().size());
        types[0] = 2;
        assertNull(bake().page());
    }

    @Test void outsideStripKeepsHolesAndDoesNotMergeDetail() {
        face(-1,0,0,-1,1);
        face(0,0,0,-1,0);
        face(1,0,0,0xff888888,2);
        var result = bake();
        assertEquals(1, result.saved());
        assertEquals(1, result.strips());
        assertEquals(6,result.page().width());
        assertEquals(0,result.page().pixels()[2]);
        assertEquals(0xff000088,result.page().pixels()[4]);
        assertEquals(4,result.layers().getFirst().count());
        assertEquals(4,result.layers().getLast().count());
    }

    @Test void lightAndNonIntegralGeometryDoNotMerge() {
        face(0,0,3,-1,1);
        face(1,0,3,-1,1);
        face(2,0,3,-1,1);
        vertices.putInt(24, 128);
        vertices.putFloat(256, 2.5F/128);
        assertNull(bake().page());
    }

    @Test void rotatedSpriteUsesItsOwnPixelsAndOuterIrisCoordinates() {
        face(0,0,2,-1,1);
        face(1,0,2,-1,1);
        var iris = ByteBuffer.allocate(8*52).order(ByteOrder.nativeOrder());
        for (int i = 0; i < 8; i++) {
            int at = i*52;
            iris.put(at,vertices,32*i,32);
            if (i >= 4) {
                iris.putFloat(at+16,1-iris.getFloat(at+16));
                iris.putFloat(at+20,1-iris.getFloat(at+20));
            }
            iris.putInt(at+32,-1);
            iris.putFloat(at+36,.5f).putFloat(at+40,.5f);
            iris.put(at+44,(byte)(i < 4 ? 127 : -127));
            iris.put(at+48,(byte)i);
        }
        var layer = new BoardGeometry.Layer(0,52,iris.array(),null,types);
        var source = new FrozenAtlas.Sheet(2,2,new int[]{0xff0000ff,0xff00ff00,0xffff0000,-1},2);
        var layout = new SurfaceBake.Layout(12,16,24,36,44,48);
        var bake = new SurfaceBake(128,2,source,layout,layer);
        var result = bake.bake(List.of(layer));
        assertEquals(1,result.saved());
        assertArrayEquals(new int[]{0xff0000ff,0xff00ff00,-1,0xffff0000,
            0xffff0000,-1,0xff00ff00,0xff0000ff},result.page().pixels());
        var panel = result.layers().getFirst().bytes();
        assertEquals(5,panel[52+48]);
        assertEquals(6,panel[104+48]);
        assertEquals(127,panel[44]);
        assertEquals(-127,panel[47]);
        for (int offset : new int[]{12,16,24,28,32,36,51}) {
            int index = 4*52+offset;
            byte old = iris.get(index);
            iris.put(index,(byte)(old+1));
            assertNull(bake.bake(List.of(layer)).page(), "merged incompatible field at " + offset);
            iris.put(index,old);
        }
    }
}
