package dev.seedgenlod.compat.iris;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.seedgenlod.render.common.GlTextureUtils;
import dev.seedgenlod.render.common.LodShaderProgram;
import net.minecraft.client.Minecraft;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL14C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL43C;

/**
 * Manages Iris universal G-buffer depth targets, depth masking ({@code iris_depth_mask.frag}),
 * and depth reprojection ({@code iris_depth_transfer.frag}) so {@link IrisLodRenderer} stays focused
 * on quad expansion and Iris shader invocation.
 */
final class IrisDepthStage {
    private LodShaderProgram depthMaskShader;
    private LodShaderProgram depthTransferShader;
    private int emptyFsVao = 0;

    private int lodDepthFbo = 0;
    private int lodDepthTex = 0;
    private int lodSolidDepthTex = 0;
    private int postLodOpaqueDepthTex = 0;
    private int vanillaRealDepthTex = 0;
    private int transferFbo = 0;
    private int attachedTransferDepthTex = 0;
    private int depthWidth = 0;
    private int depthHeight = 0;
    private int irisDepthFormat = 0;
    private int lastIrisDepthTexId = 0;
    private int lastIrisNoHandDepthTexId = 0;

    void init() {
        depthMaskShader = LodShaderProgram.createGraphics(
                "/assets/seedgenlod/shaders/common/fullscreen.vert",
                "/assets/seedgenlod/shaders/iris/iris_depth_mask.frag");
        depthTransferShader = LodShaderProgram.createGraphics(
                "/assets/seedgenlod/shaders/common/fullscreen.vert",
                "/assets/seedgenlod/shaders/iris/iris_depth_transfer.frag");
        emptyFsVao = GL30C.glGenVertexArrays();
    }

