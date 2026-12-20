package dev.mapframe3d.client;

import com.mojang.logging.LogUtils;
import dev.mapframe3d.*;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

/** Optional tail of the 9+1 probe, only for copied configs in an isolated world. */
public final class ControlsProbe {
    private final Path client, server;
    private final String oldClient, oldServer;
    private final TerrainPreview.Mode preview = MapFrame3D.PREVIEW.get();
    private final TerrainPreview.Mode alternate = preview == TerrainPreview.Mode.LOD3
        ? TerrainPreview.Mode.LOD4 : TerrainPreview.Mode.LOD3;
    private int ticks, stage, cancellationTicks;
    private final AimProbe aim = new AimProbe();
    private volatile boolean photographed;
    private int moved, floor;
    private boolean edited;
    private PanProbe pan;
    private long removed;

    public ControlsProbe(Minecraft mc, BlockPos far) {
        var root = mc.gameDirectory.toPath().toAbsolutePath().normalize();
        if (!root.endsWith(Path.of("isolated","v3-client-boards"))) throw new AssertionError("Not isolated");
        var hit = TerrainRenderer.point(Vec3.atCenterOf(far).add(0,3,0),new Vec3(0,-1,0),4);
        if (hit == null || hit.x() != 4096 || hit.y() != -42 || hit.z() != 4096)
            throw new AssertionError("Wrong source coordinate " + hit);
        LogUtils.getLogger().info("MF3D_POINTER {}",hit);
        client = root.resolve("config/mapframe3d-client.toml");
        server = root.resolve("config/mapframe3d-server.toml");
        try {
            oldClient = Files.readString(client);
            oldServer = Files.readString(server);
            for (var required : java.util.List.of("textureEdge = 8","pointerMultiplier = 1.0","baseSample = 1",
                    "distance2 = 10","level1 = 2","level2 = 3","showFog = true","shaderWater = false",
                    "cleanColdSnapshots = true"))
                if (!oldClient.contains(required)) throw new AssertionError("Expected " + required);
            if (!oldServer.contains("scrollStep = 4") || !oldServer.contains("previewLevel = \"" + preview + "\""))
                throw new AssertionError("Unexpected server config");
            net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener(
                (net.neoforged.neoforge.event.GameShuttingDownEvent event) -> { if (edited) config(true); });
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    private void config(boolean restore) {
        try {
            if (!restore) edited = true;
            Files.writeString(client,restore ? oldClient : oldClient.replace("textureEdge = 8","textureEdge = 4")
                .replace("pointerMultiplier = 1.0","pointerMultiplier = 1.5")
                .replace("baseSample = 1","baseSample = 2").replace("distance2 = 10","distance2 = 4")
                .replace("level1 = 2","level1 = 3").replace("level2 = 3","level2 = 4")
                .replace("showFog = true","showFog = false").replace("shaderWater = false","shaderWater = true")
                .replace("cleanColdSnapshots = true","cleanColdSnapshots = false"));
            Files.writeString(server,restore ? oldServer : oldServer.replace("scrollStep = 4","scrollStep = 7")
                .replace("previewLevel = \"" + preview + "\"", "previewLevel = \"" + alternate + "\""));
            if (restore) edited = false;
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    public static boolean empty(String phase) {
        var scene = TerrainRenderer.sceneSummary();
        var m = scene.memory;
        if (scene.boards != 0 || m.cpuMeshBytes() != 0 || m.gpuGeometryBytes() != 0
                || m.gpuTextureBytes() != 0 || m.cpuSnapshotBytes() != 0 || m.cpuPageBytes() != 0) return false;
        LogUtils.getLogger().info("MF3D_MEMORY {}={}", phase, m);
        return true;
    }

    public boolean tick(Minecraft mc, BlockPos near, BlockPos far) {
        // The two extra reversals run under a separate watchdog. Keep the
        // original 1400 ticks for aim, the round trip and hot reload.
        if (pan != null && pan.testingCancellation()) cancellationTicks++;
        if (++ticks - cancellationTicks > 1400 || cancellationTicks > 1000) {
            config(true);
            throw new AssertionError("Controls timeout at " + stage);
        }
        mc.options.hideGui = false;
        if (stage == 9) {
            var scene = TerrainRenderer.sceneSummary();
            if (scene.boardLod.stream().anyMatch(b -> b.displayed().isEmpty()))
                throw new AssertionError("Removal blanked a board");
            if (scene.tiles != 9 || scene.boardLod.stream().noneMatch(b -> b.displayed().getOrDefault(2,0) == 8))
                return false;
            if (mc.level.getBlockEntity(near.offset(2,0,2)) != null)
                throw new AssertionError("Removed corner still present");
            var updated = scene.boardLod.stream().filter(b -> b.displayed().getOrDefault(2,0) == 8)
                .findFirst().orElseThrow();
            if (updated.lastRemovalMs() < 0 || updated.lastPanMs() < 0)
                throw new AssertionError("Missing board timings " + updated);
            LogUtils.getLogger().info("MF3D_TIMING {}", updated);
            LogUtils.getLogger().info("MF3D_REMOVE_VISIBLE survivors=8 ms={}",(System.nanoTime()-removed)/1_000_000);
            PanProbe.center(near);
            stage = 7;
            return false;
        }
        if (ticks < 40 || !aim.done(mc,near) || ticks % 10 != 0) return false;
        if (pan == null) pan = new PanProbe(near,far);
        if (!pan.done(mc)) return false;
        if (stage == 0) {
            PanProbe.wheel(near,-1,true,false);
            var server = mc.getSingleplayerServer();
            server.execute(() -> server.getPlayerList().getPlayers().getFirst().setItemInHand(
                net.minecraft.world.InteractionHand.OFF_HAND, new net.minecraft.world.item.ItemStack(MapFrame3D.POINTER.get())));
            config(false);
            stage = 2;
        } else {
            var scene = TerrainRenderer.sceneSummary();
            var tile = (TileEntity)mc.level.getBlockEntity(near);
            if (stage == 7) {
                if (tile.area().x() != -128 || tile.area().z() != -128) return false;
                LogUtils.getLogger().info("MF3D_CENTER near={} middle={}",tile.area(),
                    ((TileEntity)mc.level.getBlockEntity(near.offset(1,0,1))).area());
                LogUtils.getLogger().info("MF3D_CONTROLS_COMPLETE preview={}",preview);
                return true;
            }
            if (stage == 3 || stage == 5) {
                int step = stage == 3 ? 7 : 4;
                if (tile.floor() != floor + step) return false;
                LogUtils.getLogger().info("MF3D_SCROLL {} -> {} step={}",floor,tile.floor(),step);
                PanProbe.wheel(near,1,false,true);
                stage++;
                return false;
            }
            if (stage == 4 || stage == 6) {
                if (tile.floor() != floor) return false;
                if (stage == 4) { config(true); stage = 8; }
                else {
                    if (scene.readyTiles != 10 || scene.tilesPerLevel.getOrDefault(0,0) != 9) return false;
                    removed = System.nanoTime();
                    var server = mc.getSingleplayerServer();
                    server.execute(() -> server.overworld().destroyBlock(near.offset(2,0,2),false));
                    stage = 9;
                }
                return false;
            }
            if (scene.readyTiles != 10 || tile.area().z() != 4096) return false;
            if (stage == 2) {
                var expectedSteps = moved == 0 ? java.util.Set.of(6,8) : java.util.Set.of(1,8);
                if (!scene.lodSteps.containsAll(expectedSteps) || scene.textureEdge != 4
                    || !scene.shaderWaterRequested || MapFrame3D.FOG.get() || MapFrame3D.CLEAN.get()
                    || MapFrame3D.POINTER_MULTIPLIER.get() != 1.5 || MapFrame3D.STEP.get() != 7
                    || MapFrame3D.PREVIEW.get() != alternate) return false;
                if (Boolean.getBoolean("mapframe3d.waterProbe")) {
                    if (scene.shaderWaterBoards == 0 || scene.shaderWaterQuads == 0) return false;
                    if (moved == 0) {
                        LogUtils.getLogger().info("MF3D_WATER far steps={} edge={}",scene.lodSteps,scene.textureEdge);
                        var server = mc.getSingleplayerServer();
                        server.execute(() -> server.getPlayerList().getPlayers().getFirst().connection.teleport(
                            near.getX()+1,near.getY(),near.getZ()-.35,0,58));
                        moved = ticks;
                        return false;
                    }
                    if (ticks - moved < 60 || scene.tilesPerLevel.getOrDefault(0,0) != 9) return false;
                    if (!photographed) {
                        if (moved > 0) {
                            LogUtils.getLogger().info("MF3D_WATER quads={} sides={} joined={} keys={}/{}",
                                scene.shaderWaterQuads,scene.shaderWaterSides,scene.waterSeamQuads,
                                scene.transparentSortKeys,scene.transparentQuads);
                            LogUtils.getLogger().info("MF3D_WATER culledMain={} frustum={}", scene.waterCulledMain,
                                scene.frustumCulledMain);
                            if (scene.waterCulledMain <= 0 || scene.waterCulledMain > scene.shaderWaterQuads)
                                throw new AssertionError("Expected visible pass to omit water back faces");
                            if (scene.shaderWaterSides <= 0 || scene.waterSeamQuads <= 0
                                || scene.transparentSortKeys >= scene.transparentQuads)
                                throw new AssertionError("Expected joined water with vertical faces and duplicate centers");
                            net.minecraft.client.Screenshot.grab(mc.gameDirectory,"water.png",mc.getMainRenderTarget(),
                                msg -> photographed = true);
                            moved = -1;
                        }
                        return false;
                    }
                }
                LogUtils.getLogger().info("MF3D_HOT_CONFIG steps={} edge={} scroll={} preview={}",
                    scene.lodSteps,scene.textureEdge,MapFrame3D.STEP.get(),MapFrame3D.PREVIEW.get());
                mc.player.connection.sendCommand("mf3d_export");
                checkZoom(mc,1.5);
                floor = tile.floor();
                PanProbe.wheel(near,-1,false,true);
                stage = 3;
            } else if (scene.textureEdge == 8 && scene.lodSteps.containsAll(java.util.Set.of(1,3))
                && !scene.shaderWaterRequested && MapFrame3D.FOG.get() && MapFrame3D.CLEAN.get()
                && MapFrame3D.POINTER_MULTIPLIER.get() == 1.0 && MapFrame3D.STEP.get() == 4
                && MapFrame3D.PREVIEW.get() == preview) {
                checkZoom(mc,1.0);
                floor = tile.floor();
                PanProbe.wheel(near,-1,false,true);
                stage = 5;
            }
        }
        return false;
    }

    private static void checkZoom(Minecraft mc, double factor) {
        var hit = ClientEvents.aim(mc);
        double expected = Math.clamp((hit == null ? 1 : hit.distance()) * 4, 4, 10) * factor;
        if (Math.abs(ClientEvents.windowZoom() - expected) > .01)
            throw new AssertionError("Hot zoom " + ClientEvents.windowZoom() + " expected " + expected);
        LogUtils.getLogger().info("MF3D_ZOOM factor={} zoom={}",factor,expected);
    }
}
