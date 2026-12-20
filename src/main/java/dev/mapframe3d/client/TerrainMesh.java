package dev.mapframe3d.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.*;
import com.mojang.logging.LogUtils;
import dev.mapframe3d.Area;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.*;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.client.model.data.ModelData;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.slf4j.Logger;
import static org.lwjgl.opengl.GL11.*;

/** Immutable local geometry. Only the board owns GPU buffers. */
final class TerrainMesh {
    private static final Logger LOG = LogUtils.getLogger();
    record LayerData(int layerIndex, int vertexSize, int vertexCount, int indexCount,
                     VertexFormat.Mode mode, VertexFormat.IndexType indexType, byte[] vertices, long[] owners) {
        LayerData(int layerIndex, int vertexSize, int vertexCount, int indexCount,
                  VertexFormat.Mode mode, VertexFormat.IndexType indexType, byte[] vertices) {
            this(layerIndex, vertexSize, vertexCount, indexCount, mode, indexType, vertices, new long[vertexCount / 4]);
        }
    }

    final List<LayerData> layers;
    final boolean fromDisk;
    private final List<BlockEntity> entities;

    private TerrainMesh(List<LayerData> layers, List<BlockEntity> entities, boolean fromDisk) {
        this.layers = List.copyOf(layers);
        this.fromDisk = fromDisk;
        this.entities = new ArrayList<>(entities);
    }

    static TerrainMesh restore(List<LayerData> layers, List<BlockEntity> entities) {
        return checked(layers, entities, true);
    }

    private static TerrainMesh checked(List<LayerData> layers, List<BlockEntity> entities, boolean fromDisk) {
        for (var data : layers) {
            // Reject foreign strides before accessing game registries or allocating GPU state.
            var detected = LodStore.format(null);
            if (detected == null || detected.getVertexSize() != data.vertexSize())
                throw new IllegalStateException("Incompatible LOD vertex size " + data.vertexSize());
            var layer = RenderType.chunkBufferLayers().get(data.layerIndex());
            var format = LodStore.format(layer);
            if (format == null || format.getVertexSize() != data.vertexSize() || layer.mode() != data.mode()
                || data.mode() != VertexFormat.Mode.QUADS || data.vertexCount() % 4 != 0
                || data.owners().length != data.vertexCount() / 4
                || (long) data.vertexSize() * data.vertexCount() != data.vertices().length)
                throw new IllegalStateException("Incompatible LOD layer " + data.layerIndex());
        }
        return new TerrainMesh(layers, entities, fromDisk);
    }

    static final class Layer {
        private final LayerBuffer buffer;
        private final QuadOrder order;
        private final FaceRanges ranges;
        private final WaterIndex water;
        private final int quads;

        Layer(QuadOrder order, FaceRanges ranges, int quads, VertexFormat format, WaterIndex water) {
            this.buffer = new LayerBuffer(format, quads * 4, order != null);
            this.water = water;
            this.order = order;
            this.ranges = ranges;
            this.quads = quads;
        }

        void measure(MemoryUsage usage) {
            usage.gpuGeometry += buffer.bytes();
            usage.ranges(ranges);
            if (order != null) order.measure(usage);
            if (water != null) water.measure(usage);
        }

        LayerBuffer buffer() { return buffer; }

        int drawLens(Matrix4f clip) {
            buffer.bind();
            if (ranges != null) return ranges.drawLens(buffer, clip);
            buffer.draw();
            return quads;
        }

        void close() {
            if (water != null) water.invalidate();
            if (order != null) order.cancel();
            buffer.close();
        }

        QuadOrder.Initial initialSort(ByteBufferBuilder indices, Vector3f eye, UploadBudget uploads) {
            if (order == null) return QuadOrder.Initial.SORT_NOW;
            var state = order.uploadInitial(eye,
                (bytes, offset, length) -> buffer.writeIndices(bytes, offset, length, uploads, false));
            if (state == QuadOrder.Initial.SORT_NOW) {
                buffer.uploadIndexBuffer(order.indices(indices, eye));
                order.sortedAt(eye);
            }
            return state;
        }

        int indexBytes() { return order == null ? 0 : order.indexBytes(); }
        int transparentQuads() { return order == null ? 0 : order.quads(); }
        int transparentSortKeys() { return order == null ? 0 : order.keys(); }

