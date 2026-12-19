package dev.mapframe3d.client;

import com.mojang.logging.LogUtils;
import java.lang.reflect.Method;
import java.util.WeakHashMap;
import net.minecraft.client.renderer.RenderType;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.common.NeoForge;
import org.slf4j.Logger;

/** Measurement hooks for the in-game export and the smoke probes. Without a sink the
 *  cost is one null field read per event site; the built-in recorder keeps the last
 *  seconds of per-frame counts so `/mf3d_export` always has data. Keep signatures
 *  cheap: no allocation, no GL state. */
public final class RenderMetrics {
    private static final Logger LOG = LogUtils.getLogger();

    /** Called on the render thread; implementations must not touch GL state or block.
     *  Mesh, part and order are opaque identity keys because their classes are package-private. */
    public interface Sink {
        /** One buffer upload: quads and index bytes of one chunk-layer buffer. */
        void compiled(Object mesh, Object part, RenderType layer, int vertexCount, int indexBytes);
        /** Compiled buffer whose index bytes have already been recorded slice by slice. */
        default void streamed(Object mesh, Object part, RenderType layer, int vertexCount, int indexBytes) {
            compiled(mesh, part, layer, vertexCount, indexBytes);
        }
        /** One draw call of one layer buffer. */
        void drawn(Object part);
        /** Actual quad count after conservative range selection, including zero. */
        default void submitted(Object part, int quads) { if (quads > 0) drawn(part); }
        /** One transparent index re-sort and re-upload, with the time it took. */
        void resorted(Object order, int quads, int indexBytes, long nanos);
        /** Block entity renderer invocations of one blockEntities() call. */
        void blockEntities(int rendered);
        /** Mesh rebuild start/end for one source chunk, with the pending queue depth. */
        void rebuildBegin(long chunkKey, int queueDepth);
        void rebuildDone(long chunkKey, Object mesh);
        /** A snapshot was accepted into a display's dirty queue. */
        void accepted(long chunkKey, int queueDepth);
        /** A display was fully invalidated (replay) or its meshes dropped (invalidate) with the cause. */
        void displayReset(Object display, String reason);
        /** One buffer upload with a read-only duplicate of its vertex bytes for forensics. */
        void uploaded(Object mesh, RenderType layer, java.nio.ByteBuffer vertices,
                      com.mojang.blaze3d.vertex.VertexFormat format, int vertexCount);
        /** One LOD snapshot store event: a load attempt (hit or miss, with read nanos) or
         *  a completed save (bytes = image size, reported after the write landed). */
        default void lodStore(long chunkKey, int step, boolean hit, boolean save, int bytes, long nanos) {}
        default void surfaces(int savedQuads, int strips, boolean disk) {}
        default boolean observeEdges() { return false; }
        default void publishedEdges(java.util.Map<Long,Integer> edges) {}
    }

    public static volatile Sink sink;

    /** One finished frame of counts, as exported. */
    public record Frame(float intervalMs, int quadsMain, int drawsMain, int quadsShadow,
                        int drawsShadow, int transparentIndexBytes, int transparentDrawIndexBytes,
                        int snapshotCacheHits, int snapshotCacheMisses, long vertexUploadBytes, long pageUploadBytes,
                        int culledMain, int culledShadow, int waterCulledMain, int frustumCulledMain) {}

    private static final int RING = 600;
    private static final Frame[] frames = new Frame[RING];
    private static final WeakHashMap<Object, int[]> parts = new WeakHashMap<>();
    private static int frameHead, framesKept;
    private static long lastFrameNanos;
    private static int quadsMain, drawsMain, quadsShadow, drawsShadow, transparentIndexBytes;
    private static int transparentDrawIndexBytes, hits, misses;
    private static int culledMain, culledShadow, waterCulledMain, frustumCulledMain;
    private static long vertexUploadBytes, pageUploadBytes;
    private static Method shadowProbe;
    private static boolean shadowResolved;

    /** Starts the always-on recorder; a probe sink installed later simply replaces it.
     *  The Iris probe resolves lazily on the first drawn() call: at client setup the
     *  Iris module is not readable yet, so resolving here would poison the cache. */
    public static void installRecorder() {
        NeoForge.EVENT_BUS.addListener(RenderMetrics::frame);
        if (sink == null) sink = new Recorder();
        LOG.info("MF3D_METRICS recorder installed");
    }

    /** Copies of the recorded frames, oldest first; call from the render thread. */
    public static Frame[] recentFrames() {
        Frame[] out = new Frame[framesKept];
        for (int i = 0; i < framesKept; i++)
            out[i] = frames[(frameHead + RING - framesKept + i) % RING];
        return out;
    }

