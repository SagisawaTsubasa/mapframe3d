package dev.mapframe3d;

import com.mojang.logging.LogUtils;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.*;
import net.minecraft.world.level.ChunkPos;
import net.neoforged.neoforge.network.PacketDistributor;
import org.slf4j.Logger;

/** Owned by one placement dimension's SavedData. All mutable state is confined to server ticks. */
final class TerrainPush {
    private static final Logger LOG = LogUtils.getLogger();
    private static final int BUDGET = 4;
    private static final int MAX_PENDING = 12;

    private record Recipient(ServerPlayer player, String dimension) {}
    private record Watch(Boards.Board board, Area area, List<ServerPlayer> viewers) {}
    private static final class Slot {
        final Set<ServerPlayer> viewers = new HashSet<>();
        final Delivery<ServerPlayer> delivery = new Delivery<>();
        final Set<Boards.Board> boards = new HashSet<>();
        final List<Watch> coverage = new ArrayList<>();
        boolean captured;
        CompletableFuture<Optional<CompoundTag>> read;
        int highest = Integer.MIN_VALUE;
        boolean live;
        long nextRead;
        long nextDiskCheck;
    }

    static final class Delivery<T> {
        private long version;
        private final Set<T> sent = new HashSet<>();

        void retain(Set<T> viewers, Consumer<T> departed) {
            sent.removeIf(viewer -> {
                if (viewers.contains(viewer)) return false;
                departed.accept(viewer);
                return true;
            });
        }
        boolean missing(Set<T> viewers) { return !sent.containsAll(viewers); }

        void publish(Set<T> viewers, long current, Consumer<T> send) {
            publish(viewers, current, viewer -> true, send);
        }

        void publish(Set<T> viewers, long current, java.util.function.Predicate<T> ready, Consumer<T> send) {
            if (version != current) {
                sent.clear();
                version = current;
            }
            for (T viewer : viewers) {
                if (sent.contains(viewer) || !ready.test(viewer)) continue;
                send.accept(viewer);
                sent.add(viewer);
            }
        }
    }

    private final Map<Terrain.Key, Slot> slots = new LinkedHashMap<>();
    private final ArrayDeque<Terrain.Key> queue = new ArrayDeque<>();
    private final Set<Terrain.Key> pending = new LinkedHashSet<>();
    private final PreviewQueue<ServerPlayer> previews = new PreviewQueue<>();

    void cached(ServerPlayer player, TerrainPreview.Cached ack) {
        previews.cached(player, ack);
    }
    private List<Watch> previous = List.of();
    private boolean topologyChanged;
    private final Set<Boards.Board> progressChanged = new LinkedHashSet<>();
    private final Map<UUID, Delivery<ServerPlayer>> boardDelivery = new LinkedHashMap<>();
    private final Map<UUID, Set<ServerPlayer>> boardViewers = new LinkedHashMap<>();

    void topologyChanged() { topologyChanged = true; }

    static void coverage(UUID world, Area area, Consumer<Terrain.Key> accept) {
        int lastX = (area.minX() + area.width() - 1) >> 4;
        int lastZ = (area.minZ() + area.width() - 1) >> 4;
        for (int z = area.minZ() >> 4; z <= lastZ; z++)
            for (int x = area.minX() >> 4; x <= lastX; x++)
                accept.accept(new Terrain.Key(world, area.dimension(), x, z));
    }

