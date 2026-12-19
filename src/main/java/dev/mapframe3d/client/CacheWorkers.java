package dev.mapframe3d.client;

import dev.mapframe3d.Terrain;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/** Serialize access to a chunk's cache files (including the temporary files).
 * Only workers acquire the lock. A sweep cannot delete a newly touched entry. */
final class CacheWorkers {
    private final Executor[] lanes;
    private final ReentrantReadWriteLock access = new ReentrantReadWriteLock(true);

    CacheWorkers(String name) {
        this(name, Runtime.getRuntime().availableProcessors() >= 4 ? 2 : 1);
    }

    CacheWorkers(String name, int count) {
        lanes = new Executor[count];
        var threads = Thread.ofPlatform().daemon().name("mapframe3d-" + name + "-", 0).factory();
        for (int i = 0; i < count; i++) lanes[i] = Executors.newSingleThreadExecutor(threads);
    }

    Executor forChunk(Terrain.Key key) {
        var lane = lanes[Math.floorMod(31 * key.x() + key.z(), lanes.length)];
        return task -> lane.execute(() -> {
            access.readLock().lock();
            try { task.run(); }
            finally { access.readLock().unlock(); }
        });
    }

    void sweep(Runnable task) {
        lanes[0].execute(() -> {
            access.writeLock().lock();
            try { task.run(); }
            finally { access.writeLock().unlock(); }
        });
    }
}
