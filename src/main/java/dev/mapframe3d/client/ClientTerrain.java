package dev.mapframe3d.client;

import com.mojang.logging.LogUtils;
import dev.mapframe3d.BoardMembers;
import dev.mapframe3d.Terrain;
import dev.mapframe3d.TerrainPreview;
import net.neoforged.neoforge.network.PacketDistributor;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.Registries;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.common.NeoForge;
import org.slf4j.Logger;

final class ClientTerrain {
    private static final Logger LOG = LogUtils.getLogger();
    private final CacheWorkers workers = new CacheWorkers("snapshots");
    private final SnapshotStore cache = new SnapshotStore(java.nio.file.Path.of("mapframe3d"));
    private final BiConsumer<Terrain.Key, Snapshot> changed;
    private final java.util.function.Consumer<TerrainPreview> showPreview;
    private final Map<Terrain.Key, Snapshot> chunks = new HashMap<>();
    private final Map<Terrain.Key, DecodeQueue> subscriptions = new HashMap<>();
    private final Map<Terrain.Key, CompletableFuture<Snapshot>> checking = new HashMap<>();
    private final Map<Terrain.Key, TerrainPreview> previews = new HashMap<>();
    private final Set<Terrain.Key> confirmed = new HashSet<>();
    private final Map<UUID, BoardMembers> boards = new HashMap<>();

    ClientTerrain(BiConsumer<Terrain.Key, Snapshot> changed, java.util.function.Consumer<TerrainPreview> showPreview) {
        this.changed = changed;
        this.showPreview = showPreview;
        NeoForge.EVENT_BUS.addListener(this::receive);
        NeoForge.EVENT_BUS.addListener(this::preview);
        NeoForge.EVENT_BUS.addListener(this::release);
        NeoForge.EVENT_BUS.addListener(this::members);
        NeoForge.EVENT_BUS.addListener(this::disconnect);
    }

    private void members(BoardMembers.Members event) {
        if (event.list.tiles().length == 0) boards.remove(event.list.board());
        else boards.put(event.list.board(), event.list);
    }

    /** Authoritative board membership; consumed by the board-unified display work. */
    Map<UUID, BoardMembers> boards() { return boards; }

    void replay(BiConsumer<Terrain.Key, Snapshot> receive) { chunks.forEach(receive); }

    Snapshot snapshot(Terrain.Key key) { return chunks.get(key); }

    Collection<TerrainPreview> previews() { return previews.values(); }
    int confirmedChunks() { return confirmed.size(); }

    private void preview(TerrainPreview.Arrival arrival) {
        Minecraft mc = Minecraft.getInstance();
        var preview = arrival.preview;
        var key = preview.key();
        if (mc.level == null || subscriptions.containsKey(key)) return;
        var biomes = mc.level.registryAccess().registryOrThrow(Registries.BIOME);
        stopChecking(key);
        var check = CompletableFuture.supplyAsync(() -> {
            var entry = cache.confirmed(key, preview.version());
            return entry == null ? null : Snapshot.decode(entry.frame(), biomes, cache, entry.outline());
        }, workers.forChunk(key));
        checking.put(key, check);
        check.whenCompleteAsync((snapshot, failure) -> {
            // A full packet, release or a later subscription always wins the race.
            if (!checking.remove(key, check)) return;
            if (failure != null) LOG.warn("Cannot restore confirmed snapshot {}", key, failure);
            if (snapshot == null) {
                previews.put(key, preview);
                showPreview.accept(preview);
                return;
            }
            var queue = new DecodeQueue();
            queue.latest = snapshot.version();
            subscriptions.put(key, queue);
            chunks.put(key, snapshot);
            confirmed.add(key);
            changed.accept(key, snapshot);
            PacketDistributor.sendToServer(new TerrainPreview.Cached(key, preview.ticket()));
        }, mc);
    }

    private void stopChecking(Terrain.Key key) {
        var pending = checking.remove(key);
        if (pending != null) pending.cancel(false);
    }

    private void release(Terrain.Release release) {
        release.forEach(key -> {
            chunks.remove(key);
            stopChecking(key);
            previews.remove(key);
            confirmed.remove(key);
            var queue = subscriptions.remove(key);
            if (queue != null) queue.cancel();
        });
    }

    /** One in-flight version and at most one successor per subscription. Applying
     * the first result lets a busy chunk participate in a complete tile even if
     * fresh packets arrive faster than the worker can drain a multi-board load. */
    static final class DecodeQueue {
        private Long latest;
        private boolean busy;
        private Terrain waiting;
        private CompletableFuture<Snapshot> decoding;

        void track(CompletableFuture<Snapshot> job) { decoding = job; }

        void cancel() {
            waiting = null;
            if (decoding != null) decoding.cancel(false);
        }

        boolean offer(Terrain frame) {
            long version = frame.version();
            if (Objects.equals(latest, version)) return false;
            latest = version;
            if (busy) {
                waiting = frame;
                return false;
            }
            busy = true;
            return true;
        }

        Terrain completed(boolean success) {
            decoding = null;
            var next = waiting;
            waiting = null;
            busy = next != null;
            if (!busy && !success) latest = null;
            return next;
        }
    }

    private void receive(Terrain.Arrival arrival) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return;
        Terrain frame = arrival.frame;
        Terrain.Key key = frame.key();
        stopChecking(key);
        var queue = subscriptions.computeIfAbsent(key, ignored -> new DecodeQueue());
        if (!queue.offer(frame)) return;
        confirmed.remove(key);
        var biomes = mc.level.registryAccess().registryOrThrow(Registries.BIOME);
        decode(mc, frame, biomes, queue);
    }

    private void decode(Minecraft mc, Terrain frame, net.minecraft.core.Registry<net.minecraft.world.level.biome.Biome> biomes,
                        DecodeQueue queue) {
        var key = frame.key();
        var job = CompletableFuture.supplyAsync(() -> Snapshot.decode(frame, biomes, cache), workers.forChunk(key));
        queue.track(job);
        job.whenCompleteAsync((snapshot, failure) -> {
            if (subscriptions.get(key) != queue) return;
            var next = queue.completed(failure == null);
            if (next != null) decode(mc, next, biomes, queue);
            if (failure != null) {
                LOG.warn("Could not decode terrain {}", key, failure);
            } else {
                previews.remove(key);
                chunks.put(key, snapshot);
                changed.accept(key, snapshot);
            }
        }, mc);
    }

    void scheduleClean(java.util.function.BooleanSupplier enabled) {
        workers.sweep(() -> cache.clean(enabled, Instant.now()));
    }

    private void disconnect(ClientPlayerNetworkEvent.LoggingOut event) {
        chunks.clear();
        for (var key : List.copyOf(checking.keySet())) stopChecking(key);
        previews.clear();
        confirmed.clear();
        var retired = List.copyOf(subscriptions.values());
        subscriptions.clear();
        retired.forEach(DecodeQueue::cancel);
        boards.clear();
    }
}
