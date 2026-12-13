package dev.seedgenlod.compat.iris;

import dev.seedgenlod.render.common.ExpandedQuadArena;
import dev.seedgenlod.render.common.FrameContext;
import dev.seedgenlod.render.common.FrameState;
import dev.seedgenlod.render.common.DepthRangeMath;
import dev.seedgenlod.render.common.ProjectionMath;
import dev.seedgenlod.render.common.GlStateSnapshot;
import dev.seedgenlod.render.common.GlTextureUtils;
import dev.seedgenlod.render.common.LodGpuArena;
import dev.seedgenlod.render.common.LodGpuProfiler;
import dev.seedgenlod.render.common.LodRenderPipeline;
import dev.seedgenlod.render.common.LodShaderProgram;
import dev.seedgenlod.render.shadow.ShadowResources;
import dev.seedgenlod.render.shadow.TerrainSunShadowClipmap;

import dev.seedgenlod.compat.dh.SeedgenDhCompatBridge;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexSorting;
import dev.seedgenlod.Config;
import dev.seedgenlod.SeedgenLodMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL40C;
import org.lwjgl.opengl.GL42C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.system.MemoryUtil;

import java.nio.FloatBuffer;

/**
 * Universal Iris G-buffer LOD renderer.
 * Expands compacted LOD/model quads on GPU into {@code IrisVertexFormats.TERRAIN}, draws through Iris's active
 * {@code TERRAIN_CUTOUT} / {@code TERRAIN_TRANSLUCENT} shaders into an isolated high-precision depth buffer,
 * and re-projects LOD depth into Iris {@code depthtex0} for composite/post-processing compatibility.
 */
public final class IrisLodRenderer implements LodRenderPipeline {
    public static final int INITIAL_OPAQUE_QUADS = ExpandedQuadArena.INITIAL_OPAQUE_QUADS;
    public static final int MAX_OPAQUE_QUADS_LIMIT = ExpandedQuadArena.MAX_OPAQUE_QUADS_LIMIT;
    public static final int INITIAL_WATER_QUADS = ExpandedQuadArena.INITIAL_WATER_QUADS;
    public static final int MAX_WATER_QUADS_LIMIT = ExpandedQuadArena.MAX_WATER_QUADS_LIMIT;
    private static final int TERRAIN_STRIDE_BYTES = IrisCompat.EXPECTED_TERRAIN_VERTEX_STRIDE; // 52 bytes

    private boolean initialized = false;
    private boolean supported = true;

    private LodShaderProgram expandTerrainShader;
    private LodShaderProgram expandModelShader;
    private LodShaderProgram depthMaskShader;
    private LodShaderProgram depthTransferShader;

    private int terrainVaoOpaque = 0;
    private int terrainVaoWater = 0;
    private int builtOpaqueVersion = -1;
    private int builtWaterVersion = -1;
    private VertexFormat builtTerrainFormat = null;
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

    private final Matrix4f frameExtProj = new Matrix4f();
    private final Matrix4f frameVanillaViewProj = new Matrix4f();
    private final Matrix4f projInvScratch = new Matrix4f();
    private final FloatBuffer projUniformScratch = MemoryUtil.memAllocFloat(16);
    private Vec3 frameCamPos = Vec3.ZERO;

    private float frameLodNear = 1.0f;
    private float frameLodFar = 4096.0f;
    private float frameLodHorizon = 4096.0f;
    private float frameEffectiveFar = 4096.0f;

    public static boolean shouldExtendShaderProjection() {
        return !SeedgenDhCompatBridge.isActive()
                && IrisCompat.isShaderPackInUse()
                && IrisCompat.isUniversalGbufferSupported()
                && Config.SPEC.isLoaded()
                && Config.SEEDGEN_ENABLED.get()
                && Config.PUSH_VANILLA_FOG.get();
    }

