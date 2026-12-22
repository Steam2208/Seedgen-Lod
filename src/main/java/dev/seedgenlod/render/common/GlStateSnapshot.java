package dev.seedgenlod.render.common;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexSorting;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.system.MemoryStack;

import java.nio.ByteBuffer;

/**
 * Captures and restores the OpenGL framebuffer, program, VAO, texture units 0-3, depth/blend/cull/scissor/stencil
 * state, color write mask, and projection matrix around isolated offscreen or overlay render passes.
 */
public record GlStateSnapshot(
        int drawFbo, int readFbo, int program, int vao, int activeTex,
        int tex0, int tex1, int tex2, int tex3,
        int depthFunc, boolean depthTest, boolean depthMask, boolean cullFace, boolean blend,
        boolean scissorTest, boolean stencilTest,
        boolean colorMaskR, boolean colorMaskG, boolean colorMaskB, boolean colorMaskA,
        int[] viewport
) {
    public static GlStateSnapshot capture() {
        int[] vp = new int[4];
        GL11C.glGetIntegerv(GL11C.GL_VIEWPORT, vp);
        boolean maskR;
        boolean maskG;
        boolean maskB;
        boolean maskA;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer colorMask = stack.malloc(4);
            GL11C.glGetBooleanv(GL11C.GL_COLOR_WRITEMASK, colorMask);
            maskR = colorMask.get(0) != 0;
            maskG = colorMask.get(1) != 0;
            maskB = colorMask.get(2) != 0;
            maskA = colorMask.get(3) != 0;
        }
        int curActive = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        RenderSystem.activeTexture(GL13C.GL_TEXTURE0);
        int t0 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        RenderSystem.activeTexture(GL13C.GL_TEXTURE1);
        int t1 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        RenderSystem.activeTexture(GL13C.GL_TEXTURE2);
        int t2 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        RenderSystem.activeTexture(GL13C.GL_TEXTURE3);
        int t3 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        RenderSystem.activeTexture(curActive);
        return new GlStateSnapshot(
                GL11C.glGetInteger(GL30C.GL_DRAW_FRAMEBUFFER_BINDING),
                GL11C.glGetInteger(GL30C.GL_READ_FRAMEBUFFER_BINDING),
                GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM),
                GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING),
                curActive,
                t0, t1, t2, t3,
                GL11C.glGetInteger(GL11C.GL_DEPTH_FUNC),
                GL11C.glIsEnabled(GL11C.GL_DEPTH_TEST),
                GL11C.glGetBoolean(GL11C.GL_DEPTH_WRITEMASK),
                GL11C.glIsEnabled(GL11C.GL_CULL_FACE),
                GL11C.glIsEnabled(GL11C.GL_BLEND),
                GL11C.glIsEnabled(GL11C.GL_SCISSOR_TEST),
                GL11C.glIsEnabled(GL11C.GL_STENCIL_TEST),
                maskR, maskG, maskB, maskA,
                vp
        );
    }

    public void restore(Matrix4f vanillaProj) {
        RenderSystem.setProjectionMatrix(vanillaProj, VertexSorting.DISTANCE_TO_ORIGIN);
        GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, drawFbo);
        GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, readFbo);
        GL11C.glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
        GL20C.glUseProgram(program);
        GL30C.glBindVertexArray(vao);
        RenderSystem.activeTexture(GL13C.GL_TEXTURE0);
        RenderSystem.bindTexture(0);
        RenderSystem.bindTexture(tex0);
        RenderSystem.activeTexture(GL13C.GL_TEXTURE1);
        RenderSystem.bindTexture(0);
        RenderSystem.bindTexture(tex1);
        RenderSystem.activeTexture(GL13C.GL_TEXTURE2);
        RenderSystem.bindTexture(0);
        RenderSystem.bindTexture(tex2);
        RenderSystem.activeTexture(GL13C.GL_TEXTURE3);
        RenderSystem.bindTexture(0);
        RenderSystem.bindTexture(tex3);
        RenderSystem.activeTexture(activeTex);
        RenderSystem.depthFunc(depthFunc);
        if (depthTest) RenderSystem.enableDepthTest(); else RenderSystem.disableDepthTest();
        RenderSystem.depthMask(depthMask);
        if (cullFace) RenderSystem.enableCull(); else RenderSystem.disableCull();
        if (blend) RenderSystem.enableBlend(); else RenderSystem.disableBlend();
        if (scissorTest) GL11C.glEnable(GL11C.GL_SCISSOR_TEST); else RenderSystem.disableScissor();
        if (stencilTest) GL11C.glEnable(GL11C.GL_STENCIL_TEST); else GL11C.glDisable(GL11C.GL_STENCIL_TEST);
        RenderSystem.colorMask(colorMaskR, colorMaskG, colorMaskB, colorMaskA);
    }
}

