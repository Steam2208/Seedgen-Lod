package dev.seedgenlod.render.vanilla;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.shaders.FogShape;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.seedgenlod.Config;
import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.render.common.FrameContext;
import dev.seedgenlod.render.common.FrustumHiZStage;
import dev.seedgenlod.render.common.GlStateSnapshot;
import dev.seedgenlod.render.common.LodGpuArena;
import dev.seedgenlod.render.common.LodGpuProfiler;
import dev.seedgenlod.render.common.LodRenderPipeline;
import dev.seedgenlod.render.common.LodShaderProgram;
import dev.seedgenlod.render.shadow.ShadowResources;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.FogRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.opengl.GL40C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.opengl.GL46C;
import org.lwjgl.system.MemoryUtil;

import java.nio.FloatBuffer;

/**
 * Built-in LOD render pipeline (without Iris shader pack, or fallback when a shader pack
 * cannot run universal G-buffer / DH compat). Renders terrain, baked models, and water via
 * {@code lod.vert/frag} and {@code lod_model.vert/frag}.
 */
public final class VanillaLodPipeline implements LodRenderPipeline {
    private boolean initialized = false;
    private boolean supported = true;

    private LodShaderProgram renderShader;
    private LodShaderProgram modelRenderShader;
    private LodShaderProgram depthMergeShader;

    private int vanillaDepthFbo = 0;
    private int vanillaDepthTex = 0;
    private int vanillaDepthW = 0;
    private int vanillaDepthH = 0;
    private int vanillaDepthFormat = 0;
    private int vanillaDepthSrcTexId = 0;
    private boolean vanillaDepthFboComplete = false;

    private boolean hasVanillaLodDepth = false;
    private float lastVanillaLodNear = 1.0f;
    private float lastVanillaLodFar = 4096.0f;

    private int lastFallbackDraws = 0;
    private FloatBuffer mat4Scratch = MemoryUtil.memAllocFloat(16);