    /**
     * Extends Minecraft's projection far plane while Iris shaders + SeedgenLOD are active so
     * depthtex0/depthtex1 store 1:1 linear meters far into the LOD horizon (fixing clouds & SSR).
     */
    public static float computeExtendedShaderDepthFar(float vanillaDepthFar) {
        int lodDistBlocks = Config.SPEC.isLoaded() ? Config.LOD_DISTANCE_CHUNKS.get() * 16 : 0;
        return DepthRangeMath.computeExtendedShaderDepthFar(vanillaDepthFar, lodDistBlocks, shouldExtendShaderProjection());
    }

    /**
     * Computes the effective Iris `far` uniform in blocks matching our depthtex0 horizon so
     * border fog and cloud culling align consistently across deferred, composite, and G-buffer passes.
     */
    public static int computeEffectiveIrisFarBlocks(int vanillaBlocks) {
        if (SeedgenDhCompatBridge.isActive()) {
            return vanillaBlocks;
        }
        boolean enabled = (FrameState.isUniversalGbufferActive() || IrisCompat.isShaderPackInUse())
                && IrisCompat.isUniversalGbufferSupported()
                && Config.SPEC.isLoaded()
                && Config.SEEDGEN_ENABLED.get()
                && Config.PUSH_VANILLA_FOG.get();
        int lodDistBlocks = Config.SPEC.isLoaded() ? Config.LOD_DISTANCE_CHUNKS.get() * 16 : vanillaBlocks;
        return DepthRangeMath.computeEffectiveIrisFarBlocks(vanillaBlocks, lodDistBlocks, enabled);
    }

    @Override
    public boolean renderOpaque(FrameContext ctx) {
        return prepareAndRenderOpaque(
                ctx.arena(),
                ctx.expandedArena(),
                ctx.vanillaProj(),
                ctx.modelView(),
                ctx.camPos(),
                ctx.nearPlane(),
                ctx.farPlane(),
                ctx.maxLodDistBlocks(),
                ctx.undergroundCam(),
                ctx.profiler(),
                ctx.hiZConsumer(),
                ctx.sunShadowClipmap()
        );
    }

    @Override
    public void renderTranslucent(
            ExpandedQuadArena expandedArena,
            Matrix4f vanillaProj,
            Matrix4f modelView,
            LodGpuProfiler profiler
    ) {
        renderTranslucentWater(expandedArena, vanillaProj, modelView, profiler);
    }

