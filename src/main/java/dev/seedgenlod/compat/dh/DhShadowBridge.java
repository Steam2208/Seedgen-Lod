package dev.seedgenlod.compat.dh;

import dev.seedgenlod.Config;
import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.compat.iris.IrisCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL32C;
import org.lwjgl.opengl.GL40C;
import org.lwjgl.system.MemoryStack;

import javax.annotation.Nullable;
import java.lang.invoke.MethodHandle;
import java.nio.ByteBuffer;

/**
 * Manages Iris {@code dh_shadow} (or adapted {@code shadow_solid}/{@code shadow} fallback) compilation,
 * shadow framebuffer lifecycle, and shadow-pass draw calls into {@code shadowtex0}/{@code shadowtex1}.
 */
final class DhShadowBridge {
    @Nullable
    private static SeedgenDhShaderProgram shadowProgram;
    @Nullable
    private static Object dhShadowFramebuffer;
    @Nullable
    private static Object pendingShadowPipeline;
    @Nullable
    private static Object pendingNativeDhShadowSource;
    private static boolean pendingShadowRegistered = false;
    private static boolean shadowInitAttempted = false;

    private static int lastOpaqueVao = 0;
    private static int lastDrawSsbo = 0;
    private static long lastOpaqueCmdOffset = 0L;
    private static int lastOriginX = 0;
    private static int lastOriginY = 0;
    private static int lastOriginZ = 0;
    private static boolean hasShadowGeometry = false;
    private static boolean shadowFboValidated = false;
    private static final java.util.concurrent.atomic.AtomicBoolean loggedShadowOnce =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private DhShadowBridge() {
    }

    static boolean isFeatureEnabled() {
        return !DhMacros.isDhModLoaded()
                && Config.SPEC.isLoaded()
                && Config.SEEDGEN_ENABLED.get()
                && Config.NEAR_LOD_SHADOWS.get()
                && IrisCompat.areShadersConfiguredAndPresent();
    }

    static boolean hasShadowProgram() {
        return isFeatureEnabled() && ((shadowProgram != null && dhShadowFramebuffer != null)
                || (!shadowInitAttempted && pendingShadowRegistered && pendingShadowPipeline != null));
    }

    static boolean isShadowProgramReady() {
        return shadowProgram != null;
    }

    static synchronized void schedulePendingShadow(Object pipeline, @Nullable Object nativeDhShadowSource) {
        pendingShadowPipeline = pipeline;
        pendingNativeDhShadowSource = nativeDhShadowSource;
        pendingShadowRegistered = true;
        shadowInitAttempted = false;
        if (isFeatureEnabled()) {
            ensureShadowProgramInitialized();
        }
    }

    static void recordOpaqueGeometry(int originX, int originY, int originZ, int vaoId, int drawSsbo, long cmdOffset) {
        lastOpaqueVao = vaoId;
        lastDrawSsbo = drawSsbo;
        lastOpaqueCmdOffset = cmdOffset;
        lastOriginX = originX;
        lastOriginY = originY;
        lastOriginZ = originZ;
        hasShadowGeometry = true;
    }

    static void clear() {
        hasShadowGeometry = false;
        shadowFboValidated = false;
        loggedShadowOnce.set(false);
        lastOpaqueVao = 0;
        lastDrawSsbo = 0;
        pendingShadowPipeline = null;
        pendingNativeDhShadowSource = null;
        pendingShadowRegistered = false;
        shadowInitAttempted = false;
        if (shadowProgram != null) {
            shadowProgram.destroy();
            shadowProgram = null;
        }
        // Owned by Iris ShadowRenderTargets.ownedFramebuffers; destroyed after DHCompat.clearPipeline().
        dhShadowFramebuffer = null;
    }

