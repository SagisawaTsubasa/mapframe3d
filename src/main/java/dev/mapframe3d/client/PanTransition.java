package dev.mapframe3d.client;

import dev.mapframe3d.Area;
import dev.mapframe3d.BoardMembers;
import java.util.HashMap;
import java.util.Map;

/** Reconcile the two independent streams at a frame boundary. Membership versions
 * are hashes. Only an actual common translation of the same physical tiles qualifies. */
final class PanTransition {
    enum Action { SAME, WAIT, MOVE, RESET }

    record Progress(int chunks, int expected, int meshes, int tiles) {
        // First half tracks chunk receipts, second half complete tile meshes.
        // Leave a gap until the renderer swaps the whole board.
        int width(int bar) {
            if (expected == 0 || tiles == 0) return 0;
            return Math.clamp(Math.round((bar - 2) * .5 * (chunks / (double)expected + meshes / (double)tiles)),
                0, bar - 2);
        }
    }

    static Action resolve(BoardMembers before, BoardMembers after, Map<Long,Area> loaded) {
        if (after == null || !before.board().equals(after.board()) || after.tiles().length == 0
                || before.tiles().length != after.tiles().length || before.scale() != after.scale()
                || !before.dimension().equals(after.dimension()) || before.bottom() != after.bottom()
                || before.height() != after.height()) return Action.RESET;
        var positions = new HashMap<Long,Integer>();
        for (int i = 0; i < before.tiles().length; i++) positions.put(before.tiles()[i], i);
        int dx = 0, dz = 0, matches = 0;
        boolean aligned = true;
        for (int i = 0; i < after.tiles().length; i++) {
            long pos = after.tiles()[i];
            Integer index = positions.remove(pos);
            if (index == null) return Action.RESET;
            int x = after.xs()[i] - before.xs()[index], z = after.zs()[i] - before.zs()[index];
            if (i == 0) { dx = x; dz = z; }
            if (x != dx || z != dz) return Action.RESET;
            Area area = loaded.get(pos);
            if (area == null) continue;
            matches++;
            if (!after.dimension().equals(area.dimension()) || after.scale() != area.scale()
                    || after.bottom() != area.bottom() || after.height() != area.height()) return Action.RESET;
            if (area.x() != after.xs()[i] || area.z() != after.zs()[i]) aligned = false;
        }
        if (matches != loaded.size()) return Action.RESET;
        if (!aligned) return Action.WAIT;
        return dx == 0 && dz == 0 ? Action.SAME : Action.MOVE;
    }

    static boolean ready(MeshBuild.Picture picture, Area area, int step) {
        int expected = area.chunksX() * area.chunksZ();
        return picture != null && picture.level() == 2 && picture.volume().area.equals(area)
            && picture.volume().grid.step() == step && picture.volume().chunks.size() == expected
            && picture.meshes().size() == expected;
    }

    static boolean current(MeshBuild.Picture image, Area area,
                           it.unimi.dsi.fastutil.longs.Long2ObjectMap<Snapshot> received) {
        if (image == null || !area.equals(image.volume().area)
                || received.size() != area.chunksX() * area.chunksZ()
                || image.meshes().size() != received.size()) return false;
        for (var entry : received.long2ObjectEntrySet()) {
            var old = image.volume().chunks.get(entry.getLongKey());
            if (old == null || old.version() != entry.getValue().version()) return false;
        }
        return true;
    }

    private PanTransition() {}
}
