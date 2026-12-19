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
import net.neoforged.neoforge.network.PacketDistributor;

/** Optional tail of the 9+1 probe, only for copied configs in an isolated world. */
public final class ControlsProbe {
    private final Path client, server;
    private final String oldClient, oldServer;
    private final TerrainPreview.Mode preview = MapFrame3D.PREVIEW.get();
    private final TerrainPreview.Mode alternate = preview == TerrainPreview.Mode.LOD3
        ? TerrainPreview.Mode.LOD4 : TerrainPreview.Mode.LOD3;
    private int ticks, stage;
    private final AimProbe aim = new AimProbe();
    private volatile boolean photographed;
    private int moved;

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
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    private void config(boolean restore) {
        try {
            Files.writeString(client,restore ? oldClient : oldClient.replace("textureEdge = 8","textureEdge = 4")
                .replace("pointerMultiplier = 1.0","pointerMultiplier = 1.5")
                .replace("baseSample = 1","baseSample = 2").replace("distance2 = 10","distance2 = 4")
                .replace("level1 = 2","level1 = 3").replace("level2 = 3","level2 = 4")
                .replace("showFog = true","showFog = false").replace("shaderWater = false","shaderWater = true")
                .replace("cleanColdSnapshots = true","cleanColdSnapshots = false"));
            Files.writeString(server,restore ? oldServer : oldServer.replace("scrollStep = 4","scrollStep = 7")
                .replace("previewLevel = \"" + preview + "\"", "previewLevel = \"" + alternate + "\""));
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    public boolean tick(Minecraft mc, BlockPos near, BlockPos far) {
        if (++ticks > 1400) {
            config(true);
            throw new AssertionError("Controls timeout at " + stage);
        }
        if (ticks < 40 || !aim.done(mc,near) || ticks % 10 != 0) return false;
        if (stage == 0) {
            PacketDistributor.sendToServer(new Pan(near,Pan.Arrow.UP));
            stage++;
        } else if (stage == 1) {
            for (int x = 0; x < 3; x++) for (int z = 0; z < 3; z++) {
                var area = ((TileEntity)mc.level.getBlockEntity(near.offset(x,0,z))).area();
                if (area.x() != 4096+x*128 || area.z() != 4096+(z-1)*128) return false;
            }
            if (((TileEntity)mc.level.getBlockEntity(far)).area().z() != 4096)
                throw new AssertionError("Independent board moved");
            if (((TileEntity)mc.level.getBlockEntity(near.south())).area().z() != 4096)
                throw new AssertionError("Original landmark did not move forward");
            LogUtils.getLogger().info("MF3D_PAN nine members, landmarks south by 128, source north by 128");
            PacketDistributor.sendToServer(new Pan(near,Pan.Arrow.DOWN));
            config(false);
            stage++;
        } else {
            var scene = TerrainRenderer.sceneSummary();
            if (scene.readyTiles != 10 || ((TileEntity)mc.level.getBlockEntity(near)).area().z() != 4096)
                return false;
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
                config(true);
                stage++;
            } else if (scene.textureEdge == 8 && scene.lodSteps.containsAll(java.util.Set.of(1,3))
                && !scene.shaderWaterRequested && MapFrame3D.FOG.get() && MapFrame3D.CLEAN.get()
                && MapFrame3D.POINTER_MULTIPLIER.get() == 1.0 && MapFrame3D.STEP.get() == 4
                && MapFrame3D.PREVIEW.get() == preview) {
                LogUtils.getLogger().info("MF3D_CONTROLS_COMPLETE preview={}",preview);
                return true;
            }
        }
        return false;
    }
}
