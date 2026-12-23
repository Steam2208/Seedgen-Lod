package dev.seedgenlod.compat.dh;

import dev.seedgenlod.Config;
import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.compat.common.ReflectLookup;
import dev.seedgenlod.compat.iris.IrisCompat;
import dev.seedgenlod.render.common.LodViewMath;
import dev.seedgenlod.render.common.ProjectionMath;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL40C;

import javax.annotation.Nullable;
import java.lang.invoke.MethodHandle;
import java.util.Optional;

/**
 * Manages Iris {@code dh_terrain} / {@code dh_water} shader programs, DH framebuffers,
 * extended DH projection matrices, and opaque/water render pass execution.
 */
final class DhShaderBridge {
    private static volatile boolean lastPackIncompatible = false;
    private static volatile float dhNearPlane = 16.0f;
    private static volatile float dhFarPlane = 4096.0f;
    private static volatile float dhClipNearDist = 16.0f;
    private static final Matrix4f dhProjection = new Matrix4f();
    private static volatile boolean hasProjection = false;

    private static boolean reflectionInit = false;
    private static boolean reflectionOk = false;
    private static MethodHandle getDhTerrainShaderHandle;
    private static MethodHandle getDhWaterShaderHandle;
    private static MethodHandle getDhShadowShaderHandle;
    private static MethodHandle createDhFbHandle;
    private static MethodHandle createDhShadowFbHandle;
    private static MethodHandle hasShadowRenderTargetsHandle;

    private static MethodHandle glFbAddDepthHandle;
    private static MethodHandle glFbBindHandle;
    private static MethodHandle glFbGetStatusHandle;
    private static MethodHandle getCapturedGbufferProjHandle;
    private static Object capturedRenderingStateInstance;

    @Nullable
    private static SeedgenDhShaderProgram solidProgram;
    @Nullable
    private static SeedgenDhShaderProgram translucentProgram;

    @Nullable
    private static Object dhTerrainFramebuffer;
    @Nullable
    private static Object dhWaterFramebuffer;
    private static int validatedOpaqueDepthTex = 0;
    private static int validatedWaterDepthTex = 0;
    private static volatile int pipelineGeneration = 0;
    private static final java.util.concurrent.atomic.AtomicBoolean loggedOpaqueOnce =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final java.util.concurrent.atomic.AtomicBoolean loggedWaterOnce =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private DhShaderBridge() {
    }

    static boolean shouldBeEnabled() {
        return !DhMacros.isDhModLoaded()
                && !lastPackIncompatible
                && Config.SPEC.isLoaded()
                && Config.SEEDGEN_ENABLED.get()
                && IrisCompat.areShadersConfiguredAndPresent();
    }

    static boolean isActive() {
        return shouldBeEnabled()
                && !lastPackIncompatible
                && solidProgram != null
                && dhTerrainFramebuffer != null;
    }

    static boolean isLastPackIncompatible() {
        return lastPackIncompatible;
    }

    static int getPipelineGeneration() {
        return pipelineGeneration;
    }

    static float getNearPlane() {
        return dhNearPlane;
    }

    static float getFarPlane() {
        return dhFarPlane;
    }

    static float getClipNearDistance() {
        return dhClipNearDist;
    }

    @Nullable
    static MethodHandle getCreateDhShadowFbHandle() {
        return createDhShadowFbHandle;
    }

    @Nullable
    static MethodHandle getHasShadowRenderTargetsHandle() {
        return hasShadowRenderTargetsHandle;
    }

    @Nullable
    static MethodHandle getGlFbBindHandle() {
        return glFbBindHandle;
    }

    @Nullable
    static MethodHandle getGlFbGetStatusHandle() {
        return glFbGetStatusHandle;
    }

    static void updateFrameMatrices(
            Matrix4f vanillaProj,
            float vanillaFarBlocks,
            float lodHorizonBlocks,
            boolean undergroundCam
    ) {
        updateFrameMatrices(vanillaProj, vanillaFarBlocks, lodHorizonBlocks, undergroundCam, -1.0f);
    }