    private void subscribe(ServerLevel level, Boards data) {
        List<Watch> current = new ArrayList<>();
        var map = level.getChunkSource().chunkMap;
        for (var board : new LinkedHashSet<>(data.byPos.values())) {
            var viewers = new LinkedHashSet<ServerPlayer>();
            for (var pos : board.tiles.keySet()) viewers.addAll(map.getPlayers(new ChunkPos(pos), false));
            if (viewers.isEmpty()) continue;
            var recipients = List.copyOf(viewers);
            for (var area : board.tiles.values()) current.add(new Watch(board, area, recipients));
        }
        if (previous.equals(current)) return;
        previous = current;
        slots.values().forEach(slot -> {
            slot.viewers.clear();
            slot.boards.clear();
            slot.coverage.clear();
        });
        for (Watch watch : current) coverage(data.world(), watch.area, key -> {
            Slot slot = slots.computeIfAbsent(key, k -> new Slot());
            slot.viewers.addAll(watch.viewers);
            slot.boards.add(watch.board);
            slot.coverage.add(watch);
            if (slot.captured) markCaptured(watch, key);
        });
        Map<Recipient, List<Long>> releases = new HashMap<>();
        slots.forEach((key, slot) -> slot.delivery.retain(slot.viewers, player -> {
            previews.remove(key, player);
            if (player.hasDisconnected()) return;
            var who = new Recipient(player, key.dimension());
            releases.computeIfAbsent(who, k -> new ArrayList<>()).add(key.pos().toLong());
        }));
        releases.forEach((who, keys) -> {
            for (int i = 0; i < keys.size(); i += Terrain.Release.MAX_KEYS) {
                int end = Math.min(keys.size(), i + Terrain.Release.MAX_KEYS);
                long[] batch = keys.subList(i, end).stream().mapToLong(Long::longValue).toArray();
                PacketDistributor.sendToPlayer(who.player, new Terrain.Release(data.world(), who.dimension, batch));
            }
        });
        slots.values().removeIf(s -> s.viewers.isEmpty());
        pending.retainAll(slots.keySet());
        // Preserve the cursor when someone arrives mid-stream.
        queue.retainAll(slots.keySet());
        Set<Terrain.Key> scheduled = new HashSet<>(queue);
        for (var key : slots.keySet()) if (!scheduled.contains(key) && !pending.contains(key)) queue.add(key);
    }

    private void heights(ServerLevel level, Boards data) {
        Map<Boards.Board, Integer> tops = new HashMap<>();
        for (Slot slot : slots.values()) {
            if (slot.highest == Integer.MIN_VALUE) continue;
            for (var board : slot.boards) tops.merge(board, slot.highest, Math::max);
        }
        tops.forEach((board, top) -> {
            if (top == board.top) return;
            int bottom = board.tiles.firstEntry().getValue().bottom();
            int oldFloor = board.floor();
            board.top = top;
            int available = Math.max(4, top - bottom + 1);
            board.layers = oldFloor == bottom ? available : Math.min(board.layers, available);
            data.setDirty();
            if (board.floor() != oldFloor) data.sync(level, board);
        });
    }

    void tick(ServerLevel level, Boards data) {
        long now = level.getGameTime();
        if (topologyChanged || now % 20 == 0) {
            if (topologyChanged) progressChanged.addAll(data.byPos.values());
            topologyChanged = false;
            subscribe(level, data);
            heights(level, data);
            publishBoards(data);
        }
        previews.drain(now, BUDGET, (player, frame) -> {
            if (player.serverLevel() == level && !player.hasDisconnected())
                PacketDistributor.sendToPlayer(player, frame);
        });
        int budget = BUDGET;
        for (Iterator<Terrain.Key> it = pending.iterator(); it.hasNext() && budget > 0 && previews.hasRoom();) {
            Terrain.Key key = it.next();
            if (!slots.get(key).read.isDone()) continue;
            it.remove();
            visit(level, key, now);
            queue.add(key);
            budget--;
        }
        int scans = Math.min(queue.size(), 64);
        while (scans-- > 0 && budget > 0 && previews.hasRoom()) {
            Terrain.Key key = queue.remove();
            Slot slot = slots.get(key);
            if (slot.nextRead <= now && pending.size() < MAX_PENDING && !previews.contains(key)) {
                if (visit(level, key, now)) budget--;
            }
            if (slot.read == null) queue.add(key);
            else pending.add(key);
        }
        for (var board : progressChanged) {
            if (!board.progress.update(board.tiles.values())) continue;
            for (var pos : board.tiles.keySet()) {
                if (level.hasChunkAt(pos)) level.updateNeighbourForOutputSignal(pos, MapFrame3D.TILE.get());
            }
        }
        progressChanged.clear();
    }

    private void markCaptured(Watch watch, Terrain.Key key) {
        watch.board.progress.arrived(watch.area, key.x(), key.z());
        progressChanged.add(watch.board);
    }

