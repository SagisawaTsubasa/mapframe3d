package dev.mapframe3d.client;

import com.mojang.blaze3d.platform.TextureUtil;
import java.util.function.IntSupplier;
import java.nio.ByteBuffer;
import org.lwjgl.system.MemoryStack;
import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL13.*;
import static org.lwjgl.opengl.GL20.*;

/** Scoped overrides after ShaderInstance.apply (Iris binds its dynamic samplers there).
 * Raw GL calls here must be paired: neither the game's state cache nor the pack owns
 * these temporary bindings. No replacement of the diffuse sheet or light map. */
final class TerrainMaterials implements AutoCloseable {
    private final int[] neutral = new int[2];
    private final int[] previous = new int[2];
    private final int[] units = new int[2];

    long bytes() {
        return (neutral[0] == 0 ? 0L : 4L) + (neutral[1] == 0 ? 0L : 4L);
    }

    static boolean safeSampler(int unit, int limit, int other) {
        return unit > 2 && unit < limit && unit != other;
    }

    int draw(IntSupplier submit) {
        int program = glGetInteger(GL_CURRENT_PROGRAM);
        if (program == 0) return submit.getAsInt();
        int time = glGetUniformLocation(program, "frameTimeCounter");
        int normal = glGetUniformLocation(program, "normals");
        int specular = glGetUniformLocation(program, "specular");
        float clock = time < 0 ? 0 : glGetUniformf(program, time);
        int active = glGetInteger(GL_ACTIVE_TEXTURE);
        int count = 0;
        try {
            if (time >= 0) glUniform1f(time, 0);
            if (normal >= 0 || specular >= 0) {
                int limit = glGetInteger(GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS);
                int n = normal < 0 ? -1 : glGetUniformi(program, normal);
                int s = specular < 0 ? -1 : glGetUniformi(program, specular);
                for (int i = 0; i < 2; i++) {
                    int unit = i == 0 ? n : s;
                    if (!safeSampler(unit, limit, i == 0 ? s : n)) continue;
                    glActiveTexture(GL_TEXTURE0 + unit);
                    units[count] = unit;
                    previous[count++] = glGetInteger(GL_TEXTURE_BINDING_2D);
                    if (neutral[i] == 0) neutral[i] = create(i == 0);
                    glBindTexture(GL_TEXTURE_2D, neutral[i]);
                }
            }
            return submit.getAsInt();
        } finally {
            while (count > 0) {
                glActiveTexture(GL_TEXTURE0 + units[--count]);
                glBindTexture(GL_TEXTURE_2D, previous[count]);
            }
            glActiveTexture(active);
            if (time >= 0) glUniform1f(time, clock);
        }
    }

    private static int create(boolean normal) {
        int id = TextureUtil.generateTextureId();
        try (var stack = MemoryStack.stackPush()) {
            ByteBuffer pixel = stack.malloc(4);
            if (normal) pixel.put((byte)128).put((byte)128).put((byte)255).put((byte)255);
            else pixel.putInt(0);
            glBindTexture(GL_TEXTURE_2D, id);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, 1, 1, 0, GL_RGBA, GL_UNSIGNED_BYTE, pixel.flip());
            return id;
        }
    }

    @Override public void close() {
        for (int i = 0; i < neutral.length; i++) {
            if (neutral[i] != 0) TextureUtil.releaseTextureId(neutral[i]);
            neutral[i] = 0;
        }
    }
}