    public boolean prepareAndRenderOpaque(
            LodGpuArena arena,
            ExpandedQuadArena expandedArena,
            Matrix4f vanillaProj,
            Matrix4f modelView,
            Vec3 camPos,
            float lodNear,
            float lodFar,
            float lodHorizon,
            boolean undergroundCam,
            LodGpuProfiler profiler,
            FrameContext.DepthConsumer hiZConsumer,
            @javax.annotation.Nullable TerrainSunShadowClipmap sunShadowClipmap
    ) {
        if (!ensureReady(expandedArena)) {
            return false;
        }
        int irisDepthTex = IrisCompat.getIrisDepthTextureId();

        ShaderInstance cutoutShader = IrisCompat.getTerrainCutoutShader();
        VertexFormat terrainFormat = IrisCompat.getTerrainVertexFormat();
        if (cutoutShader == null || terrainFormat == null || irisDepthTex <= 0) {
            return false;
        }

        int[] dims = GlTextureUtils.queryTexture2DInfo(irisDepthTex);
        if (dims[0] <= 0 || dims[1] <= 0 || dims[2] <= 0 || !ensureDepthTargets(dims[0], dims[1], dims[2])) {
            return false;
        }

        ProjectionMath.extendProjectionDepth(vanillaProj, lodNear, lodFar, frameExtProj);
        frameLodNear = lodNear;
        frameLodFar = lodFar;
        frameLodHorizon = lodHorizon;
        frameVanillaViewProj.set(vanillaProj).mul(modelView);
        frameCamPos = camPos;
        lastIrisDepthTexId = irisDepthTex;
        lastIrisNoHandDepthTexId = IrisCompat.getIrisNoHandDepthTextureId();
        Minecraft mc = Minecraft.getInstance();
        int vanillaBlocks = mc.gameRenderer != null ? Math.max(16, Math.round(mc.gameRenderer.getRenderDistance())) : 192;
        boolean extendFog = Config.SPEC.isLoaded() && Config.SEEDGEN_ENABLED.get() && Config.PUSH_VANILLA_FOG.get();
        frameEffectiveFar = DepthRangeMath.computeEffectiveIrisFarBlocks(vanillaBlocks, Math.round(lodHorizon), extendFog);

        GlStateSnapshot saved = GlStateSnapshot.capture();
        try {
            GL43C.glCopyImageSubData(
                    irisDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                    vanillaRealDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                    dims[0], dims[1], 1
            );
            if (profiler != null) profiler.beginPass(LodGpuProfiler.Pass.EXPAND);
            expandQuads(arena, expandedArena, camPos, terrainFormat, sunShadowClipmap);
            if (profiler != null) profiler.endPass();

            if (profiler != null) profiler.beginPass(LodGpuProfiler.Pass.DEPTH);
            runDepthMaskPass(0, irisDepthTex, 0, 0);
            if (profiler != null) profiler.endPass();

            if (profiler != null) profiler.beginPass(LodGpuProfiler.Pass.OPAQUE);
            boolean rendered = drawThroughIrisShader(
                    cutoutShader, terrainFormat, terrainVaoOpaque, expandedArena.getDrawSsbo(),
                    ExpandedQuadArena.OPAQUE_CMD_OFFSET, vanillaProj, modelView, dims[0], dims[1], false
            );
            if (profiler != null) profiler.endPass();
            if (!rendered) {
                return false;
            }

            GL43C.glCopyImageSubData(
                    lodDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                    lodSolidDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                    dims[0], dims[1], 1
            );

            if (profiler != null) profiler.beginPass(LodGpuProfiler.Pass.DEPTH);
            runDepthTransferPass(irisDepthTex, dims[0], dims[1], frameLodNear, frameLodFar);
            int noTranslucentsDepthTex = IrisCompat.getIrisNoTranslucentsDepthTextureId();
            if (noTranslucentsDepthTex > 0
                    && noTranslucentsDepthTex != irisDepthTex
                    && GL11C.glIsTexture(noTranslucentsDepthTex)) {
                int[] ntDims = GlTextureUtils.queryTexture2DInfo(noTranslucentsDepthTex);
                if (ntDims[0] == dims[0] && ntDims[1] == dims[1] && ntDims[2] == dims[2]) {
                    GL43C.glCopyImageSubData(
                            irisDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                            noTranslucentsDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                            dims[0], dims[1], 1
                    );
                }
            }
            GL43C.glCopyImageSubData(
                    irisDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                    postLodOpaqueDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                    dims[0], dims[1], 1
            );
            if (profiler != null) profiler.endPass();

            if (hiZConsumer != null) {
                hiZConsumer.accept(lodSolidDepthTex, dims[0], dims[1]);
            }
            return true;
        } finally {
            saved.restore(vanillaProj);
        }
    }

    public void renderTranslucentWater(
            ExpandedQuadArena expandedArena,
            Matrix4f vanillaProj,
            Matrix4f modelView,
            LodGpuProfiler profiler
    ) {
        if (!supported || !initialized || depthWidth <= 0 || depthHeight <= 0 || postLodOpaqueDepthTex == 0) {
            return;
        }
        ShaderInstance waterShader = IrisCompat.getTerrainTranslucentShader();
        VertexFormat terrainFormat = IrisCompat.getTerrainVertexFormat();
        int irisDepthTex = IrisCompat.getIrisDepthTextureId();
        if (waterShader == null || terrainFormat == null || irisDepthTex <= 0) {
            return;
        }
        syncVaos(expandedArena, terrainFormat);

        int[] dims = GlTextureUtils.queryTexture2DInfo(irisDepthTex);
        if (dims[0] != depthWidth || dims[1] != depthHeight) {
            return;
        }
        lastIrisDepthTexId = irisDepthTex;
        int noHandTex = IrisCompat.getIrisNoHandDepthTextureId();
        if (noHandTex > 0) {
            lastIrisNoHandDepthTexId = noHandTex;
        }

        GlStateSnapshot saved = GlStateSnapshot.capture();
        try {
            if (profiler != null) profiler.beginPass(LodGpuProfiler.Pass.DEPTH);
            runDepthMaskPass(1, irisDepthTex, postLodOpaqueDepthTex, lodSolidDepthTex);
            if (profiler != null) profiler.endPass();

            if (profiler != null) profiler.beginPass(LodGpuProfiler.Pass.WATER);
            boolean rendered = drawThroughIrisShader(
                    waterShader, terrainFormat, terrainVaoWater, expandedArena.getDrawSsbo(),
                    ExpandedQuadArena.WATER_CMD_OFFSET, vanillaProj, modelView, dims[0], dims[1], true
            );
            if (profiler != null) profiler.endPass();
            if (rendered) {
                float vanFar = Minecraft.getInstance().gameRenderer.getDepthFar();
                if (profiler != null) profiler.beginPass(LodGpuProfiler.Pass.DEPTH);
                runDepthTransferPass(irisDepthTex, dims[0], dims[1], 0.05f, vanFar);
                if (profiler != null) profiler.endPass();
            }
        } finally {
            saved.restore(vanillaProj);
        }
    }

