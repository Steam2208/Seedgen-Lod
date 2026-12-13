package dev.seedgenlod.compat.dh;

import dev.seedgenlod.SeedgenLodMod;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL40C;

import javax.annotation.Nullable;
import java.lang.invoke.MethodHandle;

/**
 * Manages Iris {@code dh_shadow} compilation, shadow framebuffer lifecycle,
 * and shadow-pass draw calls for DH compat LODs.
 */
final class DhShadowBridge {
    @Nullable
    private static SeedgenDhShaderProgram shadowProgram;
    @Nullable
    private static Object dhShadowFramebuffer;
    @Nullable
    private static Object pendingShadowPipeline;
    @Nullable
    private static Object pendingShadowSource;
    private static boolean shadowInitAttempted = false;

    private static int lastOpaqueVao = 0;
    private static int lastDrawSsbo = 0;
    private static long lastOpaqueCmdOffset = 0L;
    private static int lastOriginX = 0;
    private static int lastOriginY = 0;
    private static int lastOriginZ = 0;
    private static boolean hasShadowGeometry = false;

    private DhShadowBridge() {
    }

    static boolean hasShadowProgram() {
        return DhShaderBridge.isActive() && ((shadowProgram != null && dhShadowFramebuffer != null)
                || (!shadowInitAttempted && pendingShadowPipeline != null && pendingShadowSource != null));
    }

    static boolean isShadowProgramReady() {
        return shadowProgram != null;
    }

    static synchronized void schedulePendingShadow(Object pipeline, Object source) {
        pendingShadowPipeline = pipeline;
        pendingShadowSource = source;
        shadowInitAttempted = false;
        ensureShadowProgramInitialized();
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
        lastOpaqueVao = 0;
        lastDrawSsbo = 0;
        pendingShadowPipeline = null;
        pendingShadowSource = null;
        shadowInitAttempted = false;
        if (shadowProgram != null) {
            shadowProgram.destroy();
            shadowProgram = null;
        }
        DhShaderBridge.destroyFb(dhShadowFramebuffer);
        dhShadowFramebuffer = null;
    }

    static synchronized void ensureShadowProgramInitialized() {
        if (shadowProgram != null && dhShadowFramebuffer != null) {
            return;
        }
        if (shadowInitAttempted || pendingShadowPipeline == null || pendingShadowSource == null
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
            if (shadowProgram == null) {
                shadowProgram = SeedgenDhShaderProgram.compile(pendingShadowPipeline, pendingShadowSource, true, false);
            }
            if (shadowProgram != null && dhShadowFramebuffer == null) {
                dhShadowFramebuffer = createShadowFb.invoke(pendingShadowPipeline, pendingShadowSource);
            }
            if (shadowProgram != null && dhShadowFramebuffer != null) {
                SeedgenLodMod.LOGGER.info("Iris DH shadow bridge initialized lazily (shadow=true)");
            }
        } catch (Throwable t) {
            shadowInitAttempted = true;
            SeedgenLodMod.LOGGER.warn("Failed lazy initialization of Iris DH shadow program", t);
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
        if (!DhShaderBridge.isActive() || shadowProjection == null || shadowModelView == null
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
        int prevProg = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        int prevVao = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
        try {
            glFbBind.invoke(dhShadowFramebuffer);
            int status = (Integer) glFbStatus.invoke(dhShadowFramebuffer);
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

