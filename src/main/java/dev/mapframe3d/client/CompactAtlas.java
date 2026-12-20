package dev.mapframe3d.client;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/** One resource generation. Index the stitcher's rectangles, never its entire
 * pixel area. Only the assembly worker visits the index. The render executor
 * owns the native sprite images, including during a pack reload. */
final class CompactAtlas {
    private static final int LIMIT = 4096;
    private static final int BIN = 64;
    static final int PIXELS_PER_FRAME = 65536;
    private static final int CACHE_PIXELS = 4 * 1024 * 1024;
    private int retained;
    record Sprite(int x, int y, int width, int height, FrozenAtlas.Pixel pixel) {}
    private final int width, height, edge;
    private final Executor render;
    private Collection<Sprite> unindexed;
    private final Int2ObjectOpenHashMap<List<Sprite>> bins = new Int2ObjectOpenHashMap<>();
    private final Map<Sprite, int[]> samples = new IdentityHashMap<>();
    private volatile boolean closed;

    CompactAtlas(int width, int height, int edge, Executor render, Collection<Sprite> sprites) {
        this.width = width;
        this.height = height;
        this.edge = edge;
        this.render = render;
        unindexed = List.copyOf(sprites);
    }

    // Index once on the single assembly worker. A large modpack can have
    // tens of thousands of sprites even when only a few are used on the board.
    private void index() {
        if (unindexed == null) return;
        for (Sprite sprite : unindexed) {
            for (int y = sprite.y / BIN; y <= (sprite.y + sprite.height - 1) / BIN; y++)
                for (int x = sprite.x / BIN; x <= (sprite.x + sprite.width - 1) / BIN; x++)
                    bins.computeIfAbsent(y << 16 | x, k -> new ArrayList<>()).add(sprite);
        }
        unindexed = null;
    }

    void close() { closed = true; }

    private Sprite find(ByteBuffer data, int at, int stride) {
        float left = Float.POSITIVE_INFINITY, top = left, right = -left, bottom = -top;
        for (int i = 0; i < 4; i++, at += stride) {
            float x = data.getFloat(at) * width, y = data.getFloat(at+4) * height;
            left = Math.min(left, x);
            right = Math.max(right, x);
            top = Math.min(top, y);
            bottom = Math.max(bottom, y);
        }
        int x = (int)((left + right) * 0.5F), y = (int)((top + bottom) * 0.5F);
        var bin = bins.get(y / BIN << 16 | x / BIN);
        if (bin != null) for (var s : bin) {
            if (x >= s.x && x < s.x + s.width && y >= s.y && y < s.y + s.height
                && left >= s.x - 0.01F && right <= s.x + s.width + 0.01F
                && top >= s.y - 0.01F && bottom <= s.y + s.height + 0.01F) return s;
        }
        return null;
    }

    private final class Patch {
        final Sprite sprite;
        final int firstLayer;
        final int factor, w, h;
        int x, y;
        boolean opaque;
        int[] colors;
        int filled;
        Patch(Sprite sprite, int layer) {
            this.sprite = sprite;
            firstLayer = layer;
            int reduction = 16 / edge;
            while (((sprite.width | sprite.height) & (reduction - 1)) != 0) reduction /= 2;
            factor = reduction;
            w = sprite.width / factor;
            h = sprite.height / factor;
        }

        int read(int budget) {
            int count = Math.min(colors.length - filled, budget / (factor * factor));
            int end = filled + count;
            for (; filled < end; filled++)
                colors[filled] = FrozenAtlas.reduce(sprite.pixel, filled%w * factor, filled/w * factor, factor);
            return budget - count * factor * factor;
        }

        void move(ByteBuffer data, int at, int pageWidth, int pageHeight) {
            data.putFloat(at, (x + (data.getFloat(at) * width - sprite.x) / factor) / pageWidth);
            data.putFloat(at+4, (y + (data.getFloat(at+4) * height - sprite.y) / factor) / pageHeight);
        }
    }

