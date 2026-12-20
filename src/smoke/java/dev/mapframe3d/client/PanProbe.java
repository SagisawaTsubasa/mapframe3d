package dev.mapframe3d.client;

import com.mojang.logging.LogUtils;
import dev.mapframe3d.Pan;
import dev.mapframe3d.TileEntity;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.network.PacketDistributor;

/** Count real submissions, including a frame in which no layer was submitted.
 * Delay the ninth tile after the other eight finish, then reverse once in flight. */
final class PanProbe implements TerrainRenderer.Observer {
    private final BlockPos near, far;
    private int stage, frames, delayed, shadowFrames, draws, shadowDraws, visibleZ, previousZ;
    private long generation, sent;
    private boolean waiting, active = true;
    private int partialRows, pageHeight;

    PanProbe(BlockPos near, BlockPos far) {
        this.near = near;
        this.far = far;
        TerrainRenderer.observer = this;
        NeoForge.EVENT_BUS.addListener((RenderFrameEvent.Pre event) -> {
            generation = -1;
            draws = shadowDraws = 0;
            waiting = false;
        });
        NeoForge.EVENT_BUS.addListener((RenderFrameEvent.Post event) -> {
            if (!active) return;
            if (draws == 0) throw new AssertionError("No main pass on pan frame " + frames);
            if (shadowDraws > 0) shadowFrames++;
            if (Boolean.getBoolean("mapframe3d.waterProbe") && shadowDraws == 0)
                throw new AssertionError("No shadow submission on pan frame " + frames);
            if (visibleZ != previousZ) {
                if (stage != 1 && stage != 2 || visibleZ != (stage == 1 ? 3968 : 4096))
                    throw new AssertionError("Stale pan publication " + visibleZ);
                previousZ = visibleZ;
                LogUtils.getLogger().info("MF3D_PAN_VISIBLE stage={} ms={} delayedFrames={}",
                    stage, (System.nanoTime() - sent) / 1_000_000, delayed);
            }
            frames++;
            if (waiting) delayed++;
        });
        previousZ = 4096;
    }

    @Override public void beforePage(UploadBudget budget, int pitch) {
        // Simulate contention with another upload. Even a tiny sprite-only
        // sheet must survive cancellation after an actual partial GL transfer.
        if (stage == 5) budget.take(UploadBudget.LIMIT - pitch, 1);
    }

    @Override public boolean pausePage(int rows, int height) {
        if (stage != 5 && (stage != 6 || partialRows == 0)) return false;
        partialRows = rows;
        pageHeight = height;
        return true;
    }

    @Override public boolean defer(BlockPos position, long ready) {
        if (!near.offset(2,0,2).equals(position) || stage >= 4 || stage != 3 && delayed >= 3) return false;
        if (ready == 8) {
            if (delayed == 0 && !waiting) LogUtils.getLogger().info("MF3D_PAN_EIGHT stage={} ms={}",
                stage,(System.nanoTime()-sent)/1_000_000);
            waiting = true;
        }
        return true;
    }

    @Override public void submitted(BlockPos anchor, long serial, boolean shadow, Map<BlockPos,MeshBuild.Picture> images) {
        if (anchor.equals(far)) return;
        if (images.size() != 9 || generation >= 0 && generation != serial)
            throw new AssertionError("Partial or mixed board " + anchor + " generation=" + serial);
        generation = serial;
        if (shadow) shadowDraws++;
        else draws++;
        var first = images.get(near);
        if (first == null) throw new AssertionError("Missing near anchor");
        visibleZ = first.volume().area.z();
        for (int x=0;x<3;x++) for (int z=0;z<3;z++) {
            var image = images.get(near.offset(x,0,z));
            if (image == null || image.level() > 2 || image.meshes().size() != 64
                    || image.volume().area.x() != 4096 + x*128 || image.volume().area.z() != visibleZ + z*128)
                throw new AssertionError("Wrong published source at " + x + "," + z);
        }
    }

    @Override public void preview(BlockPos position) {
        if (!position.equals(far)) throw new AssertionError("Preview over pan");
    }

    private void send(Pan.Arrow arrow) {
        sent = System.nanoTime();
        delayed = 0;
        stage++;
        if (stage == 1) {
            wheel(near, 1, false, false);
            wheel(near, 1, true, false);
            wheel(near, 1, false, true);
        } else PacketDistributor.sendToServer(new Pan(near,arrow));
    }

    static void wheel(BlockPos pos, int delta, boolean alt, boolean control) {
        withTarget(pos, () -> {
            var event = new net.neoforged.neoforge.client.event.InputEvent.MouseScrollingEvent(
                0, delta, false, false, false, 0, 0);
            ClientEvents.scroll(event,alt,control);
            if (event.isCanceled() != (alt != control)) throw new AssertionError("Hotbar routing");
        });
    }

