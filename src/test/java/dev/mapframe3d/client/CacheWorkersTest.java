package dev.mapframe3d.client;

import dev.mapframe3d.Terrain;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

class CacheWorkersTest {
    private final Terrain.Key a = new Terrain.Key(UUID.randomUUID(), "d", -10, -8);
    private final Terrain.Key b = new Terrain.Key(a.world(), "d", -10, -7);

    @Test void independentChunksOverlapButReadsCannotOvertakeWrites() throws Exception {
        var workers = new CacheWorkers("test", 2);
        var hold = new CompletableFuture<Void>();
        var writing = new CompletableFuture<Void>();
        workers.forChunk(a).execute(() -> {
            writing.complete(null);
            hold.join();
        });
        var read = CompletableFuture.supplyAsync(() -> 123, workers.forChunk(a));
        try {
            writing.get(5, SECONDS);
            assertEquals(456, CompletableFuture.supplyAsync(() -> 456, workers.forChunk(b)).get(5, SECONDS));
            assertFalse(read.isDone());
        } finally { hold.complete(null); }
        assertEquals(123, read.get(5, SECONDS));
    }

    @Test void sweepIsExclusiveAndDoesNotBlockTheCaller() throws Exception {
        var workers = new CacheWorkers("test", 2);
        var sweeping = new CompletableFuture<Void>();
        var hold = new CompletableFuture<Void>();
        workers.sweep(() -> {
            sweeping.complete(null);
            hold.join();
        });
        var read = new CompletableFuture<Void>();
        try {
            sweeping.get(5, SECONDS);
            workers.forChunk(b).execute(() -> read.complete(null));
            assertThrows(TimeoutException.class, () -> read.get(100, TimeUnit.MILLISECONDS));
        } finally { hold.complete(null); }
        read.get(5, SECONDS);
    }

    @Test void retiredSubscriptionSkipsBothQueuedDecodeAndSuccessor() {
        var tasks = new java.util.ArrayDeque<Runnable>();
        var queue = new ClientTerrain.DecodeQueue();
        assertTrue(queue.offer(new Terrain(a, new byte[]{1})));
        assertFalse(queue.offer(new Terrain(a, new byte[]{2})));
        var runs = new java.util.concurrent.atomic.AtomicInteger();
        var job = CompletableFuture.supplyAsync(() -> {
            runs.incrementAndGet();
            return Snapshot.FOG;
        }, tasks::add);
        queue.track(job);
        queue.cancel();
        tasks.remove().run();
        assertTrue(job.isCancelled());
        assertEquals(0, runs.get());
        assertNull(queue.completed(false));
    }
}
