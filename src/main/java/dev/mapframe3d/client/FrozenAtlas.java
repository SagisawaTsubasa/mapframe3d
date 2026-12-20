package dev.mapframe3d.client;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.platform.TextureUtil;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.world.inventory.InventoryMenu;
import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL30.glGenerateMipmap;

/** One unticked block sheet per renderer. Keep the live atlas and its tickers untouched. */
final class FrozenAtlas implements AutoCloseable {
    // A single assembly worker submits one slice and waits off-thread.
    // Pre-frame polling avoids draining the entire resource pack in one tick.
    private final java.util.Queue<Runnable> reads = new java.util.concurrent.ConcurrentLinkedQueue<>();

    void beginFrame() {
        var read = reads.poll();
        if (read != null) read.run();
    }

    private CompactAtlas catalog;
    private int edge;
    record Sheet(int width, int height, int[] pixels, int edge, boolean compact) {
        Sheet(int width, int height, int[] pixels, int edge) { this(width,height,pixels,edge,false); }

        int mip() { return Integer.numberOfTrailingZeros(edge | width | height); }
        long bytes() { return MemoryUsage.pageBytes(width, height, mip()); }

        int sample(float u, float v) {
            return pixels[Math.clamp((int)(v * height), 0, height - 1) * width
                + Math.clamp((int)(u * width), 0, width - 1)];
        }
    }
    final TerrainMaterials materials = new TerrainMaterials();

    CompactAtlas catalog(Minecraft mc, int wanted) {
        if (catalog != null && wanted == edge) return catalog;
        if (catalog != null) catalog.close();
        edge = wanted;
        var atlas = (TextureAtlas) mc.getTextureManager().getTexture(InventoryMenu.BLOCK_ATLAS);
        atlas.bind();
        int width = GlStateManager._getTexLevelParameter(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH);
        int height = GlStateManager._getTexLevelParameter(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT);
        var sprites = new java.util.ArrayList<CompactAtlas.Sprite>();
        for (var sprite : atlas.getTextures().values()) {
            var contents = sprite.contents();
            sprites.add(new CompactAtlas.Sprite(sprite.getX(), sprite.getY(), contents.width(), contents.height(),
                new Pixel() {
                    private int frame = -1;
                    @Override public int at(int x, int y) {
                        if (frame < 0) frame = contents.getUniqueFrames().findFirst().orElse(0);
                        return sprite.getPixelRGBA(frame, x, y);
                    }
                }));
        }
        catalog = new CompactAtlas(width, height, wanted, reads::add, sprites);
        com.mojang.logging.LogUtils.getLogger().info("MF3D_ATLAS {}x{} compact edge={}", width, height, wanted);
        return catalog;
    }

    void select(Minecraft mc, RenderType layer, int page) {
        int active = page != 0 ? page : mc.getTextureManager().getTexture(InventoryMenu.BLOCK_ATLAS).getId();
        RenderSystem.bindTexture(active);
        if (page != 0) RenderSystem.texParameter(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER,
            layer == RenderType.cutout() ? GL_NEAREST : GL_NEAREST_MIPMAP_LINEAR);
        RenderSystem.setShaderTexture(0, active);
    }

    @FunctionalInterface interface Pixel { int at(int x, int y); }

    /** Upload a private page a few scanlines at a time. The caller only publishes
     * the texture id once all rows and mip levels are ready. */
    static int pageRows(Sheet sheet, int id, int row, UploadBudget budget) {
        int pitch = sheet.width() * 4;
        int bytes = budget.take((sheet.height() - row) * pitch, pitch);
        if (bytes == 0) return row;
        int length = glGetInteger(GL_UNPACK_ROW_LENGTH);
        int rows = glGetInteger(GL_UNPACK_SKIP_ROWS);
        int pixels = glGetInteger(GL_UNPACK_SKIP_PIXELS);
        int alignment = glGetInteger(GL_UNPACK_ALIGNMENT);
        var data = budget.staging(bytes).asIntBuffer();
        try {
            int mip = sheet.mip();
            if (row == 0) TextureUtil.prepareImage(id, mip, sheet.width(), sheet.height());
            else RenderSystem.bindTexture(id);
            if (row == 0) RenderSystem.texParameter(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            GlStateManager._pixelStore(GL_UNPACK_ROW_LENGTH, 0);
            GlStateManager._pixelStore(GL_UNPACK_SKIP_ROWS, 0);
            GlStateManager._pixelStore(GL_UNPACK_SKIP_PIXELS, 0);
            GlStateManager._pixelStore(GL_UNPACK_ALIGNMENT, 4);
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, row, sheet.width(), bytes / pitch,
                GL_RGBA, GL_UNSIGNED_BYTE, data.put(sheet.pixels(), row * sheet.width(), bytes / 4).flip());
            row += bytes / pitch;
            RenderMetrics.uploadedBytes(0, bytes);
            if (row == sheet.height() && mip > 0) glGenerateMipmap(GL_TEXTURE_2D);
            return row;
        } finally {
            GlStateManager._pixelStore(GL_UNPACK_ROW_LENGTH, length);
            GlStateManager._pixelStore(GL_UNPACK_SKIP_ROWS, rows);
            GlStateManager._pixelStore(GL_UNPACK_SKIP_PIXELS, pixels);
            GlStateManager._pixelStore(GL_UNPACK_ALIGNMENT, alignment);
        }
    }

    // NativeImage stores ABGR. Filter premultiplied colors so invisible RGB doesn't bleed.
    static int reduce(Pixel pixel, int x, int y, int factor) {
        int a = 0, r = 0, g = 0, b = 0;
        for (int j = y; j < y + factor; j++) for (int i = x; i < x + factor; i++) {
            int c = pixel.at(i, j), alpha = c >>> 24;
            a += alpha;
            r += (c & 255) * alpha;
            g += (c >> 8 & 255) * alpha;
            b += (c >> 16 & 255) * alpha;
        }
        if (a == 0) return 0;
        int n = factor * factor;
        return (a + n / 2) / n << 24 | (b + a / 2) / a << 16 | (g + a / 2) / a << 8 | (r + a / 2) / a;
    }

    @Override public void close() {
        materials.close();
        if (catalog != null) catalog.close();
        catalog = null;
    }
}
