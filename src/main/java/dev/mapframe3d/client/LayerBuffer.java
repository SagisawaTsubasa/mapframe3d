package dev.mapframe3d.client;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.VertexFormat;
import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL15.*;

/** One VAO/VBO per board layer. Allocate once, fill contiguous ranges over
 * several frames, and use the same format and quad indices as VertexBuffer. */
final class LayerBuffer implements AutoCloseable {
    private final int vao = GlStateManager._glGenVertexArrays();
    private final int vertices = GlStateManager._glGenBuffers();
    private final int indices;
    private int waterIndices;
    private boolean closed;
    private final int count;
    private final MemoryUsage.Geometry allocation;

    long bytes() { return allocation.bytes(); }
    private final VertexFormat.IndexType indexType;

    LayerBuffer(VertexFormat format, int vertexCount, boolean sorted) {
        allocation = new MemoryUsage.Geometry(vertexCount,format.getVertexSize());
        count = VertexFormat.Mode.QUADS.indexCount(vertexCount);
        indexType = VertexFormat.IndexType.least(vertexCount);
        indices = sorted ? GlStateManager._glGenBuffers() : 0;
        int previous = glGetInteger(GL_ARRAY_BUFFER_BINDING);
        try {
            bind();
            GlStateManager._glBindBuffer(GL_ARRAY_BUFFER, vertices);
            format.setupBufferState();
            GlStateManager._glBufferData(GL_ARRAY_BUFFER, (long)vertexCount * format.getVertexSize(), GL_STATIC_DRAW);
            if (sorted) GlStateManager._glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, indices);
            else RenderSystem.getSequentialBuffer(VertexFormat.Mode.QUADS).bind(count);
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        } finally {
            GlStateManager._glBindBuffer(GL_ARRAY_BUFFER, previous);
        }
    }

    void bind() {
        BufferUploader.invalidate();
        GlStateManager._glBindVertexArray(vao);
    }

    void write(byte[] data, int offset, int length, UploadBudget budget) {
        var chunk = budget.staging(length).put(data, offset, length).flip();
        int previous = glGetInteger(GL_ARRAY_BUFFER_BINDING);
        try {
            GlStateManager._glBindBuffer(GL_ARRAY_BUFFER, vertices);
            glBufferSubData(GL_ARRAY_BUFFER, offset, chunk);
        } finally {
            GlStateManager._glBindBuffer(GL_ARRAY_BUFFER, previous);
        }
        RenderMetrics.uploadedBytes(length, 0);
    }

    void uploadIndexBuffer(ByteBufferBuilder.Result data) {
        try (data) {
            bind();
            var bytes = data.byteBuffer();
            int capacity = bytes.remaining();
            RenderSystem.glBufferData(GL_ELEMENT_ARRAY_BUFFER, bytes, GL_DYNAMIC_DRAW);
            allocation.allocateIndex(capacity, false);
        }
    }

    void draw() {
        var type = indices == 0 ? RenderSystem.getSequentialBuffer(VertexFormat.Mode.QUADS).type() : indexType;
        RenderSystem.drawElements(GL_TRIANGLES, count, type.asGLType);
    }

    int writeIndices(byte[] bytes, int offset, int length, UploadBudget budget, boolean filtered) {
        int size = budget.take(length - offset, 6 * indexType.bytes);
        if (size == 0) return 0;
        var chunk = budget.staging(size).put(bytes, offset, size).flip();
        if (filtered && waterIndices == 0) waterIndices = GlStateManager._glGenBuffers();
        bind();
        GlStateManager._glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, filtered ? waterIndices : indices);
        try {
            if (offset == 0) {
                GlStateManager._glBufferData(GL_ELEMENT_ARRAY_BUFFER, (long)length, GL_DYNAMIC_DRAW);
                allocation.allocateIndex(length, filtered);
            }
            glBufferSubData(GL_ELEMENT_ARRAY_BUFFER, offset, chunk);
        } finally {
            if (filtered) GlStateManager._glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, indices);
        }
        RenderMetrics.indexUpload(size);
        return size;
    }

    void drawWater(int quads) {
        if (quads == 0) return;
        GlStateManager._glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, waterIndices);
        try {
            RenderSystem.drawElements(GL_TRIANGLES, quads * 6, indexType.asGLType);
        } finally {
            GlStateManager._glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, indices);
        }
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        allocation.clear();
        RenderSystem.glDeleteVertexArrays(vao);
        RenderSystem.glDeleteBuffers(vertices);
        if (indices != 0) RenderSystem.glDeleteBuffers(indices);
        if (waterIndices != 0) RenderSystem.glDeleteBuffers(waterIndices);
    }
}
