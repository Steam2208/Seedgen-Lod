package dev.seedgenlod.compat.dh;

import dev.seedgenlod.Config;
import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.compat.iris.IrisCompat;
import dev.seedgenlod.lod.VanillaChunkCoverage;
import dev.seedgenlod.render.common.ExpandedQuadArena;
import dev.seedgenlod.render.common.FrameContext;
import dev.seedgenlod.render.common.FrustumHiZStage;
import dev.seedgenlod.render.common.GlStateSnapshot;
import dev.seedgenlod.render.common.GlTextureUtils;
import dev.seedgenlod.render.common.LodGpuArena;
import dev.seedgenlod.render.common.LodGpuProfiler;
import dev.seedgenlod.render.common.LodRenderPipeline;
import dev.seedgenlod.render.common.LodShaderProgram;
import dev.seedgenlod.render.shadow.ShadowResources;
import dev.seedgenlod.render.shadow.TerrainSunShadowClipmap;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL42C;
import org.lwjgl.opengl.GL43C;

/**
 * Built-in Distant Horizons API compatibility pipeline for Iris shader packs:
 * expands LOD/model quads into DH 28-byte vertices and dispatches opaque, water, and shadow passes
 * through {@link SeedgenDhCompatBridge}. Separated from Iris's universal G-buffer pipeline.
 */
public final class DhCompatPipeline implements LodRenderPipeline {
    private boolean initialized = false;
    private boolean supported = true;

    private LodShaderProgram expandDhTerrainShader;
    private LodShaderProgram expandDhModelShader;
    private DhCrossFoliagePass crossFoliagePass;

    private int dhVaoOpaque = 0;
    private int dhVaoWater = 0;
    private int builtOpaqueVersion = -1;
    private int builtWaterVersion = -1;

    private int dhOriginX = 0;
    private int dhOriginY = -512;
    private int dhOriginZ = 0;
    private int dhWidth = 0;
    private int dhHeight = 0;
    private int cachedIrisDepthTex = 0;
    private int cachedPipelineGen = -1;
    private int cachedMainW = 0;
    private int cachedMainH = 0;
    private float cachedTaaScale = -1.0f;
    private int cachedDepthW = 0;
    private int cachedDepthH = 0;
    private Vec3 frameCamPos = Vec3.ZERO;
    private int lastVanillaDepthTex = 0;
    private float lastVanillaFarPlane = 384.0f;
    private float lastDhNearPlane = 1.0f;
    private float lastDhFarPlane = 4096.0f;
    private final Matrix4f dhViewProjScratch = new Matrix4f();

    public int getLastVanillaDepthTex() {
        return lastVanillaDepthTex;
    }

    public float getLastVanillaFarPlane() {
        return lastVanillaFarPlane;
    }

    public float getLastDhNearPlane() {
        return lastDhNearPlane;
    }

    public float getLastDhFarPlane() {
        return lastDhFarPlane;
    }

    /**
     * Computes a section-aligned DH integer render origin Y safely below {@code minBuildHeight}
     * so unsigned DH vertex positions never clamp to 0 even in deep custom dimensions.
     */
    public static int computeDhOriginY(int minBuildHeight) {
        int aligned = Math.floorDiv(minBuildHeight - 64, 16) * 16;
        return Math.min(-512, aligned);
    }

    @Override
    public boolean renderOpaque(FrameContext ctx) {
        return renderOpaque(
                ctx.arena(),
                ctx.expandedArena(),
                ctx.vanillaProj(),
                ctx.modelView(),
                ctx.camPos(),
                ctx.maxLodDistBlocks(),
                ctx.undergroundCam(),
                ctx.profiler(),
                ctx.sunShadowClipmap(),
                ctx.hiZConsumer(),
                ctx.vanillaCoverage(),
                ctx.vanillaCutoffBlocks()
        );
    }

    @Override
    public void renderTranslucent(
            ExpandedQuadArena expandedArena,
            Matrix4f vanillaProj,
            Matrix4f modelView,
            LodGpuProfiler profiler
    ) {
        renderWater(expandedArena, vanillaProj, modelView, profiler);
    }