    public boolean isReadyForRealChunkShadowOverlay() {
        return supported && initialized && vanillaRealDepthTex != 0 && depthWidth > 0 && depthHeight > 0;
    }

    public int getVanillaRealDepthTex() { return vanillaRealDepthTex; }
    public int getDepthWidth() { return depthWidth; }
    public int getDepthHeight() { return depthHeight; }
    public int getLastIrisDepthTexId() { return lastIrisDepthTexId; }
    public int getLastIrisNoHandDepthTexId() { return lastIrisNoHandDepthTexId; }
    public Matrix4f getFrameVanillaViewProj() { return frameVanillaViewProj; }
    public Vec3 getFrameCamPos() { return frameCamPos; }

    private void expandQuads(
            LodGpuArena arena,
            ExpandedQuadArena expandedArena,
            Vec3 camPos,
            VertexFormat terrainFormat,
            @javax.annotation.Nullable TerrainSunShadowClipmap sunShadowClipmap
    ) {
        expandedArena.pollAsyncCapacityFeedback();
        syncVaos(expandedArena, terrainFormat);
        expandedArena.zeroDrawBuffer();

        int waterEntityId = IrisCompat.getWaterBlockEntityId();
        int lavaEntityId = IrisCompat.getLavaBlockEntityId();
        int emissiveEntityId = IrisCompat.getEmissiveBlockEntityId();

        Minecraft mc = Minecraft.getInstance();
        float seaLevel = mc.level != null ? (float) mc.level.getSeaLevel() : 63.0f;

        // Pass A: Expand Terrain & SubBox & Cross quads from QuadBuffer -> opaqueVbo + waterVbo
        expandedArena.bindTerrainExpandBuffers(arena);
        int atlasTexId = mc.getTextureManager().getTexture(InventoryMenu.BLOCK_ATLAS).getId();
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, atlasTexId);
        long solidUvPacked = dev.seedgenlod.visual.BlockVisualResolver.resolveAtlasUv(
                net.minecraft.world.level.block.Blocks.SNOW_BLOCK.defaultBlockState());
        float solidU = 0.0f;
        float solidV = 0.0f;
        if (solidUvPacked != 0L) {
            int zWord = (int) (solidUvPacked & 0xFFFFFFFFL);
            int wWord = (int) ((solidUvPacked >>> 32) & 0xFFFFFFFFL);
            float minU = (zWord & 0xFFFF) / 65535.0f;
            float minV = ((zWord >>> 16) & 0xFFFF) / 65535.0f;
            float sizeU = (wWord & 0xFFFF) / 65535.0f;
            float sizeV = ((wWord >>> 16) & 0xFFFF) / 65535.0f;
            solidU = minU + 0.5f * sizeU;
            solidV = minV + 0.5f * sizeV;
        }
        expandTerrainShader.bind();
        GL20C.glUniform3f(expandTerrainShader.getUniformLocation("u_CameraPos"),
                (float) camPos.x, (float) camPos.y, (float) camPos.z);
        GL30C.glUniform1ui(expandTerrainShader.getUniformLocation("u_MaxOpaqueQuads"), expandedArena.getOpaqueQuadCapacity());
        GL30C.glUniform1ui(expandTerrainShader.getUniformLocation("u_MaxWaterQuads"), expandedArena.getWaterQuadCapacity());
        GL20C.glUniform1i(expandTerrainShader.getUniformLocation("u_WaterEntityId"), waterEntityId);
        GL20C.glUniform1i(expandTerrainShader.getUniformLocation("u_LavaEntityId"), lavaEntityId);
        GL20C.glUniform1i(expandTerrainShader.getUniformLocation("u_EmissiveEntityId"), emissiveEntityId);
        GL20C.glUniform1i(expandTerrainShader.getUniformLocation("u_Finalize"), 0);
        GL20C.glUniform1f(expandTerrainShader.getUniformLocation("u_SeaLevel"), seaLevel);
        GL20C.glUniform1i(expandTerrainShader.getUniformLocation("u_BlockAtlas"), 0);
        GL20C.glUniform2f(expandTerrainShader.getUniformLocation("u_SolidUv"), solidU, solidV);

