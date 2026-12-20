package dev.mapframe3d.client;

import com.mojang.logging.LogUtils;
import dev.mapframe3d.MapFrame3D;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.neoforge.client.event.ViewportEvent;
import net.neoforged.neoforge.common.NeoForge;

/** In the disposable 9+1 world, reverse a switch during assembly, jump just
 * inside the L0 boundary, then aim at real terrain and toggle the bound key. */
final class AimProbe {
    private int stage, ticks;
    private final LensProbe lens = new LensProbe();
    private double fov;
    private boolean jumped;
    private int cleanFrame;
    private boolean checkedDigital;
    private volatile boolean saved;

    AimProbe() {
        NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST, (ViewportEvent.ComputeFov event) -> {
            if (event.usedConfiguredFov()) fov = event.getFOV();
        });
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, (ViewportEvent.ComputeFov event) -> {
            if (event.usedConfiguredFov() && fov != event.getFOV())
                throw new AssertionError("Pointer changed the global FOV");
        });
    }

    private void move(Minecraft mc, BlockPos tile, double distance, boolean pointer) {
        var server = mc.getSingleplayerServer();
        server.execute(() -> {
            var player = server.getPlayerList().getPlayers().getFirst();
            player.setItemInHand(InteractionHand.MAIN_HAND,
                pointer ? new ItemStack(MapFrame3D.POINTER.get()) : ItemStack.EMPTY);
            player.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);
            player.connection.teleport(tile.getX()+.5,tile.getY()+.1,tile.getZ()+.5-distance,0,pointer ? 90 : 18);
        });
        next();
    }

    private void sky(Minecraft mc, InteractionHand hand) {
        var server = mc.getSingleplayerServer();
        server.execute(() -> {
            var player = server.getPlayerList().getPlayers().getFirst();
            player.setItemInHand(InteractionHand.MAIN_HAND,ItemStack.EMPTY);
            player.setItemInHand(hand,new ItemStack(MapFrame3D.POINTER.get()));
            player.connection.teleport(player.getX(),player.getY(),player.getZ(),0,-80);
        });
        next();
    }

    private void next() {
        LogUtils.getLogger().info("MF3D_AIM stage={} ticks={} magnification={} fov={}",
            stage++,ticks,ClientEvents.windowZoom(),fov);
        ticks = 0;
    }

    private void toggle(Minecraft mc) {
        var binding = java.util.Arrays.stream(mc.options.keyMappings)
            .filter(key -> key.getName().equals("key.mapframe3d.assist")).findFirst().orElseThrow();
        KeyMapping.click(binding.getKey());
        next();
    }

    boolean done(Minecraft mc, BlockPos tile) {
        if (stage == 10) return true;
        double zoom = ClientEvents.windowZoom();
        if (++ticks > 360) throw new AssertionError("Aim timeout at " + stage + " zoom=" + zoom);
        mc.options.hideGui = false;
        var scene = TerrainRenderer.sceneSummary();
        if (stage >= 1 && scene.tilesPerLevel.getOrDefault(0,0) != 9)
            throw new AssertionError("Unexpected published LOD during reversal/jump " + scene.tilesPerLevel);
        switch (stage) {
            case 0 -> {
                if (scene.readyTiles == 10 && scene.tilesPerLevel.getOrDefault(0,0) == 9)
                    move(mc,tile,5.7,false);
            }
            case 1 -> {
                if (scene.boardLod.stream().anyMatch(b -> b.target() == 1 && b.assembling() == 9))
                    move(mc,tile,4.7,false);
            }
            case 2 -> {
                if (ticks >= 10 && mc.player.onGround() && scene.readyTiles == 10) {
                    mc.options.keyJump.setDown(true);
                    next();
                }
            }
            case 3 -> {
                mc.options.keyJump.setDown(false);
                if (mc.player.getY() - tile.getY() > 1) jumped = true;
                if (scene.readyTiles != 10 || scene.boardLod.stream().anyMatch(b -> b.assembling() != 0))
                    throw new AssertionError("Jump triggered board refresh");
                if (jumped && mc.player.onGround()) sky(mc,InteractionHand.MAIN_HAND);
            }
            case 4 -> {
                if (ticks > 5 && zoom == 4 && lens.checked("main-miss",true)) sky(mc,InteractionHand.OFF_HAND);
            }
            case 5 -> {
                if (ticks > 5 && zoom == 4 && mc.player.getOffhandItem().is(MapFrame3D.POINTER.get())
                        && lens.checked("off-miss",true)) {
                    if (!MapFrame3D.POINTER_OPTICAL.get()) throw new AssertionError("3D lens off by default");
                    MapFrame3D.POINTER_OPTICAL.set(false);
                    move(mc,tile,0,true);
                }
            }
            case 6 -> {
                if (!checkedDigital) {
                    if (ticks > 10 && zoom > 4 && fov > 0 && lens.checked("main-hit",true)) {
                        checkedDigital = true;
                        MapFrame3D.POINTER_OPTICAL.set(true);
                    }
                    break;
                }
                if (zoom > 4 && cleanFrame == 0 && lens.checked("optical",true))
                    cleanFrame = ticks + 3;
                if (cleanFrame > 0 && ticks >= cleanFrame) {
                    Screenshot.grab(mc.gameDirectory,"pointer.png",mc.getMainRenderTarget(), msg -> saved = true);
                    toggle(mc);
                }
            }
            case 7 -> {
                if (saved && ticks > 5 && zoom == 0 && lens.checked("disabled",false)) {
                    MapFrame3D.POINTER_OPTICAL.set(false);
                    ClientEvents.moveWindow();
                    ClientEvents.moveWindow();
                    toggle(mc);
                }
            }
            case 8 -> {
                if (ticks > 5 && zoom > 4 && lens.checked("enabled",true)) {
                    if (MapFrame3D.POINTER_CORNER.get() != 2 || scene.pointer.lastWindow().top() < 100)
                        throw new AssertionError("Pointer did not move to the lower right");
                    ClientEvents.moveWindow();
                    ClientEvents.moveWindow();
                    move(mc,tile,3,false);
                    MapFrame3D.POINTER_OPTICAL.set(true);
                }
            }
            case 9 -> {
                if (ticks > 10 && zoom == 0 && lens.checked("unequipped",false)) {
                    var report = scene.pointer;
                    if (report.corner() != 0 || report.eligibleFrames() < 40 || report.blittedFrames() != report.eligibleFrames()
                            || report.fallbackFrames() < 10 || report.opticalFrames() < 1 || report.reusedFrames() < 1
                            || report.opticalFrames() + report.reusedFrames() < 10 || report.lastWindow() == null)
                        throw new AssertionError("Missing pointer evidence " + report);
                    LogUtils.getLogger().info("MF3D_POINTER_REPORT {}", report);
                    next();
                    LogUtils.getLogger().info("MF3D_AIM_COMPLETE reverse, jump, pointer on/off/on and unequip");
                }
            }
        }
        return false;
    }
}