    public boolean renderOpaque(
            LodGpuArena arena,
            ExpandedQuadArena expandedArena,
            Matrix4f vanillaProj,
            Matrix4f modelView,
            Vec3 camPos,
            float lodHorizon,
            boolean undergroundCam,
            @Nullable LodGpuProfiler profiler,
            @Nullable TerrainSunShadowClipmap sunShadowClipmap
    ) {
        return renderOpaque(
                arena, expandedArena, vanillaProj, modelView, camPos, lodHorizon,
                undergroundCam, profiler, sunShadowClipmap, null, null);
    }

    public boolean renderOpaque(
            LodGpuArena arena,
            ExpandedQuadArena expandedArena,
            Matrix4f vanillaProj,
            Matrix4f modelView,
            Vec3 camPos,
            float lodHorizon,
            boolean undergroundCam,
            @Nullable LodGpuProfiler profiler,
            @Nullable TerrainSunShadowClipmap sunShadowClipmap,
            @Nullable VanillaChunkCoverage vanillaCoverage
    ) {
        return renderOpaque(
                arena, expandedArena, vanillaProj, modelView, camPos, lodHorizon,
                undergroundCam, profiler, sunShadowClipmap, null, vanillaCoverage);
    }

    public boolean renderOpaque(
            LodGpuArena arena,
            ExpandedQuadArena expandedArena,
            Matrix4f vanillaProj,
            Matrix4f modelView,
            Vec3 camPos,
            float lodHorizon,
            boolean undergroundCam,
            @Nullable LodGpuProfiler profiler,
            @Nullable TerrainSunShadowClipmap sunShadowClipmap,
            @Nullable FrameContext.DepthConsumer hiZConsumer,
            @Nullable VanillaChunkCoverage vanillaCoverage
    ) {
        return renderOpaque(
                arena, expandedArena, vanillaProj, modelView, camPos, lodHorizon,
                undergroundCam, profiler, sunShadowClipmap, hiZConsumer, vanillaCoverage, -1.0f);
    }