        int draw(Matrix4f model, Matrix4f projection, Vector3f eye, ByteBufferBuilder indices,
                  TerrainMaterials materials, UploadBudget uploads) {
            buffer.bind();
            if (order != null && order.moved(eye)) {
                if (!order.stillSorted(eye)) {
                    if (water != null) water.invalidate();
                    var metrics = RenderMetrics.sink;
                    long start = metrics != null ? System.nanoTime() : 0;
                    var sorted = order.indices(indices, eye);
                    if (metrics != null)
                        metrics.resorted(order, order.quads(), order.indexBytes(), System.nanoTime() - start);
                    buffer.uploadIndexBuffer(sorted);
                }
                order.sortedAt(eye);
            }
            var shader = RenderSystem.getShader();
            shader.setDefaultUniforms(VertexFormat.Mode.QUADS, model, projection, Minecraft.getInstance().getWindow());
            shader.apply();
            int submitted;
            try {
                submitted = materials.draw(() -> {
                    if (water != null && !RenderMetrics.probeShadow()) {
                        if (glIsEnabled(GL_CULL_FACE) && glGetInteger(GL_CULL_FACE_MODE) == GL_BACK
                                && glGetInteger(GL_FRONT_FACE) == GL_CCW) {
                            var clip = new Matrix4f(projection).mul(model);
                            if (shader.CHUNK_OFFSET != null) clip.translate(-eye.x,-eye.y,-eye.z);
                            int visible = water.select(order, FaceRanges.Facing.of(clip),
                                (bytes, offset, length) -> buffer.writeIndices(bytes, offset, length, uploads, true));
                            if (visible < quads) {
                                buffer.drawWater(visible);
                                RenderMetrics.clippedMain(quads - visible, 0);
                                return visible;
                            }
                        }
                    }
                    if (ranges == null) {
                        buffer.draw();
                        return quads;
                    }
                    var clip = new Matrix4f(projection).mul(model);
                    if (shader.CHUNK_OFFSET != null) clip.translate(-eye.x,-eye.y,-eye.z);
                    return ranges.draw(buffer,clip);
                });
            } finally {
                shader.clear();
            }
            var metrics = RenderMetrics.sink;
            if (metrics != null) metrics.submitted(this, submitted);
            return submitted;
        }
    }

    void blockEntities(Area area, int floor, PoseStack pose) {
        Minecraft mc = Minecraft.getInstance();
        var source = mc.renderBuffers().bufferSource();
        int rendered = 0;
        for (var it = entities.iterator(); it.hasNext();) {
            BlockEntity entity = it.next();
            var renderer = mc.getBlockEntityRenderDispatcher().getRenderer(entity);
            if (renderer == null || entity.getBlockPos().getY() < floor) continue;
            BlockPos pos = entity.getBlockPos();
            pose.pushPose();
            try {
                pose.translate(pos.getX() - area.minX(), pos.getY() - floor, pos.getZ() - area.minZ());
                renderer.render(entity, 0, pose, source, LightTexture.FULL_BRIGHT, OverlayTexture.NO_OVERLAY);
                rendered++;
            } catch (RuntimeException e) {
                LOG.warn("Cannot render detached block entity at {}", pos, e);
                it.remove();
            } finally {
                pose.popPose();
            }
        }
        var metrics = RenderMetrics.sink;
        if (metrics != null) metrics.blockEntities(rendered);
    }

    /** Sliced on the render thread: modded models, the level and block entities are
     * not thread-safe. The disk worker has already prepared the candidate coordinates. */
    static final class Builder implements AutoCloseable {
        private final TerrainView view;
        private final long[] cells;
        private int cursor;
        private final Map<RenderType, QuadCells> owners = new IdentityHashMap<>();
        private final PoseStack pose = new PoseStack();
        private final RandomSource random = RandomSource.create(0);
        private final BlockRenderDispatcher renderer = Minecraft.getInstance().getBlockRenderer();
        private final Map<RenderType, BufferBuilder> buffers = new IdentityHashMap<>();
        private final Map<RenderType, MemoryUsage.Buffer> memory = new IdentityHashMap<>();

        Builder(TerrainView view, long[] cells) {
            this.view = view;
            this.cells = cells;
            float scale = view.grid.scale();
            pose.scale(scale, scale, scale);
        }

