package dev.mapframe3d.client;

/** One selector per physical board. Only brief excursions near a boundary
 * are debounced. Teleports and distance setting changes apply immediately. */
final class BoardLod {
    private static final long SETTLE = 150_000_000L;
    private int range, level = -1, candidate = -1;
    private long since;
    private double distance;
    private long lastArrival;
    private boolean receiving;
    private boolean shrinking;

    // Drop the removed geometry in one coarse transaction. Keep tracking
    // distance so refinement resumes immediately after that GPU swap.
    void removed() { shrinking = true; }
    void published() { shrinking = false; }
    boolean shrinking() { return shrinking; }

    void arrived(long now) {
        lastArrival = now;
        receiving = true;
    }

    // Show each tile's first L2 immediately. Give the rest of this board a
    // chance to publish L2 before refining, without waiting on a lost chunk.
    boolean waitForPreview(boolean missing, long now) {
        if (!missing || now - lastArrival >= 1_500_000_000L) receiving = false;
        return receiving;
    }

    static boolean sameStage(int level, int step, int otherLevel, int otherStep, int built, int expected) {
        return level == otherLevel && step == otherStep && built == expected && expected > 0;
    }

    int update(double distance, int range, long now) {
        this.distance = distance;
        int wanted = Sampling.level(distance, range);
        if (level == wanted) {
            candidate = -1;
        } else if (this.range != range || Math.abs(level - wanted) > 1 ||
                Math.abs(distance - (Math.max(level, wanted) == 2 ? range : range / 2.0)) >= .25) {
            level = wanted;
            candidate = -1;
        } else if (candidate != wanted) {
            candidate = wanted;
            since = now;
        } else if (now - since >= SETTLE) {
            level = wanted;
            candidate = -1;
        }
        this.range = range;
        return shrinking ? 2 : level;
    }

    int target() { return level; }
    double distance() { return distance; }

    /** An unpublished stage can survive a turn only if it's still on the
     * path from the visible image to the new target, with the correct grid. */
    static boolean usable(int visible, int staged, int step, int target, int[] steps) {
        if (step != steps[staged]) return false;
        return visible < 0 || staged == target || target < staged && staged < visible;
    }
}
