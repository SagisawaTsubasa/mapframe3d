package dev.mapframe3d.client;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import net.minecraft.client.Minecraft;

/** One-shot runtime snapshot for `/mf3d_export`: recent frames, frame-time stats and
 *  the current scene, written as one small JSON file under `mapframe3d/`. */
final class ExportData {
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final int RECENT = 120;

    static final class Scene {
        final SnapshotVersion snapshotVersion = SnapshotVersion.CURRENT;
        MemoryUsage.Report memory = new MemoryUsage().report();
        PointerWindow.Report pointer;
        String atlasLayout;
        int confirmedChunks;
        final java.util.Map<Integer,Integer> previewChunks = new java.util.TreeMap<>();
        record Lod(String board, double distance, int target, int assembling, int building,
                   java.util.Map<Integer,Integer> displayed, long lastPanMs, long lastRemovalMs,
                   long lastPanChunksMs, long lastPanMeshesMs) {}
        final java.util.List<Lod> boardLod = new java.util.ArrayList<>();
        record Atlas(String board, int compactEdge, java.util.Map<Integer,String> liveLayers) {}
        final java.util.List<Atlas> boardAtlas = new java.util.ArrayList<>();
        record PanTile(String board, int x, int y, int z, String state, dev.mapframe3d.Area visible,
                       dev.mapframe3d.Area requested, int received, int expected) {}
        final java.util.List<PanTile> pendingPan = new java.util.ArrayList<>();
        record Missing(String dimension, int x, int z) {}
        final java.util.List<Missing> missingChunks = new java.util.ArrayList<>();
        boolean shaderWaterRequested;
        int shaderWaterBoards, shaderWaterQuads;
        int tiles, boards, readyTiles, expectedChunks, receivedChunks, fogChunks;
        int textureEdge, requestedTextureEdge, snapshotCacheHits, snapshotCacheMisses;
        boolean liveAtlas;
        int transparentSortKeys;
        int shaderWaterSides, waterSeamQuads, waterCulledMain;
        int frustumCulledMain;
        long transparentIndexBytes, transparentQuads;
        final java.util.Set<Integer> lodSteps = new java.util.TreeSet<>();
        final java.util.Set<Integer> lodLevels = new java.util.TreeSet<>();
        final java.util.Map<Integer, Integer> tilesPerLevel = new java.util.TreeMap<>();

        void coverage(dev.mapframe3d.Area area, it.unimi.dsi.fastutil.longs.Long2ObjectMap<Snapshot> chunks) {
            int expected = area.chunksX() * area.chunksZ();
            expectedChunks += expected;
            receivedChunks += chunks.size();
            missing(area, chunks);
        }

        void missing(dev.mapframe3d.Area area, it.unimi.dsi.fastutil.longs.Long2ObjectMap<Snapshot> chunks) {
            if (chunks.size() == area.chunksX() * area.chunksZ() || missingChunks.size() >= 64) return;
            for (int x = area.minX() >> 4; x <= (area.minX()+area.width()-1) >> 4; x++)
                for (int z = area.minZ() >> 4; z <= (area.minZ()+area.width()-1) >> 4; z++) {
                    if (!chunks.containsKey(net.minecraft.world.level.ChunkPos.asLong(x,z)))
                        missingChunks.add(new Missing(area.dimension(), x, z));
                    if (missingChunks.size() == 64) return;
                }
        }

        void record(MeshBuild.Picture picture) {
            lodSteps.add(picture.volume().grid.step());
            lodLevels.add(picture.level());
            tilesPerLevel.merge(picture.level(), 1, Integer::sum);
            for (var mesh : picture.meshes().values()) {
                if (mesh.fromDisk) snapshotCacheHits++;
                else snapshotCacheMisses++;
            }
            for (var chunk : picture.volume().chunks.values()) if (chunk == Snapshot.FOG) fogChunks++;
        }
    }

    record FrameTimes(int count, float p50Ms, float p95Ms, float maxMs) {}
    record Report(String time, String world, boolean irisShadowProbe, FrameTimes frameTimes,
                  RenderMetrics.Frame[] recentFrames, Scene current) {}

    static String json(String world, boolean shadows, RenderMetrics.Frame[] frames, Scene scene) {
        var recent = Arrays.copyOfRange(frames, Math.max(0, frames.length - RECENT), frames.length);
        var intervals = Arrays.stream(frames).map(RenderMetrics.Frame::intervalMs).sorted().toList();
        int n = intervals.size();
        var times = new FrameTimes(n, n > 0 ? intervals.get(n / 2) : 0,
            n > 0 ? intervals.get((int) Math.ceil(n * 0.95) - 1) : 0, n > 0 ? intervals.getLast() : 0);
        var report = new Report(DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(LocalDateTime.now()),
            world, shadows, times, recent, scene);
        return new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(report);
    }

    static Path export(Minecraft mc) throws Exception {
        String world = mc.level == null ? "" : mc.level.dimension().location().toString();
        String json = json(world, RenderMetrics.shadowAvailable(), RenderMetrics.recentFrames(),
            TerrainRenderer.sceneSummary());
        File directory = new File(mc.gameDirectory, "mapframe3d");
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IllegalStateException("Cannot create " + directory);
        var path = directory.toPath().resolve("export-" + STAMP.format(LocalDateTime.now()) + ".json");
        Files.writeString(path, json);
        return path;
    }

    private ExportData() {}
}