    public boolean renderOpaque(
            LodGpuArena arena,
            ExpandedQuadArena expandedArena,
            Matrix4f vanillaProj,
            Matrix4f modelView,
            Vec3 camPos,
            float lodHorizon,
            boolean undergroundCam,
            @Nullable LodGpuProfiler profiler,
            @Nullable TerrainSunShadowClipmap sunShadowClipmap,
            @Nullable FrameContext.DepthConsumer hiZConsumer,
            @Nullable VanillaChunkCoverage vanillaCoverage,
            float vanillaCutoffBlocks
    ) {
        if (!ensureReady(expandedArena) || !SeedgenDhCompatBridge.isActive()) {
            return false;
        }
        int irisDepthTex = IrisCompat.getIrisDepthTextureId();
        Minecraft mc = Minecraft.getInstance();
        int mainW = mc.getMainRenderTarget() != null ? mc.getMainRenderTarget().width : 0;
        int mainH = mc.getMainRenderTarget() != null ? mc.getMainRenderTarget().height : 0;
        int w = 0;
        int h = 0;
        if (irisDepthTex > 0) {
            float taaScale = IrisCompat.getActiveTaaRenderScale();
            int pipelineGen = DhShaderBridge.getPipelineGeneration();
            if (irisDepthTex != cachedIrisDepthTex || pipelineGen != cachedPipelineGen
                    || mainW != cachedMainW || mainH != cachedMainH
                    || Float.compare(taaScale, cachedTaaScale) != 0 || cachedDepthW <= 0 || cachedDepthH <= 0) {
                int[] dims = GlTextureUtils.queryTexture2DInfo(irisDepthTex);
                cachedIrisDepthTex = irisDepthTex;
                cachedPipelineGen = pipelineGen;
                cachedMainW = mainW;
                cachedMainH = mainH;
                cachedTaaScale = taaScale;
                cachedDepthW = dims[0];
                cachedDepthH = dims[1];
            }
            w = cachedDepthW;
            h = cachedDepthH;
        } else {
            cachedIrisDepthTex = 0;
            cachedPipelineGen = -1;
            cachedDepthW = 0;
            cachedDepthH = 0;
            w = mainW;
            h = mainH;
        }
        if (w <= 0 || h <= 0) {
            return false;
        }

        float vanillaFar = mc.gameRenderer != null ? mc.gameRenderer.getDepthFar() : 384.0f;
        SeedgenDhCompatBridge.updateFrameMatrices(vanillaProj, vanillaFar, lodHorizon, undergroundCam, vanillaCutoffBlocks);
        lastVanillaDepthTex = irisDepthTex;
        lastVanillaFarPlane = vanillaFar;
        lastDhNearPlane = SeedgenDhCompatBridge.getNearPlane();
        lastDhFarPlane = SeedgenDhCompatBridge.getFarPlane();
        int halfSpan = Math.max(4096, ((int) Math.ceil(lodHorizon / 1024.0) + 2) * 1024);
        int minBuildY = mc.level != null ? mc.level.getMinBuildHeight() : -64;
        dhOriginX = Mth.floor(camPos.x) - halfSpan;
        dhOriginY = computeDhOriginY(minBuildY);
        dhOriginZ = Mth.floor(camPos.z) - halfSpan;
        frameCamPos = camPos;
        dhWidth = w;
        dhHeight = h;

        GlStateSnapshot saved = GlStateSnapshot.capture();
        boolean hasCutoutPass = crossFoliagePass != null;
        boolean includeCrossPlants = !Config.SPEC.isLoaded() || Config.RENDER_SMALL_PLANTS.get();
        int vanillaDistChunks = mc.options != null ? Math.max(2, mc.options.getEffectiveRenderDistance()) : 8;
        float loadedExcludeDist = Math.max(24.0f, (vanillaDistChunks - 1.25f) * 16.0f);
        float minCrossDist = Math.max(16.0f, vanillaCutoffBlocks);
        float focalPx = dev.seedgenlod.lod.LodQuadTree.computeEffectiveFocal(vanillaProj.m11(), h);
        // Scale cross-foliage draw distance by screen-space blade height (~3.5 px) so sub-pixel grass
        // does not flood heavy forward-lit TERRAIN_CUTOUT shaders, while spyglass/high-res stretches cleanly.
        float sseCrossDist = Math.max(loadedExcludeDist + 48.0f, focalPx / 3.5f);
        float maxCrossDist = Math.min(vanillaFar * 0.98f, Math.min(Math.max(384.0f, lodHorizon), sseCrossDist));
        try {
            if (profiler != null) profiler.beginPass(LodGpuProfiler.Pass.EXPAND);
            TerrainSunShadowClipmap dhVertexShadowClipmap =
                    IrisCompat.shouldSuppressDhVertexSkyLightShadow() ? null : sunShadowClipmap;
            expandDhQuads(arena, expandedArena, dhVertexShadowClipmap, vanillaCoverage, false, !hasCutoutPass, null);
            if (hasCutoutPass) {
                TerrainSunShadowClipmap crossVertexShadowClipmap =
                        (dhVertexShadowClipmap == null || IrisCompat.isVanillaTerrainShadowFragActive())
                                ? null : sunShadowClipmap;
                crossFoliagePass.expand(
                        arena, expandedArena.getSharedEbo(), camPos,
                        minCrossDist, loadedExcludeDist, maxCrossDist, includeCrossPlants,
                        crossVertexShadowClipmap, vanillaCoverage);
            }
            if (profiler != null) profiler.endPass();

            if (profiler != null) profiler.beginPass(LodGpuProfiler.Pass.OPAQUE);
            boolean rendered = SeedgenDhCompatBridge.renderOpaquePass(
                    modelView, camPos, dhOriginX, dhOriginY, dhOriginZ,
                    dhVaoOpaque, expandedArena.getDrawSsbo(), ExpandedQuadArena.OPAQUE_CMD_OFFSET, w, h, irisDepthTex
            );
            if (profiler != null) profiler.endPass();
            if (rendered && hasCutoutPass && irisDepthTex > 0 && saved.drawFbo() > 0) {
                int dhDepthTex = SeedgenDhCompatBridge.getDepthTexId();
                if (dhDepthTex > 0) {
                    if (profiler != null) profiler.beginPass(LodGpuProfiler.Pass.CROSS);
                    try {
                        crossFoliagePass.render(
                                saved.drawFbo(), irisDepthTex, dhDepthTex, vanillaProj, modelView,
                                SeedgenDhCompatBridge.getNearPlane(), SeedgenDhCompatBridge.getFarPlane(),
                                vanillaFar, w, h);
                    } finally {
                        if (profiler != null) profiler.endPass();
                    }
                }
            }
            if (rendered && hiZConsumer != null) {
                int dhSolidDepth = SeedgenDhCompatBridge.getDepthTexNoTranslucentId();
                if (dhSolidDepth > 0) {
                    dhViewProjScratch.set(SeedgenDhCompatBridge.computeProjectionMatrix()).mul(modelView);
                    hiZConsumer.accept(dhSolidDepth, w, h, dhViewProjScratch);
                }
            }
            return rendered;
        } finally {
            saved.restore(vanillaProj);
        }
    }