    private int align(int n) { return Math.ceilDiv(n, edge) * edge; }

    private static final class UnsupportedLayer extends RuntimeException {
        final int layer;
        UnsupportedLayer(int layer, String reason) {
            super(reason);
            this.layer = layer;
        }
    }

    record Packing(List<BoardGeometry.Layer> compact, FrozenAtlas.Sheet sheet, Map<Integer,String> live) {
        // packLayers has already remapped every supported layer in place.
        // The unmerged faces need only the small sprite sheet, including when
        // a custom model forces a different layer onto the live atlas.
        SurfaceBake.Batch unmerged(List<BoardGeometry.Layer> original) {
            return new SurfaceBake.Batch(original,sheet,0,0,false,live);
        }

        SurfaceBake.Batch assemble(List<BoardGeometry.Layer> original, SurfaceStore surfaces,
                                   int solid, int cutout, int width, SurfaceBake.Layout layout) {
            // The bake appends opaque strips to the cutout buffer. Those two
            // layers must stay on the same page for this optimization.
            if (sheet != null && !live.containsKey(cutout)) for (var layer : compact) {
                if (layer.index() != solid) continue;
                var baked = surfaces.get(compact, layer, cutout, width, sheet, layout);
                var shared = SurfaceBake.sharePage(baked, sheet, layout, cutout);
                if (live.isEmpty()) return shared;
                var layers = new ArrayList<>(shared.layers());
                for (var other : original) if (live.containsKey(other.index())) layers.add(other);
                return new SurfaceBake.Batch(layers,shared.page(),shared.saved(),shared.strips(),shared.disk(),live);
            }
            return unmerged(original);
        }
    }

    /** Keep one buffer per layer and one sort for all translucent quads.
     * An unsupported sprite only forces its own layer onto the live atlas.
     * All failures occur before UV mutation, so retries see original bytes. */
    Packing packLayers(List<BoardGeometry.Layer> layers, SurfaceBake.Layout layout, CutoutCoverage coverage) {
        return packLayers(layers,layout,coverage,() -> {});
    }

    Packing packLayers(List<BoardGeometry.Layer> layers, SurfaceBake.Layout layout,
                       CutoutCoverage coverage, Runnable checkActive) {
        var live = new TreeMap<Integer,String>();
        var remaining = new ArrayList<>(layers);
        while (!remaining.isEmpty()) {
            try {
                var sheet = layout == null ? null : tryPack(remaining,layout,coverage,checkActive);
                if (sheet != null) return new Packing(remaining,sheet,Map.copyOf(live));
                for (var layer : remaining) live.put(layer.index(),closed ? "reload" : "format");
                break;
            } catch (UnsupportedLayer ex) {
                live.put(ex.layer,ex.getMessage());
                remaining.removeIf(layer -> layer.index() == ex.layer);
            } catch (java.util.concurrent.CompletionException failure) {
                var cause = failure.getCause();
                if (!(cause instanceof UnsupportedLayer ex)) throw failure;
                live.put(ex.layer,ex.getMessage());
                remaining.removeIf(layer -> layer.index() == ex.layer);
            }
        }
        return new Packing(List.of(),null,Map.copyOf(live));
    }

    /** Operates on private assembly bytes. Validate every UV before changing
     * any, so custom models spanning sprites can fall back to the live sheet. */
    FrozenAtlas.Sheet pack(List<BoardGeometry.Layer> layers, SurfaceBake.Layout layout) {
        try {
            return tryPack(layers,layout,null,() -> {});
        } catch (UnsupportedLayer ex) {
            return null;
        }
    }

