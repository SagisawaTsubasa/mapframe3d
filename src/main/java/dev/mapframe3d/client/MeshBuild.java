package dev.mapframe3d.client;

import dev.mapframe3d.Area;
import dev.mapframe3d.Terrain;
import dev.mapframe3d.TileEntity;
import it.unimi.dsi.fastutil.longs.*;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.BlockEntity;

/** One generation of a tile at a single detail level. Results are never installed
 * piecemeal. Superseding a job releases the builder and abandons its frozen inputs. */
final class MeshBuild implements AutoCloseable {
    record Picture(int level, TileVolume volume, Long2ObjectMap<TerrainMesh> meshes) {}
    private record Input(List<TerrainMesh.LayerData> layers, long[] detailed) {}
    private record Read(Terrain.Key key, CompletableFuture<List<TerrainMesh.LayerData>> disk, CompletableFuture<Input> data) {
        void cancel() {
            data.cancel(false);
            disk.cancel(false);
        }
    }
    // Only short-lived coarse replacements get a wider disk queue. Detailed
    // chunks retain the smaller cap on decompressed mesh payloads.
    static int readWindow(boolean panning, int level) {
        return panning && level == 2 ? 24 : 8;
    }
    private final int window;
    private final LodStore store;
    private final Executor worker;
    private final UUID world;
    private final long atlasLayout;
    private final TileVolume volume;
    private final int level;
    private final Long2ObjectMap<TerrainMesh> result = new Long2ObjectOpenHashMap<>();
    private final LongIterator queue;
    private final ArrayDeque<Read> reads = new ArrayDeque<>();
    private final CompletableFuture<TileVolume> prepared;
    private TerrainMesh.Builder builder;
    private TerrainView view;

    MeshBuild(LodStore store, Executor worker, UUID world, Area area, int level, int step,
              Long2ObjectMap<Snapshot> source, LongSet dirty, Picture reuse, long atlasLayout, boolean panning) {
        window = readWindow(panning, level);
        this.atlasLayout = atlasLayout;
        this.store = store;
        this.worker = worker;
        this.world = world;
        this.level = level;
        volume = new TileVolume(area, step, new Long2ObjectOpenHashMap<>(source));
        prepared = CompletableFuture.supplyAsync(volume::prepare, worker);
        if (reuse != null) result.putAll(reuse.meshes);
        queue = dirty.iterator();
    }

    private long content(Terrain.Key key, int stride) {
        int step = volume.grid.step();
        long context = TerrainRenderer.contextHash(volume.chunks, volume.area, null, key.pos(), step);
        long version = volume.chunks.get(key.pos().toLong()).version();
        // All layers (including the open border and fog) have fixed bottom-relative
        // coordinates. Neighboring maps, the cut and viewer settings only affect assembly.
        return LodStore.contentKey(version, step, volume.area.bottom(), true, stride, context, volume.area, atlasLayout);
    }

    private Read prepare(Terrain.Key key, CompletableFuture<List<TerrainMesh.LayerData>> disk) {
        return new Read(key, disk, disk.thenCombineAsync(prepared, (layers, volume) -> new Input(layers,
            layers == null && volume.grid.step() == 1 ? volume.detailed(key.pos().toLong()) : null), worker));
    }

    boolean advance(ClientLevel client, long deadline) {
        while (System.nanoTime() < deadline) {
            while (queue.hasNext() && reads.size() < window) {
                var pos = new ChunkPos(queue.nextLong());
                var key = new Terrain.Key(world, volume.area.dimension(), pos.x, pos.z);
                var format = LodStore.format(RenderType.solid());
                reads.add(prepare(key, format == null ? CompletableFuture.completedFuture(null)
                    : store.readAsync(key, volume.grid.step(), content(key, format.getVertexSize()))));
            }
            if (reads.isEmpty()) return prepared.isDone();
            Read read = reads.getFirst();
            if (!prepared.isDone() || !read.data.isDone()) return false;
            prepared.join();
            Terrain.Key key = read.key;
            long id = key.pos().toLong();
            Snapshot snapshot = volume.chunks.get(id);
            if (view == null) view = new TerrainView(client, volume.area, volume.area.bottom(),
                volume.grid, volume.chunks, null);
            var metrics = RenderMetrics.sink;
            TerrainMesh mesh = null;
            if (builder == null) {
                var input = read.data.join();
                var layers = input.layers;
                if (layers != null) {
                    try {
                        mesh = TerrainMesh.restore(layers, entities(snapshot));
                    } catch (IllegalStateException | IndexOutOfBoundsException stale) {
                        com.mojang.logging.LogUtils.getLogger().warn("Incompatible LOD entry {}", key, stale);
                        reads.removeFirst();
                        reads.addFirst(prepare(key, CompletableFuture.completedFuture(null)));
                        continue;
                    }
                }
                RenderMetrics.snapshotRead(mesh != null);
                if (mesh == null) {
                    if (metrics != null) metrics.rebuildBegin(id, reads.size());
                    builder = new TerrainMesh.Builder(view, input.detailed != null ? input.detailed : volume.take(id));
                    if (snapshot == Snapshot.FOG)
                        builder.fog(key.pos().getMinBlockX() - volume.area.minX(),
                            key.pos().getMinBlockZ() - volume.area.minZ());
                }
            }
            if (builder != null) {
                if (!builder.advance(deadline)) return false;
                mesh = builder.finish(entities(snapshot));
                builder.close();
                builder = null;
                if (metrics != null) metrics.rebuildDone(id, mesh);
                var actual = LodStore.format(RenderType.solid());
                if (actual != null) store.saveAsync(key, volume.grid.step(),
                    content(key, actual.getVertexSize()), mesh.layers);
            }
            result.put(id, mesh);
            reads.removeFirst();
            view = null;
        }
        return false;
    }

    private List<BlockEntity> entities(Snapshot snapshot) {
        if (level != 0 || snapshot.entities().isEmpty()) return List.of();
        var out = new ArrayList<BlockEntity>();
        for (BlockPos pos : snapshot.entities().keySet()) {
            if (pos.getX() < volume.area.minX() || pos.getZ() < volume.area.minZ()
                || pos.getX() >= volume.area.minX() + volume.area.width()
                || pos.getZ() >= volume.area.minZ() + volume.area.width()) continue;
            var entity = view.entity(pos, snapshot);
            if (entity != null && !(entity instanceof TileEntity)) out.add(entity);
        }
        return out;
    }

    void measure(MemoryUsage usage) {
        volume.chunks.values().forEach(usage::snapshot);
        if (prepared.state() == Future.State.SUCCESS) usage.mesh += volume.payloadBytes();
        result.values().forEach(usage::tile);
        if (builder != null) builder.measure(usage);
        for (var read : reads) {
            if (read.disk.state() == Future.State.SUCCESS && read.disk.resultNow() != null)
                read.disk.resultNow().forEach(usage::raw);
            if (read.data.state() == Future.State.SUCCESS) usage.longs(read.data.resultNow().detailed);
        }
    }

    Picture picture() {
        prepared.join();
        volume.forgetCandidates();
        return new Picture(level, volume, result);
    }

    @Override public void close() {
        if (builder != null) builder.close();
        if (!prepared.isDone()) volume.cancelPreparation();
        prepared.cancel(false);
        for (var read : reads) read.cancel();
    }
}
