package dev.mapframe3d.client;

import com.mojang.blaze3d.vertex.VertexFormatElement;
import com.mojang.logging.LogUtils;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryStack;
import static org.lwjgl.opengl.GL30.*;

/** Narrow off-screen view of the selected board. No world pass, Iris pipeline,
 * mesh upload or second terrain sort. The camera and depth range stay fixed. */
final class OpticalLens implements AutoCloseable {
    record View(MapPointer.Hit hit, Vec3 camera, Matrix4f clip) {}
    record Board(Vector3f eye, Map<RenderType,TerrainMesh.Layer> slots, int page, Map<Integer,String> live,
                 Object publication) {}
    // Retain only an identity token, never the board or its buffers.
    record Frame(View view, Object publication, int width, int height, double zoom) {}
    private Frame cached;
    private boolean reused;
    boolean reused() { return reused; }

    static Matrix4f projection(Matrix4f clip, int width, int height, int side, double zoom, Vector3f eye) {
        return new Matrix4f().scaling((float)(zoom * width / side), (float)(zoom * height / side), 1)
            .mul(clip).translate(-eye.x, -eye.y, -eye.z);
    }

    private static final String VERTEX = """
        #version 150
        in vec3 position;
        in vec4 color;
        in vec2 uv;
        uniform mat4 clip;
        uniform vec3 eye;
        out vec3 relative;
        out vec4 tint;
        out vec2 tex;
        void main() {
            gl_Position = clip * vec4(position, 1.0);
            relative = position - eye;
            tint = color;
            tex = uv;
        }
        """;
    private static final String FRAGMENT = """
        #version 150
        in vec3 relative;
        in vec4 tint;
        in vec2 tex;
        uniform sampler2D sheet;
        uniform vec3 low;
        uniform vec3 high;
        uniform float cutoff;
        out vec4 pixel;
        void main() {
            vec4 sampleColor = texture(sheet, tex) * tint;
            if (sampleColor.a < cutoff) discard;
            vec3 inside = min(relative - low, high - relative);
            vec3 edge = step(inside, max(fwidth(relative), vec3(0.00001)));
            if (all(greaterThanEqual(inside, vec3(-0.00001))) && dot(edge, vec3(1.0)) >= 2.0)
                sampleColor = vec4(1.0, 0.7, 0.1, 1.0);
            pixel = sampleColor;
        }
        """;

    private int program, depth, size;
    private int clipLocation, eyeLocation, lowLocation, highLocation, cutoffLocation;
    private boolean failed;

    long bytes() { return 4L * size * size; }

    private void attach(int type, String source) {
        int shader = glCreateShader(type);
        try {
            glShaderSource(shader, source);
            glCompileShader(shader);
            if (glGetShaderi(shader, GL_COMPILE_STATUS) == 0)
                throw new IllegalStateException(glGetShaderInfoLog(shader));
            glAttachShader(program, shader);
        } finally {
            glDeleteShader(shader);
        }
    }

    private void prepare(int side) {
        var format = LodStore.format(RenderType.solid());
        if (format == null || format.getOffset(VertexFormatElement.POSITION) != 0
                || format.getOffset(VertexFormatElement.COLOR) != 12 || format.getOffset(VertexFormatElement.UV0) != 16)
            throw new IllegalStateException("Unsupported board vertex format");
        program = glCreateProgram();
        attach(GL_VERTEX_SHADER, VERTEX);
        attach(GL_FRAGMENT_SHADER, FRAGMENT);
        glBindAttribLocation(program, 0, "position");
        glBindAttribLocation(program, 1, "color");
        glBindAttribLocation(program, 2, "uv");
        glLinkProgram(program);
        if (glGetProgrami(program, GL_LINK_STATUS) == 0)
            throw new IllegalStateException(glGetProgramInfoLog(program));
        clipLocation = glGetUniformLocation(program, "clip");
        eyeLocation = glGetUniformLocation(program, "eye");
        lowLocation = glGetUniformLocation(program, "low");
        highLocation = glGetUniformLocation(program, "high");
        cutoffLocation = glGetUniformLocation(program, "cutoff");
        depth = glGenRenderbuffers();
        glBindRenderbuffer(GL_RENDERBUFFER, depth);
        glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH_COMPONENT24, side, side);
        glFramebufferRenderbuffer(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, depth);
        if (glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
            throw new IllegalStateException("Incomplete pointer depth attachment");
        size = side;
    }

