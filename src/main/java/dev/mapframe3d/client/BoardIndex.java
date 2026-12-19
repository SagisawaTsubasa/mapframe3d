package dev.mapframe3d.client;

import dev.mapframe3d.BoardMembers;
import dev.mapframe3d.Area;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The member rectangles of the board one tile belongs to, resolved from the
 *  authoritative membership registry. Coordinates are absolute source blocks. */
final class BoardIndex {
    record Member(int minX, int minZ, int maxX, int maxZ) {}

    private final List<Member> members = new ArrayList<>();
    private final long[] tiles;
    private final UUID board;
    private final BlockPos core;

    BoardIndex(long tile, String dimension, Map<UUID, BoardMembers> registry) {
        this(tile, dimension, null, registry);
    }

    BoardIndex(long tile, Area area, Map<UUID, BoardMembers> registry) {
        this(tile, area.dimension(), area, registry);
    }

    private BoardIndex(long tile, String dimension, Area area, Map<UUID, BoardMembers> registry) {
        BoardMembers match = null;
        for (BoardMembers board : registry.values()) {
            if (!board.dimension().equals(dimension)) continue;
            int mine = -1;
            for (int i = 0; i < board.tiles().length; i++)
                if (board.tiles()[i] == tile) { mine = i; break; }
            if (mine < 0) continue;
            // A removed tile can be replaced before its old membership retires.
            if (area != null && (area.scale() != board.scale() || area.x() != board.xs()[mine]
                    || area.z() != board.zs()[mine] || area.bottom() != board.bottom()
                    || area.height() != board.height())) continue;
            match = board;
            int width = 128 << board.scale();
            for (int i = 0; i < board.tiles().length; i++) {
                int minX = board.xs()[i] - width / 2, minZ = board.zs()[i] - width / 2;
                members.add(new Member(minX, minZ, minX + width, minZ + width));
            }
            break;
        }
        tiles = match == null ? null : match.tiles();
        this.board = match == null ? null : match.board();
        core = match == null ? null : match.core();
    }

    /** The board id this tile belongs to; null until the member list reaches the client. */
    UUID board() { return board; }
    BlockPos core(BlockPos fallback) { return core == null ? fallback : core; }

    /** Measure from the closest actual tile, including authoritative members
     * outside the frustum. A hole in a board does not count as a member.
     * Normal eye height and a jump over the pad are inside the viewing band.
     * Flying above the model or moving below it still increases distance. */
    double distance(Vec3 camera, BlockPos fallback, double modelHeight) {
        long first = tiles == null ? fallback.asLong() : tiles[0];
        double y = camera.y - BlockPos.getY(first);
        double dy = y - Math.clamp(y, 0.0, Math.max(3.25, modelHeight));
        double nearest = Double.POSITIVE_INFINITY;
        int count = tiles == null ? 1 : tiles.length;
        for (int i = 0; i < count; i++) {
            long tile = tiles == null ? first : tiles[i];
            double dx = camera.x - (BlockPos.getX(tile) + .5);
            double dz = camera.z - (BlockPos.getZ(tile) + .5);
            nearest = Math.min(nearest, dx*dx + dz*dz);
        }
        return Math.sqrt(nearest + dy*dy);
    }

    /** Index of the member containing the coordinate, or -1. */
    int memberAt(int absX, int absZ) {
        for (int i = 0; i < members.size(); i++) {
            Member m = members.get(i);
            if (absX >= m.minX() && absX < m.maxX() && absZ >= m.minZ() && absZ < m.maxZ()) return i;
        }
        return -1;
    }

    /** True when the coordinate lies inside any member of this board. */
    boolean contains(int absX, int absZ) { return memberAt(absX, absZ) >= 0; }

    /** Tile position of the member found by memberAt (only meaningful on a hit). */
    long tileAt(int member) { return tiles[member]; }

    /** True when the coordinate lies within range source blocks of any member (seam invalidation band). */
    boolean near(int absX, int absZ, int range) {
        for (Member m : members)
            if (absX >= m.minX() - range && absX < m.maxX() + range && absZ >= m.minZ() - range && absZ < m.maxZ() + range)
                return true;
        return false;
    }

    int memberCount() { return members.size(); }

    /** Member rectangles present here but missing from other; all of mine when other is null. */
    List<Member> minus(BoardIndex other) {
        var rest = other == null ? List.<Member>of() : other.members;
        var gone = new ArrayList<Member>();
        for (Member m : members) if (!rest.contains(m)) gone.add(m);
        return gone;
    }
}