    static synchronized void ensureShadowProgramInitialized() {
        if (shadowProgram != null && dhShadowFramebuffer != null) {
            return;
        }
        if (shadowInitAttempted || !pendingShadowRegistered || pendingShadowPipeline == null
                || !DhShaderBridge.ensureReflection()) {
            return;
        }
        MethodHandle hasShadowTargets = DhShaderBridge.getHasShadowRenderTargetsHandle();
        MethodHandle createShadowFb = DhShaderBridge.getCreateDhShadowFbHandle();
        if (hasShadowTargets == null || createShadowFb == null) {
            return;
        }
        try {
            if (!Boolean.TRUE.equals(hasShadowTargets.invoke(pendingShadowPipeline))) {
                return;
            }
            shadowInitAttempted = true;
            Object fbSourceToken = pendingNativeDhShadowSource;
            boolean usedFallback = false;
            if (shadowProgram == null) {
                if (pendingNativeDhShadowSource != null) {
                    shadowProgram = SeedgenDhShaderProgram.compile(
                            pendingShadowPipeline, pendingNativeDhShadowSource, true, false);
                }
                if (shadowProgram == null) {
                    SeedgenDhShadowSourceAdapter.AdaptedShadowSource adapted =
                            SeedgenDhShadowSourceAdapter.resolveFallbackShadowSource(pendingShadowPipeline);
                    if (adapted != null) {
                        shadowProgram = SeedgenDhShaderProgram.compileAdaptedShadow(pendingShadowPipeline, adapted);
                        fbSourceToken = adapted.baseProgramSource();
                        usedFallback = true;
                    }
                }
            }
            if (shadowProgram != null && dhShadowFramebuffer == null && fbSourceToken != null) {
                dhShadowFramebuffer = createShadowFb.invoke(pendingShadowPipeline, fbSourceToken);
            }
            if (shadowProgram != null && dhShadowFramebuffer != null) {
                SeedgenLodMod.LOGGER.info("Iris near-LOD shadow bridge initialized (mode={})",
                        usedFallback ? "adapted_shadow" : "native_dh_shadow");
            }
        } catch (Throwable t) {
            shadowInitAttempted = true;
            SeedgenLodMod.LOGGER.warn("Failed lazy initialization of Iris near-LOD shadow program", t);
        }
    }