        int[] savedShadowTex = ShadowResources.bindClipmapUniforms(expandTerrainShader, sunShadowClipmap, 1, 2);

        GL15C.glBindBuffer(GL43C.GL_DISPATCH_INDIRECT_BUFFER, arena.getDrawCounterSsbo());
        GL43C.glDispatchComputeIndirect(4L);
        GL42C.glMemoryBarrier(GL43C.GL_SHADER_STORAGE_BARRIER_BIT);

        ShadowResources.restoreClipmapTextures(savedShadowTex, 1, 2);

        // Pass B: Expand Baked/Curved ModelQuads -> opaqueVbo
        expandedArena.bindModelExpandBuffers(arena);

        expandModelShader.bind();
        GL20C.glUniform3f(expandModelShader.getUniformLocation("u_CameraPos"),
                (float) camPos.x, (float) camPos.y, (float) camPos.z);
        GL30C.glUniform1ui(expandModelShader.getUniformLocation("u_MaxOpaqueQuads"), expandedArena.getOpaqueQuadCapacity());
        GL20C.glUniform1i(expandModelShader.getUniformLocation("u_EmissiveEntityId"), emissiveEntityId);

        GL15C.glBindBuffer(GL43C.GL_DISPATCH_INDIRECT_BUFFER, arena.getModelDrawCounterSsbo());
        GL43C.glDispatchComputeIndirect(4L);
        GL42C.glMemoryBarrier(GL43C.GL_SHADER_STORAGE_BARRIER_BIT);

        // Pass C: Finalize DrawElementsIndirectCommand structs inside drawSsbo
        expandedArena.bindTerrainExpandBuffers(arena);
        expandTerrainShader.bind();
        GL20C.glUniform1i(expandTerrainShader.getUniformLocation("u_Finalize"), 1);
        GL43C.glDispatchCompute(1, 1, 1);

