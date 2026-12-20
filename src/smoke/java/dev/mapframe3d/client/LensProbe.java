package dev.mapframe3d.client;

import com.mojang.logging.LogUtils;
import dev.mapframe3d.MapFrame3D;
import net.minecraft.client.Minecraft;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.common.NeoForge;
import org.lwjgl.system.MemoryStack;
import static org.lwjgl.opengl.GL30.*;

/** Paint four world quadrants before capture and a black negative control before
 * compositing. Sample the final HUD from the main target before presentation. */
final class LensProbe {
    private String label;
    private int frames, hud, read, draw;
    private boolean enabled;
    private PointerWindow lens;

    LensProbe() {
        var bus = NeoForge.EVENT_BUS;
        bus.addListener((RenderLevelStageEvent event) -> {
            if (label == null || event.getStage() != RenderLevelStageEvent.Stage.AFTER_SOLID_BLOCKS
                    || RenderMetrics.probeShadow() || label.equals("unequipped")) return;
            var mc = Minecraft.getInstance();
            var stack = label.equals("off-miss") ? mc.player.getOffhandItem() : mc.player.getMainHandItem();
            var model = mc.getItemRenderer().getModel(stack,mc.level,mc.player,0);
            boolean aimed = model.getTransforms().firstPersonRightHand.scale.x() == .65f;
            if (aimed == label.endsWith("miss")) throw new AssertionError("Early pointer model " + label);
        });
        bus.addListener((RenderFrameEvent.Pre event) -> hud = 0);
        bus.addListener(EventPriority.HIGHEST, (RenderGuiEvent.Pre event) -> {
            if (label == null) return;
            event.getGuiGraphics().flush();
            var target = Minecraft.getInstance().getMainRenderTarget();
            int w = target.viewWidth, h = target.viewHeight;
            lens = PointerWindow.layout(w, h, 1, MapFrame3D.POINTER_CORNER.get());
            if (lens == null) throw new AssertionError("Small viewport");
            read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
            draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
            int half = lens.side() / 2;
            try {
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER,target.frameBufferId);
                for (int i=0;i<4;i++)
                    paint(w/2 + ((i&1)-1)*half, h/2 + ((i>>1)-1)*half, half, i);
                if (frames >= 8) {
                    // A HUD replacement skips both the normal capture and GUI Post.
                    paint(lens.left(), h-lens.top()-lens.side(),lens.side(),-1);
                    event.setCanceled(true);
                }
            } finally {
                // Force a different DRAW while capturing on half of the frames.
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, frames < 5 || frames >= 8 ? draw : 0);
            }
            hud++;
        });
        bus.addListener(EventPriority.LOWEST, (RenderGuiEvent.Pre event) -> {
            if (label == null) return;
            checkBindings(read,frames < 5 || frames >= 8 ? draw : 0);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER,draw);
        });
        bus.addListener(EventPriority.HIGHEST, (RenderGuiEvent.Post event) -> {
            if (label == null) return;
            event.getGuiGraphics().flush();
            read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
            draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
            var target = Minecraft.getInstance().getMainRenderTarget();
            paint(lens.left(), target.viewHeight-lens.top()-lens.side(),lens.side(),-1);
        });
        bus.addListener(EventPriority.LOWEST, (RenderGuiEvent.Post event) -> {
            if (label != null) checkBindings(read,draw);
        });
        bus.addListener(EventPriority.HIGHEST, (RenderFrameEvent.Post event) -> {
            if (label == null) return;
            read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
            draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
            if (frames >= 5) glBindFramebuffer(GL_DRAW_FRAMEBUFFER, 0);
        });
        bus.addListener(EventPriority.LOWEST, (RenderFrameEvent.Post event) -> {
            if (label == null) return;
            checkBindings(read, frames < 5 ? draw : 0);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
            if (hud != 1 || enabled != (ClientEvents.windowZoom() > 0))
                throw new AssertionError(label + " HUD=" + hud + " zoom=" + ClientEvents.windowZoom());
            int previous = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
            var target = Minecraft.getInstance().getMainRenderTarget();
            try (var stack = MemoryStack.stackPush()) {
                glBindFramebuffer(GL_READ_FRAMEBUFFER,target.frameBufferId);
                var pixel = stack.malloc(4);
                boolean optical = label.equals("optical");
                var report = ClientEvents.pointerReport();
                if (enabled && optical != (report.lastOpticalQuads() > 0 || report.lastReused()))
                    throw new AssertionError("Unexpected magnifier path " + label + " " + report);
                for (int i=0;i<4;i++) {
                    int x = lens.left() + (1+2*(i&1))*lens.side()/4;
                    int y = target.viewHeight-lens.top()-lens.side() + (1+2*(i>>1))*lens.side()/4;
                    glReadPixels(x,y,1,1,GL_RGBA,GL_UNSIGNED_BYTE,pixel);
                    if (optical) {
                        int r = pixel.get(0)&255, g = pixel.get(1)&255, b = pixel.get(2)&255;
                        if (r+g+b == 0 || (r == 20 && g == 23 && b == 28)
                                || (r == 255 || r == 0) && (g == 255 || g == 0) && (b == 255 || b == 0))
                            throw new AssertionError("Missing 3D terrain " + r + "," + g + "," + b);
                        continue;
                    }
                    for (int c=0;c<3;c++) {
                        int expected = enabled && (c == i || i == 3) ? 255 : 0;
                        if (Math.abs((pixel.get(c)&255)-expected)>2)
                            throw new AssertionError(label+" quadrant="+i+" channel="+c+" saw="+(pixel.get(c)&255));
                    }
                }
            } finally {
                glBindFramebuffer(GL_READ_FRAMEBUFFER,previous);
            }
            int error = glGetError();
            if (error != GL_NO_ERROR) throw new AssertionError("GL error " + error);
            if (++frames == 10) {
                LogUtils.getLogger().info("MF3D_LENS {} enabled={} frames=10 samples=40 alternateDraw=5 hiddenHud=2 zoom={}",
                    label,enabled,ClientEvents.windowZoom());
                label = null;
            }
        });
    }

    boolean checked(String name, boolean visible) {
        if (frames == 10) {
            frames = 0;
            return true;
        }
        label = name;
        enabled = visible;
        return false;
    }

    private static void checkBindings(int read, int draw) {
        if (read != glGetInteger(GL_READ_FRAMEBUFFER_BINDING) || draw != glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING))
            throw new AssertionError("Lens leaked a framebuffer binding");
    }

    private static void paint(int x,int y,int side,int quadrant) {
        boolean clip = glIsEnabled(GL_SCISSOR_TEST);
        try (var stack = MemoryStack.stackPush()) {
            var box = stack.mallocInt(4);
            glGetIntegerv(GL_SCISSOR_BOX,box);
            glEnable(GL_SCISSOR_TEST);
            glScissor(x,y,side,side);
            glClearBufferfv(GL_COLOR,0,stack.floats(quadrant==0 || quadrant==3 ? 1f:0f,
                quadrant==1 || quadrant==3 ? 1f:0f,quadrant==2 || quadrant==3 ? 1f:0f,1f));
            glScissor(box.get(0),box.get(1),box.get(2),box.get(3));
        } finally {
            if (!clip) glDisable(GL_SCISSOR_TEST);
        }
    }
}
