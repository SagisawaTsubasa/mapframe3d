package dev.mapframe3d.client;

import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import java.nio.*;
import java.util.*;
import static dev.mapframe3d.client.BoardGeometry.Layer;

/** Software UV bake from the actual resource sheet. Only axis-aligned, full opaque
 * faces qualify. A cutout page carries the strips so holes remain holes in both passes.
 * Packing is bounded: a face that cannot be represented stays in the original mesh. */
final class SurfaceBake {
    record Layout(int color, int uv, int light, int mid, int tangent, int midBlock) {
        Layout(int color, int uv, int light, int mid) {
            this(color,uv,light,mid,-1,-1);
        }

        static Layout of(VertexFormat format) {
            var mid = format.getElementMapping().get("mc_midTexCoord");
            var tangent = format.getElementMapping().get("at_tangent");
            var block = format.getElementMapping().get("at_midBlock");
            boolean known = tangent != null && tangent.type() == VertexFormatElement.Type.BYTE && tangent.count() == 4
                && block != null && block.type() == VertexFormatElement.Type.BYTE && block.count() == 3;
            return new Layout(format.getOffset(VertexFormatElement.COLOR), format.getOffset(VertexFormatElement.UV0),
                format.getOffset(VertexFormatElement.UV2), mid == null ? -1 : format.getOffset(mid),
                known ? format.getOffset(tangent) : -1, known ? format.getOffset(block) : -1);
        }
    }
    record Batch(List<Layer> layers, FrozenAtlas.Sheet page, int saved, int strips, boolean disk,
                 Map<Integer,String> live) {
        Batch(List<Layer> layers, FrozenAtlas.Sheet page, int saved, int strips, boolean disk) {
            this(layers,page,saved,strips,disk,Map.of());
        }
        Batch(List<Layer> layers, FrozenAtlas.Sheet page, int saved, int strips) {
            this(layers,page,saved,strips,false);
        }

        Batch prepareUpload(CutoutCoverage coverage) {
            return new Batch(layers.stream().map(l -> l.prepareUpload(live.containsKey(l.index()) ? null : coverage))
                .toList(), page, saved, strips, disk, live);
        }
    }
    private record Plane(int axis, int depth, int sign, int light, boolean edge) {}
    private record Face(int quad, int u, int v, int w, int h, int corners) {
        int corner(int point) { return corners >>> (point * 2) & 3; }
    }
    private record Panel(Plane plane, List<Face> cells, int u, int v, int width, int height) {}
    private record Placement(Panel panel, int x, int y) {}
    private static final int LIMIT = 4096;

    private final int scale, cutout;
    private final FrozenAtlas.Sheet source;
    private final Layout layout;
    private final Layer solid;
    private final ByteBuffer data;
    private final int stride, size;

    SurfaceBake(int scale, int cutout, FrozenAtlas.Sheet source, Layout layout, Layer solid) {
        this.scale = scale;
        this.cutout = cutout;
        this.source = source;
        this.layout = layout;
        this.solid = solid;
        this.stride = solid.stride();
        this.size = stride * 4;
        data = ByteBuffer.wrap(solid.bytes()).order(ByteOrder.nativeOrder());
    }

    private int coord(int vertex, int axis) {
        return Math.round(data.getFloat(vertex + axis * 4) * scale);
    }