    /** Board membership notices: content-hash version means unchanged boards are never resent. */
    private void publishBoards(Boards data) {
        var viewers = new LinkedHashMap<UUID, Set<ServerPlayer>>();
        for (Watch watch : previous)
            viewers.computeIfAbsent(watch.board.id, k -> new LinkedHashSet<>()).addAll(watch.viewers);
        var live = new LinkedHashMap<UUID, Boards.Board>();
        for (var board : new LinkedHashSet<>(data.byPos.values())) live.put(board.id, board);
        for (var entry : live.entrySet()) {
            Boards.Board board = entry.getValue();
            var delivery = boardDelivery.computeIfAbsent(entry.getKey(), k -> new Delivery<>());
            delivery.retain(viewers.getOrDefault(entry.getKey(), Set.of()), player -> {
                if (!player.hasDisconnected()) PacketDistributor.sendToPlayer(player, BoardMembers.removed(board.id));
            });
            long version = versionOf(board);
            delivery.publish(viewers.getOrDefault(entry.getKey(), Set.of()), version,
                player -> PacketDistributor.sendToPlayer(player, members(board, version)));
        }
        for (UUID removed : boardDelivery.keySet()) {
            if (!live.containsKey(removed))
                for (ServerPlayer player : boardViewers.getOrDefault(removed, Set.of()))
                    if (!player.hasDisconnected())
                        PacketDistributor.sendToPlayer(player, BoardMembers.removed(removed));
        }
        boardDelivery.keySet().removeIf(id -> !live.containsKey(id));
        boardViewers.clear();
        boardViewers.putAll(viewers);
    }

    private static BoardMembers members(Boards.Board board, long version) {
        int count = board.tiles.size();
        long[] tiles = new long[count];
        int[] xs = new int[count];
        int[] zs = new int[count];
        int i = 0;
        Area first = board.tiles.firstEntry().getValue();
        for (var entry : board.tiles.entrySet()) {
            tiles[i] = entry.getKey().asLong();
            xs[i] = entry.getValue().x();
            zs[i] = entry.getValue().z();
            i++;
        }
        return new BoardMembers(board.id, version, board.core(), board.floor(), first.dimension(),
            first.scale(), first.bottom(), first.height(), tiles, xs, zs);
    }

    private static long versionOf(Boards.Board board) {
        long v = board.floor() * 31 + board.core().asLong();
        for (var entry : board.tiles.entrySet()) {
            var area = entry.getValue();
            v = v * 31 + entry.getKey().asLong() + area.x() * 1000003L + area.z() * 1000033L
                + area.scale() * 7L + area.bottom() * 13L + area.height() * 17L;
        }
        return v;
    }

    private boolean visit(ServerLevel level, Terrain.Key key, long now) {
        Slot slot = slots.get(key);
        var future = slot.read;
        slot.read = null;
        try {
            ServerLevel source = level.getServer().getLevel(ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(key.dimension())));
            if (source == null) return false;
            var chunks = source.getChunkSource();
            var chunk = chunks.getChunkNow(key.x(), key.z());
            if (chunk == null && future == null) {
                if (!slot.live && !slot.delivery.missing(slot.viewers)) {
                    // No changes are possible while absent, except generation between polls.
                    if (now < slot.nextDiskCheck) return false;
                }
                slot.read = chunks.chunkMap.read(key.pos());
                return true;
            }
            slot.live = chunk != null;
            int preview = slot.delivery.missing(slot.viewers) ? MapFrame3D.PREVIEW.get().level(slot.viewers.size()) : 0;
            ChunkCapture capture = slot.live ? ChunkCapture.live(source, chunk, preview)
                : ChunkCapture.stored(source, key, future.join(), preview);
            slot.highest = capture.highest();
            Terrain frame = new Terrain(key, capture.data());
            long version = frame.version();
            slot.delivery.publish(slot.viewers, version,
                player -> player.serverLevel() == level && !player.hasDisconnected(),
                player -> {
                    if (capture.samples() != null && player.connection.hasChannel(TerrainPreview.TYPE)
                            && player.connection.hasChannel(TerrainPreview.Cached.TYPE)) {
                        long ticket = previews.defer(frame, now, player);
                        PacketDistributor.sendToPlayer(player,
                            new TerrainPreview(key, version, ticket, preview, capture.samples()));
                    } else PacketDistributor.sendToPlayer(player, frame);
                });
            slot.nextRead = now + 20;
            if (!slot.captured) {
                slot.captured = true;
                for (var watch : slot.coverage) markCaptured(watch, key);
            }
            slot.nextDiskCheck = now + 1200;
        } catch (RuntimeException failure) {
            // An over-limit payload throws IllegalStateException at construction and keeps
            // throwing until the chunk's content changes, so rereading every 10 seconds
            // would loop forever without ever delivering: back off a full minute (same
            // order as nextDiskCheck). The retry also recovers chunks that later shrink
            // below Terrain.LIMIT. Other failures stay on the short transient path.
            slot.nextRead = now + (failure instanceof IllegalStateException ? 1200 : 200);
            LOG.warn("Terrain read failed for {}, retrying", key, failure);
        }
        return true;
    }
}
