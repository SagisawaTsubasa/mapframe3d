package dev.mapframe3d.client;

import dev.mapframe3d.Area;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Walk source voxels under the displayed cut, including negative dimensions.
 * Only queries the local snapshots backing the published picture. */
final class MapPointer {
    record Hit(String dimension, int x, int y, int z, double distance, AABB bounds, BlockPos tile) {}

    static double windowZoom(boolean enabled, boolean holding, Hit hit, double multiplier) {
        if (!enabled || !holding) return 0;
        return magnification(hit == null ? 1 : hit.distance(), multiplier);
    }

    static double magnification(double distance, double playerMultiplier) {
        return Math.clamp(4 * distance, 4, 10) * playerMultiplier;
    }
    interface Occupied { boolean at(int x, int y, int z); }
    interface Owner { boolean present(int column, int row); }

    static Hit trace(Area area, BlockPos tile, int cut, double base, Vec3 eye, Vec3 direction,
                     double maxDistance, int size, Owner owner, Occupied occupied) {
        int width = area.width();
        double[] p = {(eye.x - tile.getX()) * width, (eye.y - tile.getY() - base) * width + cut,
                      (eye.z - tile.getZ()) * width};
        double[] d = {direction.x, direction.y, direction.z};
        int[] lo = {0, cut, 0}, hi = {width, area.height(), width};
        double enter = 0, exit = maxDistance * width;
        for (int i = 0; i < 3; i++) {
            if (d[i] == 0) {
                if (p[i] < lo[i] || p[i] >= hi[i]) return null;
                continue;
            }
            double a = (lo[i] - p[i]) / d[i], b = (hi[i] - p[i]) / d[i];
            enter = Math.max(enter, Math.min(a,b));
            exit = Math.min(exit, Math.max(a,b));
        }
        if (enter >= exit) return null;
        int[] cell = new int[3], step = new int[3];
        double[] next = new double[3];
        for (int i = 0; i < 3; i++) {
            double start = p[i] + d[i]*enter;
            step[i] = d[i] < 0 ? -1 : 1;
            int first = d[i] < 0 ? (int)Math.ceil(start)-1 : (int)Math.floor(start);
            cell[i] = Math.clamp(first, lo[i], hi[i]-1);
            cell[i] /= size;
            int wall = (cell[i] + (d[i] > 0 ? 1 : 0)) * size;
            next[i] = d[i] == 0 ? Double.POSITIVE_INFINITY : (wall-p[i])/d[i];
        }
        while (enter < exit) {
            if (owner.present(cell[0],cell[2])) {
                int x0 = cell[0]*size, y0 = cell[1]*size, z0 = cell[2]*size;
                // Match Sampling's uppermost layer. On broad flat surfaces prefer
                // the actual column under the cursor over the cell's NW corner.
                double px = p[0]+enter*d[0], pz = p[2]+enter*d[2];
                for (int y = Math.min(y0+size,hi[1])-1; y >= Math.max(cut,y0); y--) {
                    double nearest = Double.POSITIVE_INFINITY;
                    int bestX = 0, bestZ = 0;
                    for (int z = z0; z < Math.min(z0+size,width); z++) {
                        for (int x = x0; x < Math.min(x0+size,width); x++) {
                            double dx = x+.5-px, dz = z+.5-pz;
                            double squared = dx*dx + dz*dz;
                            if (squared < nearest && occupied.at(area.minX()+x,area.bottom()+y,area.minZ()+z)) {
                                bestX = x;
                                bestZ = z;
                                nearest = squared;
                            }
                        }
                    }
                    if (Double.isFinite(nearest)) {
                        double scale = 1.0 / width;
                        var box = new AABB(x0 * scale, (Math.max(cut,y0)-cut) * scale, z0 * scale,
                            Math.min(x0+size,width) * scale, (Math.min(y0+size,hi[1])-cut) * scale,
                            Math.min(z0+size,width) * scale).move(tile.getX(), tile.getY()+base, tile.getZ());
                        return new Hit(area.dimension(),area.minX()+bestX,area.bottom()+y,area.minZ()+bestZ,enter/width,box,tile);
                    }
                }
            }
            enter = Math.min(next[0],Math.min(next[1],next[2]));
            for (int i = 0; i < 3; i++) if (next[i] <= enter) {
                cell[i] += step[i];
                if (cell[i] < lo[i]/size || cell[i]*size >= hi[i]) return null;
                next[i] += size / Math.abs(d[i]);
            }
        }
        return null;
    }

    private MapPointer() {}
}
