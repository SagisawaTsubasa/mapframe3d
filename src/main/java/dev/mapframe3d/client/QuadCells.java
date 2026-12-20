package dev.mapframe3d.client;

import com.mojang.blaze3d.vertex.VertexConsumer;
import it.unimi.dsi.fastutil.longs.LongArrayList;

/** Owner of each complete quad, also for unculled model faces and reverse liquid faces.
 * Stored with the raw vertices so clipping and opening a seam need no model queries. */
final class QuadCells implements VertexConsumer {
    static final long FOG = -1;
    static final long FLUID = 1L << 40;
    static final long FULL = 1L << 41;
    // Fluid owners have no FULL state id, leaving bit 42 available.
    static final long WATER = 1L << 42;
    private final VertexConsumer out;
    private final LongArrayList cells = new LongArrayList();
    private long owner = FOG;
    private int count;

    QuadCells(VertexConsumer out) { this.out = out; }

    static long pack(int x, int y, int z) { return x | (long) z << 12 | (long) y << 24; }
    static int x(long cell) { return (int) cell & 4095; }
    static int z(long cell) { return (int) (cell >>> 12) & 4095; }
    static int y(long cell) { return (int) (cell >>> 24) & 65535; }

    VertexConsumer owner(long cell) { owner = cell; return this; }
    long payloadBytes() { return 8L * cells.elements().length; }
    long[] owners() { return cells.toLongArray(); }

    @Override public VertexConsumer addVertex(float x, float y, float z) {
        if ((count++ & 3) == 0) cells.add(owner);
        out.addVertex(x, y, z);
        return this;
    }
    @Override public VertexConsumer setColor(int r, int g, int b, int a) { out.setColor(r,g,b,a); return this; }
    @Override public VertexConsumer setUv(float u, float v) { out.setUv(u,v); return this; }
    @Override public VertexConsumer setUv1(int u, int v) { out.setUv1(u,v); return this; }
    @Override public VertexConsumer setUv2(int u, int v) { out.setUv2(u,v); return this; }
    @Override public VertexConsumer setNormal(float x, float y, float z) { out.setNormal(x,y,z); return this; }
}
