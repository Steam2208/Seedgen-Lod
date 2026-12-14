package dev.seedgenlod.render.common;

import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL14C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL43C;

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

    /** Allocates a nearest-filtered 2D depth/stencil texture matching {@code internalFormat}. */
    public static int createMatchingDepthTexture(int w, int h, int internalFormat) {
        boolean depthStencil24 = internalFormat == GL30C.GL_DEPTH24_STENCIL8;
        boolean depthStencil32f = internalFormat == GL30C.GL_DEPTH32F_STENCIL8;
        int uploadFmt = (depthStencil24 || depthStencil32f) ? GL30C.GL_DEPTH_STENCIL : GL11C.GL_DEPTH_COMPONENT;
        int uploadType = depthStencil24 ? GL30C.GL_UNSIGNED_INT_24_8
                : (depthStencil32f ? GL30C.GL_FLOAT_32_UNSIGNED_INT_24_8_REV
                : (internalFormat == GL30C.GL_DEPTH_COMPONENT32F ? GL11C.GL_FLOAT : GL11C.GL_UNSIGNED_INT));
        int tex = GL11C.glGenTextures();
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, tex);
        GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, internalFormat, w, h, 0, uploadFmt, uploadType, 0L);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_S, GL12C.GL_CLAMP_TO_EDGE);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_T, GL12C.GL_CLAMP_TO_EDGE);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL14C.GL_TEXTURE_COMPARE_MODE, GL11C.GL_NONE);
        if (depthStencil24 || depthStencil32f) {
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL43C.GL_DEPTH_STENCIL_TEXTURE_MODE, GL11C.GL_DEPTH_COMPONENT);
        }
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, 0);
        return tex;
    }
}

