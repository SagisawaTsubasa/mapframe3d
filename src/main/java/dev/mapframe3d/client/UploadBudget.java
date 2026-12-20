package dev.mapframe3d.client;

import java.nio.ByteBuffer;
import org.lwjgl.system.MemoryUtil;

/** One render-thread staging area and transfer allowance shared by all boards
 * and both passes. Texture transfers have to end on complete scanlines. */
final class UploadBudget implements AutoCloseable {
    static final int LIMIT = 4 << 20;
    private int remaining;
    private ByteBuffer staging;

    int capacity() { return staging == null ? 0 : staging.capacity(); }

    void beginFrame() { remaining = LIMIT; }

    int take(int bytes, int alignment) {
        int amount = Math.min(bytes, remaining) / alignment * alignment;
        remaining -= amount;
        return amount;
    }

    ByteBuffer staging(int bytes) {
        if (staging == null) staging = MemoryUtil.memAlloc(LIMIT);
        return staging.clear().limit(bytes);
    }

    @Override public void close() {
        if (staging != null) MemoryUtil.memFree(staging);
        staging = null;
    }
}