    /** The two coordinates increase in model space, independent of sprite orientation. */
    private void scan(int q, Map<Plane, List<Face>> groups) {
        if (solid.materials()[q] == 0) return;
        int base = q * size;
        int light = data.getInt(base + layout.light);
        for (int i = 1; i < 4; i++) if (data.getInt(base + i * stride + layout.light) != light) return;
        for (int axis = 0; axis < 3; axis++) {
            int ua = (axis + 1) % 3, va = (axis + 2) % 3, plane = coord(base, axis);
            int u = coord(base, ua), v = coord(base, va), endU = u, endV = v;
            boolean flat = true;
            for (int i = 0; i < 4; i++) {
                int vertex = base + i * stride;
                for (int a = 0; a < 3; a++) {
                    float raw = data.getFloat(vertex + a * 4) * scale;
                    if (!Float.isFinite(raw) || Math.abs(raw - Math.round(raw)) > 0.0001F) return;
                }
                if (coord(vertex, axis) != plane) { flat = false; break; }
                u = Math.min(u, coord(vertex, ua));
                v = Math.min(v, coord(vertex, va));
                endU = Math.max(endU, coord(vertex, ua));
                endV = Math.max(endV, coord(vertex, va));
            }
            if (!flat || endU == u || endV == v) continue;
            int corners = 0, seen = 0;
            for (int i = 0; i < 4; i++) {
                int vertex = base + i * stride;
                int a = coord(vertex, ua), b = coord(vertex, va);
                if (a != u && a != endU || b != v && b != endV) return;
                int corner = (a == endU ? 1 : 0) | (b == endV ? 2 : 0);
                seen |= 1 << corner;
                corners |= i << (corner * 2);
            }
            if (seen != 15) return;
            int du = coord(base + stride, ua) - coord(base, ua);
            int dv = coord(base + stride, va) - coord(base, va);
            int sign = Integer.signum(du * (coord(base + 2*stride, va) - coord(base, va))
                - dv * (coord(base + 2*stride, ua) - coord(base, ua)));
            boolean edge = axis != 1 && plane % scale == 0;
            var key = new Plane(axis, plane, sign, light, edge);
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(new Face(q,u,v,endU-u,endV-v,corners));
            return;
        }
    }

    private boolean same(Face a, Face b) {
        if (b == null || a.w != b.w || a.h != b.h || solid.materials()[a.quad] != solid.materials()[b.quad]
            || a.corners != b.corners) return false;
        // The panel paints each cell with its own UVs, including random rotations.
        // Require a permutation of the same four UV pairs. All non-derived fields
        // (including AO, light, normal, material id and emission) must still agree.
        int matched = 0;
        for (int i = 0; i < 4; i++) {
            int left = a.quad * size + i * stride, right = b.quad * size + i * stride;
            if (!Arrays.equals(solid.bytes(),left+12,left+layout.uv,solid.bytes(),right+12,right+layout.uv))
                return false;
            if (layout.tangent >= layout.uv + 8 && layout.midBlock == layout.tangent + 4) {
                if (!Arrays.equals(solid.bytes(),left+layout.uv+8,left+layout.tangent,
                    solid.bytes(),right+layout.uv+8,right+layout.tangent)
                    || !Arrays.equals(solid.bytes(),left+layout.midBlock+3,left+stride,
                    solid.bytes(),right+layout.midBlock+3,right+stride)) return false;
            } else if (!Arrays.equals(solid.bytes(),left+layout.uv+8,left+stride,
                solid.bytes(),right+layout.uv+8,right+stride)) return false;
            long uv = data.getLong(left+layout.uv);
            for (int j = 0; j < 4; j++) {
                if ((matched & (1<<j)) == 0 && uv == data.getLong(b.quad*size+j*stride+layout.uv)) {
                    matched |= 1<<j;
                    break;
                }
            }
        }
        return matched == 15;
    }

    private static long key(int u, int v) { return (long)u << 32 | v & 0xffffffffL; }

    private void rectangles(Plane plane, List<Face> faces, List<Panel> out) {
        if (faces.size() < 2) return;
        if (plane.edge) {
            int u = Integer.MAX_VALUE, v = u, endU = Integer.MIN_VALUE, endV = endU;
            for (Face face : faces) {
                u = Math.min(u,face.u); v = Math.min(v,face.v);
                endU = Math.max(endU,face.u + face.w); endV = Math.max(endV,face.v + face.h);
            }
            out.add(new Panel(plane, faces, u, v, endU-u, endV-v));
            return;
        }
        faces.sort(Comparator.comparingInt(Face::v).thenComparingInt(Face::u));
        Map<Long, Face> remaining = new HashMap<>();
        for (Face f : faces) remaining.put(key(f.u, f.v), f);
        for (Face f : faces) {
            if (remaining.get(key(f.u,f.v)) != f) continue;
            int w = 1, h = 1;
            while (same(f,remaining.get(key(f.u+w*f.w, f.v)))) w++;
            rows: while (true) {
                for (int i = 0; i < w; i++) if (!same(f,remaining.get(key(f.u+i*f.w,f.v+h*f.h)))) break rows;
                h++;
            }
            if (w == 1 && h == 1) continue;
            var cells = new ArrayList<Face>(w*h);
            for (int j = 0; j < h; j++) for (int i = 0; i < w; i++)
                cells.add(remaining.remove(key(f.u+i*f.w,f.v+j*f.h)));
            out.add(new Panel(plane, cells, f.u, f.v, w*f.w, h*f.h));
        }
    }

