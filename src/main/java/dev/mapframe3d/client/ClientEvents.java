package dev.mapframe3d.client;

import com.mojang.brigadier.Command;
import com.mojang.logging.LogUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.ChatFormatting;
import dev.mapframe3d.MapFrame3D;
import org.lwjgl.glfw.GLFW;
import net.minecraft.client.Minecraft;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.*;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.InputEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.minecraft.client.renderer.item.ItemProperties;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.network.PacketDistributor;
import org.slf4j.Logger;

public final class ClientEvents {
    private static final Logger LOG = LogUtils.getLogger();
    private static final KeyMapping ASSIST = new KeyMapping("key.mapframe3d.assist", GLFW.GLFW_KEY_V,
        KeyMapping.CATEGORY_GAMEPLAY);
    private static boolean centerHeld;
    private static BoardControls mode = BoardControls.HEIGHT;
    private static BoardControls.Pulse pulse;
    private static boolean assist = true;
    private static MapPointer.Hit selection;
    private static boolean traced;
    private static double windowZoom, capturedZoom;
    private static final PointerWindow.Capture lens = new PointerWindow.Capture();
    private static long eligibleFrames, blittedFrames, fallbackFrames;
    private static double lastZoom;
    private static PointerWindow lastWindow;
    private static OpticalLens.View lensView;
    private static long opticalFrames, reusedFrames;
    private static boolean lastReused;
    private static int lastOpticalQuads;

    static PointerWindow.Report pointerReport() {
        return new PointerWindow.Report(assist, MapFrame3D.POINTER_CORNER.get(), eligibleFrames,
            blittedFrames, fallbackFrames, lastZoom, lastWindow, opticalFrames, lastOpticalQuads, reusedFrames, lastReused);
    }

    static void clearWindow() {
        pulse = null;
        eligibleFrames = blittedFrames = fallbackFrames = 0;
        lastWindow = null;
        lastZoom = 0;
        lensView = null;
        opticalFrames = reusedFrames = lastOpticalQuads = 0;
        lastReused = false;
        traced = false;
        selection = null;
        windowZoom = capturedZoom = 0;
        lens.close();
    }

    static long lensBytes() { return lens.bytes(); }

    static double windowZoom() { return windowZoom; }

    private ClientEvents() {}

    public static void register(IEventBus bus) {
        new TerrainRenderer(bus);
        bus.addListener((RegisterKeyMappingsEvent e) -> {
            e.register(ASSIST);
        });
        bus.addListener((FMLClientSetupEvent e) -> e.enqueueWork(() ->
            ItemProperties.register(MapFrame3D.POINTER.get(),
                ResourceLocation.fromNamespaceAndPath(MapFrame3D.ID, "aiming"),
                (stack, world, entity, seed) -> entity != null && entity == Minecraft.getInstance().player
                    && frameHit(Minecraft.getInstance()) != null ? 1f : 0f)));
        NeoForge.EVENT_BUS.addListener(ClientEvents::toggle);
        NeoForge.EVENT_BUS.addListener((RenderFrameEvent.Pre event) -> {
            windowZoom = capturedZoom = 0;
            lensView = null;
            traced = false;
            selection = null;
            var mc = Minecraft.getInstance();
            if (lens.bytes() != 0 && (mc.options.hideGui || !assist || !holdingPointer(mc))) lens.close();
        });
        NeoForge.EVENT_BUS.addListener(ClientEvents::capture);
        NeoForge.EVENT_BUS.addListener(net.neoforged.bus.api.EventPriority.LOW, ClientEvents::window);
        NeoForge.EVENT_BUS.addListener(ClientEvents::toolbar);
        NeoForge.EVENT_BUS.addListener(ClientEvents::outline);
        NeoForge.EVENT_BUS.addListener(ClientEvents::onScroll);
        NeoForge.EVENT_BUS.addListener(ClientEvents::point);
        NeoForge.EVENT_BUS.addListener(ClientEvents::commands);
        RenderMetrics.installRecorder();
    }

