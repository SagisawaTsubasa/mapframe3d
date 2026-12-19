package dev.mapframe3d;

import java.util.*;

/** Server-side coverage of first successful captures (including confirmed fog). */
final class BoardProgress {
    private final Map<Area, BitSet> covered = new HashMap<>();
    private int signal;

    void arrived(Area area, int x, int z) {
        int i = x - (area.minX() >> 4), j = z - (area.minZ() >> 4);
        if (i < 0 || j < 0 || i >= area.chunksX() || j >= area.chunksZ()) return;
        covered.computeIfAbsent(area, a -> new BitSet()).set(j * area.chunksX() + i);
    }

    void remove(Area area) { covered.remove(area); }

    double fraction(Area area) {
        var bits = covered.get(area);
        return bits == null ? 0 : (double) bits.cardinality() / (area.chunksX() * area.chunksZ());
    }

    int signal() { return signal; }

    boolean update(Collection<Area> members) {
        double total = 0;
        for (Area area : members) total += fraction(area);
        int next = members.isEmpty() ? 0 : (int) (15 * total / members.size());
        if (signal == next) return false;
        signal = next;
        return true;
    }
}