    public void renderWater(
            ExpandedQuadArena expandedArena,
            Matrix4f vanillaProj,
            Matrix4f modelView,
            @Nullable LodGpuProfiler profiler
    ) {
        if (!supported || !initialized || !SeedgenDhCompatBridge.isActive()) {
            return;
        }
        syncVaos(expandedArena);
        if (dhWidth <= 0 || dhHeight <= 0 || dhVaoWater == 0) {
            return;
        }
        GlStateSnapshot saved = GlStateSnapshot.capture();
        try {
            if (profiler != null) profiler.beginPass(LodGpuProfiler.Pass.WATER);
            int irisDepthTex = IrisCompat.getIrisDepthTextureId();
            SeedgenDhCompatBridge.renderWaterPass(
                    modelView, frameCamPos, dhOriginX, dhOriginY, dhOriginZ,
                    dhVaoWater, expandedArena.getDrawSsbo(), ExpandedQuadArena.WATER_CMD_OFFSET,
                    dhWidth, dhHeight, irisDepthTex
            );
            if (profiler != null) profiler.endPass();
        } finally {
            saved.restore(vanillaProj);
        }
    }

    public void renderShadowPass(
            LodGpuArena arena,
            ExpandedQuadArena expandedArena,
            Matrix4fc shadowProj,
            Matrix4fc shadowModelView,
            Vec3 camPos,
            float lodHorizon,
            @Nullable TerrainSunShadowClipmap sunShadowClipmap
    ) {
        renderShadowPass(
                arena, expandedArena, shadowProj, shadowModelView,
                camPos, lodHorizon, sunShadowClipmap, null);
    }

