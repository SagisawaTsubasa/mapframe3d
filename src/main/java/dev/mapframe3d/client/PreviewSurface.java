package dev.mapframe3d.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.mapframe3d.Area;
import dev.mapframe3d.TerrainPreview;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.world.level.block.Block;

/** Temporary surface samples. Never put these in the mesh cache, shell, or pointer hit test. */
final class PreviewSurface {
    interface Face {
        void emit(int state, int x, int y, int z, int endX, int endZ);
    }

    static int visit(TerrainPreview preview, Area area, int floor, Face face) {
        int startX = (preview.key().x() << 4) - area.minX();
        int startZ = (preview.key().z() << 4) - area.minZ();
        int step = preview.step(), count = 0, i = 0;
        for (int z = startZ; z < startZ + 16; z += step) for (int x = startX; x < startX + 16; x += step) {
            long sample = preview.samples()[i++];
            int height = (int)(sample >>> 32);
            if (height <= 0 || height > area.height() || x >= area.width() || z >= area.width()
                || x + step <= 0 || z + step <= 0) continue;
            int y = height - (floor - area.bottom());
            if (y <= 0) continue;
            face.emit((int)sample, Math.max(0,x), y, Math.max(0,z),
                Math.min(area.width(),x+step), Math.min(area.width(),z+step));
            count++;
        }
        return count;
    }

    static int draw(Minecraft mc, VertexConsumer vertices, PoseStack.Pose pose,
                    TerrainPreview preview, Area area, int floor) {
        return visit(preview, area, floor, (id,x,y,z,endX,endZ) -> {
            var state = Block.stateById(id);
            var sprite = mc.getBlockRenderer().getBlockModelShaper().getParticleIcon(state);
            vertex(vertices, pose, x,y,z, sprite.getU0(),sprite.getV0());
            vertex(vertices, pose, x,y,endZ, sprite.getU0(),sprite.getV1());
            vertex(vertices, pose, endX,y,endZ, sprite.getU1(),sprite.getV1());
            vertex(vertices, pose, endX,y,z, sprite.getU1(),sprite.getV0());
        });
    }

    private static void vertex(VertexConsumer out, PoseStack.Pose pose, int x, int y, int z, float u, float v) {
        out.addVertex(pose,x,y,z).setColor(-1).setUv(u,v).setOverlay(OverlayTexture.NO_OVERLAY)
            .setLight(LightTexture.FULL_BRIGHT).setNormal(pose,0,1,0);
    }
}