    static void updateFrameMatrices(
            Matrix4f vanillaProj,
            float vanillaFarBlocks,
            float lodHorizonBlocks,
            boolean undergroundCam,
            float vanillaCutoffBlocks
    ) {
        float near;
        if (undergroundCam) {
            near = 1.0f;
        } else {
            float farBased = Math.max(2.0f, Math.min(12.0f, vanillaFarBlocks * 0.08f));
            if (vanillaCutoffBlocks >= 0.0f) {
                near = Math.min(farBased, LodViewMath.computeAdaptiveLodNearPlane(vanillaCutoffBlocks, lodHorizonBlocks));
            } else {
                near = farBased;
            }
        }
        float far = Math.max(512.0f, lodHorizonBlocks * 1.45f);
        dhNearPlane = near;
        dhFarPlane = far;
        dhClipNearDist = (undergroundCam || (vanillaCutoffBlocks >= 0.0f && near <= 2.0f))
                ? 0.5f
                : Math.max(2.0f, near * 0.5f);
        ProjectionMath.extendProjectionDepth(vanillaProj, near, far, dhProjection);
        hasProjection = true;
    }

    static Matrix4f computeProjectionMatrix() {
        if (hasProjection) {
            return new Matrix4f(dhProjection);
        }
        ensureReflection();
        try {
            if (capturedRenderingStateInstance != null && getCapturedGbufferProjHandle != null) {
                Matrix4fc baseProj = (Matrix4fc) getCapturedGbufferProjHandle.invoke(capturedRenderingStateInstance);
                if (baseProj != null) {
                    Matrix4f out = new Matrix4f();
                    ProjectionMath.extendProjectionDepth(new Matrix4f(baseProj), dhNearPlane, dhFarPlane, out);
                    return out;
                }
            }
        } catch (Throwable ignored) {
        }
        return new Matrix4f().identity();
    }

    static synchronized boolean ensureReflection() {
        if (reflectionInit) {
            return reflectionOk;
        }
        reflectionInit = true;
        Class<?> pipeClass = ReflectLookup.findClass("net.irisshaders.iris.pipeline.IrisRenderingPipeline");
        Class<?> psClass = ReflectLookup.findClass("net.irisshaders.iris.shaderpack.programs.ProgramSource");
        Class<?> fbClass = ReflectLookup.findClass("net.irisshaders.iris.gl.framebuffer.GlFramebuffer");
        Class<?> crsClass = ReflectLookup.findClass("net.irisshaders.iris.uniforms.CapturedRenderingState");
        if (pipeClass == null || psClass == null || fbClass == null || crsClass == null) {
            reflectionOk = false;
            return false;
        }

        getDhTerrainShaderHandle = ReflectLookup.findVirtual(pipeClass, "getDHTerrainShader");
        getDhWaterShaderHandle = ReflectLookup.findVirtual(pipeClass, "getDHWaterShader");
        getDhShadowShaderHandle = ReflectLookup.findVirtual(pipeClass, "getDHShadowShader");
        createDhFbHandle = ReflectLookup.findVirtual(pipeClass, "createDHFramebuffer", psClass, boolean.class);
        createDhShadowFbHandle = ReflectLookup.findVirtual(pipeClass, "createDHFramebufferShadow", psClass);
        hasShadowRenderTargetsHandle = ReflectLookup.findVirtual(pipeClass, "hasShadowRenderTargets");

        glFbAddDepthHandle = ReflectLookup.findVirtual(fbClass, "addDepthAttachment", int.class);
        glFbBindHandle = ReflectLookup.findVirtual(fbClass, "bind");
        glFbGetStatusHandle = ReflectLookup.findVirtual(fbClass, "getStatus");

        capturedRenderingStateInstance = ReflectLookup.readStaticField(crsClass, "INSTANCE");
        getCapturedGbufferProjHandle = ReflectLookup.findVirtual(crsClass, "getGbufferProjection");

        reflectionOk = getDhTerrainShaderHandle != null && getDhWaterShaderHandle != null
                && getDhShadowShaderHandle != null && createDhFbHandle != null
                && createDhShadowFbHandle != null && hasShadowRenderTargetsHandle != null
                && glFbAddDepthHandle != null && glFbBindHandle != null
                && glFbGetStatusHandle != null
                && capturedRenderingStateInstance != null && getCapturedGbufferProjHandle != null;
        if (!reflectionOk) {
            SeedgenLodMod.LOGGER.warn("Failed to resolve Iris DH framebuffer reflection handles");
        }
        return reflectionOk;
    }

