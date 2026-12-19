package dev.mapframe3d.client;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.core.BlockPos;

/** LiquidBlockRenderer emits section-relative vertices directly instead of using a PoseStack. */
record FluidVertices(VertexConsumer target, Sampling grid, BlockPos cell) implements VertexConsumer {
    static float coordinate(float vertex, int cell, int step, int span) {
        return cell * step + (vertex - (cell & 15)) * span;
    }

    @Override public VertexConsumer addVertex(float x, float y, float z) {
        float scale = grid.scale();
        target.addVertex(scale * coordinate(x, cell.getX(), grid.step(), grid.span(cell.getX())),
            scale * coordinate(y, cell.getY(), grid.step(), grid.rise(cell.getY())),
            scale * coordinate(z, cell.getZ(), grid.step(), grid.span(cell.getZ())));
        return this;
    }
    @Override public VertexConsumer setColor(int r, int g, int b, int a) { target.setColor(r,g,b,a); return this; }
    @Override public VertexConsumer setUv(float u, float v) { target.setUv(u,v); return this; }
    @Override public VertexConsumer setUv1(int u, int v) { target.setUv1(u,v); return this; }
    @Override public VertexConsumer setUv2(int u, int v) { target.setUv2(u,v); return this; }
    @Override public VertexConsumer setNormal(float x, float y, float z) { target.setNormal(x,y,z); return this; }
}
