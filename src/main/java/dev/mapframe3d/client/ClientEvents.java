package dev.mapframe3d.client;

import com.mojang.brigadier.Command;
import com.mojang.logging.LogUtils;
import dev.mapframe3d.Scroll;
import dev.mapframe3d.Pan;
import dev.mapframe3d.MapFrame3D;
import org.lwjgl.glfw.GLFW;
import dev.mapframe3d.TileEntity;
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
    private static boolean assist = true;
    private static MapPointer.Hit selection;
    private static double windowZoom;

    static double windowZoom() { return windowZoom; }

    private ClientEvents() {}

    public static void register(IEventBus bus) {
        new TerrainRenderer(bus);
        bus.addListener((RegisterKeyMappingsEvent e) -> e.register(ASSIST));
        bus.addListener((FMLClientSetupEvent e) -> e.enqueueWork(() ->
            ItemProperties.register(MapFrame3D.POINTER.get(),
                ResourceLocation.fromNamespaceAndPath(MapFrame3D.ID, "aiming"),
                (stack, world, entity, seed) -> selection != null && entity == Minecraft.getInstance().player
                    && entity != null ? 1f : 0f)));
        NeoForge.EVENT_BUS.addListener(ClientEvents::toggle);
        NeoForge.EVENT_BUS.addListener(ClientEvents::window);
        NeoForge.EVENT_BUS.addListener(ClientEvents::outline);
        NeoForge.EVENT_BUS.addListener(ClientEvents::scroll);
        NeoForge.EVENT_BUS.addListener(ClientEvents::pan);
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
                    mc.player.displayClientMessage(Component.literal("MapFrame3D 导出完成: " + path), false);
                return Command.SINGLE_SUCCESS;
            } catch (Exception error) {
                LOG.warn("mf3d_export failed", error);
                if (mc.player != null)
                    mc.player.displayClientMessage(Component.literal("MapFrame3D 导出失败: " + error), false);
                return 0;
            }
        }));
    }

    private static void pan(InputEvent.Key event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.screen != null || mc.player == null || mc.player.isSpectator()
            || event.getAction() != GLFW.GLFW_PRESS || !Screen.hasControlDown()) return;
        Pan.Arrow arrow = switch (event.getKey()) {
            case GLFW.GLFW_KEY_UP -> Pan.Arrow.UP;
            case GLFW.GLFW_KEY_RIGHT -> Pan.Arrow.RIGHT;
            case GLFW.GLFW_KEY_DOWN -> Pan.Arrow.DOWN;
            case GLFW.GLFW_KEY_LEFT -> Pan.Arrow.LEFT;
            default -> null;
        };
        if (arrow != null && mc.hitResult instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK
            && mc.level.getBlockEntity(hit.getBlockPos()) instanceof TileEntity)
            PacketDistributor.sendToServer(new Pan(hit.getBlockPos(), arrow));
    }

    private static boolean holdingPointer(Minecraft mc) {
        return mc.player != null && mc.screen == null && mc.player.isHolding(MapFrame3D.POINTER.get());
    }

    private static void toggle(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        while (ASSIST.consumeClick()) {
            if (!holdingPointer(mc)) continue;
            assist = !assist;
            selection = null;
            mc.player.displayClientMessage(Component.translatable(assist
                ? "mapframe3d.assist.on" : "mapframe3d.assist.off"), true);
        }
    }

    private static MapPointer.Hit aim(Minecraft mc) {
        var camera = mc.gameRenderer.getMainCamera();
        boolean first = mc.options.getCameraType().isFirstPerson() && camera.getEntity() == mc.player;
        Vec3 origin = first ? camera.getPosition() : mc.player.getEyePosition();
        Vec3 direction = first ? new Vec3(camera.getLookVector()) : mc.player.getLookAngle();
        double range = mc.player.blockInteractionRange();
        if (mc.hitResult != null && mc.hitResult.getType() != HitResult.Type.MISS)
            range = Math.min(range, origin.distanceTo(mc.hitResult.getLocation()));
        return TerrainRenderer.point(origin, direction, range);
    }

    private static void window(RenderGuiEvent.Pre event) {
        var mc = Minecraft.getInstance();
        windowZoom = 0;
        if (selection == null || !assist || !holdingPointer(mc) || mc.options.hideGui || mc.level == null) return;
        double zoom = MapPointer.magnification(selection.distance(), MapFrame3D.POINTER_MULTIPLIER.get());
        if (PointerWindow.draw(mc, event.getGuiGraphics(), zoom)) windowZoom = zoom;
    }

    private static void outline(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_PARTICLES
            || RenderMetrics.probeShadow()) return;
        var mc = Minecraft.getInstance();
        selection = null;
        if (!holdingPointer(mc) || mc.player.isScoping() || event.getCamera().getEntity() != mc.player
            || !mc.options.getCameraType().isFirstPerson()) return;
        selection = aim(mc);
        if (selection == null || !assist || mc.options.hideGui) return;
        Vec3 eye = event.getCamera().getPosition();
        var buffers = mc.renderBuffers().bufferSource();
        var lines = RenderType.lines();
        LevelRenderer.renderLineBox(event.getPoseStack(), buffers.getBuffer(lines),
            selection.bounds().inflate(.0001).move(-eye.x,-eye.y,-eye.z), 1f,.7f,.1f,1f);
        buffers.endBatch(lines);
    }

    private static void point(InputEvent.InteractionKeyMappingTriggered event) {
        Minecraft mc = Minecraft.getInstance();
        if (!event.isUseItem() || mc.player == null || mc.level == null || mc.screen != null
            || !mc.player.getItemInHand(event.getHand()).is(MapFrame3D.POINTER.get())) return;
        event.setCanceled(true);
        event.setSwingHand(false);
        var hit = aim(mc);
        mc.player.displayClientMessage(hit == null ? Component.translatable("mapframe3d.pointer.miss")
            : Component.translatable("mapframe3d.pointer.hit",hit.dimension(),hit.x(),hit.y(),hit.z()), false);
    }

    private static void scroll(InputEvent.MouseScrollingEvent event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.screen != null || !Screen.hasControlDown() || event.getScrollDeltaY() == 0) return;
        if (mc.hitResult instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK
            && mc.level.getBlockEntity(hit.getBlockPos()) instanceof TileEntity) {
            event.setCanceled(true);
            PacketDistributor.sendToServer(new Scroll(hit.getBlockPos(), event.getScrollDeltaY() > 0));
        }
    }
}
