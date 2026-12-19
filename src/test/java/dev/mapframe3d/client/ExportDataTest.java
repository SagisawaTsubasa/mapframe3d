package dev.mapframe3d.client;

import com.google.gson.JsonParser;
import dev.mapframe3d.Area;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ExportDataTest {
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