    Batch bake(List<Layer> input) {
        var unchanged = new Batch(input, null, 0, 0);
        if (source == null || layout.uv < 0 || layout.color < 0 || layout.light < 0) return unchanged;
        var groups = new LinkedHashMap<Plane,List<Face>>();
        for (int q = 0; q < solid.count() / 4; q++) scan(q, groups);
        var panels = new ArrayList<Panel>();
        groups.forEach((plane, faces) -> rectangles(plane, faces, panels));
        panels.sort(Comparator.comparingInt(Panel::height).reversed());
        Layer old = input.stream().filter(l -> l.index() == cutout).findFirst().orElse(null);
        boolean keepSource = source.compact() || old != null;
        int px = source.edge(), baseWidth = keepSource ? source.width() : 0;
        int baseHeight = keepSource ? source.height() : 0;
        int maxWidth = Math.max(baseWidth, 2048);
        for (Panel panel : panels) maxWidth = Math.min(LIMIT, Math.max(maxWidth, panel.width * px));
        int x = 0, y = baseHeight, row = 0, width = baseWidth, strips = 0;
        var packed = new ArrayList<Placement>();
        var removed = new BitSet();
        for (Panel panel : panels) {
            int w = panel.width * px, h = panel.height * px;
            if (w > maxWidth || h > LIMIT || w <= 0 || h <= 0) continue;
            if (x + w > maxWidth) { x = 0; y += row; row = 0; }
            if (y + h > LIMIT) continue;
            packed.add(new Placement(panel,x,y));
            if (panel.plane.edge) strips++;
            for (Face f : panel.cells) removed.set(f.quad);
            x += w;
            width = Math.max(width,x);
            row = Math.max(row,h);
        }
        if (packed.isEmpty()) return unchanged;
        int height = y + row;
        int[] pixels = new int[width * height];
        int oldBytes = old == null ? 0 : old.bytes().length;
        var merged = ByteBuffer.allocate(oldBytes + packed.size() * size).order(ByteOrder.nativeOrder());
        if (keepSource) {
            for (int j = 0; j < baseHeight; j++)
                System.arraycopy(source.pixels(), j * baseWidth, pixels, j * width, baseWidth);
        }
        if (old != null) {
            merged.put(old.bytes());
            for (int start = 0; start < oldBytes; start += stride) {
                scaleUV(merged, start + layout.uv, width, height);
                if (layout.mid >= 0) scaleUV(merged, start + layout.mid, width, height);
            }
        }
        for (var p : packed) {
            for (Face f : p.panel.cells) paint(p, f, pixels, width);
            emit(merged, p, width, height);
        }
        var layers = new ArrayList<>(input);
        layers.remove(solid);
        if (old != null) layers.remove(old);
        byte[] rest = new byte[solid.bytes().length - removed.cardinality() * size];
        int written = 0;
        for (int q = 0; q < solid.count()/4; q++) if (!removed.get(q)) {
            System.arraycopy(solid.bytes(), q * size, rest, written, size);
            written += size;
        }
        if (rest.length != 0) layers.add(new Layer(solid.index(),stride,rest,null,null));
        layers.add(new Layer(cutout,stride,merged.array(),null,null));
        return new Batch(layers, new FrozenAtlas.Sheet(width,height,pixels,px),
            removed.cardinality() - packed.size(), strips);
    }

    // A compact page is shared by all layers. The cached cutout bytes already
    // use its final dimensions. Convert the other layers once after cache lookup.
    static Batch sharePage(Batch batch, FrozenAtlas.Sheet source, Layout layout, int cutout) {
        if (batch.page == null) return new Batch(batch.layers, source, 0, 0);
        for (var layer : batch.layers) {
            if (layer.index() == cutout) continue;
            var bytes = ByteBuffer.wrap(layer.bytes()).order(ByteOrder.nativeOrder());
            for (int i = 0; i < bytes.limit(); i += layer.stride()) {
                scaleUV(bytes, i + layout.uv, source, batch.page.width(), batch.page.height());
                if (layout.mid >= 0) scaleUV(bytes, i + layout.mid, source, batch.page.width(), batch.page.height());
            }
        }
        return batch;
    }

