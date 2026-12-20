package dev.mapframe3d.client;

import java.nio.*;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CompactAtlasTest {
    private static final SurfaceBake.Layout LAYOUT = new SurfaceBake.Layout(12,16,24,32);
    private static final int WIDTH = 32768, HEIGHT = 16384;

    private static BoardGeometry.Layer quad(int x, int y) {
        ByteBuffer bytes = ByteBuffer.allocate(4*52).order(ByteOrder.nativeOrder());
        for (int i = 0; i < 4; i++) {
            bytes.putFloat(i*52+16, (x + (i&1)*16F)/WIDTH);
            bytes.putFloat(i*52+20, (y + (i>>1)*16F)/HEIGHT);
            bytes.putFloat(i*52+32, (x+8F)/WIDTH);
            bytes.putFloat(i*52+36, (y+8F)/HEIGHT);
        }
        return new BoardGeometry.Layer(1,52,bytes.array(),null,null);
    }

    @Test void onlyVisibleSpritesAreSampledEvenOnAnUnalignedHugeAtlas() {
        var reads = new AtomicInteger();
        var used = new CompactAtlas.Sprite(32001,15003,16,16,(x,y) -> {
            reads.incrementAndGet();
            return x < 8 ? 0xff0000ff : 0xff00ff00;
        });
        var unused = new CompactAtlas.Sprite(0,0,3,3,(x,y) -> { throw new AssertionError(); });
        for (int edge : new int[]{4, 8, 16}) {
            var atlas = new CompactAtlas(WIDTH, HEIGHT, edge, Runnable::run, List.of(used,unused));
            reads.set(0);
            for (int i = 0; i < 2; i++) {
                var layer = quad(used.x(),used.y());
                var sheet = atlas.pack(List.of(layer), LAYOUT);
                assertEquals(edge, sheet.width());
                assertEquals(edge, sheet.height());
                assertEquals(256, reads.get());
                assertEquals(0xff0000ff, sheet.sample(.25F,.5F));
                assertEquals(0xff00ff00, sheet.sample(.75F,.5F));
                var buf = ByteBuffer.wrap(layer.bytes()).order(ByteOrder.nativeOrder());
                assertEquals(0F,buf.getFloat(16));
                assertEquals(1F,buf.getFloat(52+16));
                assertEquals(.5F,buf.getFloat(32));
                assertEquals(.5F,buf.getFloat(36));
                var larger = new FrozenAtlas.Sheet(edge*2, edge*4, new int[8*edge*edge],edge);
                SurfaceBake.sharePage(new SurfaceBake.Batch(List.of(layer), larger, 1, 0),sheet,LAYOUT,2);
                assertEquals(.5F,buf.getFloat(52+16));
                assertEquals(.25F,buf.getFloat(32));
                assertEquals(.125F,buf.getFloat(36));
            }
            atlas.close();
            assertNull(atlas.pack(List.of(quad(used.x(),used.y())), LAYOUT));
        }
    }

    @Test void retiredBoardStopsShellAndAtlasWorkBeforeReadingPixels() {
        var board = new BoardGeometry(List.of(), 0, java.util.Set.of(), true, null);
        board.cancel();
        var cancelled = java.util.concurrent.CancellationException.class;
        assertThrows(cancelled, board::build);
        var shell = new BoardShell(0, 16);
        shell.column(0, 0, new java.util.BitSet(), 0);
        assertThrows(cancelled, () -> shell.connect(board::checkActive));
        var sprite = new CompactAtlas.Sprite(0,0,16,16,(x,y) -> { throw new AssertionError(); });
        var atlas = new CompactAtlas(WIDTH, HEIGHT, 4, Runnable::run, List.of(sprite));
        assertThrows(cancelled, () -> atlas.packLayers(List.of(quad(0,0)), LAYOUT, null, board::checkActive));
    }

    @Test void unsupportedUvsLeaveAllLayersUntouched() {
        var s = new CompactAtlas.Sprite(0,0,16,16,(x,y) -> -1);
        var atlas = new CompactAtlas(WIDTH, HEIGHT, 4, Runnable::run, List.of(s));
        var valid = quad(0,0);
        var original = valid.bytes().clone();
        assertNull(atlas.pack(List.of(valid,quad(3,0)),LAYOUT));
        assertArrayEquals(original,valid.bytes());
    }

    @Test void aCustomTranslucentModelCannotDisableOtherLayersOrBreakItsSort() {
        var s = new CompactAtlas.Sprite(0,0,16,16,(x,y) -> -1);
        var atlas = new CompactAtlas(WIDTH,HEIGHT,4,Runnable::run,List.of(s));
        var valid = quad(0,0);
        var centers = new org.joml.Vector3f[]{new org.joml.Vector3f(1,2,3)};
        var unsupported = new BoardGeometry.Layer(3,52,quad(3,0).bytes(),centers,null);
        var original = unsupported.bytes().clone();
        var input = List.of(valid,unsupported);
        var packing = atlas.packLayers(input,LAYOUT,null);
        assertEquals(List.of(valid),packing.compact());
        assertEquals(4,packing.sheet().edge());
        assertEquals(1f,ByteBuffer.wrap(valid.bytes()).order(ByteOrder.nativeOrder()).getFloat(52+16));
        var batch = packing.assemble(input,null,0,2,128,LAYOUT).prepareUpload(null);
        assertEquals(java.util.Map.of(3,"uv at quad 0"),batch.live());
        assertEquals(2,batch.layers().size());
        assertSame(centers,batch.layers().getLast().centers());
        assertArrayEquals(original,batch.layers().getLast().bytes());
    }

    @Test void interactivePreviewUsesOnlyTheSpriteSheetAndKeepsAllLayers() {
        var sprite = new CompactAtlas.Sprite(0,0,16,16,(x,y) -> -1);
        var atlas = new CompactAtlas(WIDTH,HEIGHT,4,Runnable::run,List.of(sprite));
        var solid = new BoardGeometry.Layer(0,52,quad(0,0).bytes(),null,new int[1]);
        var custom = new BoardGeometry.Layer(2,52,quad(3,0).bytes(),null,null);
        var original = custom.bytes().clone();
        var layers = List.of(solid,custom);
        var packing = atlas.packLayers(layers,LAYOUT,null);
        var batch = packing.unmerged(layers);
        assertSame(packing.sheet(),batch.page());
        assertEquals(4,batch.page().width());
        assertEquals(layers,batch.layers());
        assertEquals(0,batch.saved());
        assertEquals(1f,ByteBuffer.wrap(solid.bytes()).order(ByteOrder.nativeOrder()).getFloat(52+16));
        assertEquals("uv at quad 0",batch.live().get(2));
        assertArrayEquals(original,custom.bytes());
    }

    @Test void unreadableAndOversizedSpritesFallBackIndependentlyBeforeUvMutation() {
        var s = new CompactAtlas.Sprite(0,0,16,16,(x,y) -> -1);
        var bad = new CompactAtlas.Sprite(16,0,16,16,(x,y) -> { throw new IllegalStateException(); });
        var huge = new CompactAtlas.Sprite(32,0,20000,16,(x,y) -> { throw new AssertionError(); });
        var atlas = new CompactAtlas(WIDTH,HEIGHT,4,Runnable::run,List.of(s,bad,huge));
        var solid = new BoardGeometry.Layer(0,52,quad(0,0).bytes(),null,new int[1]);
        var cutout = new BoardGeometry.Layer(2,52,quad(16,0).bytes(),null,null);
        var oversized = quad(32,0);
        var input = List.of(solid,oversized,cutout);
        var result = atlas.packLayers(input,LAYOUT,null).assemble(input,null,0,2,128,LAYOUT);
        assertEquals(4,result.page().width());
        assertEquals(0,result.saved());
        assertEquals("sprite size",result.live().get(1));
        assertEquals("sprite read IllegalStateException",result.live().get(2));
        assertArrayEquals(quad(16,0).bytes(),cutout.bytes());
        assertArrayEquals(quad(32,0).bytes(),oversized.bytes());
    }

    @Test void evenASingleLargeSpriteIsReadOverSeveralFramesAndCanBeRetired() {
        var reads = new AtomicInteger();
        var frames = new AtomicInteger();
        var sprite = new CompactAtlas.Sprite(0,0,512,512,(x,y) -> {
            reads.incrementAndGet();
            return -1;
        });
        var atlas = new CompactAtlas(WIDTH,HEIGHT,4,task -> {
            int before = reads.get();
            task.run();
            assertTrue(reads.get()-before <= CompactAtlas.PIXELS_PER_FRAME);
            frames.incrementAndGet();
        }, List.of(sprite));
        assertNotNull(atlas.pack(List.of(quad(0,0)),LAYOUT));
        assertEquals(512*512,reads.get());
        assertEquals(4,frames.get());
        assertNotNull(atlas.pack(List.of(quad(0,0)),LAYOUT));
        assertEquals(4,frames.get());

        CompactAtlas[] reload = new CompactAtlas[1];
        reload[0] = new CompactAtlas(WIDTH,HEIGHT,4,task -> {
            reload[0].close();
            task.run();
        },List.of(sprite));
        assertNull(reload[0].pack(List.of(quad(0,0)),LAYOUT));
        assertEquals(512*512,reads.get());
    }
}
