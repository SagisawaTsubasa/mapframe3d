package dev.mapframe3d.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexFormat;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.opengl.GL14;
import org.lwjgl.system.MemoryStack;
import static org.lwjgl.opengl.GL11.*;

/** Group unsorted axis-aligned faces by winding and depth on the assembly worker.
 * A draw uses the current pass's transform and cull state, never the other pass's
 * camera. No second index buffer, re-upload or change to transparent ordering. */
final class FaceRanges {
    private static final int GROUP = 256;
    private static final int MAX_SPANS = 1024;

    // Bounds are over the actual four corners after baking, including long
    // strips, not the owning voxel. The stable order within a band is unchanged.
    private static final class Bounds {
        float x0 = Float.POSITIVE_INFINITY, y0 = x0, z0 = x0;
        float x1 = -x0, y1 = x1, z1 = x1;

        void add(ByteBuffer data, int at, int stride) {
            for (int i = 0; i < 4; i++, at += stride) {
                float x = data.getFloat(at), y = data.getFloat(at+4), z = data.getFloat(at+8);
                x0 = Math.min(x0,x); x1 = Math.max(x1,x);
                y0 = Math.min(y0,y); y1 = Math.max(y1,y);
                z0 = Math.min(z0,z); z1 = Math.max(z1,z);
            }
        }

        boolean visible(FrustumIntersection view) {
            if (!Float.isFinite(x0+y0+z0+x1+y1+z1)) return true;
            // Leave a guard band for numerical error and projection jitter.
            return view.testAab(x0-.08f,y0-.08f,z0-.08f,x1+.08f,y1+.08f,z1+.08f);
        }
    }
    private static final class Band {
        final int direction, depth;
        int first, count;
        float min = Float.POSITIVE_INFINITY, max = Float.NEGATIVE_INFINITY;
        final boolean covered, internal;
        Band(int direction, int depth, boolean covered, boolean internal) {
            this.covered = covered;
            this.internal = internal;
            this.direction = direction;
            this.depth = depth;
        }
    }

    private final Band[] bands;
    private final int total;
    private final CutoutCoverage coverage;
    private final int[] first, count;
    private final Bounds[] bounds;
    private int spans, clippedMain;

    long payloadBytes() {
        return 4L * (first.length + count.length) + 26L * bands.length + 24L * bounds.length;
    }

    private FaceRanges(Band[] bands, int total, CutoutCoverage coverage, Bounds[] bounds) {
        this.coverage = coverage;
        this.bands = bands;
        this.total = total;
        this.bounds = bounds;
        first = new int[bands.length + bounds.length];
        count = new int[first.length];
    }

    // The two triangles must be flat and have the same winding. Normals are
    // shading attributes and cannot establish the geometric front face.
    static int direction(ByteBuffer data, int base, int stride) {
        for (int a = 0; a < 3; a++) {
            int at = base + 4*a;
            float p = data.getFloat(at);
            if (p != data.getFloat(at + stride) || p != data.getFloat(at + stride*2)
                || p != data.getFloat(at + stride*3) || !Float.isFinite(p)) continue;
            int u = base + (a+1)%3 * 4, v = base + (a+2)%3 * 4;
            float x = data.getFloat(u), y = data.getFloat(v);
            float dx = data.getFloat(u+2*stride)-x, dy = data.getFloat(v+2*stride)-y;
            float left = (data.getFloat(u+stride)-x)*dy - (data.getFloat(v+stride)-y)*dx;
            float right = dx*(data.getFloat(v+3*stride)-y) - dy*(data.getFloat(u+3*stride)-x);
            if (left > 0 && right > 0) return a+1;
            if (left < 0 && right < 0) return -a-1;
        }
        return 0;
    }

    /** Called after surface caching. Reorder private output bytes in place with a
     * stable permutation and one quad of scratch, leaving raw tile meshes intact. */
    static FaceRanges pack(byte[] bytes, int stride) {
        return pack(bytes, stride, null);
    }