        GL15C.glBindBuffer(GL43C.GL_DISPATCH_INDIRECT_BUFFER, 0);
        GL42C.glMemoryBarrier(GL42C.GL_COMMAND_BARRIER_BIT
                | GL43C.GL_VERTEX_ATTRIB_ARRAY_BARRIER_BIT
                | GL43C.GL_SHADER_STORAGE_BARRIER_BIT);
        LodShaderProgram.unbind();
        expandedArena.recordAsyncCounterReadback();
        arena.bindStorageBuffers();
    }

    private void runDepthMaskPass(int mode, int vanDepthTex, int vanSolidTex, int prevLodSolidTex) {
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
        GL20C.glUniform1f(depthMaskShader.getUniformLocation("u_LodNear"), frameLodNear);
        GL20C.glUniform1f(depthMaskShader.getUniformLocation("u_LodFar"), frameLodFar);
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

    private boolean drawThroughIrisShader(
            ShaderInstance shader,
            VertexFormat terrainFormat,
            int vaoId,
            int drawSsbo,
            long cmdByteOffset,
            Matrix4f vanillaProj,
            Matrix4f modelView,
            int width,
            int height,
            boolean translucent
    ) {
        Minecraft mc = Minecraft.getInstance();
        int atlasTexId = mc.getTextureManager().getTexture(InventoryMenu.BLOCK_ATLAS).getId();
        RenderSystem.activeTexture(GL13C.GL_TEXTURE0);
        RenderSystem.bindTexture(atlasTexId);
        RenderSystem.setShaderTexture(0, atlasTexId);
        mc.gameRenderer.lightTexture().turnOnLightLayer();

        // Translucent water samples depthtex1 (vanillaProj) and compares gl_FragCoord.z against it, so use vanillaProj for water.
        Matrix4f activeProj = translucent ? vanillaProj : frameExtProj;
        RenderSystem.setProjectionMatrix(activeProj, VertexSorting.DISTANCE_TO_ORIGIN);
        shader.setDefaultUniforms(VertexFormat.Mode.TRIANGLES, modelView, activeProj, mc.getWindow());
        shader.apply();
        if (shader.CHUNK_OFFSET != null) {
            shader.CHUNK_OFFSET.set(0.0f, 0.0f, 0.0f);
            shader.CHUNK_OFFSET.upload();
        }
        int farLoc = GL20C.glGetUniformLocation(shader.getId(), "far");
        if (farLoc >= 0) {
            GL20C.glUniform1f(farLoc, frameEffectiveFar);
        }
        int projLoc = GL20C.glGetUniformLocation(shader.getId(), "gbufferProjection");
        if (projLoc >= 0) {
            projUniformScratch.clear();
            activeProj.get(projUniformScratch);
            GL20C.glUniformMatrix4fv(projLoc, false, projUniformScratch);
        }
        int projInvLoc = GL20C.glGetUniformLocation(shader.getId(), "gbufferProjectionInverse");
        if (projInvLoc >= 0) {
            projUniformScratch.clear();
            activeProj.invert(projInvScratch).get(projUniformScratch);
            GL20C.glUniformMatrix4fv(projInvLoc, false, projUniformScratch);
        }

        int prevDepthType = GL30C.glGetFramebufferAttachmentParameteri(
                GL30C.GL_DRAW_FRAMEBUFFER, GL30C.GL_DEPTH_ATTACHMENT, GL30C.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE);
        int prevDepthName = prevDepthType == GL11C.GL_TEXTURE
                ? GL30C.glGetFramebufferAttachmentParameteri(
                        GL30C.GL_DRAW_FRAMEBUFFER, GL30C.GL_DEPTH_ATTACHMENT, GL30C.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME)
                : 0;
        int prevStencilType = GL30C.glGetFramebufferAttachmentParameteri(
                GL30C.GL_DRAW_FRAMEBUFFER, GL30C.GL_STENCIL_ATTACHMENT, GL30C.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE);
        int prevStencilName = prevStencilType == GL11C.GL_TEXTURE
                ? GL30C.glGetFramebufferAttachmentParameteri(
                        GL30C.GL_DRAW_FRAMEBUFFER, GL30C.GL_STENCIL_ATTACHMENT, GL30C.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME)
                : 0;

        boolean swapped = false;
        try {
            if (prevStencilName != 0) {
                GL30C.glFramebufferTexture2D(GL30C.GL_DRAW_FRAMEBUFFER, GL30C.GL_STENCIL_ATTACHMENT, GL11C.GL_TEXTURE_2D, 0, 0);
            }
            GL30C.glFramebufferTexture2D(GL30C.GL_DRAW_FRAMEBUFFER, GL30C.GL_DEPTH_ATTACHMENT, GL11C.GL_TEXTURE_2D, lodDepthTex, 0);
            swapped = true;

            if (GL30C.glCheckFramebufferStatus(GL30C.GL_DRAW_FRAMEBUFFER) != GL30C.GL_FRAMEBUFFER_COMPLETE) {
                return false;
            }

            GL11C.glViewport(0, 0, width, height);
            GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
            GL11C.glDisable(GL11C.GL_STENCIL_TEST);
            GL11C.glEnable(GL11C.GL_DEPTH_TEST);
            GL11C.glDepthFunc(GL11C.GL_LEQUAL);
            GL11C.glDepthMask(true);
            GL11C.glEnable(GL11C.GL_CULL_FACE);
            GL11C.glCullFace(GL11C.GL_BACK);
            if (translucent) {
                GL11C.glEnable(GL11C.GL_POLYGON_OFFSET_FILL);
                GL11C.glPolygonOffset(-0.5f, -2.0f);
            }
            // Respect per-buffer blend & color masks configured by shader.apply() (e.g. Complementary colortex4/8 = off).

            GL30C.glBindVertexArray(vaoId);
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, drawSsbo);
            GL40C.glDrawElementsIndirect(GL11C.GL_TRIANGLES, GL11C.GL_UNSIGNED_INT, cmdByteOffset);
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, 0);
            GL30C.glBindVertexArray(0);
            if (translucent) {
                GL11C.glDisable(GL11C.GL_POLYGON_OFFSET_FILL);
                GL11C.glPolygonOffset(0.0f, 0.0f);
            }
            return true;
        } finally {
            if (translucent) {
                GL11C.glDisable(GL11C.GL_POLYGON_OFFSET_FILL);
                GL11C.glPolygonOffset(0.0f, 0.0f);
            }
            if (swapped) {
                GL30C.glFramebufferTexture2D(GL30C.GL_DRAW_FRAMEBUFFER, GL30C.GL_DEPTH_ATTACHMENT, GL11C.GL_TEXTURE_2D, prevDepthName, 0);
                if (prevStencilName != 0) {
                    GL30C.glFramebufferTexture2D(GL30C.GL_DRAW_FRAMEBUFFER, GL30C.GL_STENCIL_ATTACHMENT, GL11C.GL_TEXTURE_2D, prevStencilName, 0);
                }
            }
            shader.clear();
            RenderSystem.setProjectionMatrix(vanillaProj, VertexSorting.DISTANCE_TO_ORIGIN);
        }
    }

    private void runDepthTransferPass(int irisDepthTex, int width, int height, float srcNear, float srcFar) {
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

        Minecraft mc = Minecraft.getInstance();
        float vanFar = mc.gameRenderer.getDepthFar();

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
        GL20C.glUniform1f(depthTransferShader.getUniformLocation("u_LodHorizon"), frameLodHorizon);

        GL30C.glBindVertexArray(emptyFsVao);
        GL11C.glDrawArrays(GL11C.GL_TRIANGLES, 0, 3);
        GL30C.glBindVertexArray(0);
        LodShaderProgram.unbind();
        RenderSystem.colorMask(true, true, true, true);
    }

    private boolean ensureReady(ExpandedQuadArena expandedArena) {
        if (!supported || !expandedArena.ensureReady()) {
            return false;
        }
        VertexFormat terrainFormat = IrisCompat.getTerrainVertexFormat();
        if (terrainFormat == null || terrainFormat.getVertexSize() != TERRAIN_STRIDE_BYTES) {
            supported = false;
            return false;
        }
        if (initialized) {
            syncVaos(expandedArena, terrainFormat);
            return true;
        }
        initialized = true;
        if (!GL.getCapabilities().OpenGL43) {
            supported = false;
            return false;
        }

        try {
            expandTerrainShader = LodShaderProgram.createCompute("/assets/seedgenlod/shaders/iris/expand_iris_terrain.comp");
            expandModelShader = LodShaderProgram.createCompute("/assets/seedgenlod/shaders/iris/expand_iris_model.comp");
            depthMaskShader = LodShaderProgram.createGraphics(
                    "/assets/seedgenlod/shaders/common/fullscreen.vert",
                    "/assets/seedgenlod/shaders/iris/iris_depth_mask.frag");
            depthTransferShader = LodShaderProgram.createGraphics(
                    "/assets/seedgenlod/shaders/common/fullscreen.vert",
                    "/assets/seedgenlod/shaders/iris/iris_depth_transfer.frag");

            syncVaos(expandedArena, terrainFormat);
            emptyFsVao = GL30C.glGenVertexArrays();

            SeedgenLodMod.LOGGER.info(
                    "Iris universal G-buffer LOD bridge initialized (opaque={}..{} quads, water={}..{} quads)",
                    expandedArena.getOpaqueQuadCapacity(), MAX_OPAQUE_QUADS_LIMIT,
                    expandedArena.getWaterQuadCapacity(), MAX_WATER_QUADS_LIMIT);
            return true;
        } catch (Throwable t) {
            supported = false;
            SeedgenLodMod.LOGGER.warn("Disabling Iris universal G-buffer bridge cleanly, falling back to composite pass", t);
            destroy();
            supported = false;
            return false;
        }
    }

    private void syncVaos(ExpandedQuadArena expandedArena, VertexFormat terrainFormat) {
        boolean formatChanged = terrainFormat != builtTerrainFormat;
        if (formatChanged || builtOpaqueVersion != expandedArena.getOpaqueLayoutVersion()) {
            if (terrainVaoOpaque != 0) {
                GL30C.glDeleteVertexArrays(terrainVaoOpaque);
            }
            terrainVaoOpaque = buildTerrainVao(expandedArena.getOpaqueVbo(), expandedArena.getSharedEbo(), terrainFormat);
            builtOpaqueVersion = expandedArena.getOpaqueLayoutVersion();
        }
        if (formatChanged || builtWaterVersion != expandedArena.getWaterLayoutVersion()) {
            if (terrainVaoWater != 0) {
                GL30C.glDeleteVertexArrays(terrainVaoWater);
            }
            terrainVaoWater = buildTerrainVao(expandedArena.getWaterVbo(), expandedArena.getSharedEbo(), terrainFormat);
            builtWaterVersion = expandedArena.getWaterLayoutVersion();
        }
        builtTerrainFormat = terrainFormat;
    }

    private static int buildTerrainVao(int vboId, int eboId, VertexFormat format) {
        int prevVao = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
        int vao = GL30C.glGenVertexArrays();
        GL30C.glBindVertexArray(vao);
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, vboId);
        format.setupBufferState();
        GL15C.glBindBuffer(GL15C.GL_ELEMENT_ARRAY_BUFFER, eboId);
        GL30C.glBindVertexArray(prevVao);
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);
        return vao;
    }

    private boolean ensureDepthTargets(int w, int h, int irisFmt) {
        if (lodDepthFbo != 0 && w == depthWidth && h == depthHeight && irisFmt == irisDepthFormat) {
            return true;
        }
        releaseDepthTargets();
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
            releaseDepthTargets();
            return false;
        }
        depthWidth = w;
        depthHeight = h;
        irisDepthFormat = irisFmt;
        return true;
    }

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
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, org.lwjgl.opengl.GL14C.GL_TEXTURE_COMPARE_MODE, GL11C.GL_NONE);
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

    private void releaseDepthTargets() {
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

    public void destroy() {
        releaseDepthTargets();
        if (expandTerrainShader != null) { expandTerrainShader.destroy(); expandTerrainShader = null; }
        if (expandModelShader != null) { expandModelShader.destroy(); expandModelShader = null; }
        if (depthMaskShader != null) { depthMaskShader.destroy(); depthMaskShader = null; }
        if (depthTransferShader != null) { depthTransferShader.destroy(); depthTransferShader = null; }
        if (terrainVaoOpaque != 0) { GL30C.glDeleteVertexArrays(terrainVaoOpaque); terrainVaoOpaque = 0; }
        if (terrainVaoWater != 0) { GL30C.glDeleteVertexArrays(terrainVaoWater); terrainVaoWater = 0; }
        if (emptyFsVao != 0) { GL30C.glDeleteVertexArrays(emptyFsVao); emptyFsVao = 0; }
        builtOpaqueVersion = -1;
        builtWaterVersion = -1;
        builtTerrainFormat = null;
        initialized = false;
    }
}
