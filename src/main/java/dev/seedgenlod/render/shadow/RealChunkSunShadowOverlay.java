package dev.seedgenlod.render.shadow;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.render.common.GlStateSnapshot;
import dev.seedgenlod.render.common.GlTextureUtils;
import dev.seedgenlod.render.common.LodShaderProgram;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.system.MemoryUtil;

import java.nio.FloatBuffer;

/**
 * Projects long-range heightfield mountain shadows from {@link TerrainSunShadowClipmap} onto
 * loaded real chunks after composite/final passes when a shader pack lacks a Sodium terrain hook.
 */
public final class RealChunkSunShadowOverlay {
    private boolean initialized = false;
    private boolean supported = true;
    private LodShaderProgram realSunShadowShader;
    private int emptyFsVao = 0;

    private int sceneColorCopyTex = 0;
    private int sceneColorW = 0;
    private int sceneColorH = 0;
    private int sceneColorFormat = 0;

    private final Matrix4f invVanillaViewProjScratch = new Matrix4f();
    private FloatBuffer projUniformScratch;

    public void render(
            @Nullable TerrainSunShadowClipmap sunShadowClipmap,
            int vanillaRealDepthTex,
            int depthWidth,
            int depthHeight,
            int irisDepthTexId,
            int irisNoHandDepthTexId,
            Matrix4f frameVanillaViewProj,
            Matrix4f vanillaProj,
            Vec3 frameCamPos,
            float taaRenderScale
    ) {
        if (!ensureReady() || realSunShadowShader == null || sunShadowClipmap == null
                || !sunShadowClipmap.isEnabledAndReady() || vanillaRealDepthTex == 0
                || depthWidth <= 0 || depthHeight <= 0) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        RenderTarget mainTarget = mc.getMainRenderTarget();
        if (mainTarget == null || mainTarget.getColorTextureId() <= 0
                || mainTarget.width <= 0 || mainTarget.height <= 0) {
            return;
        }
        int sceneColorTex = mainTarget.getColorTextureId();
        int[] colorInfo = GlTextureUtils.queryTexture2DInfo(sceneColorTex);
        if (colorInfo[0] <= 0 || colorInfo[1] <= 0 || colorInfo[2] <= 0
                || !ensureSceneColorCopyTarget(colorInfo[0], colorInfo[1], colorInfo[2])) {
            return;
        }

        int prevActive = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE3);
        int prevTex3 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE4);
        int prevTex4 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE5);
        int prevTex5 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        GL13C.glActiveTexture(prevActive);

        GlStateSnapshot saved = GlStateSnapshot.capture();
        boolean prevSrgb = GL11C.glIsEnabled(GL30C.GL_FRAMEBUFFER_SRGB);
        try {
            GL11C.glDisable(GL30C.GL_FRAMEBUFFER_SRGB);
            // Copy final mainTarget color via FBO read so unsized/driver-specific color formats always copy cleanly
            GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, mainTarget.frameBufferId);
            GL11C.glReadBuffer(GL30C.GL_COLOR_ATTACHMENT0);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, sceneColorCopyTex);
            GL11C.glCopyTexSubImage2D(GL11C.GL_TEXTURE_2D, 0, 0, 0, 0, 0, colorInfo[0], colorInfo[1]);

            mainTarget.bindWrite(false);
            GL11C.glDrawBuffer(GL30C.GL_COLOR_ATTACHMENT0);
            GL11C.glViewport(0, 0, mainTarget.width, mainTarget.height);
            RenderSystem.disableScissor();
            GL11C.glDisable(GL11C.GL_STENCIL_TEST);
            RenderSystem.colorMask(true, true, true, true);
            RenderSystem.disableBlend();
            RenderSystem.disableCull();
            RenderSystem.disableDepthTest();
            RenderSystem.depthMask(false);

            realSunShadowShader.bind();
            RenderSystem.activeTexture(GL13C.GL_TEXTURE0);
            RenderSystem.bindTexture(sceneColorCopyTex);
            GL20C.glUniform1i(realSunShadowShader.getUniformLocation("u_SceneColor"), 0);

            RenderSystem.activeTexture(GL13C.GL_TEXTURE1);
            RenderSystem.bindTexture(vanillaRealDepthTex);
            GL20C.glUniform1i(realSunShadowShader.getUniformLocation("u_VanillaRealDepth"), 1);

            boolean hasHandMask = irisDepthTexId > 0
                    && irisNoHandDepthTexId > 0
                    && GL11C.glIsTexture(irisDepthTexId)
                    && GL11C.glIsTexture(irisNoHandDepthTexId);
            GL20C.glUniform1i(realSunShadowShader.getUniformLocation("u_HasHandDepthMask"), hasHandMask ? 1 : 0);
            if (hasHandMask) {
                RenderSystem.activeTexture(GL13C.GL_TEXTURE2);
                RenderSystem.bindTexture(irisDepthTexId);
                GL20C.glUniform1i(realSunShadowShader.getUniformLocation("u_IrisCurrentDepth"), 2);

                GL13C.glActiveTexture(GL13C.GL_TEXTURE5);
                GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, irisNoHandDepthTexId);
                GL20C.glUniform1i(realSunShadowShader.getUniformLocation("u_IrisNoHandDepth"), 5);
            }

            GL13C.glActiveTexture(GL13C.GL_TEXTURE3);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, sunShadowClipmap.getVisNearTex());
            GL20C.glUniform1i(realSunShadowShader.getUniformLocation("u_SunShadowNear"), 3);

            GL13C.glActiveTexture(GL13C.GL_TEXTURE4);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, sunShadowClipmap.getVisFarTex());
            GL20C.glUniform1i(realSunShadowShader.getUniformLocation("u_SunShadowFar"), 4);

            GL20C.glUniform1f(realSunShadowShader.getUniformLocation("u_DepthScale"), taaRenderScale);

            projUniformScratch.clear();
            frameVanillaViewProj.invert(invVanillaViewProjScratch).get(projUniformScratch);
            GL20C.glUniformMatrix4fv(realSunShadowShader.getUniformLocation("u_InvVanillaViewProj"), false, projUniformScratch);
            GL20C.glUniform3f(realSunShadowShader.getUniformLocation("u_CameraPos"),
                    (float) frameCamPos.x, (float) frameCamPos.y, (float) frameCamPos.z);
            GL20C.glUniform2f(realSunShadowShader.getUniformLocation("u_ShadowNearOrigin"),
                    sunShadowClipmap.getNearOriginX(), sunShadowClipmap.getNearOriginZ());
            GL20C.glUniform2f(realSunShadowShader.getUniformLocation("u_ShadowFarOrigin"),
                    sunShadowClipmap.getFarOriginX(), sunShadowClipmap.getFarOriginZ());
            GL20C.glUniform1f(realSunShadowShader.getUniformLocation("u_ShadowNearSpan"), TerrainSunShadowClipmap.NEAR_SPAN);
            GL20C.glUniform1f(realSunShadowShader.getUniformLocation("u_ShadowFarSpan"), TerrainSunShadowClipmap.FAR_SPAN);

            GL30C.glBindVertexArray(emptyFsVao);
            GL11C.glDrawArrays(GL11C.GL_TRIANGLES, 0, 3);
            GL30C.glBindVertexArray(0);
            LodShaderProgram.unbind();
        } finally {
            GL13C.glActiveTexture(GL13C.GL_TEXTURE3);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex3);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE4);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex4);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE5);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex5);
            GL13C.glActiveTexture(prevActive);
            if (prevSrgb) {
                GL11C.glEnable(GL30C.GL_FRAMEBUFFER_SRGB);
            } else {
                GL11C.glDisable(GL30C.GL_FRAMEBUFFER_SRGB);
            }
            saved.restore(vanillaProj);
        }
    }

    private boolean ensureReady() {
        if (!supported) {
            return false;
        }
        if (initialized) {
            return true;
        }
        initialized = true;
        if (!GL.getCapabilities().OpenGL43) {
            supported = false;
            return false;
        }
        try {
            realSunShadowShader = LodShaderProgram.createGraphics(
                    "/assets/seedgenlod/shaders/common/fullscreen.vert",
                    "/assets/seedgenlod/shaders/shadow/real_sun_shadow.frag");
            emptyFsVao = GL30C.glGenVertexArrays();
            projUniformScratch = MemoryUtil.memAllocFloat(16);
            return true;
        } catch (Throwable t) {
            supported = false;
            SeedgenLodMod.LOGGER.warn("Disabling real-chunk sun shadow overlay cleanly", t);
            destroy();
            supported = false;
            return false;
        }
    }

    private boolean ensureSceneColorCopyTarget(int w, int h, int internalFormat) {
        int sizedFormat = (internalFormat == GL11C.GL_RGBA) ? GL11C.GL_RGBA8 : internalFormat;
        if (sceneColorCopyTex != 0 && sceneColorW == w && sceneColorH == h && sceneColorFormat == sizedFormat) {
            return true;
        }
        releaseTargets();
        int fmt = GL11C.GL_RGBA;
        int type = (sizedFormat == GL30C.GL_RGBA16F) ? GL30C.GL_HALF_FLOAT : GL11C.GL_UNSIGNED_BYTE;
        int tex = GL11C.glGenTextures();
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, tex);
        GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, sizedFormat, w, h, 0, fmt, type, 0L);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_S, GL12C.GL_CLAMP_TO_EDGE);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_T, GL12C.GL_CLAMP_TO_EDGE);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, 0);
        sceneColorCopyTex = tex;
        sceneColorW = w;
        sceneColorH = h;
        sceneColorFormat = sizedFormat;
        return true;
    }

    public void releaseTargets() {
        if (sceneColorCopyTex != 0) {
            GL11C.glDeleteTextures(sceneColorCopyTex);
            sceneColorCopyTex = 0;
        }
        sceneColorW = 0;
        sceneColorH = 0;
        sceneColorFormat = 0;
    }

    public void destroy() {
        releaseTargets();
        if (realSunShadowShader != null) {
            realSunShadowShader.destroy();
            realSunShadowShader = null;
        }
        if (emptyFsVao != 0) {
            GL30C.glDeleteVertexArrays(emptyFsVao);
            emptyFsVao = 0;
        }
        if (projUniformScratch != null) {
            MemoryUtil.memFree(projUniformScratch);
            projUniformScratch = null;
        }
        initialized = false;
    }
}
