package dev.seedgenlod.compat.dh;

import dev.seedgenlod.render.common.ProjectionMath;

import dev.seedgenlod.render.common.LodShaderProgram;

import dev.seedgenlod.Config;
import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.compat.iris.IrisCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import net.neoforged.fml.loading.FMLLoader;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL14C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL40C;
import org.lwjgl.opengl.GL43C;

import javax.annotation.Nullable;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.Optional;

/**
 * Manages Iris Distant Horizons compatibility directly from SeedgenLOD when the
 * Distant Horizons mod itself is not present. Compiles and executes shaderpack
 * {@code dh_terrain}, {@code dh_water}, and {@code dh_shadow} programs, maintains
 * {@code dhDepthTex} / {@code dhDepthTex1}, and exposes DH projection/plane metrics.
 */
public final class SeedgenDhCompatBridge {
    private static final boolean DH_MOD_LOADED;

    static {
        boolean loaded = false;
        try {
            loaded = FMLLoader.getLoadingModList().getModFileById("distanthorizons") != null;
        } catch (Throwable ignored) {
        }
        DH_MOD_LOADED = loaded;
    }

    private static volatile boolean lastPackIncompatible = false;
    private static volatile float dhNearPlane = 16.0f;
    private static volatile float dhFarPlane = 4096.0f;
    private static volatile float dhClipNearDist = 16.0f;
    private static final Matrix4f dhProjection = new Matrix4f();
    private static volatile boolean hasProjection = false;

    private static boolean reflectionInit = false;
    private static boolean reflectionOk = false;
    private static Method getDhTerrainShaderMethod;
    private static Method getDhWaterShaderMethod;
    private static Method getDhShadowShaderMethod;
    private static Method createDhFbMethod;
    private static Method createDhShadowFbMethod;
    private static Method hasShadowRenderTargetsMethod;

    private static Method glFbAddDepthMethod;
    private static Method glFbBindMethod;
    private static Method glFbGetStatusMethod;
    private static Method glFbDestroyMethod;
    private static Method getCapturedGbufferProjMethod;
    private static Object capturedRenderingStateInstance;
    private static boolean macroPairInit = false;
    @Nullable
    private static Constructor<?> stringPairCtor;

    @Nullable
    private static LodShaderProgram dhDepthMaskShader;
    private static int dhEmptyFsVao = 0;

    @Nullable
    private static SeedgenDhShaderProgram solidProgram;
    @Nullable
    private static SeedgenDhShaderProgram translucentProgram;
    @Nullable
    private static SeedgenDhShaderProgram shadowProgram;

    @Nullable
    private static Object dhTerrainFramebuffer;
    @Nullable
    private static Object dhWaterFramebuffer;
    @Nullable
    private static Object dhShadowFramebuffer;
    @Nullable
    private static Object pendingShadowPipeline;
    @Nullable
    private static Object pendingShadowSource;
    private static boolean shadowInitAttempted = false;

    private static int dhDepthTex = 0;
    private static int dhDepthTexNoTranslucent = 0;
    private static int depthWidth = 0;
    private static int depthHeight = 0;
    private static boolean depthAttached = false;

    private static int lastOpaqueVao = 0;
    private static int lastDrawSsbo = 0;
    private static long lastOpaqueCmdOffset = 0L;
    private static int lastOriginX = 0;
    private static int lastOriginY = 0;
    private static int lastOriginZ = 0;
    private static boolean hasShadowGeometry = false;

    private SeedgenDhCompatBridge() {
    }

    public static boolean isDhModLoaded() {
        return DH_MOD_LOADED;
    }

    public static boolean shouldDefineDistantHorizonsMacro() {
        return !DH_MOD_LOADED
                && (!Config.SPEC.isLoaded() || Config.SEEDGEN_ENABLED.get());
    }

