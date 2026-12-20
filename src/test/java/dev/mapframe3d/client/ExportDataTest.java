package dev.mapframe3d.client;

import com.google.gson.JsonParser;
import dev.mapframe3d.Area;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ExportDataTest {
    @Test void pointerAndPublicationHistorySurviveOpeningChatForExport() {
        var scene = new ExportData.Scene();
        scene.pointer = new PointerWindow.Report(true,2,12,10,4,2.5,PointerWindow.layout(855,481,2.5,2),7,325,2,false);
        scene.boardLod.add(new ExportData.Scene.Lod("board",1.2,0,0,0,java.util.Map.of(0,8),321,123,84,210));
        var current = JsonParser.parseString(ExportData.json("source",false,new RenderMetrics.Frame[0],scene))
            .getAsJsonObject().getAsJsonObject("current");
        var pointer = current.getAsJsonObject("pointer");
        assertEquals(12,pointer.get("eligibleFrames").getAsLong());
        assertEquals(10,pointer.get("blittedFrames").getAsLong());
        assertEquals(4,pointer.get("fallbackFrames").getAsLong());
        assertEquals(7,pointer.get("opticalFrames").getAsLong());
        assertEquals(325,pointer.get("lastOpticalQuads").getAsInt());
        assertEquals(2,pointer.get("reusedFrames").getAsLong());
        assertFalse(pointer.get("lastReused").getAsBoolean());
        assertEquals(644,pointer.getAsJsonObject("lastWindow").get("left").getAsInt());
        var board = current.getAsJsonArray("boardLod").get(0).getAsJsonObject();
        assertEquals(321,board.get("lastPanMs").getAsLong());
        assertEquals(84,board.get("lastPanChunksMs").getAsLong());
        assertEquals(210,board.get("lastPanMeshesMs").getAsLong());
        assertEquals(123,board.get("lastRemovalMs").getAsLong());
    }

    @Test void memoryIsAByteSnapshotSeparateFromFrameTransfers() {
        var gpu = new MemoryUsage.Geometry(4,52);
        gpu.allocateIndex(12,false);
        gpu.allocateIndex(12,true);
        assertEquals(232L,gpu.bytes());
        gpu.allocateIndex(24,true);
        assertEquals(244L,gpu.bytes());
        assertEquals(84L,MemoryUsage.pageBytes(4,4,2));
        assertEquals(4294967296L,MemoryUsage.pageBytes(32768,32768,0));
        assertEquals(5200000000L,new MemoryUsage.Geometry(100000000,52).bytes());
        var usage = new MemoryUsage();
        usage.gpuGeometry += gpu.bytes();
        usage.gpuTexture += MemoryUsage.pageBytes(4,4,2);
        var scene = new ExportData.Scene();
        scene.memory = usage.report();
        var current = JsonParser.parseString(ExportData.json("source",false,new RenderMetrics.Frame[0],scene))
            .getAsJsonObject().getAsJsonObject("current");
        var memory = current.getAsJsonObject("memory");
        assertEquals(244L,memory.get("gpuGeometryBytes").getAsLong());
        assertEquals(84L,memory.get("gpuTextureBytes").getAsLong());
        assertEquals(0L,memory.get("cpuMeshBytes").getAsLong());
        assertEquals(0L,memory.get("cpuSnapshotBytes").getAsLong());
        assertTrue(memory.get("snapshotEstimated").getAsBoolean());
        gpu.clear();
        gpu.clear();
        assertEquals(0,gpu.bytes());
    }

    @Test void memoryFollowsUniqueStorageAcrossPublishedAndPendingReferences() {
        var usage = new MemoryUsage();
        var snapshot = new Snapshot(1,0,new net.minecraft.world.level.chunk.LevelChunkSection[0],
            new java.util.BitSet(128),java.util.Map.of(),new java.util.BitSet(256));
        usage.snapshot(snapshot);
        assertEquals(48,usage.report().cpuSnapshotBytes());
        usage.snapshot(snapshot);
        assertEquals(48,usage.report().cpuSnapshotBytes());
        var layer = new BoardGeometry.Layer(1,52,new byte[208],new org.joml.Vector3f[1],null,
            null,new int[]{0,1},new byte[1]);
        usage.layer(layer);
        usage.layer(layer);
        assertEquals(229,usage.report().cpuMeshBytes());
        var second = new MemoryUsage();
        second.snapshot(snapshot);
        assertEquals(48,second.report().cpuSnapshotBytes());
        assertEquals(0,new MemoryUsage().report().cpuSnapshotBytes());
    }

    @Test void missingPacketIsDistinctFromFogAndWaterReportsPublishedFaces() {
        var scene = new ExportData.Scene();
        var chunks = new Long2ObjectOpenHashMap<Snapshot>();
        var area = new Area("d", -64, 64, 0, 0, 16);
        for (int x = -8; x < 0; x++) for (int z = 0; z < 8; z++)
            if (x != -3 || z != 2) chunks.put(net.minecraft.world.level.ChunkPos.asLong(x,z), Snapshot.FOG);
        scene.coverage(area, chunks);
        assertEquals(64, scene.expectedChunks);
        assertEquals(63, scene.receivedChunks);
        assertEquals(List.of(new ExportData.Scene.Missing("d",-3,2)), scene.missingChunks);
        scene.shaderWaterRequested = true;
        scene.shaderWaterQuads = 52;
        var json = JsonParser.parseString(ExportData.json("d",true,new RenderMetrics.Frame[0],scene))
            .getAsJsonObject().getAsJsonObject("current");
        assertTrue(json.get("shaderWaterRequested").getAsBoolean());
        assertEquals(52, json.get("shaderWaterQuads").getAsInt());
    }

    @Test void culledBandsAreExcludedFromSubmittedQuadsAndEmptyDraws() {
        RenderMetrics.reset();
        try {
            var recorder = new RenderMetrics.Recorder();
            var slot = new Object();
            RenderMetrics.finishFrame(1);
            recorder.compiled(this, slot, null, 400, 0);
            recorder.submitted(slot, 63);
            RenderMetrics.finishFrame(2);
            recorder.submitted(slot, 0);
            RenderMetrics.finishFrame(3);
            var frames = RenderMetrics.recentFrames();
            assertEquals(63, frames[0].quadsMain());
            assertEquals(37, frames[0].culledMain());
            assertEquals(1, frames[0].drawsMain());
            assertEquals(0, frames[1].quadsMain());
            assertEquals(100, frames[1].culledMain());
            assertEquals(0, frames[1].drawsMain());
            assertEquals(0, frames[1].culledShadow());
        } finally { RenderMetrics.reset(); }
    }

    @Test void stationaryDrawsKeepTheirDataSizeButDoNotUploadAgain() {
        RenderMetrics.reset();
        try {
            var recorder = new RenderMetrics.Recorder();
            var slot = new Object();
            RenderMetrics.finishFrame(1);
            RenderMetrics.snapshotRead(true);
            RenderMetrics.snapshotRead(false);
            RenderMetrics.uploadedBytes(416, 1024);
            recorder.compiled(this, slot, null, 8, 24);
            recorder.drawn(slot);
            RenderMetrics.finishFrame(1_000_001);
            recorder.drawn(slot);
            RenderMetrics.finishFrame(2_000_001);
            recorder.resorted(slot, 2, 24, 17);
            RenderMetrics.finishFrame(3_000_001);
            var frames = RenderMetrics.recentFrames();
            assertEquals(24, frames[0].transparentIndexBytes());
            assertEquals(1, frames[0].snapshotCacheHits());
            assertEquals(1, frames[0].snapshotCacheMisses());
            assertEquals(416, frames[0].vertexUploadBytes());
            assertEquals(1024, frames[0].pageUploadBytes());
            assertEquals(0, frames[1].transparentIndexBytes());
            assertEquals(24, frames[1].transparentDrawIndexBytes());
            assertEquals(0, frames[1].snapshotCacheHits());
            assertEquals(24, frames[2].transparentIndexBytes());
        } finally { RenderMetrics.reset(); }
        assertEquals(0, RenderMetrics.recentFrames().length);
    }

    @Test void exportUsesPublishedLodAndActualTextureAndKeepsOnlyRecentFrames() {
        var scene = new ExportData.Scene();
        scene.textureEdge = 16;
        scene.requestedTextureEdge = 8;
        var volume = new TileVolume(new Area("d",0,0,0,0,16), 1, new Long2ObjectOpenHashMap<>());
        volume.chunks.put(1L, Snapshot.FOG);
        var meshes = new Long2ObjectOpenHashMap<TerrainMesh>();
        meshes.put(1L, TerrainMesh.restore(List.of(), List.of()));
        scene.record(new MeshBuild.Picture(1,volume,meshes));
        var frames = new RenderMetrics.Frame[600];
        for (int i = 0; i < frames.length; i++)
            frames[i] = new RenderMetrics.Frame(i, 1, 1, 1, 1, 0, 24, 0, 0, 0, 0, 0, 0, 0, 0);
        var json = JsonParser.parseString(ExportData.json("d",true,frames,scene)).getAsJsonObject();
        assertEquals(600, json.getAsJsonObject("frameTimes").get("count").getAsInt());
        assertEquals(120, json.getAsJsonArray("recentFrames").size());
        var current = json.getAsJsonObject("current");
        assertEquals(16, current.get("textureEdge").getAsInt());
        assertEquals(1, current.get("snapshotCacheHits").getAsInt());
        assertEquals(0, current.get("snapshotCacheMisses").getAsInt());
        assertEquals(1, current.get("fogChunks").getAsInt());
        assertEquals(1, current.getAsJsonArray("lodLevels").get(0).getAsInt());
        assertEquals(1, current.getAsJsonObject("tilesPerLevel").get("1").getAsInt());
    }
    @Test void clippingCountersOnlyIncludeTheLastCompletedFrame() {
        RenderMetrics.reset();
        try {
            RenderMetrics.finishFrame(100);
            assertNull(RenderMetrics.lastCompleted());
            RenderMetrics.clippedMain(15,0);
            RenderMetrics.clippedMain(4,600);
            RenderMetrics.finishFrame(200);
            var last = RenderMetrics.lastCompleted();
            assertEquals(19,last.waterCulledMain());
            assertEquals(600,last.frustumCulledMain());
            RenderMetrics.finishFrame(300);
            assertEquals(0,RenderMetrics.lastCompleted().waterCulledMain());
            assertEquals(0,RenderMetrics.lastCompleted().frustumCulledMain());
            assertSame(last, RenderMetrics.recentFrames()[0]);
        } finally {
            RenderMetrics.reset();
        }
    }
}
