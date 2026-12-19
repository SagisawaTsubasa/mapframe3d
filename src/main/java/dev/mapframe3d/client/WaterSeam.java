package dev.mapframe3d.client;

import java.nio.ByteBuffer;

/** Restore the fluid renderer's corner heights after two open tile edges meet.
 * Operates only on the assembly copy, in tile-local coordinates before clipping. */
final class WaterSeam {
    @FunctionalInterface interface Heights {
        // A solid returns -1, air 0, water (0,1], an unjoined tile NaN.
        float get(int x, int y, int z);
    }

    static boolean join(ByteBuffer vertices, int base, int stride, long owner, Sampling grid, Heights heights) {
        int i = QuadCells.x(owner), j = QuadCells.y(owner), k = QuadCells.z(owner);
        int last = grid.columns() - 1;
        if (i != 0 && i != last && k != 0 && k != last) return false;
        boolean joined = false;
        int y = j * grid.step(), rise = grid.rise(j);
        for (int v = base; v < base + 4 * stride; v += stride) {
            float h = (vertices.getFloat(v+4) * grid.width() - y) / rise;
            if (h <= .002f) continue; // lower edge of a side or the bottom
            float x = (vertices.getFloat(v) * grid.width() - i * grid.step()) / grid.span(i);
            float z = (vertices.getFloat(v+8) * grid.width() - k * grid.step()) / grid.span(k);
            int a = x < .002f ? i-1 : x > .998f ? i+1 : i;
            int b = z < .002f ? k-1 : z > .998f ? k+1 : k;
            if (a == i || b == k || (a >= 0 && a <= last && b >= 0 && b <= last)) continue;
            float eastWest = heights.get(a,j,k), northSouth = heights.get(i,j,b);
            if (!((a < 0 || a > last) && eastWest > 0 || (b < 0 || b > last) && northSouth > 0)) continue;
            float own = heights.get(i,j,k);
            if (!(own > 0) || own >= 1) continue;
            float level = corner(own, eastWest, northSouth, heights.get(a,j,b));
            vertices.putFloat(v+4, (y + (level - .001f) * rise) / grid.width());
            joined = true;
        }
        return joined;
    }

    // As in LiquidBlockRenderer, high fluid contributes ten times the weight.
    // Called only with at least one wet cardinal neighbor, so include the diagonal.
    static float corner(float own, float x, float z, float diagonal) {
        double sum = 0;
        int count = 0;
        for (float value : new float[]{own,x,z,diagonal}) {
            if (value >= 1) return 1;
            if (value < 0) continue;
            int weight = value >= .8f ? 10 : 1;
            if (value > 0) sum += (double)value * weight;
            count += weight;
        }
        return (float)(sum / count);
    }

    private WaterSeam() {}
}
