package dev.mapframe3d.client;

import com.mojang.blaze3d.pipeline.RenderTarget;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import static org.lwjgl.opengl.GL30.*;

/** Copy just the reticle area after post-processing and before HUD compositing.
 * The two rectangles in the same framebuffer must be disjoint, even at 1x. */
record PointerWindow(int sourceX, int sourceY, int span, int left, int top, int side) {
    static PointerWindow layout(int width, int height, double zoom) {
        int side = Math.min(width / 4, height * 2 / 5);
        if (side < 32) return null;
        int span = Math.clamp(Math.round(side / zoom), 1, side);
        int margin = side / 10;
        return new PointerWindow((width - span) / 2, (height - span) / 2, span,
            margin, margin, side);
    }

    static boolean draw(Minecraft mc, GuiGraphics gui, double zoom) {
        RenderTarget target = mc.getMainRenderTarget();
        int w = target.viewWidth, h = target.viewHeight;
        var lens = layout(w, h, zoom);
        if (lens == null || glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) != target.frameBufferId) return false;
        gui.flush();
        int previous = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        try {
            glBindFramebuffer(GL_READ_FRAMEBUFFER, target.frameBufferId);
            int x = lens.sourceX, y = lens.sourceY, bottom = h - lens.top - lens.side;
            glBlitFramebuffer(x, y, x + lens.span, y + lens.span, lens.left, bottom,
                lens.left + lens.side, bottom + lens.side, GL_COLOR_BUFFER_BIT, GL_NEAREST);
        } finally {
            glBindFramebuffer(GL_READ_FRAMEBUFFER, previous);
        }
        int left = lens.left * gui.guiWidth() / w, top = lens.top * gui.guiHeight() / h;
        int right = (lens.left + lens.side) * gui.guiWidth() / w;
        int base = (lens.top + lens.side) * gui.guiHeight() / h;
        gui.renderOutline(left - 2, top - 2, right - left + 4, base - top + 4, 0xff201c18);
        gui.renderOutline(left - 1, top - 1, right - left + 2, base - top + 2, 0xffffba45);
        String label = String.format(Locale.ROOT, "%.1f×", zoom);
        gui.fill(left - 2, base + 2, left + mc.font.width(label) + 5, base + 14, 0xd0201c18);
        gui.drawString(mc.font, label, left + 2, base + 4, 0xffffd287);
        return true;
    }
}
