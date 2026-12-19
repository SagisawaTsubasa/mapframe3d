package dev.mapframe3d.client;

import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import java.nio.ByteBuffer;
import net.minecraft.world.level.block.Blocks;

/** Complementary's integrated water branch also accepts cauldron water. Unlike
 * ordinary water it does not run the world-scale vertex wave in either pass.
 * Never guess another shader pack's ids or assume a fixed Iris vertex stride. */
final class WaterMaterial {
    private static final short STILL_WATER = 32001;
    private static final java.util.regex.Pattern PACK = java.util.regex.Pattern.compile(
        "(?:shaderpack-)?ComplementaryUnbound_r5[.]10 *[+] *EuphoriaPatches_1[.]11[.]2(?:[.]zip)?");

    static boolean supported(String pack, int waterId) {
        return waterId == 32000 && pack != null && PACK.matcher(pack).matches();
    }

    static int offset(VertexFormat format) {
        if (format == null) return -1;
        var entity = format.getElementMapping().get("mc_Entity");
        if (entity == null || entity.type() != VertexFormatElement.Type.SHORT || entity.count() != 2) return -1;
        try {
            Class<?> iris = Class.forName("net.irisshaders.iris.Iris");
            String pack = (String) iris.getMethod("getCurrentPackName").invoke(null);
            Class<?> settings = Class.forName("net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings");
            Object singleton = settings.getField("INSTANCE").get(null);
            var ids = (Object2IntMap<?>) settings.getMethod("getBlockStateIds").invoke(singleton);
            if (ids != null && supported(pack, ids.getInt(Blocks.WATER.defaultBlockState())))
                return format.getOffset(entity);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException incompatible) {
            com.mojang.logging.LogUtils.getLogger().debug("No compatible still water material", incompatible);
        }
        return -1;
    }

    static boolean water(long owner) {
        return owner != QuadCells.FOG && (owner & QuadCells.FLUID) != 0 && (owner & QuadCells.WATER) != 0;
    }

    static boolean apply(ByteBuffer vertices, int base, int stride, int offset, long owner) {
        // The fluid renderer also emits vertical waterfalls and reverse windings.
        // The non-fluid model of a waterlogged block has a separate owner.
        if (offset < 0 || !water(owner)) return false;
        for (int i = 0; i < 4; i++) {
            vertices.putShort(base+i*stride+offset, STILL_WATER);
            vertices.putShort(base+i*stride+offset+2, (short)1);
        }
        return true;
    }

    private WaterMaterial() {}
}
