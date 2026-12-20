package dev.mapframe3d.client;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexSorting;
import org.joml.Matrix4f;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import static org.lwjgl.opengl.GL30.*;

/** Pixel coordinates of the world sample and the HUD inset. */
record PointerWindow(int sourceX, int sourceY, int span, int left, int top, int side) {
    record Report(boolean enabled, int corner, long eligibleFrames, long blittedFrames,
                  long fallbackFrames, double lastZoom, PointerWindow lastWindow,
                  long opticalFrames, int lastOpticalQuads, long reusedFrames, boolean lastReused) {}

    static PointerWindow layout(int width, int height, double zoom) {
        return layout(width, height, zoom, 0);
    }

    static PointerWindow layout(int width, int height, double zoom, int corner) {
        int side = Math.min(width / 4, height * 2 / 5);
        if (side < 32) return null;
        int span = Math.clamp(Math.round(side / zoom), 1, side);
        int margin = side / 10;
        return new PointerWindow((width - span) / 2, (height - span) / 2, span,
            corner == 1 || corner == 2 ? width - side - margin : margin,
            corner >= 2 ? height - side - margin : margin, side);
    }

    /** Read the post-processed world before the HUD, composite onto the main target
     * just before presentation. A private color attachment keeps both blits disjoint. */
    static final class Capture implements AutoCloseable {
        private int framebuffer, color, size;
        private PointerWindow lens;
        private int width, height;
        private final OpticalLens optical = new OpticalLens();
        private int opticalQuads;

        int opticalQuads() { return opticalQuads; }
        boolean reused() { return optical.reused(); }
        long bytes() { return 4L * size * size + optical.bytes(); }

        private void allocate(int side) {
            if (size == side) return;
            close();
            framebuffer = glGenFramebuffers();
            color = glGenRenderbuffers();
            glBindRenderbuffer(GL_RENDERBUFFER, color);
            glRenderbufferStorage(GL_RENDERBUFFER, GL_RGBA8, side, side);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer);
            glFramebufferRenderbuffer(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, color);
            if (glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) size = side;
            else close();
        }

        boolean capture(RenderTarget target, double zoom, int corner, OpticalLens.View view) {
            width = target.viewWidth;
            height = target.viewHeight;
            lens = layout(width, height, zoom, corner);
            if (lens == null) {
                close();
                return false;
            }
            int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
            int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
            int renderbuffer = glGetInteger(GL_RENDERBUFFER_BINDING);
            boolean clip = glIsEnabled(GL_SCISSOR_TEST);
            try {
                allocate(lens.side);
                if (size == 0) return false;
                if (clip) glDisable(GL_SCISSOR_TEST);
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer);
                opticalQuads = optical.render(view, width, height, size, zoom);
                if (opticalQuads > 0 || reused()) return true;
                glBindFramebuffer(GL_READ_FRAMEBUFFER, target.frameBufferId);
                int x = lens.sourceX, y = lens.sourceY;
                glBlitFramebuffer(x, y, x + lens.span, y + lens.span, 0, 0, size, size,
                    GL_COLOR_BUFFER_BIT, GL_NEAREST);
                return true;
            } finally {
                glBindRenderbuffer(GL_RENDERBUFFER, renderbuffer);
                glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
                if (clip) glEnable(GL_SCISSOR_TEST);
            }
        }

        PointerWindow draw(Minecraft mc, double zoom) {
            var target = mc.getMainRenderTarget();
            if (target.viewWidth != width || target.viewHeight != height) return null;
            int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
            int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
            boolean clip = glIsEnabled(GL_SCISSOR_TEST);
            boolean depth = glIsEnabled(GL_DEPTH_TEST);
            var projection = new Matrix4f(RenderSystem.getProjectionMatrix());
            var sorting = RenderSystem.getVertexSorting();
            var model = RenderSystem.getModelViewStack();
            try (var stack = org.lwjgl.system.MemoryStack.stackPush()) {
                var viewport = stack.mallocInt(4);
                glGetIntegerv(GL_VIEWPORT, viewport);
                model.pushMatrix();
                try {
                    if (clip) glDisable(GL_SCISSOR_TEST);
                    glBindFramebuffer(GL_READ_FRAMEBUFFER, framebuffer);
                    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target.frameBufferId);
                    glBlitFramebuffer(0, 0, size, size, lens.left, height - lens.top - size,
                        lens.left + size, height - lens.top, GL_COLOR_BUFFER_BIT, GL_NEAREST);
                    RenderSystem.viewport(0, 0, width, height);
                    var gui = new GuiGraphics(mc, mc.renderBuffers().bufferSource());
                    RenderSystem.setProjectionMatrix(new Matrix4f().setOrtho(
                        0, gui.guiWidth(), gui.guiHeight(), 0, -1000, 1000), VertexSorting.ORTHOGRAPHIC_Z);
                    model.identity();
                    RenderSystem.applyModelViewMatrix();
                    border(mc, gui, zoom);
                    return lens;
                } finally {
                    model.popMatrix();
                    RenderSystem.applyModelViewMatrix();
                    RenderSystem.setProjectionMatrix(projection, sorting);
                    RenderSystem.viewport(viewport.get(0), viewport.get(1), viewport.get(2), viewport.get(3));
                    glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
                    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
                    if (clip) glEnable(GL_SCISSOR_TEST);
                    if (!depth) RenderSystem.disableDepthTest();
                }
            }
        }

        private void border(Minecraft mc, GuiGraphics gui, double zoom) {
            int left = lens.left * gui.guiWidth() / width, top = lens.top * gui.guiHeight() / height;
            int right = (lens.left + size) * gui.guiWidth() / width;
            int base = (lens.top + size) * gui.guiHeight() / height;
            gui.renderOutline(left - 2, top - 2, right - left + 4, base - top + 4, 0xff201c18);
            gui.renderOutline(left - 1, top - 1, right - left + 2, base - top + 2, 0xffffba45);
            String label = String.format(Locale.ROOT, "%.1f×", zoom) + (opticalQuads > 0 || reused() ? " 3D" : "");
            int labelY = lens.top > height / 2 ? top - 14 : base + 2;
            gui.fill(left - 2, labelY, left + mc.font.width(label) + 5, labelY + 12, 0xd0201c18);
            gui.drawString(mc.font, label, left + 2, labelY + 2, 0xffffd287);
            gui.flush();
        }

        @Override public void close() {
            optical.close();
            if (framebuffer != 0) glDeleteFramebuffers(framebuffer);
            if (color != 0) glDeleteRenderbuffers(color);
            framebuffer = color = size = 0;
        }
    }
}