    /** `/mf3d_export`: write one runtime snapshot and report the file in chat. */
    private static void commands(RegisterClientCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("mf3d_export").executes(ctx -> {
            Minecraft mc = Minecraft.getInstance();
            try {
                var path = ExportData.export(mc);
                if (mc.player != null)
                    mc.player.displayClientMessage(Component.literal("PinPan 导出完成: " + path), false);
                return Command.SINGLE_SUCCESS;
            } catch (Exception error) {
                LOG.warn("mf3d_export failed", error);
                if (mc.player != null)
                    mc.player.displayClientMessage(Component.literal("PinPan 导出失败: " + error), false);
                return 0;
            }
        }));
    }

    private static BlockPos target(Minecraft mc) {
        if (mc.level == null || mc.screen != null || mc.player == null || mc.player.isSpectator()
                || !(mc.hitResult instanceof BlockHitResult hit) || hit.getType() != HitResult.Type.BLOCK)
            return null;
        return mc.level.getBlockState(hit.getBlockPos()).getBlock() instanceof dev.mapframe3d.TileBlock ? hit.getBlockPos() : null;
    }

    private static boolean holdingPointer(Minecraft mc) {
        return mc.player != null && mc.screen == null && mc.player.isHolding(MapFrame3D.POINTER.get());
    }

    private static void toggle(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (!mc.options.keyUse.isDown()) centerHeld = false;
        while (ASSIST.consumeClick()) {
            if (!holdingPointer(mc)) continue;
            if (Screen.hasShiftDown()) {
                moveWindow();
                continue;
            }
            assist = !assist;
            mc.player.displayClientMessage(Component.translatable(assist
                ? "mapframe3d.assist.on" : "mapframe3d.assist.off"), true);
        }
    }

    static void moveWindow() {
        var corner = MapFrame3D.POINTER_CORNER;
        corner.set((corner.get() + 1) % 4);
        corner.save();
    }

    static MapPointer.Hit aim(Minecraft mc) {
        var camera = mc.gameRenderer.getMainCamera();
        boolean first = mc.options.getCameraType().isFirstPerson() && camera.getEntity() == mc.player;
        Vec3 origin = first ? camera.getPosition() : mc.player.getEyePosition();
        Vec3 direction = first ? new Vec3(camera.getLookVector()) : mc.player.getLookAngle();
        double range = mc.player.blockInteractionRange();
        if (mc.hitResult != null && mc.hitResult.getType() != HitResult.Type.MISS)
            range = Math.min(range, origin.distanceTo(mc.hitResult.getLocation()));
        return TerrainRenderer.point(origin, direction, range);
    }

    // Iris can request the item model before AFTER_PARTICLES. Whichever pass
    // needs the hit first computes it, including when the overlay is disabled.
    private static MapPointer.Hit frameHit(Minecraft mc) {
        if (mc.level == null || !holdingPointer(mc) || mc.player.isScoping()
                || !mc.options.getCameraType().isFirstPerson()
                || mc.gameRenderer.getMainCamera().getEntity() != mc.player) return null;
        if (!traced) {
            selection = aim(mc);
            traced = true;
        }
        return selection;
    }

    private static void sample(Minecraft mc) {
        double zoom = MapPointer.windowZoom(true, true, frameHit(mc), MapFrame3D.POINTER_MULTIPLIER.get());
        if (lens.capture(mc.getMainRenderTarget(), zoom, MapFrame3D.POINTER_CORNER.get(),
                MapFrame3D.POINTER_OPTICAL.get() ? lensView : null)) capturedZoom = zoom;
    }

    private static boolean showWindow(Minecraft mc) {
        return assist && !mc.options.hideGui && mc.level != null && holdingPointer(mc);
    }

    private static void capture(RenderGuiEvent.Pre event) {
        var mc = Minecraft.getInstance();
        if (!showWindow(mc)) return;
        event.getGuiGraphics().flush();
        sample(mc);
    }

    private static void window(RenderFrameEvent.Post event) {
        var mc = Minecraft.getInstance();
        if (!showWindow(mc)) return;
        eligibleFrames++;
        // Cached or replaced HUDs may skip the vanilla GUI callbacks entirely.
        if (capturedZoom == 0) {
            fallbackFrames++;
            sample(mc);
        }
        if (capturedZoom == 0) return;
        var drawn = lens.draw(mc, capturedZoom);
        if (drawn != null) {
            lastWindow = drawn;
            lastOpticalQuads = lens.opticalQuads();
            lastReused = lens.reused();
            if (lastReused) reusedFrames++;
            if (lastOpticalQuads > 0) opticalFrames++;
            blittedFrames++;
            windowZoom = lastZoom = capturedZoom;
        }
        capturedZoom = 0;
    }

    private static void outline(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_PARTICLES
            || RenderMetrics.probeShadow()) return;
        var mc = Minecraft.getInstance();
        var selection = frameHit(mc);
        if (selection == null || !assist || mc.options.hideGui) return;
        Vec3 eye = event.getCamera().getPosition();
        lensView = new OpticalLens.View(selection, eye,
            new org.joml.Matrix4f(event.getProjectionMatrix()).mul(event.getModelViewMatrix()));
        var buffers = mc.renderBuffers().bufferSource();
        var lines = RenderType.lines();
        LevelRenderer.renderLineBox(event.getPoseStack(), buffers.getBuffer(lines),
            selection.bounds().inflate(.0001).move(-eye.x,-eye.y,-eye.z), 1f,.7f,.1f,1f);
        buffers.endBatch(lines);
    }

    private static void point(InputEvent.InteractionKeyMappingTriggered event) {
        Minecraft mc = Minecraft.getInstance();
        if (!event.isUseItem() || mc.player == null || mc.level == null || mc.screen != null) return;
        if (event.getHand() == net.minecraft.world.InteractionHand.MAIN_HAND && !mc.options.hideGui) {
            var center = mode.use(target(mc));
            if (center != null) {
                event.setCanceled(true);
                event.setSwingHand(false);
                if (!centerHeld) PacketDistributor.sendToServer(center);
                centerHeld = true;
                return;
            }
        }
        if (!mc.player.getItemInHand(event.getHand()).is(MapFrame3D.POINTER.get())) return;
        event.setCanceled(true);
        event.setSwingHand(false);
        var hit = aim(mc);
        mc.player.displayClientMessage(hit == null ? Component.translatable("mapframe3d.pointer.miss")
            : Component.translatable("mapframe3d.pointer.hit",hit.dimension(),hit.x(),hit.y(),hit.z()), false);
    }

    private static void onScroll(InputEvent.MouseScrollingEvent event) {
        scroll(event, Screen.hasAltDown(), Screen.hasControlDown());
    }

    static void scroll(InputEvent.MouseScrollingEvent event, boolean alt, boolean control) {
        var mc = Minecraft.getInstance();
        if (mc.options.hideGui || event.getScrollDeltaY() == 0) return;
        var result = mode.wheel(target(mc), event.getScrollDeltaY() > 0, alt, control);
        if (!result.consumed()) return;
        event.setCanceled(true);
        mode = result.mode();
        if (result.packet() instanceof dev.mapframe3d.Pan pan)
            pulse = new BoardControls.Pulse(pan, System.nanoTime());
        if (result.packet() != null) PacketDistributor.sendToServer(result.packet());
    }

    private static void toolbar(RenderGuiEvent.Post event) {
        var mc = Minecraft.getInstance();
        var target = target(mc);
        if (mc.options.hideGui || target == null) return;
        var gui = event.getGuiGraphics();
        var choices = Component.empty();
        for (var option : BoardControls.values()) {
            var label = Component.translatable("mapframe3d.controls." + option.name().toLowerCase(java.util.Locale.ROOT));
            if (option == mode) label.withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD);
            else label.withStyle(ChatFormatting.GRAY);
            choices.append("  ").append(label).append("  ");
        }
        var hint = Component.translatable(mode == BoardControls.CENTER
            ? "mapframe3d.controls.confirm" : "mapframe3d.controls.hint");
        int x = gui.guiWidth() / 2, y = gui.guiHeight() - 82;
        int half = Math.max(mc.font.width(choices), mc.font.width(hint)) / 2 + 6;
        gui.fill(x-half, y-4, x+half, y+23, 0xb0121419);
        gui.drawCenteredString(mc.font, choices, x, y, 0xffffff);
        gui.drawCenteredString(mc.font, hint, x, y+12, 0xd4d6dc);
        if (mode == BoardControls.HORIZONTAL && pulse != null) {
            int offset = pulse.offset(target, System.nanoTime());
            if (offset >= 0) {
                boolean up = pulse.request().arrow() == dev.mapframe3d.Pan.Arrow.UP;
                gui.drawString(mc.font, up ? "↑" : "↓", x + half + 3, y + offset, 0xffffba45);
            }
        }
        var progress = TerrainRenderer.panProgress(target);
        if (progress != null) {
            gui.fill(x-half, y+23, x+half, y+26, 0xff201c18);
            gui.fill(x-half, y+23, x-half + progress.width(2*half), y+26, 0xffffba45);
        }
    }
}
