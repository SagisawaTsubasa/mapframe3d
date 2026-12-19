package dev.mapframe3d.client;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;

/** Changes that arrive during a build belong to the next picture, even when the
 * same source key is already in flight. Never restart a tile on every live packet. */
final class TileUpdates {
    private long lastArrival;

    void arrived(long now) { lastArrival = now; }

    // Allow a stalled stream to show its real chunks. Missing packets are
    // neither ungenerated terrain nor permission to hide a neighbour's wall.
    boolean canStart(int expected, int received, int built, long now) {
        return received > 0 && (received == expected ||
            (built != received || size() != 0) && now - lastArrival >= 1_500_000_000L);
    }

    private final LongSet pending = new LongOpenHashSet();
    private final LongSet building = new LongOpenHashSet();
    private final LongSet staged = new LongOpenHashSet();

    void add(long key) { pending.add(key); }

    int size() { return pending.size() + building.size(); }

    LongSet begin(LongSet all, boolean partial, boolean publish) {
        LongSet work = new LongOpenHashSet(partial ? pending : all);
        if (publish) {
            building.addAll(pending);
            pending.clear();
        }
        return work;
    }

    void committed() { building.clear(); }

    // Keep edits recoverable until the GPU replacement actually goes live.
    void stage() {
        staged.addAll(building);
        committed();
    }

    void published() { staged.clear(); }

    void discard() {
        pending.addAll(staged);
        staged.clear();
    }

    void abort() {
        pending.addAll(building);
        building.clear();
    }

    void clear() {
        pending.clear();
        building.clear();
        staged.clear();
        lastArrival = 0;
    }

    static int firstStage(int current, int target, boolean dirty) {
        return current < 0 || current <= target || dirty ? 2 : current - 1;
    }

    static boolean publish(int current, int target, int stage) {
        // Warm the coarse entry on the way from L0 to L1 or on a live edit,
        // without flashing L2 over an already finer picture.
        return current < 0 || current > stage || stage == target;
    }
}