        boolean advance(long deadline) {
            while (cursor < cells.length) {
                long cell = cells[cursor++];
                cell(QuadCells.x(cell), QuadCells.y(cell), QuadCells.z(cell));
                if ((cursor & 31) == 0 && System.nanoTime() >= deadline) break;
            }
            return cursor == cells.length;
        }

        private QuadCells buffer(RenderType layer) {
            return owners.computeIfAbsent(layer, l -> new QuadCells(vertices(l)));
        }

        private BufferBuilder vertices(RenderType layer) {
            return buffers.computeIfAbsent(layer, l -> {
                var bytes = new MemoryUsage.Buffer();
                memory.put(l, bytes);
                return new BufferBuilder(bytes, l.mode(), l.format());
            });
        }

        void fog(int x, int z) {
            pose.pushPose();
            pose.translate(x, 0, z);
            pose.scale(16, 0.125F, 16);
            // Keep the fog model's ambient occlusion probes clear of terrain at the map origin.
            var above = new BlockPos(0, view.getHeight() + 2, 0);
            renderer.renderBatched(Blocks.LIGHT_GRAY_CONCRETE.defaultBlockState(), above, view, pose,
                buffer(RenderType.solid()), false, random, ModelData.EMPTY, RenderType.solid());
            pose.popPose();
        }

        void cell(int x, int y, int z) {
            BlockPos pos = new BlockPos(x, y, z);
            BlockState state = view.getBlockState(pos);
            if (state.isAir()) return;
            Sampling grid = view.grid;
            var fluid = state.getFluidState();
            if (!fluid.isEmpty()) {
                long liquid = QuadCells.pack(x,y,z) | QuadCells.FLUID;
                if (net.minecraft.world.level.material.Fluids.WATER.isSame(fluid.getType())) liquid |= QuadCells.WATER;
                var target = buffer(ItemBlockRenderTypes.getRenderLayer(fluid)).owner(liquid);
                renderer.renderLiquid(pos, view, new FluidVertices(target, grid, pos), state, fluid);
            }
            if (state.getRenderShape() != RenderShape.MODEL) return;
            var model = renderer.getBlockModel(state);
            var entity = grid.step() == 1 && state.hasBlockEntity() ? view.getBlockEntity(pos) : null;
            long owner = QuadCells.pack(x, y, z);
            if (!state.hasBlockEntity() && fluid.isEmpty() && !(state.getBlock() instanceof LeavesBlock)
                && state.isSolidRender(view, pos) && state.isCollisionShapeFullBlock(view, pos))
                owner |= QuadCells.FULL | ((long) Block.getId(state) << 42);
            var data = model.getModelData(view, pos, state, entity == null ? ModelData.EMPTY : entity.getModelData());
            random.setSeed(state.getSeed(pos));
            for (RenderType layer : model.getRenderTypes(state, random, data)) {
                pose.pushPose();
                try {
                    pose.translate(x * grid.step(), y * grid.step(), z * grid.step());
                    if (grid.step() != 1) pose.scale(grid.span(x), grid.rise(y), grid.span(z));
                    renderer.renderBatched(state, pos, view, pose, buffer(layer).owner(owner), true, random, data, layer);
                } finally { pose.popPose(); }
            }
        }

        void measure(MemoryUsage usage) {
            usage.longs(cells);
            for (var bytes : memory.values()) usage.mesh += bytes.capacity();
            for (var owner : owners.values()) usage.mesh += owner.payloadBytes();
        }

        TerrainMesh finish(List<BlockEntity> entities) {
            var layers = new ArrayList<LayerData>();
            buffers.forEach((layer, builder) -> {
                try (MeshData mesh = builder.build()) {
                    if (mesh == null) return;
                    var draw = mesh.drawState();
                    LodStore.note(draw.format());
                    var vertices = mesh.vertexBuffer();
                    var metrics = RenderMetrics.sink;
                    if (metrics != null)
                        metrics.uploaded(this, layer, vertices.asReadOnlyBuffer(), draw.format(), draw.vertexCount());
                    byte[] copy = new byte[vertices.remaining()];
                    vertices.get(copy);
                    layers.add(new LayerData(RenderType.chunkBufferLayers().indexOf(layer),
                        draw.format().getVertexSize(), draw.vertexCount(), draw.indexCount(),
                        draw.mode(), draw.indexType(), copy, owners.get(layer).owners()));
                }
            });
            return checked(layers, entities, false);
        }

        @Override public void close() { memory.values().forEach(ByteBufferBuilder::close); }
    }
}