    /** True when the Iris shadow-pass probe resolved; call after some rendering, since
     *  the Iris module only becomes readable once it is actually on the render path. */
    public static boolean shadowAvailable() {
        probeShadow();
        return shadowProbe != null;
    }

    private RenderMetrics() {}

    static boolean probeShadow() {
        if (!shadowResolved) {
            shadowResolved = true;
            try {
                shadowProbe = Class.forName("net.irisshaders.iris.shadows.ShadowRenderingState")
                    .getMethod("areShadowsCurrentlyBeingRendered");
            } catch (Throwable ignored) {
                shadowProbe = null;
            }
        }
        if (shadowProbe == null) return false;
        try {
            return (Boolean) shadowProbe.invoke(null);
        } catch (Throwable e) {
            return false;
        }
    }

    private static void frame(RenderFrameEvent.Pre event) {
        finishFrame(System.nanoTime());
    }

    // Count validated mesh restores on the render thread. A damaged payload which
    // passed the outer checksum but needed rebuilding is a miss, never two events.
    static void snapshotRead(boolean hit) {
        if (hit) hits++;
        else misses++;
    }

    static void uploadedBytes(long vertices, long pixels) {
        vertexUploadBytes += vertices;
        pageUploadBytes += pixels;
    }

    static void indexUpload(int bytes) {
        transparentIndexBytes += bytes;
    }

    static void clippedMain(int water, int frustum) {
        waterCulledMain += water;
        frustumCulledMain += frustum;
    }

    static Frame lastCompleted() {
        return framesKept == 0 ? null : frames[(frameHead + RING - 1) % RING];
    }

    static void reset() {
        frameHead = framesKept = 0;
        lastFrameNanos = 0;
        parts.clear();
        finishFrame(0);
    }

    static void finishFrame(long now) {
        if (lastFrameNanos != 0) {
            frames[frameHead] = new Frame((now - lastFrameNanos) / 1_000_000f,
                quadsMain, drawsMain, quadsShadow, drawsShadow, transparentIndexBytes, transparentDrawIndexBytes,
                hits, misses, vertexUploadBytes, pageUploadBytes, culledMain, culledShadow,
                waterCulledMain, frustumCulledMain);
            frameHead = (frameHead + 1) % RING;
            if (framesKept < RING) framesKept++;
        }
        lastFrameNanos = now;
        quadsMain = drawsMain = quadsShadow = drawsShadow = transparentIndexBytes = 0;
        transparentDrawIndexBytes = hits = misses = 0;
        culledMain = culledShadow = waterCulledMain = frustumCulledMain = 0;
        vertexUploadBytes = pageUploadBytes = 0;
    }

    static final class Recorder implements Sink {
        @Override public void compiled(Object mesh, Object part, RenderType layer,
                                       int vertexCount, int indexBytes) {
            streamed(mesh, part, layer, vertexCount, indexBytes);
            transparentIndexBytes += indexBytes;
        }

        @Override public void streamed(Object mesh, Object part, RenderType layer,
                                       int vertexCount, int indexBytes) {
            parts.put(part, new int[]{vertexCount / 4, indexBytes});
        }

        @Override public void drawn(Object part) {
            int[] info = parts.get(part);
            submitted(part, info == null ? 0 : info[0]);
        }

        @Override public void submitted(Object part, int quads) {
            int[] info = parts.get(part);
            int skipped = info == null ? 0 : info[0] - quads;
            if (info != null && info[0] > 0) transparentDrawIndexBytes += quads * (info[1] / info[0]);
            if (probeShadow()) {
                culledShadow += skipped;
                quadsShadow += quads;
                if (quads > 0) drawsShadow++;
            } else {
                culledMain += skipped;
                quadsMain += quads;
                if (quads > 0) drawsMain++;
            }
        }

        @Override public void resorted(Object order, int quads, int indexBytes, long nanos) {
            transparentIndexBytes += indexBytes;
        }

        @Override public void blockEntities(int rendered) {}
        @Override public void rebuildBegin(long chunkKey, int queueDepth) {}
        @Override public void rebuildDone(long chunkKey, Object mesh) {}
        @Override public void accepted(long chunkKey, int queueDepth) {}
        @Override public void displayReset(Object display, String reason) {}
        @Override public void uploaded(Object mesh, RenderType layer, java.nio.ByteBuffer vertices,
                                       com.mojang.blaze3d.vertex.VertexFormat format, int vertexCount) {}
    }
}
