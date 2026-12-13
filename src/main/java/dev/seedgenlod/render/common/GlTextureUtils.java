package dev.seedgenlod.render.common;

import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL30C;

/** Small OpenGL 2D texture helpers shared by render pipelines without cross-pipeline coupling. */
public final class GlTextureUtils {
    private GlTextureUtils() {
    }

    /** @return {@code {width, height, internalFormat}} for level 0 of {@code texId}. */
    public static int[] queryTexture2DInfo(int texId) {
        int prevTex = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, texId);
        int w = GL11C.glGetTexLevelParameteri(GL11C.GL_TEXTURE_2D, 0, GL11C.GL_TEXTURE_WIDTH);
        int h = GL11C.glGetTexLevelParameteri(GL11C.GL_TEXTURE_2D, 0, GL11C.GL_TEXTURE_HEIGHT);
        int fmt = GL11C.glGetTexLevelParameteri(GL11C.GL_TEXTURE_2D, 0, GL30C.GL_TEXTURE_INTERNAL_FORMAT);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex);
        return new int[]{w, h, fmt};
    }
}

