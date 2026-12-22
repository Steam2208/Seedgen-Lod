package dev.seedgenlod.render.common;

import dev.seedgenlod.SeedgenLodMod;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL43C;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Compiles and manages OpenGL shader programs (graphics + compute) from mod resources.
 */
public final class LodShaderProgram {
    private final int programId;

    private LodShaderProgram(int programId) {
        this.programId = programId;
    }

    public static LodShaderProgram createGraphics(String vertPath, String fragPath) {
        int vert = compileShader(GL20C.GL_VERTEX_SHADER, vertPath);
        int frag = 0;
        int program = 0;
        try {
            frag = compileShader(GL20C.GL_FRAGMENT_SHADER, fragPath);
            program = GL20C.glCreateProgram();
            GL20C.glAttachShader(program, vert);
            GL20C.glAttachShader(program, frag);
            GL20C.glLinkProgram(program);

            if (GL20C.glGetProgrami(program, GL20C.GL_LINK_STATUS) == GL20C.GL_FALSE) {
                String log = GL20C.glGetProgramInfoLog(program);
                GL20C.glDeleteProgram(program);
                program = 0;
                throw new IllegalStateException("Failed to link graphics shader: " + log);
            }
            return new LodShaderProgram(program);
        } catch (RuntimeException e) {
            if (program != 0) {
                GL20C.glDeleteProgram(program);
            }
            throw e;
        } finally {
            GL20C.glDeleteShader(vert);
            if (frag != 0) {
                GL20C.glDeleteShader(frag);
            }
        }
    }

    public static LodShaderProgram createCompute(String compPath) {
        int comp = compileShader(GL43C.GL_COMPUTE_SHADER, compPath);
        int program = GL20C.glCreateProgram();
        GL20C.glAttachShader(program, comp);
        GL20C.glLinkProgram(program);

        if (GL20C.glGetProgrami(program, GL20C.GL_LINK_STATUS) == GL20C.GL_FALSE) {
            String log = GL20C.glGetProgramInfoLog(program);
            GL20C.glDeleteProgram(program);
            GL20C.glDeleteShader(comp);
            throw new IllegalStateException("Failed to link compute shader: " + log);
        }

        GL20C.glDeleteShader(comp);
        return new LodShaderProgram(program);
    }

    private static int compileShader(int type, String resourcePath) {
        String source = loadResource(resourcePath);
        int shader = GL20C.glCreateShader(type);
        GL20C.glShaderSource(shader, source);
        GL20C.glCompileShader(shader);
        if (GL20C.glGetShaderi(shader, GL20C.GL_COMPILE_STATUS) == GL20C.GL_FALSE) {
            String log = GL20C.glGetShaderInfoLog(shader);
            GL20C.glDeleteShader(shader);
            throw new IllegalStateException("Failed to compile shader " + resourcePath + ": " + log);
        }
        return shader;
    }

    private static String loadResource(String path) {
        try (InputStream in = LodShaderProgram.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("Shader resource not found: " + path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            SeedgenLodMod.LOGGER.error("Failed to read shader resource {}", path, e);
            throw new IllegalStateException(e);
        }
    }

    public void bind() {
        GL20C.glUseProgram(programId);
    }

    public static void unbind() {
        GL20C.glUseProgram(0);
    }

    public int getUniformLocation(String name) {
        return GL20C.glGetUniformLocation(programId, name);
    }

    public void destroy() {
        GL20C.glDeleteProgram(programId);
    }
}