    static synchronized void onPipelineConstructed(@Nullable Object pipeline, boolean hasShadowPass) {
        lastPackIncompatible = false;
        if (DhMacros.isDhModLoaded() || !Config.SPEC.isLoaded() || !Config.SEEDGEN_ENABLED.get()
                || pipeline == null || !ensureReflection()) {
            return;
        }
        clearPipeline();
        try {
            @SuppressWarnings("unchecked")
            Optional<Object> terrainOpt = (Optional<Object>) getDhTerrainShaderHandle.invoke(pipeline);
            @SuppressWarnings("unchecked")
            Optional<Object> waterOpt = (Optional<Object>) getDhWaterShaderHandle.invoke(pipeline);
            @SuppressWarnings("unchecked")
            Optional<Object> shadowOpt = (Optional<Object>) getDhShadowShaderHandle.invoke(pipeline);

            if (terrainOpt.isEmpty() && waterOpt.isEmpty()) {
                lastPackIncompatible = true;
                DhShadowBridge.schedulePendingShadow(pipeline, shadowOpt.orElse(null));
                SeedgenLodMod.LOGGER.info("Active shaderpack defines no DH shaders; using Universal G-buffer LOD fallback (irisDhShadowFlag={})", hasShadowPass);
                return;
            }

            lastPackIncompatible = false;
            if (terrainOpt.isPresent()) {
                Object src = terrainOpt.get();
                solidProgram = SeedgenDhShaderProgram.compile(pipeline, src, false, false);
                if (solidProgram != null) {
                    dhTerrainFramebuffer = createDhFbHandle.invoke(pipeline, src, false);
                }
            }
            if (waterOpt.isPresent()) {
                Object src = waterOpt.get();
                translucentProgram = SeedgenDhShaderProgram.compile(pipeline, src, false, true);
                if (translucentProgram != null) {
                    dhWaterFramebuffer = createDhFbHandle.invoke(pipeline, src, true);
                }
            }
            DhShadowBridge.schedulePendingShadow(pipeline, shadowOpt.orElse(null));

            if (solidProgram == null || dhTerrainFramebuffer == null) {
                lastPackIncompatible = true;
                clearPipelineObjectsOnly();
            } else {
                SeedgenLodMod.LOGGER.info("Iris DH bridge initialized (solid={}, water={}, shadow={})",
                        solidProgram != null, translucentProgram != null, DhShadowBridge.isShadowProgramReady());
            }
        } catch (Throwable t) {
            lastPackIncompatible = true;
            SeedgenLodMod.LOGGER.warn("Failed to initialize Iris DH pipeline bridge", t);
            clearPipelineObjectsOnly();
        }
    }

    static synchronized void clearPipeline() {
        lastPackIncompatible = false;
        clearPipelineObjectsOnly();
    }

    static boolean ensureDepthTextures(int w, int h) {
        return DhDepthMaskPass.ensureDepthTextures(w, h, dhTerrainFramebuffer, dhWaterFramebuffer, glFbAddDepthHandle);
    }