    @Nullable
    public static Object createMacroStringPair(String key, String value) {
        if (!macroPairInit) {
            macroPairInit = true;
            try {
                Class<?> spClass = Class.forName("net.irisshaders.iris.helpers.StringPair");
                stringPairCtor = spClass.getConstructor(String.class, String.class);
            } catch (Throwable ignored) {
                stringPairCtor = null;
            }
        }
        if (stringPairCtor == null) {
            return null;
        }
        try {
            return stringPairCtor.newInstance(key, value);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean shouldBeEnabled() {
        return !DH_MOD_LOADED
                && !lastPackIncompatible
                && Config.SPEC.isLoaded()
                && Config.SEEDGEN_ENABLED.get()
                && IrisCompat.areShadersConfiguredAndPresent();
    }

    public static boolean isActive() {
        return shouldBeEnabled()
                && !lastPackIncompatible
                && solidProgram != null
                && dhTerrainFramebuffer != null;
    }

    public static boolean hasShadowProgram() {
        return isActive() && ((shadowProgram != null && dhShadowFramebuffer != null)
                || (!shadowInitAttempted && pendingShadowPipeline != null && pendingShadowSource != null));
    }

    public static boolean isLastPackIncompatible() {
        return lastPackIncompatible;
    }

    public static int getRenderDistanceChunks() {
        if (Config.SPEC.isLoaded()) {
            return Math.max(8, Config.LOD_DISTANCE_CHUNKS.get());
        }
        return 64;
    }

    public static int getRenderDistanceBlocks() {
        return getRenderDistanceChunks() * 16;
    }

    public static float getNearPlane() {
        return dhNearPlane;
    }

    public static float getFarPlane() {
        return dhFarPlane;
    }

    public static float getClipNearDistance() {
        return dhClipNearDist;
    }

    public static int getDepthTexId() {
        return dhDepthTex;
    }

    public static int getDepthTexNoTranslucentId() {
        return dhDepthTexNoTranslucent;
    }

    public static Matrix4f computeProjectionMatrix() {
        if (hasProjection) {
            return new Matrix4f(dhProjection);
        }
        ensureReflection();
        try {
            if (capturedRenderingStateInstance != null && getDhTerrainShaderMethod != null) {
                Matrix4fc baseProj = (Matrix4fc) getCapturedGbufferProjMethod.invoke(capturedRenderingStateInstance);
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

    private static synchronized boolean ensureReflection() {
        if (reflectionInit) {
            return reflectionOk;
        }
        reflectionInit = true;
        try {
            Class<?> pipeClass = Class.forName("net.irisshaders.iris.pipeline.IrisRenderingPipeline");
            Class<?> psClass = Class.forName("net.irisshaders.iris.shaderpack.programs.ProgramSource");
            getDhTerrainShaderMethod = pipeClass.getMethod("getDHTerrainShader");
            getDhWaterShaderMethod = pipeClass.getMethod("getDHWaterShader");
            getDhShadowShaderMethod = pipeClass.getMethod("getDHShadowShader");
            createDhFbMethod = pipeClass.getMethod("createDHFramebuffer", psClass, boolean.class);
            createDhShadowFbMethod = pipeClass.getMethod("createDHFramebufferShadow", psClass);
            hasShadowRenderTargetsMethod = pipeClass.getMethod("hasShadowRenderTargets");

            Class<?> fbClass = Class.forName("net.irisshaders.iris.gl.framebuffer.GlFramebuffer");
            glFbAddDepthMethod = fbClass.getMethod("addDepthAttachment", int.class);
            glFbBindMethod = fbClass.getMethod("bind");
            glFbGetStatusMethod = fbClass.getMethod("getStatus");
            glFbDestroyMethod = fbClass.getMethod("destroy");

            Class<?> crsClass = Class.forName("net.irisshaders.iris.uniforms.CapturedRenderingState");
            capturedRenderingStateInstance = crsClass.getField("INSTANCE").get(null);
            getCapturedGbufferProjMethod = crsClass.getMethod("getGbufferProjection");

            reflectionOk = true;
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.warn("Failed to resolve Iris DH framebuffer reflection", t);
            reflectionOk = false;
        }
        return reflectionOk;
    }

    public static synchronized void onPipelineConstructed(@Nullable Object pipeline, boolean hasShadowPass) {
        lastPackIncompatible = false;
        if (DH_MOD_LOADED || !Config.SPEC.isLoaded() || !Config.SEEDGEN_ENABLED.get()
                || pipeline == null || !ensureReflection()) {
            return;
        }
        clearPipeline();
        try {
            @SuppressWarnings("unchecked")
            Optional<Object> terrainOpt = (Optional<Object>) getDhTerrainShaderMethod.invoke(pipeline);
            @SuppressWarnings("unchecked")
            Optional<Object> waterOpt = (Optional<Object>) getDhWaterShaderMethod.invoke(pipeline);
            @SuppressWarnings("unchecked")
            Optional<Object> shadowOpt = (Optional<Object>) getDhShadowShaderMethod.invoke(pipeline);

            if (terrainOpt.isEmpty() && waterOpt.isEmpty()) {
                lastPackIncompatible = true;
                SeedgenLodMod.LOGGER.info("Active shaderpack defines no DH shaders; using Universal G-buffer LOD fallback");
                return;
            }

            lastPackIncompatible = false;
            if (terrainOpt.isPresent()) {
                Object src = terrainOpt.get();
                solidProgram = SeedgenDhShaderProgram.compile(pipeline, src, false, false);
                if (solidProgram != null) {
                    dhTerrainFramebuffer = createDhFbMethod.invoke(pipeline, src, false);
                }
            }
            if (waterOpt.isPresent()) {
                Object src = waterOpt.get();
                translucentProgram = SeedgenDhShaderProgram.compile(pipeline, src, false, true);
                if (translucentProgram != null) {
                    dhWaterFramebuffer = createDhFbMethod.invoke(pipeline, src, true);
                }
            }
            if (hasShadowPass && shadowOpt.isPresent()) {
                pendingShadowPipeline = pipeline;
                pendingShadowSource = shadowOpt.get();
                shadowInitAttempted = false;
                ensureShadowProgramInitialized();
            }

            if (solidProgram == null || dhTerrainFramebuffer == null) {
                lastPackIncompatible = true;
                clearPipelineObjectsOnly();
            } else {
                SeedgenLodMod.LOGGER.info("Iris DH bridge initialized (solid={}, water={}, shadow={})",
                        solidProgram != null, translucentProgram != null, shadowProgram != null);
            }
        } catch (Throwable t) {
            lastPackIncompatible = true;
            SeedgenLodMod.LOGGER.warn("Failed to initialize Iris DH pipeline bridge", t);
            clearPipelineObjectsOnly();
        }
    }

    public static synchronized void clearPipeline() {
        lastPackIncompatible = false;
        clearPipelineObjectsOnly();
    }

    private static void clearPipelineObjectsOnly() {
        hasShadowGeometry = false;
        lastOpaqueVao = 0;
        lastDrawSsbo = 0;
        depthAttached = false;
        pendingShadowPipeline = null;
        pendingShadowSource = null;
        shadowInitAttempted = false;
        if (solidProgram != null) {
            solidProgram.destroy();
            solidProgram = null;
        }
        if (translucentProgram != null) {
            translucentProgram.destroy();
            translucentProgram = null;
        }
        if (shadowProgram != null) {
            shadowProgram.destroy();
            shadowProgram = null;
        }
        destroyFb(dhTerrainFramebuffer);
        dhTerrainFramebuffer = null;
        destroyFb(dhWaterFramebuffer);
        dhWaterFramebuffer = null;
        destroyFb(dhShadowFramebuffer);
        dhShadowFramebuffer = null;
        destroyDepthTextures();
        destroyMaskResources();
    }

    private static void destroyFb(@Nullable Object fb) {
        if (fb == null || glFbDestroyMethod == null) {
            return;
        }
        try {
            glFbDestroyMethod.invoke(fb);
        } catch (Throwable ignored) {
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

    private static void destroyMaskResources() {
        if (dhDepthMaskShader != null) {
            dhDepthMaskShader.destroy();
            dhDepthMaskShader = null;
        }
        if (dhEmptyFsVao != 0) {
            GL30C.glDeleteVertexArrays(dhEmptyFsVao);
            dhEmptyFsVao = 0;
        }
    }

    private static boolean ensureDepthMaskResources() {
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
            return true;
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.warn("Failed initializing DH depth mask shader", t);
            destroyMaskResources();
            return false;
        }
    }

    /**
     * Masks vanilla scene pixels in {@code dhDepthTex} so DH LODs cannot overwrite closer vanilla chunks
     * (mode 0 = seed opaque pre-pass, mode 1 = restore vanilla pixels to 1.0 post-pass, mode 2 = seed water pre-pass).
     */
    private static void runDhDepthMaskPass(int mode, int vanillaDepthTex, int width, int height) {
        if (vanillaDepthTex <= 0 || !ensureDepthMaskResources()) {
            return;
        }
        int prevActive = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
        int prevTex0 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        int prevVao = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
        int prevProg = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        boolean prevBlend = GL11C.glIsEnabled(GL11C.GL_BLEND);
        boolean prevCull = GL11C.glIsEnabled(GL11C.GL_CULL_FACE);
        int prevDepthFunc = GL11C.glGetInteger(GL11C.GL_DEPTH_FUNC);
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
        } finally {
            GL11C.glColorMask(true, true, true, true);
            GL11C.glDepthFunc(prevDepthFunc);
            if (prevCull) GL11C.glEnable(GL11C.GL_CULL_FACE); else GL11C.glDisable(GL11C.GL_CULL_FACE);
            if (prevBlend) GL11C.glEnable(GL11C.GL_BLEND); else GL11C.glDisable(GL11C.GL_BLEND);
            GL30C.glBindVertexArray(prevVao);
            GL20C.glUseProgram(prevProg);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex0);
            GL13C.glActiveTexture(prevActive);
        }
    }

    public static void updateFrameMatrices(Matrix4f vanillaProj, float vanillaFarBlocks, float lodHorizonBlocks) {
        updateFrameMatrices(vanillaProj, vanillaFarBlocks, lodHorizonBlocks, false);
    }

    public static void updateFrameMatrices(
            Matrix4f vanillaProj, float vanillaFarBlocks, float lodHorizonBlocks, boolean undergroundCam
    ) {
        float near = undergroundCam ? 1.0f : Math.max(2.0f, Math.min(12.0f, vanillaFarBlocks * 0.08f));
        float far = Math.max(512.0f, lodHorizonBlocks * 1.45f);
        dhNearPlane = near;
        dhFarPlane = far;
        dhClipNearDist = undergroundCam ? 0.5f : Math.max(2.0f, near * 0.5f);
        ProjectionMath.extendProjectionDepth(vanillaProj, near, far, dhProjection);
        hasProjection = true;
    }

    public static boolean ensureDepthTextures(int w, int h) {
        if (w <= 0 || h <= 0) {
            return false;
        }
        if (dhDepthTex != 0 && dhDepthTexNoTranslucent != 0 && depthWidth == w && depthHeight == h) {
            if (!depthAttached) {
                attachDepthToFramebuffers();
            }
            return true;
        }
        destroyDepthTextures();
        dhDepthTex = createDepthTexture2D(w, h);
        dhDepthTexNoTranslucent = createDepthTexture2D(w, h);
        depthWidth = w;
        depthHeight = h;
        depthAttached = false;
        return attachDepthToFramebuffers();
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

    private static boolean attachDepthToFramebuffers() {
        try {
            if (dhTerrainFramebuffer != null) {
                glFbAddDepthMethod.invoke(dhTerrainFramebuffer, dhDepthTex);
            }
            if (dhWaterFramebuffer != null) {
                glFbAddDepthMethod.invoke(dhWaterFramebuffer, dhDepthTex);
            }
            depthAttached = true;
            return true;
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.warn("Failed attaching DH depth texture", t);
            return false;
        }
    }

    public static boolean renderOpaquePass(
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
            glFbBindMethod.invoke(dhTerrainFramebuffer);
            int status = (Integer) glFbGetStatusMethod.invoke(dhTerrainFramebuffer);
            if (status != GL30C.GL_FRAMEBUFFER_COMPLETE) {
                return false;
            }

            GL11C.glViewport(0, 0, width, height);
            GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
            GL11C.glDisable(GL11C.GL_STENCIL_TEST);
            GL11C.glEnable(GL11C.GL_DEPTH_TEST);
            GL11C.glDepthFunc(GL11C.GL_LEQUAL);
            GL11C.glDepthMask(true);
            GL11C.glClearDepth(1.0);
            GL11C.glClear(GL11C.GL_DEPTH_BUFFER_BIT);
            if (vanillaDepthTex > 0) {
                runDhDepthMaskPass(0, vanillaDepthTex, width, height);
            }
            GL11C.glEnable(GL11C.GL_CULL_FACE);
            GL11C.glCullFace(GL11C.GL_BACK);

            Minecraft mc = Minecraft.getInstance();
            int minY = mc.level != null ? mc.level.getMinBuildHeight() : -64;
            float offX = (float) (renderOriginX - camPos.x);
            float offY = (float) (renderOriginY - camPos.y);
            float offZ = (float) (renderOriginZ - camPos.z);

            solidProgram.bindAndFillUniforms(dhProjection, modelView, offX, offY, offZ, dhClipNearDist, minY);
            GL30C.glBindVertexArray(vaoId);
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, drawSsbo);
            GL40C.glDrawElementsIndirect(GL11C.GL_TRIANGLES, GL11C.GL_UNSIGNED_INT, cmdByteOffset);
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, 0);
            GL30C.glBindVertexArray(0);
            SeedgenDhShaderProgram.unbind();

            if (vanillaDepthTex > 0) {
                runDhDepthMaskPass(1, vanillaDepthTex, width, height);
            }

            GL43C.glCopyImageSubData(
                    dhDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                    dhDepthTexNoTranslucent, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                    width, height, 1
            );

            lastOpaqueVao = vaoId;
            lastDrawSsbo = drawSsbo;
            lastOpaqueCmdOffset = cmdByteOffset;
            lastOriginX = renderOriginX;
            lastOriginY = renderOriginY;
            lastOriginZ = renderOriginZ;
            hasShadowGeometry = true;
            return true;
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.warn("Error rendering Iris DH opaque pass", t);
            return false;
        }
    }

    public static void renderWaterPass(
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
        if (!isActive() || translucentProgram == null || dhWaterFramebuffer == null || dhDepthTex == 0) {
            return;
        }
        try {
            glFbBindMethod.invoke(dhWaterFramebuffer);
            int status = (Integer) glFbGetStatusMethod.invoke(dhWaterFramebuffer);
            if (status != GL30C.GL_FRAMEBUFFER_COMPLETE) {
                return;
            }

            GL11C.glViewport(0, 0, width, height);
            GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
            GL11C.glDisable(GL11C.GL_STENCIL_TEST);
            GL11C.glEnable(GL11C.GL_DEPTH_TEST);
            GL11C.glDepthFunc(GL11C.GL_LEQUAL);
            GL11C.glDepthMask(true);
            if (vanillaDepthTex > 0) {
                runDhDepthMaskPass(2, vanillaDepthTex, width, height);
            }
            GL11C.glEnable(GL11C.GL_CULL_FACE);
            GL11C.glCullFace(GL11C.GL_BACK);

            Minecraft mc = Minecraft.getInstance();
            int minY = mc.level != null ? mc.level.getMinBuildHeight() : -64;
            float offX = (float) (renderOriginX - camPos.x);
            float offY = (float) (renderOriginY - camPos.y);
            float offZ = (float) (renderOriginZ - camPos.z);

            translucentProgram.bindAndFillUniforms(dhProjection, modelView, offX, offY, offZ, dhClipNearDist, minY);
            GL30C.glBindVertexArray(vaoId);
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, drawSsbo);
            GL40C.glDrawElementsIndirect(GL11C.GL_TRIANGLES, GL11C.GL_UNSIGNED_INT, cmdByteOffset);
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, 0);
            GL30C.glBindVertexArray(0);
            SeedgenDhShaderProgram.unbind();

            if (vanillaDepthTex > 0) {
                runDhDepthMaskPass(1, vanillaDepthTex, width, height);
            }
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.warn("Error rendering Iris DH translucent pass", t);
        }
    }