    // Capture owns DRAW, READ, renderbuffer and scissor. Raw GL changes below
    // are paired so the game's cached render state still matches on return.
    int render(View view, int width, int height, int side, double zoom) {
        var previousFrame = cached;
        cached = null; // A digital blit overwrites the same attachment.
        reused = false;
        if (view == null || failed) return 0;
        var board = TerrainRenderer.lensBoard(view.hit, view.camera);
        if (board == null) return 0;
        var frame = board.page != 0 && board.live.isEmpty()
            ? new Frame(view, board.publication, width, height, zoom) : null;
        if (frame != null && frame.equals(previousFrame)) {
            cached = frame;
            reused = true;
            return 0;
        }
        if (program == 0) {
            try {
                prepare(side);
            } catch (RuntimeException failure) {
                LogUtils.getLogger().warn("Pointer using screen magnification", failure);
                glFramebufferRenderbuffer(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, 0);
                close();
                failed = true;
                return 0;
            }
        }
        var clip = projection(view.clip, width, height, side, zoom, board.eye);
        var box = view.hit.bounds().move(-view.camera.x, -view.camera.y, -view.camera.z);
        var layers = RenderType.chunkBufferLayers();
        int atlas = Minecraft.getInstance().getTextureManager().getTexture(InventoryMenu.BLOCK_ATLAS).getId();
        try (var stack = MemoryStack.stackPush()) {
            var viewport = stack.mallocInt(4);
            glGetIntegerv(GL_VIEWPORT, viewport);
            int previous = glGetInteger(GL_CURRENT_PROGRAM), vao = glGetInteger(GL_VERTEX_ARRAY_BINDING);
            int func = glGetInteger(GL_DEPTH_FUNC), active = glGetInteger(GL_ACTIVE_TEXTURE);
            boolean test = glIsEnabled(GL_DEPTH_TEST), mask = glGetBoolean(GL_DEPTH_WRITEMASK);
            boolean cull = glIsEnabled(GL_CULL_FACE), blend = glIsEnabled(GL_BLEND);
            int src = glGetInteger(GL_BLEND_SRC_RGB), dst = glGetInteger(GL_BLEND_DST_RGB);
            int srcAlpha = glGetInteger(GL_BLEND_SRC_ALPHA), dstAlpha = glGetInteger(GL_BLEND_DST_ALPHA);
            if (glGetInteger(GL_CULL_FACE_MODE) != GL_BACK || glGetInteger(GL_FRONT_FACE) != GL_CCW) return 0;
            glActiveTexture(GL_TEXTURE0);
            int texture = glGetInteger(GL_TEXTURE_BINDING_2D);
            try {
                glViewport(0, 0, side, side);
                glEnable(GL_DEPTH_TEST);
                glDepthFunc(GL_LEQUAL);
                glDepthMask(true);
                glEnable(GL_CULL_FACE);
                glClearBufferfv(GL_DEPTH, 0, stack.floats(1f));
                glClearBufferfv(GL_COLOR, 0, stack.floats(.08f, .09f, .11f, 1f));
                glUseProgram(program);
                glUniformMatrix4fv(clipLocation, false, clip.get(stack.mallocFloat(16)));
                glUniform3f(eyeLocation, board.eye.x, board.eye.y, board.eye.z);
                glUniform3f(lowLocation, (float)box.minX, (float)box.minY, (float)box.minZ);
                glUniform3f(highLocation, (float)box.maxX, (float)box.maxY, (float)box.maxZ);
                int quads = 0;
                for (int i = 0; i < layers.size(); i++) {
                    var layer = layers.get(i);
                    var part = board.slots.get(layer);
                    if (part == null) continue;
                    glBindTexture(GL_TEXTURE_2D, board.page == 0 || board.live.containsKey(i) ? atlas : board.page);
                    if (layer.sortOnUpload()) {
                        glEnable(GL_BLEND);
                        glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
                        glUniform1f(cutoffLocation, .01f);
                    } else {
                        glDisable(GL_BLEND);
                        glUniform1f(cutoffLocation, layer == RenderType.solid() ? 0 : .1f);
                    }
                    quads += part.drawLens(clip);
                }
                if (quads > 0) cached = frame;
                return quads;
            } finally {
                glBindVertexArray(vao);
                glUseProgram(previous);
                glBindTexture(GL_TEXTURE_2D, texture);
                glActiveTexture(active);
                glBlendFuncSeparate(src, dst, srcAlpha, dstAlpha);
                if (blend) glEnable(GL_BLEND); else glDisable(GL_BLEND);
                if (!cull) glDisable(GL_CULL_FACE);
                glDepthFunc(func);
                glDepthMask(mask);
                if (!test) glDisable(GL_DEPTH_TEST);
                glViewport(viewport.get(0), viewport.get(1), viewport.get(2), viewport.get(3));
            }
        }
    }

    @Override public void close() {
        if (program != 0) glDeleteProgram(program);
        if (depth != 0) glDeleteRenderbuffers(depth);
        program = depth = size = 0;
        cached = null;
        reused = false;
        failed = false;
    }
}