    @Override
    public boolean renderOpaque(FrameContext ctx) {
        hasVanillaLodDepth = false;
        if (!ensureReady() || renderShader == null) {
            return false;
        }
        Minecraft mc = Minecraft.getInstance();
        LodGpuArena arena = ctx.arena();
        LodGpuProfiler gpuProfiler = ctx.profiler();
        Vec3 camPos = ctx.camPos();
        Matrix4f viewProj = ctx.viewProj();
        float[] fogColor = ctx.fogColor();
        float fogStart = ctx.maxLodDistBlocks() * 0.75f;
        float fogEnd = ctx.maxLodDistBlocks() * 0.98f;
        if (!ctx.shaderActive() && mc.gameRenderer != null && mc.level != null) {
            Camera cam = mc.gameRenderer.getMainCamera();
            if (cam.getFluidInCamera() != FogType.NONE) {
                float prevStart = RenderSystem.getShaderFogStart();
                float prevEnd = RenderSystem.getShaderFogEnd();
                FogShape prevShape = RenderSystem.getShaderFogShape();
                BlockPos camBlock = cam.getBlockPosition();
                boolean foggy = mc.level.effects().isFoggyAt(camBlock.getX(), camBlock.getZ())
                        || mc.gui.getBossOverlay().shouldCreateWorldFog();
                float partialTick = mc.getTimer().getGameTimeDeltaPartialTick(true);
                FogRenderer.setupFog(cam, FogRenderer.FogMode.FOG_TERRAIN, mc.gameRenderer.getRenderDistance(), foggy, partialTick);
                fogStart = RenderSystem.getShaderFogStart();
                fogEnd = Math.max(fogStart + 1.0f, RenderSystem.getShaderFogEnd());
                RenderSystem.setShaderFogStart(prevStart);
                RenderSystem.setShaderFogEnd(prevEnd);
                RenderSystem.setShaderFogShape(prevShape);
            }
        }
        int sectionCount = ctx.sectionCount();

        int prevActiveTex = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
        int prevTex0 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        int prevSampler0 = GL11C.glGetInteger(GL33C.GL_SAMPLER_BINDING);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE1);
        int prevTex1 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        int prevSampler1 = GL11C.glGetInteger(GL33C.GL_SAMPLER_BINDING);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE2);
        int prevTex2 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        int prevSampler2 = GL11C.glGetInteger(GL33C.GL_SAMPLER_BINDING);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE3);
        int prevTex3 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        int prevSampler3 = GL11C.glGetInteger(GL33C.GL_SAMPLER_BINDING);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE4);
        int prevTex4 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        int prevSampler4 = GL11C.glGetInteger(GL33C.GL_SAMPLER_BINDING);
        GL13C.glActiveTexture(prevActiveTex);

        boolean clipWithCopiedVanillaDepth = false;
        RenderTarget mainTarget = mc.getMainRenderTarget();
        int prevDrawFbo = GL11C.glGetInteger(GL30C.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadFbo = GL11C.glGetInteger(GL30C.GL_READ_FRAMEBUFFER_BINDING);
        boolean supportsGl46 = GL.getCapabilities().OpenGL46;
        boolean gl46 = supportsGl46 && (!Config.SPEC.isLoaded() || Config.USE_INDIRECT_COUNT.get());
        boolean inProfilerPass = false;
        boolean completedDraws = false;
        try {
            if (ctx.shaderActive() && mainTarget != null && mainTarget.getDepthTextureId() > 0) {
                clipWithCopiedVanillaDepth = copyMainDepthToScratch(mainTarget);
            }

            if (mainTarget != null) {
                mainTarget.bindWrite(false);
                GL11C.glViewport(0, 0, mainTarget.width, mainTarget.height);
            }

            GL11C.glClear(GL11C.GL_DEPTH_BUFFER_BIT);
            RenderSystem.colorMask(true, true, true, true);
            RenderSystem.disableScissor();
            GL11C.glDisable(GL11C.GL_STENCIL_TEST);
            RenderSystem.enableDepthTest();
            RenderSystem.depthFunc(GL11C.GL_LEQUAL);
            RenderSystem.depthMask(true);
            RenderSystem.enableCull();
            // Disable color blending for opaque terrain & cutout models to avoid redundant RMW bandwidth
            RenderSystem.disableBlend();
            RenderSystem.defaultBlendFunc();

            for (int unit = 0; unit <= 4; unit++) {
                GL33C.glBindSampler(unit, 0);
            }

            renderShader.bind();
            int atlasTexId = mc.getTextureManager().getTexture(InventoryMenu.BLOCK_ATLAS).getId();
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, atlasTexId);
            GL20C.glUniform1i(renderShader.getUniformLocation("u_BlockAtlas"), 0);

            GL13C.glActiveTexture(GL13C.GL_TEXTURE1);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, clipWithCopiedVanillaDepth ? vanillaDepthTex : 0);
            GL20C.glUniform1i(renderShader.getUniformLocation("u_VanillaDepth"), 1);
            GL20C.glUniform1i(renderShader.getUniformLocation("u_ClipVanillaDepth"), clipWithCopiedVanillaDepth ? 1 : 0);

            mc.gameRenderer.lightTexture().turnOnLightLayer();
            int lightMapTexId = RenderSystem.getShaderTexture(2);
            boolean hasLightMap = lightMapTexId > 0;
            GL13C.glActiveTexture(GL13C.GL_TEXTURE2);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, hasLightMap ? lightMapTexId : 0);
            GL20C.glUniform1i(renderShader.getUniformLocation("u_LightMap"), 2);
            GL20C.glUniform1i(renderShader.getUniformLocation("u_HasLightMap"), hasLightMap ? 1 : 0);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0);

            uploadMat4(renderShader.getUniformLocation("u_ViewProj"), viewProj);
            GL20C.glUniform3f(renderShader.getUniformLocation("u_CameraPos"), (float) camPos.x, (float) camPos.y, (float) camPos.z);
            GL20C.glUniform4f(renderShader.getUniformLocation("u_FogColor"), fogColor[0], fogColor[1], fogColor[2], fogColor[3]);
            GL20C.glUniform1f(renderShader.getUniformLocation("u_FogStart"), fogStart);
            GL20C.glUniform1f(renderShader.getUniformLocation("u_FogEnd"), fogEnd);
            GL20C.glUniform1f(renderShader.getUniformLocation("u_SkyBrightness"), ctx.skyBrightness());
            GL20C.glUniform1f(renderShader.getUniformLocation("u_SeaLevel"), ctx.seaLevel());
            GL20C.glUniform1f(renderShader.getUniformLocation("u_VanillaCutoff"), ctx.vanillaCutoffBlocks());
            GL20C.glUniform1f(renderShader.getUniformLocation("u_TransitionWidth"), ctx.transitionWidth());
            FrustumHiZStage.uploadVanillaChunkMask(renderShader, ctx.vanillaCoverage());
            ShadowResources.bindClipmapUniforms(
                    renderShader,
                    ctx.sunShadowsEnabled() ? ctx.sunShadowClipmap() : null,
                    3,
                    4
            );
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0);

            GL30C.glBindVertexArray(arena.getEmptyVao());
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, arena.getIndirectCmdSsbo());

            int renderPassLoc = renderShader.getUniformLocation("u_RenderPass");
            if (gl46) {
                GL15C.glBindBuffer(GL46C.GL_PARAMETER_BUFFER, arena.getDrawCounterSsbo());
                // Pass 0: All opaque/partial terrain & lakebeds with depth writes enabled
                gpuProfiler.beginPass(LodGpuProfiler.Pass.OPAQUE);
                inProfilerPass = true;
                GL20C.glUniform1i(renderPassLoc, 0);
                GL11C.glDepthMask(true);
                GL46C.glMultiDrawArraysIndirectCount(GL11C.GL_TRIANGLES, 0L, 0L, sectionCount, 0);

                // Pass 0b: Exact BakedQuad models & Create curved track meshes (cutout alpha, depth write on)
                drawModelPass(true, ctx, clipWithCopiedVanillaDepth, fogStart, fogEnd, hasLightMap);
                gpuProfiler.endPass();
                inProfilerPass = false;

                // Pass 1: Translucent water surface over full lakebed & model depth buffer
                gpuProfiler.beginPass(LodGpuProfiler.Pass.WATER);
                inProfilerPass = true;
                renderShader.bind();
                GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, arena.getIndirectCmdSsbo());
                GL15C.glBindBuffer(GL46C.GL_PARAMETER_BUFFER, arena.getDrawCounterSsbo());
                GL20C.glUniform1i(renderPassLoc, 1);
                RenderSystem.enableBlend();
                GL11C.glDepthMask(false);
                GL11C.glDisable(GL11C.GL_CULL_FACE);
                GL11C.glEnable(GL11C.GL_POLYGON_OFFSET_FILL);
                GL11C.glPolygonOffset(-0.5f, -2.0f);
                GL46C.glMultiDrawArraysIndirectCount(GL11C.GL_TRIANGLES, 0L, 0L, sectionCount, 0);
                GL11C.glDisable(GL11C.GL_POLYGON_OFFSET_FILL);
                GL11C.glPolygonOffset(0.0f, 0.0f);
                GL11C.glEnable(GL11C.GL_CULL_FACE);
                GL11C.glDepthMask(true);
                gpuProfiler.endPass();
                inProfilerPass = false;
            } else {
                int drawCount = arena.readDrawCounterFallback();
                lastFallbackDraws = drawCount;
                gpuProfiler.beginPass(LodGpuProfiler.Pass.OPAQUE);
                inProfilerPass = true;
                if (drawCount > 0) {
                    GL20C.glUniform1i(renderPassLoc, 0);
                    GL11C.glDepthMask(true);
                    GL43C.glMultiDrawArraysIndirect(GL11C.GL_TRIANGLES, 0L, drawCount, 0);
                }

                drawModelPass(false, ctx, clipWithCopiedVanillaDepth, fogStart, fogEnd, hasLightMap);
                gpuProfiler.endPass();
                inProfilerPass = false;

                if (drawCount > 0) {
                    gpuProfiler.beginPass(LodGpuProfiler.Pass.WATER);
                    inProfilerPass = true;
                    renderShader.bind();
                    GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, arena.getIndirectCmdSsbo());
                    GL20C.glUniform1i(renderPassLoc, 1);
                    RenderSystem.enableBlend();
                    GL11C.glDepthMask(false);
                    GL11C.glDisable(GL11C.GL_CULL_FACE);
                    GL11C.glEnable(GL11C.GL_POLYGON_OFFSET_FILL);
                    GL11C.glPolygonOffset(-0.5f, -2.0f);
                    GL43C.glMultiDrawArraysIndirect(GL11C.GL_TRIANGLES, 0L, drawCount, 0);
                    GL11C.glDisable(GL11C.GL_POLYGON_OFFSET_FILL);
                    GL11C.glPolygonOffset(0.0f, 0.0f);
                    GL11C.glEnable(GL11C.GL_CULL_FACE);
                    GL11C.glDepthMask(true);
                    gpuProfiler.endPass();
                    inProfilerPass = false;
                }
            }
            completedDraws = true;
        } finally {
            if (inProfilerPass) {
                gpuProfiler.endPass();
            }
            GL11C.glDisable(GL11C.GL_POLYGON_OFFSET_FILL);
            GL11C.glPolygonOffset(0.0f, 0.0f);
            GL11C.glEnable(GL11C.GL_CULL_FACE);
            GL11C.glDepthMask(true);
            RenderSystem.enableBlend();
            if (gl46) {
                GL15C.glBindBuffer(GL46C.GL_PARAMETER_BUFFER, 0);
            }
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, 0);
            GL30C.glBindVertexArray(0);
            LodShaderProgram.unbind();

            // Sync RenderSystem texture & state shadow cache cleanly before GUI/Spyglass overlay draws
            RenderSystem.activeTexture(GL13C.GL_TEXTURE0);
            RenderSystem.bindTexture(0);
            RenderSystem.bindTexture(prevTex0);
            GL33C.glBindSampler(0, prevSampler0);
            RenderSystem.activeTexture(GL13C.GL_TEXTURE1);
            RenderSystem.bindTexture(0);
            RenderSystem.bindTexture(prevTex1);
            GL33C.glBindSampler(1, prevSampler1);
            RenderSystem.activeTexture(GL13C.GL_TEXTURE2);
            RenderSystem.bindTexture(0);
            RenderSystem.bindTexture(prevTex2);
            GL33C.glBindSampler(2, prevSampler2);
            RenderSystem.activeTexture(GL13C.GL_TEXTURE3);
            RenderSystem.bindTexture(0);
            RenderSystem.bindTexture(prevTex3);
            GL33C.glBindSampler(3, prevSampler3);
            RenderSystem.activeTexture(GL13C.GL_TEXTURE4);
            RenderSystem.bindTexture(0);
            RenderSystem.bindTexture(prevTex4);
            GL33C.glBindSampler(4, prevSampler4);
            RenderSystem.activeTexture(prevActiveTex);

            if (clipWithCopiedVanillaDepth && mainTarget != null) {
                restoreMainDepthFromScratch(mainTarget, prevDrawFbo, prevReadFbo);
            } else {
                if (completedDraws && mainTarget != null && mainTarget.getDepthTextureId() > 0) {
                    if (ctx.hiZConsumer() != null) {
                        ctx.hiZConsumer().accept(mainTarget.getDepthTextureId(), mainTarget.width, mainTarget.height);
                    }
                    if (!ctx.shaderActive()) {
                        hasVanillaLodDepth = copyMainDepthToScratch(mainTarget);
                        lastVanillaLodNear = ctx.nearPlane();
                        lastVanillaLodFar = ctx.farPlane();
                    }
                }
                // Clear depth so vanilla terrain renders on top with its native 0.05..far precision
                GL11C.glClear(GL11C.GL_DEPTH_BUFFER_BIT);
                if (ctx.shaderActive()) {
                    GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, prevReadFbo);
                    GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
                }
            }
        }
        return true;
    }

    public void clearFrameDepthState() {
        hasVanillaLodDepth = false;
    }

    /**
     * Merges reprojected 1:1 vanilla LOD depth into {@code mainTarget}'s depth buffer right before
     * {@code LevelRenderer.renderClouds} so vanilla clouds and weather occlude behind closer LODs
     * while still rendering in front of farther mountains (works in Fast, Fancy, and Fabulous).
     */
    public void mergeLodDepthIntoMainDepth(int emptyVao, Matrix4f vanillaProj) {
        if (!hasVanillaLodDepth) {
            return;
        }
        hasVanillaLodDepth = false;
        if (depthMergeShader == null || !vanillaDepthFboComplete || vanillaDepthTex <= 0 || emptyVao <= 0) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        RenderTarget mainTarget = mc.getMainRenderTarget();
        if (mainTarget == null || mainTarget.width != vanillaDepthW || mainTarget.height != vanillaDepthH) {
            return;
        }
        float vanNear = 0.05f;
        float vanFar = (mc.gameRenderer != null)
                ? Math.max(vanNear + 1.0f, mc.gameRenderer.getDepthFar())
                : 1024.0f;

        GlStateSnapshot snapshot = GlStateSnapshot.capture();
        try {
            mainTarget.bindWrite(false);
            GL11C.glViewport(0, 0, mainTarget.width, mainTarget.height);
            RenderSystem.disableScissor();
            GL11C.glDisable(GL11C.GL_STENCIL_TEST);
            RenderSystem.colorMask(false, false, false, false);
            RenderSystem.disableBlend();
            RenderSystem.disableCull();
            RenderSystem.enableDepthTest();
            RenderSystem.depthFunc(GL11C.GL_LESS);
            RenderSystem.depthMask(true);

            depthMergeShader.bind();
            RenderSystem.activeTexture(GL13C.GL_TEXTURE0);
            RenderSystem.bindTexture(vanillaDepthTex);
            GL20C.glUniform1i(depthMergeShader.getUniformLocation("u_LodDepth"), 0);
            GL20C.glUniform1f(depthMergeShader.getUniformLocation("u_LodNear"), lastVanillaLodNear);
            GL20C.glUniform1f(depthMergeShader.getUniformLocation("u_LodFar"), lastVanillaLodFar);
            GL20C.glUniform1f(depthMergeShader.getUniformLocation("u_VanNear"), vanNear);
            GL20C.glUniform1f(depthMergeShader.getUniformLocation("u_VanFar"), vanFar);

            GL30C.glBindVertexArray(emptyVao);
            GL11C.glDrawArrays(GL11C.GL_TRIANGLES, 0, 3);
        } finally {
            LodShaderProgram.unbind();
            snapshot.restore(vanillaProj);
        }
    }

    public int getLastFallbackDraws() {
        return lastFallbackDraws;
    }

    public void resetFallbackDraws() {
        lastFallbackDraws = 0;
    }

    private void drawModelPass(
            boolean gl46,
            FrameContext ctx,
            boolean clipWithCopiedVanillaDepth,
            float fogStart,
            float fogEnd,
            boolean hasLightMap
    ) {
        if (modelRenderShader == null) {
            return;
        }
        LodGpuArena arena = ctx.arena();
        int modelDraws = gl46 ? -1 : arena.readModelDrawCounterFallback();
        if (!gl46 && modelDraws <= 0) {
            return;
        }
        Vec3 camPos = ctx.camPos();
        float[] fogColor = ctx.fogColor();
        modelRenderShader.bind();
        GL20C.glUniform1i(modelRenderShader.getUniformLocation("u_BlockAtlas"), 0);
        GL20C.glUniform1i(modelRenderShader.getUniformLocation("u_VanillaDepth"), 1);
        GL20C.glUniform1i(modelRenderShader.getUniformLocation("u_ClipVanillaDepth"), clipWithCopiedVanillaDepth ? 1 : 0);
        GL20C.glUniform1i(modelRenderShader.getUniformLocation("u_LightMap"), 2);
        GL20C.glUniform1i(modelRenderShader.getUniformLocation("u_HasLightMap"), hasLightMap ? 1 : 0);
        uploadMat4(modelRenderShader.getUniformLocation("u_ViewProj"), ctx.viewProj());
        GL20C.glUniform3f(modelRenderShader.getUniformLocation("u_CameraPos"), (float) camPos.x, (float) camPos.y, (float) camPos.z);
        GL20C.glUniform4f(modelRenderShader.getUniformLocation("u_FogColor"), fogColor[0], fogColor[1], fogColor[2], fogColor[3]);
        GL20C.glUniform1f(modelRenderShader.getUniformLocation("u_FogStart"), fogStart);
        GL20C.glUniform1f(modelRenderShader.getUniformLocation("u_FogEnd"), fogEnd);
        GL20C.glUniform1f(modelRenderShader.getUniformLocation("u_SkyBrightness"), ctx.skyBrightness());
        GL20C.glUniform1f(modelRenderShader.getUniformLocation("u_VanillaCutoff"), ctx.vanillaCutoffBlocks());
        GL20C.glUniform1f(modelRenderShader.getUniformLocation("u_TransitionWidth"), ctx.transitionWidth());
        FrustumHiZStage.uploadVanillaChunkMask(modelRenderShader, ctx.vanillaCoverage());

        GL11C.glDepthMask(true);
        GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, arena.getModelIndirectCmdSsbo());
        if (gl46) {
            GL15C.glBindBuffer(GL46C.GL_PARAMETER_BUFFER, arena.getModelDrawCounterSsbo());
            GL46C.glMultiDrawArraysIndirectCount(GL11C.GL_TRIANGLES, 0L, 0L, ctx.sectionCount(), 0);
        } else {
            GL43C.glMultiDrawArraysIndirect(GL11C.GL_TRIANGLES, 0L, modelDraws, 0);
        }
    }

    private boolean copyMainDepthToScratch(RenderTarget mainTarget) {
        int w = mainTarget.width;
        int h = mainTarget.height;
        int mainDepthTex = mainTarget.getDepthTextureId();
        if (w <= 0 || h <= 0 || mainDepthTex <= 0) {
            return false;
        }
        int prevReadFbo = GL11C.glGetInteger(GL30C.GL_READ_FRAMEBUFFER_BINDING);
        int prevDrawFbo = GL11C.glGetInteger(GL30C.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevTex2D = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        try {
            if (vanillaDepthFbo == 0 || w != vanillaDepthW || h != vanillaDepthH || mainDepthTex != vanillaDepthSrcTexId) {
                GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, mainDepthTex);
                int fmt = GL11C.glGetTexLevelParameteri(GL11C.GL_TEXTURE_2D, 0, GL30C.GL_TEXTURE_INTERNAL_FORMAT);
                if (fmt <= 0) {
                    return false;
                }
                if (vanillaDepthFbo == 0 || w != vanillaDepthW || h != vanillaDepthH || fmt != vanillaDepthFormat) {
                    releaseVanillaDepthScratch();
                    vanillaDepthTex = GL11C.glGenTextures();
                    GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, vanillaDepthTex);
                    boolean depthStencil24 = fmt == GL30C.GL_DEPTH24_STENCIL8;
                    boolean depthStencil32f = fmt == GL30C.GL_DEPTH32F_STENCIL8;
                    int uploadFmt = (depthStencil24 || depthStencil32f) ? GL30C.GL_DEPTH_STENCIL : GL11C.GL_DEPTH_COMPONENT;
                    int uploadType = depthStencil24 ? GL30C.GL_UNSIGNED_INT_24_8
                            : (depthStencil32f ? GL30C.GL_FLOAT_32_UNSIGNED_INT_24_8_REV : GL11C.GL_FLOAT);
                    GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, fmt, w, h, 0,
                            uploadFmt, uploadType, 0L);
                    GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
                    GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);

                    vanillaDepthFbo = GL30C.glGenFramebuffers();
                    GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, vanillaDepthFbo);
                    int attachment = (depthStencil24 || depthStencil32f)
                            ? GL30C.GL_DEPTH_STENCIL_ATTACHMENT
                            : GL30C.GL_DEPTH_ATTACHMENT;
                    GL30C.glFramebufferTexture2D(GL30C.GL_FRAMEBUFFER, attachment, GL11C.GL_TEXTURE_2D, vanillaDepthTex, 0);
                    vanillaDepthFboComplete = GL30C.glCheckFramebufferStatus(GL30C.GL_FRAMEBUFFER) == GL30C.GL_FRAMEBUFFER_COMPLETE;
                    vanillaDepthW = w;
                    vanillaDepthH = h;
                    vanillaDepthFormat = fmt;
                }
                vanillaDepthSrcTexId = mainDepthTex;
            }
            if (!vanillaDepthFboComplete) {
                return false;
            }
            GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, mainTarget.frameBufferId);
            GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, vanillaDepthFbo);
            GL30C.glBlitFramebuffer(0, 0, w, h, 0, 0, w, h, GL11C.GL_DEPTH_BUFFER_BIT, GL11C.GL_NEAREST);
            return true;
        } finally {
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex2D);
            GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, prevReadFbo);
            GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
        }
    }

    private void restoreMainDepthFromScratch(RenderTarget mainTarget, int prevDrawFbo, int prevReadFbo) {
        GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, vanillaDepthFbo);
        GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, mainTarget.frameBufferId);
        GL30C.glBlitFramebuffer(0, 0, vanillaDepthW, vanillaDepthH, 0, 0, vanillaDepthW, vanillaDepthH,
                GL11C.GL_DEPTH_BUFFER_BIT, GL11C.GL_NEAREST);
        GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, prevReadFbo);
        GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
    }

    private void releaseVanillaDepthScratch() {
        if (vanillaDepthFbo != 0) {
            GL30C.glDeleteFramebuffers(vanillaDepthFbo);
            vanillaDepthFbo = 0;
        }
        if (vanillaDepthTex != 0) {
            GL11C.glDeleteTextures(vanillaDepthTex);
            vanillaDepthTex = 0;
        }
        vanillaDepthW = 0;
        vanillaDepthH = 0;
        vanillaDepthFormat = 0;
        vanillaDepthSrcTexId = 0;
        vanillaDepthFboComplete = false;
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
            if (mat4Scratch == null) {
                mat4Scratch = MemoryUtil.memAllocFloat(16);
            }
            renderShader = LodShaderProgram.createGraphics(
                    "/assets/seedgenlod/shaders/vanilla/lod.vert",
                    "/assets/seedgenlod/shaders/vanilla/lod.frag"
            );
            modelRenderShader = LodShaderProgram.createGraphics(
                    "/assets/seedgenlod/shaders/vanilla/lod_model.vert",
                    "/assets/seedgenlod/shaders/vanilla/lod_model.frag"
            );
            depthMergeShader = LodShaderProgram.createGraphics(
                    "/assets/seedgenlod/shaders/common/fullscreen.vert",
                    "/assets/seedgenlod/shaders/vanilla/lod_depth_merge.frag"
            );
            return true;
        } catch (Exception e) {
            supported = false;
            SeedgenLodMod.LOGGER.error("Failed to initialize vanilla LOD shader pipeline", e);
            return false;
        }
    }

    private void uploadMat4(int location, Matrix4f mat) {
        mat4Scratch.clear();
        mat.get(mat4Scratch);
        GL20C.glUniformMatrix4fv(location, false, mat4Scratch);
    }

    @Override
    public void destroy() {
        hasVanillaLodDepth = false;
        releaseVanillaDepthScratch();
        if (renderShader != null) { renderShader.destroy(); renderShader = null; }
        if (modelRenderShader != null) { modelRenderShader.destroy(); modelRenderShader = null; }
        if (depthMergeShader != null) { depthMergeShader.destroy(); depthMergeShader = null; }
        if (mat4Scratch != null) {
            MemoryUtil.memFree(mat4Scratch);
            mat4Scratch = null;
        }
        initialized = false;
    }
}