    public void renderShadowPass(
            LodGpuArena arena,
            ExpandedQuadArena expandedArena,
            Matrix4fc shadowProj,
            Matrix4fc shadowModelView,
            Vec3 camPos,
            float lodHorizon,
            @Nullable TerrainSunShadowClipmap sunShadowClipmap,
            @Nullable VanillaChunkCoverage vanillaCoverage
    ) {
        if (!ensureReady(expandedArena) || dhVaoOpaque == 0 || !SeedgenDhCompatBridge.hasShadowProgram()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        int minBuildY = mc.level != null ? mc.level.getMinBuildHeight() : -64;
        int halfSpan = Math.max(4096, ((int) Math.ceil(lodHorizon / 1024.0) + 2) * 1024);
        int shOriginX = Mth.floor(camPos.x) - halfSpan;
        int shOriginY = computeDhOriginY(minBuildY);
        int shOriginZ = Mth.floor(camPos.z) - halfSpan;
        int prevOriginX = dhOriginX;
        int prevOriginY = dhOriginY;
        int prevOriginZ = dhOriginZ;
        Vec3 prevCam = frameCamPos;

        int prevDrawFbo = GL11C.glGetInteger(GL30C.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadFbo = GL11C.glGetInteger(GL30C.GL_READ_FRAMEBUFFER_BINDING);
        int prevProg = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        int prevVao = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
        int prevActiveTex = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
        int prevTex0 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        boolean prevDepthTest = GL11C.glIsEnabled(GL11C.GL_DEPTH_TEST);
        int prevDepthFunc = GL11C.glGetInteger(GL11C.GL_DEPTH_FUNC);
        boolean prevDepthMask = GL11C.glGetBoolean(GL11C.GL_DEPTH_WRITEMASK);
        boolean prevCull = GL11C.glIsEnabled(GL11C.GL_CULL_FACE);
        try {
            dhOriginX = shOriginX;
            dhOriginY = shOriginY;
            dhOriginZ = shOriginZ;
            frameCamPos = camPos;
            expandDhQuads(arena, expandedArena, null, vanillaCoverage, true, true, shadowModelView);
            SeedgenDhCompatBridge.renderShadowPassDirect(
                    shadowProj, shadowModelView, camPos,
                    shOriginX, shOriginY, shOriginZ,
                    dhVaoOpaque, expandedArena.getDrawSsbo(), ExpandedQuadArena.OPAQUE_CMD_OFFSET
            );
            if (crossFoliagePass != null && (!Config.SPEC.isLoaded() || Config.RENDER_SMALL_PLANTS.get())) {
                crossFoliagePass.renderShadow(
                        arena, expandedArena.getSharedEbo(),
                        shadowProj, shadowModelView, camPos,
                        lodHorizon, vanillaCoverage);
            }
        } finally {
            dhOriginX = prevOriginX;
            dhOriginY = prevOriginY;
            dhOriginZ = prevOriginZ;
            frameCamPos = prevCam;
            GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
            GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, prevReadFbo);
            GL20C.glUseProgram(prevProg);
            GL30C.glBindVertexArray(prevVao);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex0);
            GL13C.glActiveTexture(prevActiveTex);
            if (prevDepthTest) GL11C.glEnable(GL11C.GL_DEPTH_TEST); else GL11C.glDisable(GL11C.GL_DEPTH_TEST);
            GL11C.glDepthFunc(prevDepthFunc);
            GL11C.glDepthMask(prevDepthMask);
            if (prevCull) GL11C.glEnable(GL11C.GL_CULL_FACE); else GL11C.glDisable(GL11C.GL_CULL_FACE);
        }
    }

    private void expandDhQuads(
            LodGpuArena arena,
            ExpandedQuadArena expandedArena,
            @Nullable TerrainSunShadowClipmap sunShadowClipmap,
            @Nullable VanillaChunkCoverage vanillaCoverage,
            boolean shadowPass,
            boolean includeModelsInDh,
            @Nullable Matrix4fc shadowModelView
    ) {
        if (!shadowPass) {
            expandedArena.pollAsyncCapacityFeedback();
        }
        syncVaos(expandedArena);
        expandedArena.zeroDrawBuffer();

        Minecraft mc = Minecraft.getInstance();
        float seaLevel = mc.level != null ? (float) mc.level.getSeaLevel() : 63.0f;

        expandedArena.bindTerrainExpandBuffers(arena);
        if (!shadowPass) {
            int atlasTexId = mc.getTextureManager().getTexture(InventoryMenu.BLOCK_ATLAS).getId();
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, atlasTexId);
        }

        expandDhTerrainShader.bind();
        GL20C.glUniform3f(expandDhTerrainShader.getUniformLocation("u_CameraPos"),
                (float) frameCamPos.x, (float) frameCamPos.y, (float) frameCamPos.z);
        GL30C.glUniform3i(expandDhTerrainShader.getUniformLocation("u_DhRenderOrigin"),
                dhOriginX, dhOriginY, dhOriginZ);
        GL30C.glUniform1ui(expandDhTerrainShader.getUniformLocation("u_MaxOpaqueQuads"), expandedArena.getOpaqueQuadCapacity());
        GL30C.glUniform1ui(expandDhTerrainShader.getUniformLocation("u_MaxWaterQuads"), expandedArena.getWaterQuadCapacity());
        GL20C.glUniform1i(expandDhTerrainShader.getUniformLocation("u_Finalize"), 0);
        GL20C.glUniform1i(expandDhTerrainShader.getUniformLocation("u_ShadowPass"), shadowPass ? 1 : 0);
        int shDirLoc = expandDhTerrainShader.getUniformLocation("u_ShadowLightDir");
        if (shDirLoc >= 0) {
            if (shadowPass && shadowModelView != null) {
                // Row 2 (+Z axis) of shadowModelView points from the scene toward the shadow camera (sun/moon).
                GL20C.glUniform3f(shDirLoc, shadowModelView.m02(), shadowModelView.m12(), shadowModelView.m22());
            } else {
                GL20C.glUniform3f(shDirLoc, 0.0f, 0.0f, 0.0f);
            }
        }
        GL20C.glUniform1f(expandDhTerrainShader.getUniformLocation("u_SeaLevel"), seaLevel);
        GL20C.glUniform1i(expandDhTerrainShader.getUniformLocation("u_BlockAtlas"), 0);
        FrustumHiZStage.uploadVanillaChunkMask(expandDhTerrainShader, vanillaCoverage);