    static boolean renderOpaquePass(
            Matrix4f modelView,
            Vec3 camPos,
            int renderOriginX,
            int renderOriginY,
            int renderOriginZ,
            int vaoId,
            int drawSsbo,
            long cmdByteOffset,
            int width,
            int height,
            int vanillaDepthTex
    ) {
        if (!isActive() || solidProgram == null || dhTerrainFramebuffer == null || !ensureDepthTextures(width, height)) {
            return false;
        }
        try {
            glFbBindHandle.invoke(dhTerrainFramebuffer);
            int curDepthTex = DhDepthMaskPass.getDepthTexId();
            int status = GL30C.GL_FRAMEBUFFER_COMPLETE;
            if (validatedOpaqueDepthTex != curDepthTex) {
                status = (Integer) glFbGetStatusHandle.invoke(dhTerrainFramebuffer);
                if (status != GL30C.GL_FRAMEBUFFER_COMPLETE) {
                    return false;
                }
                validatedOpaqueDepthTex = curDepthTex;
            }

            GL11C.glViewport(0, 0, width, height);
            GL11C.glDisable(GL11C.GL_BLEND);
            GL11C.glColorMask(true, true, true, true);
            GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
            GL11C.glDisable(GL11C.GL_STENCIL_TEST);
            GL11C.glEnable(GL11C.GL_DEPTH_TEST);
            GL11C.glDepthFunc(GL11C.GL_LEQUAL);
            GL11C.glDepthMask(true);
            GL11C.glClearDepth(1.0);
            GL11C.glClear(GL11C.GL_DEPTH_BUFFER_BIT);
            if (vanillaDepthTex > 0 && !DhDepthMaskPass.runDhDepthMaskPass(0, vanillaDepthTex, width, height)) {
                return false;
            }
            GL11C.glEnable(GL11C.GL_CULL_FACE);
            GL11C.glCullFace(GL11C.GL_BACK);

            Minecraft mc = Minecraft.getInstance();
            int minY = mc.level != null ? mc.level.getMinBuildHeight() : -64;
            float offX = (float) (renderOriginX - camPos.x);
            float offY = (float) (renderOriginY - camPos.y);
            float offZ = (float) (renderOriginZ - camPos.z);

            GL30C.glBindVertexArray(vaoId);
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, drawSsbo);

            boolean ranDepthPrepass = false;
            boolean depthPrepassBound = false;
            boolean solidBound = false;
            try {
                if (solidProgram.hasDepthPrepass()) {
                    GL11C.glColorMask(false, false, false, false);
                    GL11C.glDepthFunc(GL11C.GL_LEQUAL);
                    GL11C.glDepthMask(true);
                    if (solidProgram.bindDepthPrepassUniforms(
                            dhProjection, modelView, offX, offY, offZ, dhClipNearDist, minY)) {
                        depthPrepassBound = true;
                        GL40C.glDrawElementsIndirect(GL11C.GL_TRIANGLES, GL11C.GL_UNSIGNED_INT, cmdByteOffset);
                        SeedgenDhShaderProgram.unbindDepthPrepass();
                        depthPrepassBound = false;
                        ranDepthPrepass = true;
                    }
                    GL11C.glColorMask(true, true, true, true);
                }

                if (ranDepthPrepass) {
                    GL11C.glDepthFunc(GL11C.GL_EQUAL);
                    GL11C.glDepthMask(false);
                }
                solidProgram.bindAndFillUniforms(dhProjection, modelView, offX, offY, offZ, dhClipNearDist, minY);
                solidBound = true;
                GL40C.glDrawElementsIndirect(GL11C.GL_TRIANGLES, GL11C.GL_UNSIGNED_INT, cmdByteOffset);
                if (loggedOpaqueOnce.compareAndSet(false, true)) {
                    SeedgenLodMod.LOGGER.info(
                            "Iris DH opaque pass active ({}x{}, fboStatus={}, near={}, far={}, vanillaDepthTex={}, zPrepass={})",
                            width, height, status, dhNearPlane, dhFarPlane, vanillaDepthTex, ranDepthPrepass
                    );
                }
            } finally {
                GL11C.glColorMask(true, true, true, true);
                GL11C.glDepthFunc(GL11C.GL_LEQUAL);
                GL11C.glDepthMask(true);
                GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, 0);
                GL30C.glBindVertexArray(0);
                if (solidBound) {
                    SeedgenDhShaderProgram.unbind();
                } else if (depthPrepassBound) {
                    SeedgenDhShaderProgram.unbindDepthPrepass();
                }
            }

            if (vanillaDepthTex > 0) {
                DhDepthMaskPass.runDhDepthMaskPass(1, vanillaDepthTex, width, height);
            }

