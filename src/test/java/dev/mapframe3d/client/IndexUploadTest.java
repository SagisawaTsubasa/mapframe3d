package dev.mapframe3d.client;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.VertexFormat.IndexType;
import java.util.ArrayDeque;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import static dev.mapframe3d.client.QuadOrder.Initial.*;
import static org.junit.jupiter.api.Assertions.*;

class IndexUploadTest {
    private static QuadOrder large(IndexType type) {
        int n = type == IndexType.INT ? 150000 : 4100;
        var centers = new Vector3f[n];
        int[] starts = new int[n+1];
        for (int i = 0; i < n; i++) {
            centers[i] = new Vector3f(i % 13,i % 5,i / 71);
            starts[i+1] = (i+1)*2;
        }
        return new QuadOrder(centers,starts,type,new Vector3f(),1/128f);
    }

    @Test void preparedBytesMatchFullPermutationAtBothWidthsAndShareFrameBudget() {
        for (var type : IndexType.values()) {
            var order = large(type);
            var tasks = new ArrayDeque<Runnable>();
            order.prepare(tasks::add);
            var eye = new Vector3f();
            var actual = new byte[order.indexBytes()];
            try (var budget = new UploadBudget(); var memory = new ByteBufferBuilder(actual.length)) {
                QuadOrder.Upload upload = (bytes,offset,total) -> {
                    assertEquals(actual.length,total);
                    int n = budget.take(total-offset,type.bytes*6);
                    System.arraycopy(bytes,offset,actual,offset,n);
                    return n;
                };
                assertEquals(WAIT,order.uploadInitial(eye,upload));
                tasks.remove().run();
                budget.beginFrame();
                budget.take(UploadBudget.LIMIT-48,1);
                assertEquals(WAIT,order.uploadInitial(eye,upload));
                assertFalse(order.stillSorted(eye));
                assertEquals(WAIT,order.uploadInitial(eye,upload));
                budget.beginFrame();
                if (type == IndexType.INT) {
                    assertEquals(WAIT,order.uploadInitial(eye,upload));
                    budget.beginFrame();
                }
                assertEquals(STREAMED,order.uploadInitial(eye,upload));
                assertTrue(order.stillSorted(eye));
                try (var expected = large(type).indices(memory,eye)) {
                    assertEquals(java.nio.ByteBuffer.wrap(actual),expected.byteBuffer());
                }
            }
        }
    }

    @Test void moveDuringUploadRequiresACompleteCurrentSort() {
        var order = large(IndexType.SHORT);
        order.prepare(Runnable::run);
        assertEquals(WAIT,order.uploadInitial(new Vector3f(),(bytes,offset,n) -> 120));
        var opposite = new Vector3f(0,0,100);
        assertEquals(SORT_NOW,order.uploadInitial(opposite,(b,o,n) -> fail("old view")));
        try (var memory = new ByteBufferBuilder(order.indexBytes()); var data = order.indices(memory,opposite)) {
            assertEquals(order.indexBytes(),data.byteBuffer().remaining());
            assertTrue(order.stillSorted(opposite));
            assertFalse(order.stillSorted(new Vector3f()));
        }
    }

    @Test void reuseRequiresExactStableOrderIncludingTies() {
        var centers = new Vector3f[]{new Vector3f(-1,0,0),new Vector3f(1,0,0)};
        var left = new Vector3f(-3,0,0);
        var order = new QuadOrder(centers,null,IndexType.SHORT,left,1/128f);
        try (var memory = new ByteBufferBuilder(128); var data = order.indices(memory,left)) {
            assertTrue(order.stillSorted(new Vector3f(-1,0,0)));
            assertFalse(order.stillSorted(new Vector3f()));
            assertFalse(order.stillSorted(new Vector3f(2,0,0)));
            assertFalse(order.stillSorted(new Vector3f(Float.NaN,0,0)));
        }
    }

    @Test void publishingDoesNotDoubleCountAStreamedIndex() {
        RenderMetrics.reset();
        try {
            var sink = new RenderMetrics.Recorder();
            RenderMetrics.finishFrame(1);
            RenderMetrics.indexUpload(720);
            RenderMetrics.finishFrame(2);
            RenderMetrics.indexUpload(1680);
            sink.streamed(this,this,null,400,2400);
            sink.submitted(this,90);
            RenderMetrics.finishFrame(3);
            var frames = RenderMetrics.recentFrames();
            assertEquals(720,frames[0].transparentIndexBytes());
            assertEquals(1680,frames[1].transparentIndexBytes());
            assertEquals(2160,frames[1].transparentDrawIndexBytes());
        } finally { RenderMetrics.reset(); }
    }
}