    private static synchronized void ensureShadowProgramInitialized() {
        if (shadowProgram != null && dhShadowFramebuffer != null) {
            return;
        }
        if (shadowInitAttempted || pendingShadowPipeline == null || pendingShadowSource == null || !ensureReflection()) {
            return;
        }
        try {
            if (!Boolean.TRUE.equals(hasShadowRenderTargetsMethod.invoke(pendingShadowPipeline))) {
                return;
            }
            shadowInitAttempted = true;
            if (shadowProgram == null) {
                shadowProgram = SeedgenDhShaderProgram.compile(pendingShadowPipeline, pendingShadowSource, true, false);
            }
            if (shadowProgram != null && dhShadowFramebuffer == null) {
                dhShadowFramebuffer = createDhShadowFbMethod.invoke(pendingShadowPipeline, pendingShadowSource);
            }
            if (shadowProgram != null && dhShadowFramebuffer != null) {
                SeedgenLodMod.LOGGER.info("Iris DH shadow bridge initialized lazily (shadow=true)");
            }
        } catch (Throwable t) {
            shadowInitAttempted = true;
            SeedgenLodMod.LOGGER.warn("Failed lazy initialization of Iris DH shadow program", t);
        }
    }

    public static void renderShadowPassIfActive(
            @Nullable Matrix4fc shadowProjection,
            @Nullable Matrix4fc shadowModelView,
            Vec3 camPos
    ) {
        if (!hasShadowGeometry || lastOpaqueVao == 0 || lastDrawSsbo == 0) {
            return;
        }
        renderShadowPassDirect(shadowProjection, shadowModelView, camPos,
                lastOriginX, lastOriginY, lastOriginZ, lastOpaqueVao, lastDrawSsbo, lastOpaqueCmdOffset);
    }