    static void center(BlockPos pos) {
        // The height control is selected after the scroll checks.
        wheel(pos,-1,true,false);
        withTarget(pos, () -> {
            var event = new net.neoforged.neoforge.client.event.InputEvent.InteractionKeyMappingTriggered(
                1, Minecraft.getInstance().options.keyUse, net.minecraft.world.InteractionHand.MAIN_HAND);
            NeoForge.EVENT_BUS.post(event);
            if (!event.isCanceled() || event.shouldSwingHand()) throw new AssertionError("Center did not consume use");
        });
    }

    private static void withTarget(BlockPos pos, Runnable action) {
        var mc = Minecraft.getInstance();
        var previous = mc.hitResult;
        try {
            mc.hitResult = new net.minecraft.world.phys.BlockHitResult(
                Vec3.atCenterOf(pos), net.minecraft.core.Direction.UP, pos, false);
            action.run();
        } finally {
            mc.hitResult = previous;
        }
    }

    boolean testingCancellation() { return active && stage >= 3; }

    boolean done(Minecraft mc) {
        if (!active) return true;
        if (frames == 0) return false;
        if (stage == 0) {
            var before = TerrainRenderer.sceneSummary().memory;
            if (!before.equals(TerrainRenderer.sceneSummary().memory) || before.gpuGeometryBytes() <= 0
                    || before.gpuTextureBytes() <= 0 || before.cpuMeshBytes() <= 0 || before.cpuSnapshotBytes() <= 0)
                throw new AssertionError("Invalid stable census " + before);
            LogUtils.getLogger().info("MF3D_MEMORY stable={}", before);
            send(Pan.Arrow.UP);
            return false;
        }
        int target = stage % 2 == 1 ? 3968 : 4096;
        for (int x=0;x<3;x++) for (int z=0;z<3;z++) {
            var area = ((TileEntity)mc.level.getBlockEntity(near.offset(x,0,z))).area();
            if (area.x() != 4096+x*128 || area.z() != target+z*128) return false;
        }
        if (((TileEntity)mc.level.getBlockEntity(far)).area().z() != 4096)
            throw new AssertionError("Independent board moved");
        var scene = TerrainRenderer.sceneSummary();
        if (stage == 3) {
            if (delayed < 3) return false;
            var progress = TerrainRenderer.panProgress(near);
            if (progress == null || progress.tiles() != 9 || progress.meshes() != 8
                    || progress.chunks() != 576 || TerrainRenderer.panProgress(far) != null)
                throw new AssertionError("Incorrect pending pan progress " + progress);
            if (scene.pendingPan.size() != 9 || scene.pendingPan.stream().anyMatch(tile ->
                    tile.visible().z() != tile.requested().z() + 128 || tile.expected() != 64)
                    || scene.receivedChunks != 640 || scene.expectedChunks != 640)
                throw new AssertionError("Visible and requested sources not separated " + scene.pendingPan);
            mc.player.connection.sendCommand("mf3d_export");
            LogUtils.getLogger().info("MF3D_PAN_CANCEL waiting={} memory={}",delayed,scene.memory);
            send(Pan.Arrow.DOWN);
            return false;
        }
        if (stage == 5) {
            if (partialRows == 0) return false;
            if (partialRows >= pageHeight || scene.memory.cpuPageBytes() <= 0)
                throw new AssertionError("Missing partially uploaded page");
            mc.player.connection.sendCommand("mf3d_export");
            LogUtils.getLogger().info("MF3D_PAN_PARTIAL rows={}/{} memory={}",partialRows,pageHeight,scene.memory);
            send(Pan.Arrow.DOWN);
            return false;
        }
        if (stage == 6) partialRows = 0;
        if (visibleZ != target || scene.readyTiles != 10) return false;
        var timing = scene.boardLod.stream().filter(b -> b.lastPanMs() >= 0).findFirst().orElseThrow();
        if (timing.lastPanChunksMs() < 0 || timing.lastPanMeshesMs() < timing.lastPanChunksMs()
                || timing.lastPanMs() < timing.lastPanMeshesMs() || TerrainRenderer.panProgress(near) != null)
            throw new AssertionError("Pan progress or publication timings " + timing);
        LogUtils.getLogger().info("MF3D_PAN_TIMING stage={} {}",stage,timing);
        if (stage < 4 && delayed < 3) throw new AssertionError("Ninth tile did not wait");
        var pos = target == 3968 ? near.south() : near;
        var hit = TerrainRenderer.point(Vec3.atCenterOf(pos).add(0,3,0),new Vec3(0,-1,0),4);
        if (hit == null || hit.x()!=4096 || hit.y()!=-42 || hit.z()!=4096)
            throw new AssertionError("Pan hit failed " + hit);
        LogUtils.getLogger().info("MF3D_PAN stage={} z={} delayed={} ready={} hit={} memory={}",
            stage,target,delayed,scene.readyTiles,hit,scene.memory);
        if (stage == 1) send(Pan.Arrow.DOWN);
        else if (stage == 2 || stage == 4) send(Pan.Arrow.UP);
        else {
            active = false;
            TerrainRenderer.observer = null;
            LogUtils.getLogger().info("MF3D_PAN_COMPLETE frames={} shadowFrames={} coverage=9/9 empty=0 mixed=0",
                frames,shadowFrames);
        }
        return !active;
    }
}