    private FrozenAtlas.Sheet tryPack(List<BoardGeometry.Layer> layers, SurfaceBake.Layout layout,
                                      CutoutCoverage coverage, Runnable checkActive) {
        if (layout.uv() < 0 || layers.isEmpty() || closed) return null;
        index();
        var used = new IdentityHashMap<Sprite,Patch>();
        var references = new ArrayList<Patch[]>();
        for (var layer : layers) {
            var data = ByteBuffer.wrap(layer.bytes()).order(ByteOrder.nativeOrder());
            var patches = new Patch[layer.count()/4];
            references.add(patches);
            for (int i = 0; i < patches.length; i++) {
                if ((i & 4095) == 0) checkActive.run();
                var sprite = find(data, i*4*layer.stride()+layout.uv(), layer.stride());
                if (sprite == null) throw new UnsupportedLayer(layer.index(),"uv at quad " + i);
                patches[i] = used.computeIfAbsent(sprite, s -> new Patch(s,layer.index()));
            }
        }
        var order = new ArrayList<>(used.values());
        order.sort(Comparator.comparingInt((Patch p) -> p.h).reversed()
            .thenComparingInt(p -> p.sprite.y).thenComparingInt(p -> p.sprite.x));
        int x = 0, y = 0, row = 0, w = 0;
        for (var p : order) {
            if (p.w > LIMIT || p.h > LIMIT) throw new UnsupportedLayer(p.firstLayer,"sprite size");
            if (x + p.w > LIMIT) { x = 0; y += row; row = 0; }
            if (y + p.h > LIMIT) throw new UnsupportedLayer(p.firstLayer,"page capacity");
            p.x = x;
            p.y = y;
            x += align(p.w);
            row = Math.max(row, align(p.h));
            w = Math.max(w,x);
        }
        int h = y + row;
        if (w == 0 || h == 0) return null;
        var unread = new ArrayDeque<Patch>();
        for (var patch : order) {
            patch.colors = samples.get(patch.sprite);
            if (patch.colors == null) {
                patch.colors = new int[patch.w * patch.h];
                unread.add(patch);
            }
        }
        while (!unread.isEmpty()) {
            checkActive.run();
            if (closed) return null;
            CompletableFuture.runAsync(() -> {
                int budget = PIXELS_PER_FRAME;
                while (!closed && !unread.isEmpty() && budget >= 16) {
                    var p = unread.getFirst();
                    try {
                        budget = p.read(budget);
                    } catch (RuntimeException failure) {
                        throw new UnsupportedLayer(p.firstLayer,"sprite read " + failure.getClass().getSimpleName());
                    }
                    if (p.filled == p.colors.length) unread.removeFirst();
                }
            }, render).join();
        }
        if (closed) return null;
        int[] pixels = new int[w*h];
        for (var p : order) {
            var colors = p.colors;
            if (p.filled != 0 && colors.length <= CACHE_PIXELS) {
                if (retained + colors.length > CACHE_PIXELS) {
                    samples.clear();
                    retained = 0;
                }
                samples.put(p.sprite, colors);
                retained += colors.length;
            }
            p.opaque = coverage != null && p.w % edge == 0 && p.h % edge == 0 && CutoutCoverage.solidPatch(colors);
            for (int j = 0; j < p.h; j++)
                System.arraycopy(colors,j*p.w,pixels,(p.y+j)*w+p.x,p.w);
        }
        for (int i = 0; i < layers.size(); i++) {
            var layer = layers.get(i);
            var data = ByteBuffer.wrap(layer.bytes()).order(ByteOrder.nativeOrder());
            int at = 0;
            boolean check = coverage != null && coverage.accepts(layer.index()) && layout.color() >= 0;
            for (var patch : references.get(i)) {
                if ((at & 4095) == 0) checkActive.run();
                if (check && patch.opaque) coverage.consider(data, at / (4 * layer.stride()), layer.stride(), layout.color());
                for (int v = 0; v < 4; v++, at += layer.stride()) {
                    patch.move(data, at+layout.uv(), w,h);
                    if (layout.mid() >= 0) patch.move(data, at+layout.mid(), w,h);
                }
            }
        }
        return new FrozenAtlas.Sheet(w,h,pixels,edge,true);
    }
}