        int[] savedShadowTex = shadowPass
                ? null
                : ShadowResources.bindClipmapUniforms(expandDhTerrainShader, sunShadowClipmap, 1, 2);

        GL15C.glBindBuffer(GL43C.GL_DISPATCH_INDIRECT_BUFFER, arena.getDrawCounterSsbo());
        GL43C.glDispatchComputeIndirect(4L);
        GL42C.glMemoryBarrier(GL43C.GL_SHADER_STORAGE_BARRIER_BIT);

        // Pass B: Expand Baked/Curved ModelQuads into DH vertices only in shadow pass or when cutout pass is unavailable
        if (includeModelsInDh) {
            expandedArena.bindModelExpandBuffers(arena);

            expandDhModelShader.bind();
            GL30C.glUniform3i(expandDhModelShader.getUniformLocation("u_DhRenderOrigin"),
                    dhOriginX, dhOriginY, dhOriginZ);
            GL30C.glUniform1ui(expandDhModelShader.getUniformLocation("u_MaxOpaqueQuads"), expandedArena.getOpaqueQuadCapacity());
            int modelShadowLoc = expandDhModelShader.getUniformLocation("u_ShadowPass");
            if (modelShadowLoc >= 0) {
                GL20C.glUniform1i(modelShadowLoc, shadowPass ? 1 : 0);
            }
            FrustumHiZStage.uploadVanillaChunkMask(expandDhModelShader, vanillaCoverage);
            if (shadowPass) {
                GL20C.glUniform1i(expandDhModelShader.getUniformLocation("u_SunShadowEnabled"), 0);
            } else {
                ShadowResources.uploadClipmapUniforms(expandDhModelShader, sunShadowClipmap, 1, 2);
            }

            GL15C.glBindBuffer(GL43C.GL_DISPATCH_INDIRECT_BUFFER, arena.getModelDrawCounterSsbo());
            GL43C.glDispatchComputeIndirect(4L);
            GL42C.glMemoryBarrier(GL43C.GL_SHADER_STORAGE_BARRIER_BIT);
        }

        if (savedShadowTex != null) {
            ShadowResources.restoreClipmapTextures(savedShadowTex, 1, 2);
        }

        // Pass C: Finalize DrawElementsIndirectCommand structs inside drawSsbo
        expandedArena.bindTerrainExpandBuffers(arena);
        expandDhTerrainShader.bind();
        GL20C.glUniform1i(expandDhTerrainShader.getUniformLocation("u_Finalize"), 1);
        GL43C.glDispatchCompute(1, 1, 1);