    static void renderShadowPassIfActive(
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

    static void renderShadowPassDirect(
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
        if (!isFeatureEnabled() || shadowProjection == null || shadowModelView == null
                || vaoId == 0 || drawSsbo == 0) {
            return;
        }
        ensureShadowProgramInitialized();
        if (shadowProgram == null || dhShadowFramebuffer == null) {
            return;
        }
        MethodHandle glFbBind = DhShaderBridge.getGlFbBindHandle();
        MethodHandle glFbStatus = DhShaderBridge.getGlFbGetStatusHandle();
        if (glFbBind == null || glFbStatus == null) {
            return;
        }
        int prevDrawFbo = GL11C.glGetInteger(GL30C.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadFbo = GL11C.glGetInteger(GL30C.GL_READ_FRAMEBUFFER_BINDING);
        int prevProg = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        int prevVao = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
        int prevDrawIndirectBuf = GL11C.glGetInteger(GL40C.GL_DRAW_INDIRECT_BUFFER_BINDING);
        int prevActiveTex = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE2);
        int prevTex2 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        GL13C.glActiveTexture(prevActiveTex);
        boolean prevBlend = GL11C.glIsEnabled(GL11C.GL_BLEND);
        boolean prevDepthTest = GL11C.glIsEnabled(GL11C.GL_DEPTH_TEST);
        int prevDepthFunc = GL11C.glGetInteger(GL11C.GL_DEPTH_FUNC);
        boolean prevDepthMask = GL11C.glGetBoolean(GL11C.GL_DEPTH_WRITEMASK);
        boolean prevCull = GL11C.glIsEnabled(GL11C.GL_CULL_FACE);
        int prevCullFaceMode = GL11C.glGetInteger(GL11C.GL_CULL_FACE_MODE);
        boolean prevDepthClamp = GL11C.glIsEnabled(GL32C.GL_DEPTH_CLAMP);
        boolean prevPolyOffset = GL11C.glIsEnabled(GL11C.GL_POLYGON_OFFSET_FILL);
        float prevPolyFactor = GL11C.glGetFloat(GL11C.GL_POLYGON_OFFSET_FACTOR);
        float prevPolyUnits = GL11C.glGetFloat(GL11C.GL_POLYGON_OFFSET_UNITS);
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
        boolean programBound = false;
        try {
            glFbBind.invoke(dhShadowFramebuffer);
            int status = GL30C.GL_FRAMEBUFFER_COMPLETE;
            if (!shadowFboValidated) {
                status = (Integer) glFbStatus.invoke(dhShadowFramebuffer);
                if (status != GL30C.GL_FRAMEBUFFER_COMPLETE) {
                    return;
                }
                shadowFboValidated = true;
            }
            GL11C.glDisable(GL11C.GL_BLEND);
            // Must write vec4(0,0,0,1) into shadowcolor0 so shaderpacks using SHADOW_COLOR (e.g. Photon)
            // treat opaque LOD occluders as opaque (0 reserved) instead of leaking 4x shadowcolor0 light.
            GL11C.glColorMask(true, true, true, true);
            GL11C.glEnable(GL11C.GL_DEPTH_TEST);
            GL11C.glDepthFunc(GL11C.GL_LEQUAL);
            GL11C.glDepthMask(true);
            GL11C.glEnable(GL32C.GL_DEPTH_CLAMP);
            GL11C.glEnable(GL11C.GL_CULL_FACE);
            GL11C.glCullFace(GL11C.GL_BACK);
            // Slope-scaled positive bias suppresses self-shadow acne on coarse near LODs under non-linear
            // shadow distortion (and where photon dh_terrain.vsh snaps vertices by up to 0.5 blocks).
            GL11C.glEnable(GL11C.GL_POLYGON_OFFSET_FILL);
            GL11C.glPolygonOffset(2.5f, 4.0f);

            Minecraft mc = Minecraft.getInstance();
            int minY = mc.level != null ? mc.level.getMinBuildHeight() : -64;
            float offX = (float) (originX - camPos.x);
            float offY = (float) (originY - camPos.y);
            float offZ = (float) (originZ - camPos.z);

            shadowProgram.bindAndFillUniforms(shadowProjection, shadowModelView, offX, offY, offZ, 0.5f, minY);
            programBound = true;
            GL30C.glBindVertexArray(vaoId);
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, drawSsbo);
            GL40C.glDrawElementsIndirect(GL11C.GL_TRIANGLES, GL11C.GL_UNSIGNED_INT, cmdOffset);
            if (loggedShadowOnce.compareAndSet(false, true)) {
                SeedgenLodMod.LOGGER.info(
                        "Iris near-LOD shadow pass active (fboStatus={}, origin=({}, {}, {}))",
                        status, originX, originY, originZ
                );
            }
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.warn("Error rendering Iris near-LOD shadow pass", t);
        } finally {
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, prevDrawIndirectBuf);
            if (programBound) {
                SeedgenDhShaderProgram.unbind();
            }
            GL13C.glActiveTexture(GL13C.GL_TEXTURE2);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex2);
            GL13C.glActiveTexture(prevActiveTex);
            GL11C.glPolygonOffset(prevPolyFactor, prevPolyUnits);
            if (prevPolyOffset) GL11C.glEnable(GL11C.GL_POLYGON_OFFSET_FILL); else GL11C.glDisable(GL11C.GL_POLYGON_OFFSET_FILL);
            if (prevDepthClamp) GL11C.glEnable(GL32C.GL_DEPTH_CLAMP); else GL11C.glDisable(GL32C.GL_DEPTH_CLAMP);
            GL11C.glCullFace(prevCullFaceMode);
            if (prevCull) GL11C.glEnable(GL11C.GL_CULL_FACE); else GL11C.glDisable(GL11C.GL_CULL_FACE);
            GL11C.glDepthMask(prevDepthMask);
            GL11C.glDepthFunc(prevDepthFunc);
            if (prevDepthTest) GL11C.glEnable(GL11C.GL_DEPTH_TEST); else GL11C.glDisable(GL11C.GL_DEPTH_TEST);
            GL11C.glColorMask(prevColorMaskR, prevColorMaskG, prevColorMaskB, prevColorMaskA);
            if (prevBlend) GL11C.glEnable(GL11C.GL_BLEND); else GL11C.glDisable(GL11C.GL_BLEND);
            GL30C.glBindVertexArray(prevVao);
            GL20C.glUseProgram(prevProg);
            GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
            GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, prevReadFbo);
        }
    }
}