    public static void renderShadowPassDirect(
            @Nullable Matrix4fc shadowProjection,
            @Nullable Matrix4fc shadowModelView,
            Vec3 camPos,
            int originX,
            int originY,
            int originZ,
            int vaoId,
            int drawSsbo,
            long cmdOffset
    ) {
        if (!isActive() || shadowProjection == null || shadowModelView == null || vaoId == 0 || drawSsbo == 0) {
            return;
        }
        ensureShadowProgramInitialized();
        if (shadowProgram == null || dhShadowFramebuffer == null) {
            return;
        }
        int prevDrawFbo = GL11C.glGetInteger(GL30C.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevProg = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        int prevVao = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
        try {
            glFbBindMethod.invoke(dhShadowFramebuffer);
            int status = (Integer) glFbGetStatusMethod.invoke(dhShadowFramebuffer);
            if (status != GL30C.GL_FRAMEBUFFER_COMPLETE) {
                return;
            }
            GL11C.glEnable(GL11C.GL_DEPTH_TEST);
            GL11C.glDepthFunc(GL11C.GL_LEQUAL);
            GL11C.glDepthMask(true);
            GL11C.glEnable(GL11C.GL_CULL_FACE);
            GL11C.glCullFace(GL11C.GL_BACK);

            Minecraft mc = Minecraft.getInstance();
            int minY = mc.level != null ? mc.level.getMinBuildHeight() : -64;
            float offX = (float) (originX - camPos.x);
            float offY = (float) (originY - camPos.y);
            float offZ = (float) (originZ - camPos.z);

            shadowProgram.bindAndFillUniforms(shadowProjection, shadowModelView, offX, offY, offZ, 0.5f, minY);
            GL30C.glBindVertexArray(vaoId);
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, drawSsbo);
            GL40C.glDrawElementsIndirect(GL11C.GL_TRIANGLES, GL11C.GL_UNSIGNED_INT, cmdOffset);
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, 0);
            SeedgenDhShaderProgram.unbind();
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.warn("Error rendering Iris DH shadow pass", t);
        } finally {
            GL30C.glBindVertexArray(prevVao);
            GL20C.glUseProgram(prevProg);
            GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
        }
    }
}
