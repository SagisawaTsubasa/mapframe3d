package dev.mapframe3d.client;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.BitSet;
import net.minecraft.core.BlockPos;
import org.joml.Matrix4f;

/**
 * A mipped cutout can still have holes after downsampling. Only consider sprites
 * whose entire aligned patch passes the half-alpha test at every mip level.
 * If six such quads close a unit cube, its neighbour's face against that cube
 * is hidden from an exterior eye. No faces are removed from the model or merged.
 */
final class CutoutCoverage {
    private final int layer, width, entity;
    private final BitSet candidates = new BitSet();
    private final BitSet internal = new BitSet();
    private float x0 = Float.POSITIVE_INFINITY, y0 = x0, z0 = x0;
    private float x1 = -x0, y1 = x1, z1 = x1;

    CutoutCoverage(int layer, int width, int entity) {
        this.layer = layer;
        this.width = width;
        this.entity = entity;
    }

    boolean accepts(int index) { return layer == index; }
    boolean covered(int q) { return candidates.get(q); }
    boolean internal(int q) { return internal.get(q); }
    boolean empty() { return candidates.isEmpty(); }

    static boolean solidPatch(int[] pixels) {
        for (int pixel : pixels) if ((pixel >>> 24) < 128) return false;
        return true;
    }

    void consider(ByteBuffer data, int q, int stride, int color) {
        for (int i = q * 4 * stride, n = 0; n < 4; n++, i += stride) {
            if (data.get(i + color + 3) != -1 || entity >= 0 && data.getShort(i + entity) != -1) return;
        }
        candidates.set(q);
    }

    /** Match exact one-voxel rectangles only. Slopes, coarse quads, clipped
     * faces, incomplete neighbours and non-grid models stay in the draw. */
    void resolve(byte[] bytes, int stride) {
        if (empty()) return;
        ByteBuffer data = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder());
        var masks = new Long2ByteOpenHashMap();
        long[] neighbours = new long[candidates.length()];
        for (int q = candidates.nextSetBit(0); q >= 0; q = candidates.nextSetBit(q + 1)) {
            int at = q * stride * 4;
            int d = FaceRanges.direction(data, at, stride);
            int axis = Math.abs(d) - 1;
            int x = minimum(data, at, stride, axis == 0);
            int y = minimum(data, at + 4, stride, axis == 1);
            int z = minimum(data, at + 8, stride, axis == 2);
            if (d == 0 || x == Integer.MIN_VALUE || z == Integer.MIN_VALUE || y < 0 || y > 4093) {
                candidates.clear(q);
                continue;
            }
            int dx = axis == 0 ? 1 : 0, dy = axis == 1 ? 1 : 0, dz = axis == 2 ? 1 : 0;
            long self = d < 0 ? BlockPos.asLong(x,y,z) : BlockPos.asLong(x-dx,y-dy,z-dz);
            neighbours[q] = d > 0 ? BlockPos.asLong(x,y,z) : BlockPos.asLong(x-dx,y-dy,z-dz);
            int bit = 1 << (2 * axis + (d > 0 ? 1 : 0));
            masks.put(self, (byte)(masks.get(self) | bit));
            x0 = Math.min(x0, (float)x/width);
            y0 = Math.min(y0, (float)y/width);
            z0 = Math.min(z0, (float)z/width);
            x1 = Math.max(x1, (float)(x + 1)/width);
            y1 = Math.max(y1, (float)(y + 1)/width);
            z1 = Math.max(z1, (float)(z + 1)/width);
        }
        for (int q = candidates.nextSetBit(0); q >= 0; q = candidates.nextSetBit(q + 1)) {
            long near = neighbours[q];
            if (masks.get(near) != 63) {
                candidates.clear(q);
            } else if (entity >= 0) {
                // Only the inspected Iris pack. A two-sided shadow can see the
                // reverse winding too, so BOTH adjacent cells must be closed.
                int d = FaceRanges.direction(data,q * stride * 4,stride);
                long self = BlockPos.asLong(BlockPos.getX(near) - (Math.abs(d) == 1 ? Integer.signum(d) : 0),
                    BlockPos.getY(near) - (Math.abs(d) == 2 ? Integer.signum(d) : 0),
                    BlockPos.getZ(near) - (Math.abs(d) == 3 ? Integer.signum(d) : 0));
                if (masks.get(self) == 63) internal.set(q);
            }
        }
    }

    private int minimum(ByteBuffer data, int at, int stride, boolean plane) {
        int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
        for (int n = 0; n < 4; n++, at += stride) {
            float v = data.getFloat(at) * width;
            int pos = (int)v;
            if (v != pos || pos < -30_000_000 || pos > 30_000_000) return Integer.MIN_VALUE;
            min = Math.min(min, pos);
            max = Math.max(max, pos);
        }
        return max - min == (plane ? 0 : 1) ? min : Integer.MIN_VALUE;
    }

    /** All occluders must be beyond the near plane. An inside eye or a
     * shadow projection needs the original complete set of draw ranges. */
    boolean exterior(Matrix4f clip) {
        if (empty() || clip.m03() == 0 && clip.m13() == 0 && clip.m23() == 0) return false;
        return beyondNear(clip);
    }

    boolean shadowExterior(Matrix4f clip) {
        return !internal.isEmpty() && clip.m03() == 0 && clip.m13() == 0 && clip.m23() == 0
            && clip.m33() == 1 && beyondNear(clip);
    }

    private boolean beyondNear(Matrix4f clip) {
        float a = clip.m02()+clip.m03(), b = clip.m12()+clip.m13(), c = clip.m22()+clip.m23();
        return clip.m32()+clip.m33() + Math.min(a*x0,a*x1) + Math.min(b*y0,b*y1)
            + Math.min(c*z0,c*z1) > 0.1f;
    }
}
