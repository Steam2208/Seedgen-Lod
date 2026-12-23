package dev.seedgenlod.compat.dh;

import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.render.common.LodShaderProgram;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL14C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.system.MemoryStack;

import javax.annotation.Nullable;
import java.lang.invoke.MethodHandle;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Owns {@code dhDepthTex} / {@code dhDepthTexNoTranslucent} textures, attaches them to
 * Iris DH framebuffers, and executes the {@code dh_depth_mask.frag} fullscreen depth-masking passes.
 */
final class DhDepthMaskPass {
    private static final AtomicBoolean MASK_INIT_WARNED = new AtomicBoolean(false);
    @Nullable
    private static LodShaderProgram dhDepthMaskShader;
    private static int dhEmptyFsVao = 0;

    private static int dhDepthTex = 0;
    private static int dhDepthTexNoTranslucent = 0;
    private static int depthWidth = 0;
    private static int depthHeight = 0;
    private static boolean depthAttached = false;

    private DhDepthMaskPass() {
    }

    static int getDepthTexId() {
        return dhDepthTex;
    }

    static int getDepthTexNoTranslucentId() {
        return dhDepthTexNoTranslucent;
    }

    static boolean hasDepthTexture() {
        return dhDepthTex != 0;
    }

    static void markDetached() {
        depthAttached = false;
    }

    /**
     * Releases only per-pipeline DH depth textures when Iris rebuilds its shader pipeline,
     * keeping SeedgenLOD's own mask shader and fullscreen VAO compiled across shader switches.
     */
    static void releaseDepthTexturesForPipelineClear() {
        markDetached();
        destroyDepthTextures();
    }

    static void destroyAll() {
        releaseDepthTexturesForPipelineClear();
        destroyMaskResources();
    }

    static boolean ensureDepthTextures(
            int w,
            int h,
            @Nullable Object dhTerrainFramebuffer,
            @Nullable Object dhWaterFramebuffer,
            @Nullable MethodHandle glFbAddDepthHandle
    ) {
        if (w <= 0 || h <= 0) {
            return false;
        }
        if (dhDepthTex != 0 && dhDepthTexNoTranslucent != 0 && depthWidth == w && depthHeight == h) {
            if (!depthAttached) {
                attachDepthToFramebuffers(dhTerrainFramebuffer, dhWaterFramebuffer, glFbAddDepthHandle);
            }
            return true;
        }
        destroyDepthTextures();
        dhDepthTex = createDepthTexture2D(w, h);
        dhDepthTexNoTranslucent = createDepthTexture2D(w, h);
        depthWidth = w;
        depthHeight = h;
        depthAttached = false;
        return attachDepthToFramebuffers(dhTerrainFramebuffer, dhWaterFramebuffer, glFbAddDepthHandle);
    }

    static void copyOpaqueDepthToNoTranslucent(int width, int height) {
        GL43C.glCopyImageSubData(
                dhDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                dhDepthTexNoTranslucent, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                width, height, 1
        );
    }

    /**
     * Masks vanilla scene pixels in {@code dhDepthTex} so DH LODs cannot overwrite closer vanilla chunks
     * (mode 0 = seed opaque pre-pass, mode 1 = restore vanilla pixels to 1.0 post-pass, mode 2 = seed water pre-pass).
     *
     * @return {@code true} if masking succeeded or was not needed; {@code false} if the mask shader could not initialize.
     */
    static boolean runDhDepthMaskPass(int mode, int vanillaDepthTex, int width, int height) {
        if (vanillaDepthTex <= 0) {
            return true;
        }
        if (!ensureDepthMaskResources()) {
            return false;
        }
        int prevActive = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
        int prevTex0 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        int prevVao = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
        int prevProg = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        boolean prevBlend = GL11C.glIsEnabled(GL11C.GL_BLEND);
        boolean prevCull = GL11C.glIsEnabled(GL11C.GL_CULL_FACE);
        boolean prevDepthTest = GL11C.glIsEnabled(GL11C.GL_DEPTH_TEST);
        int prevDepthFunc = GL11C.glGetInteger(GL11C.GL_DEPTH_FUNC);
        boolean prevDepthMask = GL11C.glGetBoolean(GL11C.GL_DEPTH_WRITEMASK);
        boolean prevColorMaskR;
        boolean prevColorMaskG;
        boolean prevColorMaskB;
        boolean prevColorMaskA;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer colorMask = stack.malloc(4);
            GL11C.glGetBooleanv(GL11C.GL_COLOR_WRITEMASK, colorMask);
            prevColorMaskR = colorMask.get(0) != 0;
            prevColorMaskG = colorMask.get(1) != 0;
            prevColorMaskB = colorMask.get(2) != 0;
            prevColorMaskA = colorMask.get(3) != 0;
        }
        try {
            GL11C.glColorMask(false, false, false, false);
            GL11C.glDisable(GL11C.GL_BLEND);
            GL11C.glDisable(GL11C.GL_CULL_FACE);
            GL11C.glEnable(GL11C.GL_DEPTH_TEST);
            GL11C.glDepthFunc(GL11C.GL_ALWAYS);
            GL11C.glDepthMask(true);
            GL11C.glViewport(0, 0, width, height);

            dhDepthMaskShader.bind();
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, vanillaDepthTex);
            GL20C.glUniform1i(dhDepthMaskShader.getUniformLocation("u_VanillaDepth"), 0);
            GL20C.glUniform1i(dhDepthMaskShader.getUniformLocation("u_Mode"), mode);