    static FaceRanges pack(byte[] bytes, int stride, CutoutCoverage coverage) {
        return pack(bytes, stride, coverage, false);
    }

    static FaceRanges pack(byte[] bytes, int stride, CutoutCoverage coverage, boolean staticLayer) {
        if (coverage != null) coverage.resolve(bytes, stride);
        int size = 4*stride, n = bytes.length / size;
        var data = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder());
        var byKey = new Int2ObjectOpenHashMap<Band>();
        int[] to = new int[n];
        for (int i = 0; i < n; i++) {
            int dir = direction(data, i*size, stride);
            float plane = dir == 0 ? 0 : data.getFloat(i*size + (Math.abs(dir)-1)*4);
            int depth = (int)Math.floor(plane*8);
            boolean covered = coverage != null && coverage.covered(i);
            boolean internal = coverage != null && coverage.internal(i);
            int key = depth*32 + dir + (covered ? 8 : 0) + (internal ? 16 : 0);
            var band = byKey.get(key);
            if (band == null) {
                band = new Band(dir,depth,covered,internal);
                byKey.put(key,band);
            }
            band.min = Math.min(band.min, plane);
            band.max = Math.max(band.max, plane);
            band.count++;
            to[i] = key;
        }
        var bands = byKey.values().toArray(Band[]::new);
        Arrays.sort(bands, java.util.Comparator.comparingInt((Band b) -> b.direction)
            .thenComparing(b -> b.covered).thenComparing(b -> b.internal).thenComparingInt(b -> b.depth));
        int cursor = 0;
        for (var band : bands) {
            band.first = cursor;
            cursor += band.count;
            band.count = 0;
        }
        var bounds = new Bounds[staticLayer && n >= 8192 ? Math.ceilDiv(n, GROUP) : 0];
        Arrays.setAll(bounds, i -> new Bounds());
        for (int i = 0; i < n; i++) {
            var band = byKey.get(to[i]);
            int dest = band.first + band.count++;
            to[i] = dest;
            if (bounds.length != 0) bounds[dest/GROUP].add(data, i*size, stride);
        }
        var tmp = new byte[size];
        for (int i = 0; i < n; i++) {
            while (to[i] != i) {
                int j = to[i];
                System.arraycopy(bytes, i*size, tmp, 0, size);
                System.arraycopy(bytes, j*size, bytes, i*size, size);
                System.arraycopy(tmp, 0, bytes, j*size, size);
                to[i] = to[j];
                to[j] = j;
            }
        }
        return new FaceRanges(bands,n,coverage,bounds);
    }

    private static Vector3f xyw(Matrix4f matrix, int column) {
        return new Vector3f(matrix.get(column,0), matrix.get(column,1), matrix.get(column,3));
    }

    /** Signed projected area is proportional to det(U,V,origin + plane*axis)
     * in homogeneous x,y,w. It is linear in plane, so testing its maximum over
     * each band works for perspective, orthographic and mirrored transforms. */
    record Facing(float slope, float ox, float oy, float oz) {
        static Facing of(Matrix4f clip) {
            var x = xyw(clip,0);
            var y = xyw(clip,1);
            var z = xyw(clip,2);
            var origin = xyw(clip,3);
            var yz = y.cross(z, new Vector3f());
            var zx = z.cross(x, new Vector3f());
            var xy = x.cross(y, new Vector3f());
            return new Facing(yz.dot(x), yz.dot(origin), zx.dot(origin), xy.dot(origin));
        }

        boolean back(int d, float min, float max) {
            if (d == 0) return false;
            float offset = switch (Math.abs(d)) { case 1 -> ox; case 2 -> oy; default -> oz; };
            float a = offset + slope * min, b = offset + slope * max;
            float epsilon = 1e-5f * (1 + Math.abs(offset) + Math.abs(slope));
            return d > 0 ? Math.max(a,b) < -epsilon : Math.min(a,b) > epsilon;
        }
    }

    int select(Matrix4f clip) {
        return select(clip, false);
    }

    int select(Matrix4f clip, boolean depth) {
        return select(clip,depth,true,false);
    }

    int select(Matrix4f clip, boolean depth, boolean cullBack, boolean shadow) {
        FrustumIntersection view = null;
        if (!shadow) {
            clippedMain = 0;
            if (bounds.length != 0 && clip.isFinite() && (clip.m03()!=0 || clip.m13()!=0 || clip.m23()!=0))
                view = new FrustumIntersection(new Matrix4f(clip).scaleLocal(.90f,.90f,1), false);
        }
        boolean exterior = depth && cullBack && !shadow && coverage != null && coverage.exterior(clip);
        boolean omitInternal = depth && shadow && coverage != null && coverage.shadowExterior(clip);
        var facing = Facing.of(clip);
        spans = 0;
        int submitted = 0;
        for (var band : bands) {
            if (exterior && band.covered || omitInternal && band.internal) continue;
            if (cullBack && facing.back(band.direction, band.min, band.max)) continue;
            int end = band.first + band.count;
            for (int at = band.first, next; at < end; at = next) {
                next = view == null ? end : Math.min(end,(at/GROUP+1)*GROUP);
                if (view != null && !bounds[at/GROUP].visible(view)) {
                    clippedMain += next - at;
                    continue;
                }
                if (spans > 0 && first[spans-1]+count[spans-1] == at) count[spans-1] += next-at;
                else {
                    first[spans] = at;
                    count[spans++] = next-at;
                }
                submitted += next-at;
            }
        }
        return submitted;
    }

    int clippedMain() { return clippedMain; }

    int draw(LayerBuffer buffer, Matrix4f clip) {
        boolean cull = glIsEnabled(GL_CULL_FACE);
        boolean shadow = RenderMetrics.probeShadow();
        if (!shadow) clippedMain = 0;
        if (cull ? glGetInteger(GL_CULL_FACE_MODE) != GL_BACK || glGetInteger(GL_FRONT_FACE) != GL_CCW
                 : !shadow) {
            buffer.draw();
            return total;
        }
        boolean depth = coverage != null && !coverage.empty() && glIsEnabled(GL_DEPTH_TEST)
            && glGetBoolean(GL_DEPTH_WRITEMASK) && !glIsEnabled(GL_BLEND)
            && !glIsEnabled(org.lwjgl.opengl.GL13.GL_SAMPLE_ALPHA_TO_COVERAGE)
            && (glGetInteger(GL_DEPTH_FUNC) == GL_LEQUAL || glGetInteger(GL_DEPTH_FUNC) == GL_LESS);
        int visible = select(clip, depth, cull, shadow);
        return submit(buffer, visible, true);
    }

    // The inset has its own frustum and no shadow or coverage pass. Do not
    // attribute its clipping to the main camera in /mf3d_export.
    int drawLens(LayerBuffer buffer, Matrix4f clip) {
        return submit(buffer, select(clip, false, true, false), false);
    }

    private int submit(LayerBuffer buffer, int visible, boolean report) {
        boolean shadow = !report || RenderMetrics.probeShadow();
        // Bound native stack usage even with highly fragmented modded geometry.
        if (spans > MAX_SPANS) {
            if (!shadow) clippedMain = 0;
            buffer.draw();
            return total;
        }
        if (!shadow && clippedMain > 0) RenderMetrics.clippedMain(0, clippedMain);
        if (visible == total) buffer.draw();
        else if (visible > 0) try (var stack = MemoryStack.stackPush()) {
            // Vanilla's shared quad EBO can promote itself to INT after our upload.
            var type = RenderSystem.getSequentialBuffer(VertexFormat.Mode.QUADS).type();
            var counts = stack.mallocInt(spans);
            var offsets = stack.mallocPointer(spans);
            for (int i = 0; i < spans; i++) {
                counts.put(count[i]*6);
                offsets.put((long)first[i]*6*type.bytes);
            }
            GL14.glMultiDrawElements(GL_TRIANGLES, counts.flip(), type.asGLType, offsets.flip());
        }
        return visible;
    }
}