            DhDepthMaskPass.copyOpaqueDepthToNoTranslucent(width, height);
            DhShadowBridge.recordOpaqueGeometry(renderOriginX, renderOriginY, renderOriginZ, vaoId, drawSsbo, cmdByteOffset);
            return true;
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.warn("Error rendering Iris DH opaque pass", t);
            return false;
        }
    }

    static void renderWaterPass(
            Matrix4f modelView,
            Vec3 camPos,
            int renderOriginX,
            int renderOriginY,
            int renderOriginZ,
            int vaoId,
            int drawSsbo,
            long cmdByteOffset,
            int width,
            int height,
            int vanillaDepthTex
    ) {
        if (!isActive() || translucentProgram == null || dhWaterFramebuffer == null || !DhDepthMaskPass.hasDepthTexture()) {
            return;
        }
        try {
            glFbBindHandle.invoke(dhWaterFramebuffer);
            int curDepthTex = DhDepthMaskPass.getDepthTexId();
            int status = GL30C.GL_FRAMEBUFFER_COMPLETE;
            if (validatedWaterDepthTex != curDepthTex) {
                status = (Integer) glFbGetStatusHandle.invoke(dhWaterFramebuffer);
                if (status != GL30C.GL_FRAMEBUFFER_COMPLETE) {
                    return;
                }
                validatedWaterDepthTex = curDepthTex;
            }

            GL11C.glViewport(0, 0, width, height);
            GL11C.glDisable(GL11C.GL_BLEND);
            GL11C.glColorMask(true, true, true, true);
            GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
            GL11C.glDisable(GL11C.GL_STENCIL_TEST);
            GL11C.glEnable(GL11C.GL_DEPTH_TEST);
            GL11C.glDepthFunc(GL11C.GL_LEQUAL);
            GL11C.glDepthMask(true);
            if (vanillaDepthTex > 0 && !DhDepthMaskPass.runDhDepthMaskPass(2, vanillaDepthTex, width, height)) {
                return;
            }
            // Water meshes emit flat +Y top surfaces without undersides; disable culling so they render from underwater too
            GL11C.glDisable(GL11C.GL_CULL_FACE);

            Minecraft mc = Minecraft.getInstance();
            int minY = mc.level != null ? mc.level.getMinBuildHeight() : -64;
            float offX = (float) (renderOriginX - camPos.x);
            float offY = (float) (renderOriginY - camPos.y);
            float offZ = (float) (renderOriginZ - camPos.z);

            boolean waterBound = false;
            try {
                translucentProgram.bindAndFillUniforms(dhProjection, modelView, offX, offY, offZ, dhClipNearDist, minY);
                waterBound = true;
                GL30C.glBindVertexArray(vaoId);
                GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, drawSsbo);
                GL40C.glDrawElementsIndirect(GL11C.GL_TRIANGLES, GL11C.GL_UNSIGNED_INT, cmdByteOffset);
                if (loggedWaterOnce.compareAndSet(false, true)) {
                    SeedgenLodMod.LOGGER.info(
                            "Iris DH water pass active ({}x{}, fboStatus={}, near={}, far={}, vanillaDepthTex={})",
                            width, height, status, dhNearPlane, dhFarPlane, vanillaDepthTex
                    );
                }
            } finally {
                GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, 0);
                GL30C.glBindVertexArray(0);
                if (waterBound) {
                    SeedgenDhShaderProgram.unbind();
                }
            }

            if (vanillaDepthTex > 0) {
                DhDepthMaskPass.runDhDepthMaskPass(1, vanillaDepthTex, width, height);
            }
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.warn("Error rendering Iris DH translucent pass", t);
        }
    }

    private static void clearPipelineObjectsOnly() {
        DhShadowBridge.clear();
        if (solidProgram != null) {
            solidProgram.destroy();
            solidProgram = null;
        }
        if (translucentProgram != null) {
            translucentProgram.destroy();
            translucentProgram = null;
        }
        // Iris RenderTargets/ShadowRenderTargets own createDHFramebuffer instances in ownedFramebuffers
        // and destroy them during IrisRenderingPipeline.destroy(); releasing early causes double-destroy crashes.
        loggedOpaqueOnce.set(false);
        loggedWaterOnce.set(false);
        dhTerrainFramebuffer = null;
        dhWaterFramebuffer = null;
        validatedOpaqueDepthTex = 0;
        validatedWaterDepthTex = 0;
        pipelineGeneration++;
        DhDepthMaskPass.releaseDepthTexturesForPipelineClear();
    }
}