        GL15C.glBindBuffer(GL43C.GL_DISPATCH_INDIRECT_BUFFER, 0);
        GL42C.glMemoryBarrier(GL42C.GL_COMMAND_BARRIER_BIT
                | GL43C.GL_VERTEX_ATTRIB_ARRAY_BARRIER_BIT
                | GL43C.GL_SHADER_STORAGE_BARRIER_BIT);
        LodShaderProgram.unbind();
        if (!shadowPass) {
            expandedArena.recordAsyncCounterReadback();
        }
        arena.bindStorageBuffers();
    }

    private boolean ensureReady(ExpandedQuadArena expandedArena) {
        if (!supported || !expandedArena.ensureReady(ExpandedQuadArena.DH_VERTEX_STRIDE_BYTES)) {
            return false;
        }
        if (initialized) {
            syncVaos(expandedArena);
            return true;
        }
        initialized = true;
        if (!GL.getCapabilities().OpenGL43) {
            supported = false;
            return false;
        }
        try {
            expandDhTerrainShader = LodShaderProgram.createCompute("/assets/seedgenlod/shaders/dh/expand_dh_terrain.comp");
            expandDhModelShader = LodShaderProgram.createCompute("/assets/seedgenlod/shaders/dh/expand_dh_model.comp");
            DhDepthMaskPass.ensureDepthMaskResources();
            DhCrossFoliagePass crossPass = new DhCrossFoliagePass();
            try {
                crossPass.init(expandedArena.getSharedEbo());
                crossFoliagePass = crossPass;
            } catch (Throwable crossErr) {
                crossPass.destroy();
                SeedgenLodMod.LOGGER.warn("Disabling DH LOD0 cross-foliage pass cleanly", crossErr);
                crossFoliagePass = null;
            }
            syncVaos(expandedArena);
            return true;
        } catch (Throwable t) {
            supported = false;
            SeedgenLodMod.LOGGER.warn("Disabling Iris DH-compat expand pipeline cleanly", t);
            destroy();
            supported = false;
            return false;
        }
    }

    private void syncVaos(ExpandedQuadArena expandedArena) {
        if (builtOpaqueVersion != expandedArena.getOpaqueLayoutVersion()) {
            if (dhVaoOpaque != 0) {
                GL30C.glDeleteVertexArrays(dhVaoOpaque);
            }
            dhVaoOpaque = buildDhVao(expandedArena.getOpaqueVbo(), expandedArena.getSharedEbo());
            builtOpaqueVersion = expandedArena.getOpaqueLayoutVersion();
        }
        if (builtWaterVersion != expandedArena.getWaterLayoutVersion()) {
            if (dhVaoWater != 0) {
                GL30C.glDeleteVertexArrays(dhVaoWater);
            }
            dhVaoWater = buildDhVao(expandedArena.getWaterVbo(), expandedArena.getSharedEbo());
            builtWaterVersion = expandedArena.getWaterLayoutVersion();
        }
    }

    private static int buildDhVao(int vboId, int eboId) {
        int prevVao = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
        int vao = GL30C.glGenVertexArrays();
        GL30C.glBindVertexArray(vao);
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, vboId);
        // 0: in uvec4 vPosition (4 * uint = 16 bytes)
        GL20C.glEnableVertexAttribArray(0);
        GL30C.glVertexAttribIPointer(0, 4, GL11C.GL_UNSIGNED_INT, 28, 0L);
        // 1: in vec4 iris_color (4 * ubyte normalized = 4 bytes)
        GL20C.glEnableVertexAttribArray(1);
        GL20C.glVertexAttribPointer(1, 4, GL11C.GL_UNSIGNED_BYTE, true, 28, 16L);
        // 2: in uvec4 irisExtra (2 * uint = 8 bytes)
        GL20C.glEnableVertexAttribArray(2);
        GL30C.glVertexAttribIPointer(2, 2, GL11C.GL_UNSIGNED_INT, 28, 20L);
        GL15C.glBindBuffer(GL15C.GL_ELEMENT_ARRAY_BUFFER, eboId);
        GL30C.glBindVertexArray(prevVao);
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);
        return vao;
    }

    public void destroy() {
        if (crossFoliagePass != null) { crossFoliagePass.destroy(); crossFoliagePass = null; }
        if (expandDhTerrainShader != null) { expandDhTerrainShader.destroy(); expandDhTerrainShader = null; }
        if (expandDhModelShader != null) { expandDhModelShader.destroy(); expandDhModelShader = null; }
        DhDepthMaskPass.destroyMaskResources();
        if (dhVaoOpaque != 0) { GL30C.glDeleteVertexArrays(dhVaoOpaque); dhVaoOpaque = 0; }
        if (dhVaoWater != 0) { GL30C.glDeleteVertexArrays(dhVaoWater); dhVaoWater = 0; }
        builtOpaqueVersion = -1;
        builtWaterVersion = -1;
        cachedIrisDepthTex = 0;
        cachedPipelineGen = -1;
        cachedMainW = 0;
        cachedMainH = 0;
        cachedTaaScale = -1.0f;
        cachedDepthW = 0;
        cachedDepthH = 0;
        lastVanillaDepthTex = 0;
        initialized = false;
    }
}