            GL30C.glBindVertexArray(dhEmptyFsVao);
            GL11C.glDrawArrays(GL11C.GL_TRIANGLES, 0, 3);
            return true;
        } finally {
            GL11C.glColorMask(prevColorMaskR, prevColorMaskG, prevColorMaskB, prevColorMaskA);
            GL11C.glDepthMask(prevDepthMask);
            GL11C.glDepthFunc(prevDepthFunc);
            if (prevDepthTest) GL11C.glEnable(GL11C.GL_DEPTH_TEST); else GL11C.glDisable(GL11C.GL_DEPTH_TEST);
            if (prevCull) GL11C.glEnable(GL11C.GL_CULL_FACE); else GL11C.glDisable(GL11C.GL_CULL_FACE);
            if (prevBlend) GL11C.glEnable(GL11C.GL_BLEND); else GL11C.glDisable(GL11C.GL_BLEND);
            GL30C.glBindVertexArray(prevVao);
            GL20C.glUseProgram(prevProg);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex0);
            GL13C.glActiveTexture(prevActive);
        }
    }

    private static void destroyDepthTextures() {
        if (dhDepthTex != 0) {
            GL11C.glDeleteTextures(dhDepthTex);
            dhDepthTex = 0;
        }
        if (dhDepthTexNoTranslucent != 0) {
            GL11C.glDeleteTextures(dhDepthTexNoTranslucent);
            dhDepthTexNoTranslucent = 0;
        }
        depthWidth = 0;
        depthHeight = 0;
    }

    static void destroyMaskResources() {
        if (dhDepthMaskShader != null) {
            dhDepthMaskShader.destroy();
            dhDepthMaskShader = null;
        }
        if (dhEmptyFsVao != 0) {
            GL30C.glDeleteVertexArrays(dhEmptyFsVao);
            dhEmptyFsVao = 0;
        }
    }

    static boolean ensureDepthMaskResources() {
        if (dhDepthMaskShader != null && dhEmptyFsVao != 0) {
            return true;
        }
        try {
            if (dhDepthMaskShader == null) {
                dhDepthMaskShader = LodShaderProgram.createGraphics(
                        "/assets/seedgenlod/shaders/common/fullscreen.vert",
                        "/assets/seedgenlod/shaders/dh/dh_depth_mask.frag");
            }
            if (dhEmptyFsVao == 0) {
                dhEmptyFsVao = GL30C.glGenVertexArrays();
            }
            MASK_INIT_WARNED.set(false);
            return true;
        } catch (Throwable t) {
            if (MASK_INIT_WARNED.compareAndSet(false, true)) {
                SeedgenLodMod.LOGGER.warn("Failed initializing DH depth mask shader; skipping unmasked DH draws", t);
            }
            destroyMaskResources();
            return false;
        }
    }

    private static int createDepthTexture2D(int w, int h) {
        int tex = GL11C.glGenTextures();
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, tex);
        GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, GL30C.GL_DEPTH_COMPONENT32F, w, h, 0,
                GL11C.GL_DEPTH_COMPONENT, GL11C.GL_FLOAT, (ByteBuffer) null);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_S, GL12C.GL_CLAMP_TO_EDGE);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_T, GL12C.GL_CLAMP_TO_EDGE);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL14C.GL_TEXTURE_COMPARE_MODE, GL11C.GL_NONE);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, 0);
        return tex;
    }

    private static boolean attachDepthToFramebuffers(
            @Nullable Object dhTerrainFramebuffer,
            @Nullable Object dhWaterFramebuffer,
            @Nullable MethodHandle glFbAddDepthHandle
    ) {
        if (glFbAddDepthHandle == null) {
            return false;
        }
        try {
            if (dhTerrainFramebuffer != null) {
                glFbAddDepthHandle.invoke(dhTerrainFramebuffer, dhDepthTex);
            }
            if (dhWaterFramebuffer != null) {
                glFbAddDepthHandle.invoke(dhWaterFramebuffer, dhDepthTex);
            }
            depthAttached = true;
            return true;
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.warn("Failed attaching DH depth texture", t);
            return false;
        }
    }
}