    boolean ensureTargets(int w, int h, int irisFmt) {
        if (lodDepthFbo != 0 && w == depthWidth && h == depthHeight && irisFmt == irisDepthFormat) {
            return true;
        }
        releaseTargets();
        lodDepthTex = createDepth32fTexture(w, h);
        lodSolidDepthTex = createDepth32fTexture(w, h);
        postLodOpaqueDepthTex = createMatchingDepthTexture(w, h, irisFmt);
        vanillaRealDepthTex = createMatchingDepthTexture(w, h, irisFmt);
        lodDepthFbo = GL30C.glGenFramebuffers();
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, lodDepthFbo);
        GL30C.glFramebufferTexture2D(GL30C.GL_FRAMEBUFFER, GL30C.GL_DEPTH_ATTACHMENT, GL11C.GL_TEXTURE_2D, lodDepthTex, 0);
        GL11C.glDrawBuffer(GL11C.GL_NONE);
        GL11C.glReadBuffer(GL11C.GL_NONE);
        boolean ok = GL30C.glCheckFramebufferStatus(GL30C.GL_FRAMEBUFFER) == GL30C.GL_FRAMEBUFFER_COMPLETE;
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
        if (!ok) {
            releaseTargets();
            return false;
        }
        depthWidth = w;
        depthHeight = h;
        irisDepthFormat = irisFmt;
        return true;
    }

    void snapshotVanillaRealDepth(int irisDepthTex, int w, int h) {
        GL43C.glCopyImageSubData(
                irisDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                vanillaRealDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                w, h, 1
        );
    }

    void snapshotSolidLodDepth(int w, int h) {
        GL43C.glCopyImageSubData(
                lodDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                lodSolidDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                w, h, 1
        );
    }

    void runMaskPass(int mode, int vanDepthTex, int vanSolidTex, int prevLodSolidTex, float lodNear, float lodFar) {
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, lodDepthFbo);
        GL11C.glViewport(0, 0, depthWidth, depthHeight);
        RenderSystem.disableScissor();
        GL11C.glDisable(GL11C.GL_STENCIL_TEST);
        RenderSystem.colorMask(false, false, false, false);
        RenderSystem.disableBlend();
        RenderSystem.disableCull();
        RenderSystem.enableDepthTest();
        RenderSystem.depthFunc(GL11C.GL_ALWAYS);
        RenderSystem.depthMask(true);

        depthMaskShader.bind();
        GL20C.glUniform1i(depthMaskShader.getUniformLocation("u_Mode"), mode);
        GL20C.glUniform1f(depthMaskShader.getUniformLocation("u_LodNear"), lodNear);
        GL20C.glUniform1f(depthMaskShader.getUniformLocation("u_LodFar"), lodFar);
        GL20C.glUniform1f(depthMaskShader.getUniformLocation("u_VanNear"), 0.05f);
        GL20C.glUniform1f(depthMaskShader.getUniformLocation("u_VanFar"), Minecraft.getInstance().gameRenderer.getDepthFar());

        RenderSystem.activeTexture(GL13C.GL_TEXTURE0);
        RenderSystem.bindTexture(vanDepthTex);
        GL20C.glUniform1i(depthMaskShader.getUniformLocation("u_VanillaDepth"), 0);

        RenderSystem.activeTexture(GL13C.GL_TEXTURE1);
        RenderSystem.bindTexture(vanSolidTex);
        GL20C.glUniform1i(depthMaskShader.getUniformLocation("u_VanillaSolidDepth"), 1);

        RenderSystem.activeTexture(GL13C.GL_TEXTURE2);
        RenderSystem.bindTexture(prevLodSolidTex);
        GL20C.glUniform1i(depthMaskShader.getUniformLocation("u_PrevLodSolidDepth"), 2);

        GL30C.glBindVertexArray(emptyFsVao);
        GL11C.glDrawArrays(GL11C.GL_TRIANGLES, 0, 3);
        GL30C.glBindVertexArray(0);
        LodShaderProgram.unbind();
        RenderSystem.activeTexture(GL13C.GL_TEXTURE0);
        RenderSystem.colorMask(true, true, true, true);
    }

    void runTransferPass(int irisDepthTex, int width, int height, float srcNear, float srcFar, float lodHorizon) {
        if (transferFbo == 0) {
            transferFbo = GL30C.glGenFramebuffers();
            attachedTransferDepthTex = 0;
        }
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, transferFbo);
        if (attachedTransferDepthTex != irisDepthTex) {
            GL30C.glFramebufferTexture2D(GL30C.GL_FRAMEBUFFER, GL30C.GL_DEPTH_ATTACHMENT, GL11C.GL_TEXTURE_2D, irisDepthTex, 0);
            GL11C.glDrawBuffer(GL11C.GL_NONE);
            GL11C.glReadBuffer(GL11C.GL_NONE);
            attachedTransferDepthTex = irisDepthTex;
        }
        if (GL30C.glCheckFramebufferStatus(GL30C.GL_FRAMEBUFFER) != GL30C.GL_FRAMEBUFFER_COMPLETE) {
            return;
        }

        float vanFar = Minecraft.getInstance().gameRenderer.getDepthFar();

        GL11C.glViewport(0, 0, width, height);
        RenderSystem.disableScissor();
        GL11C.glDisable(GL11C.GL_STENCIL_TEST);
        RenderSystem.colorMask(false, false, false, false);
        RenderSystem.disableBlend();
        RenderSystem.disableCull();
        RenderSystem.enableDepthTest();
        RenderSystem.depthFunc(GL11C.GL_LEQUAL);
        RenderSystem.depthMask(true);

        depthTransferShader.bind();
        RenderSystem.activeTexture(GL13C.GL_TEXTURE0);
        RenderSystem.bindTexture(lodDepthTex);
        GL20C.glUniform1i(depthTransferShader.getUniformLocation("u_LodDepth"), 0);
        GL20C.glUniform1f(depthTransferShader.getUniformLocation("u_LodNear"), srcNear);
        GL20C.glUniform1f(depthTransferShader.getUniformLocation("u_LodFar"), srcFar);
        GL20C.glUniform1f(depthTransferShader.getUniformLocation("u_VanNear"), 0.05f);
        GL20C.glUniform1f(depthTransferShader.getUniformLocation("u_VanFar"), vanFar);
        GL20C.glUniform1f(depthTransferShader.getUniformLocation("u_LodHorizon"), lodHorizon);

        GL30C.glBindVertexArray(emptyFsVao);
        GL11C.glDrawArrays(GL11C.GL_TRIANGLES, 0, 3);
        GL30C.glBindVertexArray(0);
        LodShaderProgram.unbind();
        RenderSystem.colorMask(true, true, true, true);
    }

    void syncPostOpaqueDepthTargets(int irisDepthTex, int noTranslucentsDepthTex, int w, int h, int irisFmt) {
        if (noTranslucentsDepthTex > 0
                && noTranslucentsDepthTex != irisDepthTex
                && GL11C.glIsTexture(noTranslucentsDepthTex)) {
            int[] ntDims = GlTextureUtils.queryTexture2DInfo(noTranslucentsDepthTex);
            if (ntDims[0] == w && ntDims[1] == h && ntDims[2] == irisFmt) {
                GL43C.glCopyImageSubData(
                        irisDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                        noTranslucentsDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                        w, h, 1
                );
            }
        }
        GL43C.glCopyImageSubData(
                irisDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                postLodOpaqueDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                w, h, 1
        );
    }

    void setIrisDepthHistory(int irisDepthTexId, int irisNoHandDepthTexId) {
        this.lastIrisDepthTexId = irisDepthTexId;
        this.lastIrisNoHandDepthTexId = irisNoHandDepthTexId;
    }

    void updateIrisDepthHistory(int irisDepthTexId, int noHandTex) {
        this.lastIrisDepthTexId = irisDepthTexId;
        if (noHandTex > 0) {
            this.lastIrisNoHandDepthTexId = noHandTex;
        }
    }

    int getLodDepthTex() { return lodDepthTex; }
    int getLodSolidDepthTex() { return lodSolidDepthTex; }
    int getPostLodOpaqueDepthTex() { return postLodOpaqueDepthTex; }
    int getVanillaRealDepthTex() { return vanillaRealDepthTex; }
    int getDepthWidth() { return depthWidth; }
    int getDepthHeight() { return depthHeight; }
    int getLastIrisDepthTexId() { return lastIrisDepthTexId; }
    int getLastIrisNoHandDepthTexId() { return lastIrisNoHandDepthTexId; }

    private static int createMatchingDepthTexture(int w, int h, int internalFormat) {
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

    private static int createDepth32fTexture(int w, int h) {
        int tex = GL11C.glGenTextures();
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, tex);
        GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, GL30C.GL_DEPTH_COMPONENT32F, w, h, 0,
                GL11C.GL_DEPTH_COMPONENT, GL11C.GL_FLOAT, 0L);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_S, GL12C.GL_CLAMP_TO_EDGE);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_T, GL12C.GL_CLAMP_TO_EDGE);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, 0);
        return tex;
    }

    void releaseTargets() {
        if (lodDepthFbo != 0) { GL30C.glDeleteFramebuffers(lodDepthFbo); lodDepthFbo = 0; }
        if (lodDepthTex != 0) { GL11C.glDeleteTextures(lodDepthTex); lodDepthTex = 0; }
        if (lodSolidDepthTex != 0) { GL11C.glDeleteTextures(lodSolidDepthTex); lodSolidDepthTex = 0; }
        if (postLodOpaqueDepthTex != 0) { GL11C.glDeleteTextures(postLodOpaqueDepthTex); postLodOpaqueDepthTex = 0; }
        if (vanillaRealDepthTex != 0) { GL11C.glDeleteTextures(vanillaRealDepthTex); vanillaRealDepthTex = 0; }
        if (transferFbo != 0) { GL30C.glDeleteFramebuffers(transferFbo); transferFbo = 0; }
        attachedTransferDepthTex = 0;
        depthWidth = 0;
        depthHeight = 0;
        irisDepthFormat = 0;
        lastIrisDepthTexId = 0;
        lastIrisNoHandDepthTexId = 0;
    }

    void destroy() {
        releaseTargets();
        if (depthMaskShader != null) { depthMaskShader.destroy(); depthMaskShader = null; }
        if (depthTransferShader != null) { depthTransferShader.destroy(); depthTransferShader = null; }
        if (emptyFsVao != 0) { GL30C.glDeleteVertexArrays(emptyFsVao); emptyFsVao = 0; }
    }
}

