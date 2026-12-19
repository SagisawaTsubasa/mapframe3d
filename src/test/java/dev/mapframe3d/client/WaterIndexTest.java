package dev.mapframe3d.client;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.VertexFormat.IndexType;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WaterIndexTest {
    private static final FaceRanges.Facing ABOVE = new FaceRanges.Facing(-1,0,4,0);
    private static final FaceRanges.Facing BELOW = new FaceRanges.Facing(-1,0,-4,0);

    @Test void onlyBackFacingWaterLeavesTheStablePermutation() {
        for (var type : IndexType.values()) {
            var input = new WaterIndex.Input(new Vector3f[]{new Vector3f(1,1,0), new Vector3f(2,3,0)},
                new int[]{0,3,5},new int[]{1,0},type);
            var result = WaterIndex.filter(input,new byte[]{2,-2,0,-2,2},ABOVE);
            assertEquals(3, result.selection().quads());
            assertTrue(result.selection().valid(ABOVE));
            assertFalse(result.selection().valid(BELOW));
            assertFalse(result.selection().valid(new FaceRanges.Facing(-1,0,3,0)));
            assertFalse(result.selection().valid(new FaceRanges.Facing(1,0,-2,0)));
            var out = ByteBuffer.wrap(result.bytes(),0,result.length()).order(ByteOrder.nativeOrder());
            for (int q : new int[]{4,0,2}) for (int i : new int[]{0,1,2,2,3,0})
                assertEquals(q*4+i,type == IndexType.INT ? out.getInt() : out.getShort());
            assertFalse(out.hasRemaining());
        }
    }

    @Test void keepsNonWaterAndEdgeOnFacesAndIntIndicesAcrossTheShortLimit() {
        int n = 16386;
        var centers = new Vector3f[n];
        var dirs = new byte[n];
        for (int i = 0; i < n; i++) centers[i] = new Vector3f(0,4,0);
        dirs[n-1] = -2;
        int[] order = java.util.stream.IntStream.range(0,n).map(i -> n-1-i).toArray();
        var result = WaterIndex.filter(new WaterIndex.Input(centers,null,order,IndexType.INT),dirs,ABOVE);
        assertEquals(n,result.selection().quads());
        assertEquals((n-1)*4,ByteBuffer.wrap(result.bytes()).order(ByteOrder.nativeOrder()).getInt());
    }

    @Test void waitsForEveryByteAndDiscardsOnReversalAndResort() {
        var pending = new ArrayDeque<Runnable>();
        var index = new WaterIndex(new byte[]{-2,2,0},pending::add);
        var centers = new Vector3f[]{new Vector3f(0,1,0),new Vector3f(0,2,0),new Vector3f(0,3,0)};
        var order = new QuadOrder(centers,null,IndexType.SHORT,new Vector3f(),1/128f);
        try (var memory = new ByteBufferBuilder(128); var ignored = order.indices(memory,new Vector3f())) {
            QuadOrder.Upload slice = (bytes,offset,length) -> 12;
            for (int i=0;i<4;i++) assertEquals(3,index.select(order,ABOVE,slice));
            pending.remove().run();
            assertEquals(3,index.select(order,ABOVE,slice));
            assertEquals(2,index.select(order,ABOVE,slice));
            assertEquals(2,index.select(order,ABOVE,(b,o,l) -> fail("uploaded twice")));
            assertEquals(3,index.select(order,BELOW,slice));
            for (int i=0;i<2;i++) assertEquals(3,index.select(order,BELOW,slice));
            index.invalidate();
            pending.remove().run();
            for (int i=0;i<3;i++) assertEquals(3,index.select(order,ABOVE,slice));
            pending.remove().run();
            assertEquals(3,index.select(order,BELOW,(b,o,l) -> fail("stale upload")));
        }
    }

    @Test void metricsDistinguishFilteredDrawAndStagedUploadFromFullMesh() {
        RenderMetrics.reset();
        try {
            var sink = new RenderMetrics.Recorder();
            RenderMetrics.finishFrame(1);
            sink.compiled(this,this,null,400,2400);
            RenderMetrics.indexUpload(720);
            sink.submitted(this,30);
            RenderMetrics.finishFrame(2);
            var frame = RenderMetrics.recentFrames()[0];
            assertEquals(720,frame.transparentDrawIndexBytes());
            assertEquals(3120,frame.transparentIndexBytes());
            assertEquals(70,frame.culledMain());
        } finally { RenderMetrics.reset(); }
    }
}