    private void scaleUV(ByteBuffer dest, int at, int width, int height) {
        scaleUV(dest, at, source, width, height);
    }

    private static void scaleUV(ByteBuffer dest, int at, FrozenAtlas.Sheet source, int width, int height) {
        dest.putFloat(at, dest.getFloat(at) * source.width() / width);
        dest.putFloat(at+4, dest.getFloat(at+4) * source.height() / height);
    }

    private void emit(ByteBuffer dst, Placement p, int width, int height) {
        Panel panel = p.panel;
        Face face = panel.cells.getFirst();
        int base = dst.position();
        dst.put(solid.bytes(), face.quad * size, size);
        int axis = panel.plane.axis;
        for (int corner = 0; corner < 4; corner++) {
            int offset = base + face.corner(corner) * stride;
            int du = (corner & 1) * panel.width, dv = (corner >> 1) * panel.height;
            dst.putFloat(offset + (axis+1)%3 * 4, (float)(panel.u + du) / scale);
            dst.putFloat(offset + (axis+2)%3 * 4, (float)(panel.v + dv) / scale);
            dst.putInt(offset + layout.color, -1);
            dst.putFloat(offset + layout.uv, (float)(p.x + du * source.edge()) / width);
            dst.putFloat(offset + layout.uv + 4, (float)(p.y + dv * source.edge()) / height);
            if (layout.tangent >= 0) {
                // The new page runs U along the first in-plane axis. Derive the
                // tangent in that frame instead of copying one rotated sprite.
                dst.putInt(offset+layout.tangent,0);
                dst.put(offset+layout.tangent+(axis+1)%3,(byte)127);
                dst.put(offset+layout.tangent+3,(byte)(-127*panel.plane.sign));
                if (!panel.plane.edge) {
                    int columns = panel.width / face.w;
                    int u = (corner & 1) == 0 ? 0 : columns-1;
                    int v = (corner >> 1) == 0 ? 0 : panel.height / face.h-1;
                    Face far = panel.cells.get(v*columns+u);
                    int from = far.quad*size + far.corner(corner)*stride + layout.midBlock;
                    for (int i = 0; i < 3; i++) dst.put(offset+layout.midBlock+i,data.get(from+i));
                }
            }
            if (layout.mid >= 0) {
                dst.putFloat(offset + layout.mid, (p.x + panel.width * source.edge() * 0.5F) / width);
                dst.putFloat(offset + layout.mid + 4, (p.y + panel.height * source.edge() * 0.5F) / height);
            }
        }
    }

    private static float mix(float a, float b, float c, float d, float x, float y) {
        float lo = a + (b - a) * x;
        return lo + (c + (d-c) * x - lo) * y;
    }

    private void paint(Placement p, Face f, int[] pixels, int width) {
        int base = f.quad * size, px = source.edge();
        int a = base + f.corner(0) * stride, b = base + f.corner(1) * stride;
        int c = base + f.corner(2) * stride, d = base + f.corner(3) * stride;
        int u = layout.uv, v = u + 4;
        int start = (p.y + (f.v - p.panel.v) * px) * width + p.x + (f.u - p.panel.u) * px;
        for (int j = 0; j < f.h * px; j++) for (int i = 0; i < f.w * px; i++) {
            float x = (i + 0.5F) / (f.w * px), y = (j + 0.5F) / (f.h * px);
            float s = mix(data.getFloat(a+u),data.getFloat(b+u),data.getFloat(c+u),data.getFloat(d+u),x,y);
            float t = mix(data.getFloat(a+v),data.getFloat(b+v),data.getFloat(c+v),data.getFloat(d+v),x,y);
            int texel = source.sample(s,t);
            int color = texel & 0xff000000;
            for (int channel = 0; channel < 3; channel++) {
                int off = layout.color + channel, shift = channel * 8;
                float value = mix(data.get(a+off)&255,data.get(b+off)&255,data.get(c+off)&255,data.get(d+off)&255,x,y);
                color |= Math.round((texel >>> shift & 255) * value / 255) << shift;
            }
            pixels[start + j * width + i] = color;
        }
    }
}
