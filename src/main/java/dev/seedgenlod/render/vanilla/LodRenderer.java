package dev.seedgenlod.render.vanilla;

import dev.seedgenlod.render.common.ExpandedQuadArena;
import dev.seedgenlod.render.common.FrameContext;
import dev.seedgenlod.render.common.FrameState;
import dev.seedgenlod.render.common.LodViewMath;
import dev.seedgenlod.render.common.PipelineSelector;
import dev.seedgenlod.render.common.ProjectionMath;
import dev.seedgenlod.render.common.LodGpuArena;
import dev.seedgenlod.render.common.LodGpuProfiler;
import dev.seedgenlod.render.common.LodMeshWorker;
import dev.seedgenlod.render.common.LodShaderProgram;
import dev.seedgenlod.render.shadow.ShadowPipeline;
import dev.seedgenlod.render.shadow.TerrainSunShadowClipmap;

import dev.seedgenlod.compat.iris.IrisLodRenderer;
import dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher;

import dev.seedgenlod.compat.dh.DhCompatPipeline;
import dev.seedgenlod.compat.dh.SeedgenDhCompatBridge;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.seedgenlod.Config;
import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.compat.iris.IrisCompat;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.chunk.EmptyLevelChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;

import javax.annotation.Nullable;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL42C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.system.MemoryUtil;

import java.nio.FloatBuffer;

/**
 * GPU-driven LOD renderer using Compute Shader frustum + Hi-Z occlusion culling and Multi-Draw Indirect.
 */
public final class LodRenderer {
    private static final int MAX_UPLOADS_PER_FRAME = 512;
    private static final long UPLOAD_CPU_BUDGET_NS = 4_000_000L; // 4.0 ms frame budget (min 32 meshes/frame)

    private final LodMeshWorker meshWorker;
    private LodGpuArena arena;
    private LodShaderProgram cullShader;
    private LodShaderProgram hiZShader;
    private boolean initialized = false;
    private boolean supported = true;

    private final Matrix4f extProj = new Matrix4f();
    private final Matrix4f viewProj = new Matrix4f();
    private final Matrix4f prevViewProj = new Matrix4f();
    private final Matrix4f shadowViewProjScratch = new Matrix4f();
    private Vec3 prevCamPos = Vec3.ZERO;
    private float prevProjM11 = LodViewMath.BASE_TAN_HALF_FOV_M11;
    private final Vector4f[] frustumPlanes = new Vector4f[6];
    private final Vector4f[] shadowFrustumPlanes = new Vector4f[6];
    private final FloatBuffer mat4Scratch = MemoryUtil.memAllocFloat(16);
    @Nullable
    private static volatile LodRenderer activeInstance;

    private int hiZTex = 0;
    private int hiZWidth = 0;
    private int hiZHeight = 0;
    private int hiZMipCount = 0;
    private int hiZSrcW = 0;
    private int hiZSrcH = 0;
    private boolean hiZValid = false;

    private final LodGpuProfiler gpuProfiler = new LodGpuProfiler();

    private final float[] cachedFogColor = new float[] {0.72f, 0.84f, 1.0f, 1.0f};

    private final ExpandedQuadArena expandedQuadArena = new ExpandedQuadArena();
    private final VanillaLodPipeline vanillaPipeline = new VanillaLodPipeline();
    private final IrisLodRenderer irisLodRenderer = new IrisLodRenderer();
    private final DhCompatPipeline dhCompatPipeline = new DhCompatPipeline();
    private final ShadowPipeline shadowPipeline = new ShadowPipeline();
    private final PipelineSelector pipelineSelector = new PipelineSelector(
            vanillaPipeline,
            irisLodRenderer,
            dhCompatPipeline,
            SeedgenDhCompatBridge::isActive,
            IrisCompat::isUniversalGbufferSupported
    );
    private final dev.seedgenlod.lod.LodQuadTree quadTree = new dev.seedgenlod.lod.LodQuadTree();
    private final dev.seedgenlod.lod.GazeFocusTracker gazeFocusTracker = new dev.seedgenlod.lod.GazeFocusTracker();
    @Nullable
    private volatile dev.seedgenlod.lod.GazeFocusTracker.HeightSampler gazeHeightSampler;
    @Nullable
    private volatile java.util.function.BooleanSupplier terrain3dDensitySupplier;
    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet touchedColumns = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    @Nullable
    private PipelineSelector.Selection cutoutSelectionThisFrame;
    private boolean cutoutRenderedThisFrame = false;
    private boolean sunShadowsUpdatedThisFrame = false;
    private int cachedVanillaChunkX = Integer.MIN_VALUE;
    private int cachedVanillaChunkZ = Integer.MIN_VALUE;
    private int cachedVanillaDist = -1;
    private int cachedVanillaRadius = 0;
    private long cachedVanillaSampleNs = 0L;
    private int cachedGroundChunkX = Integer.MIN_VALUE;
    private int cachedGroundChunkZ = Integer.MIN_VALUE;
    private int cachedGroundY = 63;

    public LodRenderer(LodMeshWorker meshWorker) {
        this.meshWorker = meshWorker;
        for (int i = 0; i < 6; i++) {
            frustumPlanes[i] = new Vector4f();
            shadowFrustumPlanes[i] = new Vector4f();
        }
        activeInstance = this;
    }

    @Nullable
    public static LodRenderer getActiveInstance() {
        return activeInstance;
    }

    public void renderDhShadowPassIfActive(
            @Nullable org.joml.Matrix4fc shadowProj,
            @Nullable org.joml.Matrix4fc shadowModelView,
            Vec3 camPos
    ) {
        if (!initialized || !supported || arena == null || cullShader == null
                || shadowProj == null || shadowModelView == null
                || !Config.SPEC.isLoaded() || !Config.SEEDGEN_ENABLED.get()
                || !SeedgenDhCompatBridge.hasShadowProgram()) {
            return;
        }
        int sectionCount = arena.getSectionCount();
        if (sectionCount <= 0) {
            return;
        }
        shadowViewProjScratch.set(shadowProj).mul(shadowModelView);
        extractFrustumPlanes(shadowViewProjScratch, shadowFrustumPlanes);
        float maxShadowDist = Math.max(384.0f, Math.min(1024.0f, Config.LOD_DISTANCE_CHUNKS.get() * 16.0f));
        runFrustumCullComputeForPlanes(camPos, 0.0f, maxShadowDist, sectionCount, shadowFrustumPlanes, false);
        dhCompatPipeline.renderShadowPass(
                arena, expandedQuadArena, shadowProj, shadowModelView, camPos, maxShadowDist, shadowPipeline.getClipmap());
    }

    public void onRenderLevelStage(RenderLevelStageEvent event) {
        RenderLevelStageEvent.Stage stage = event.getStage();
        boolean shaderActive = IrisCompat.isShaderPackInUse();
        if (shaderActive && IrisCompat.isRenderingShadowPass()) {
            return;
        }
        PipelineSelector.Selection selection = pipelineSelector.select(shaderActive);
        if (stage == RenderLevelStageEvent.Stage.AFTER_SKY) {
            cutoutSelectionThisFrame = null;
            cutoutRenderedThisFrame = false;
            sunShadowsUpdatedThisFrame = false;
            float[] fog = RenderSystem.getShaderFogColor();
            if (fog != null && fog.length >= 4) {
                System.arraycopy(fog, 0, cachedFogColor, 0, 4);
            }
            if (shaderActive) {
                Minecraft mcSky = Minecraft.getInstance();
                if (mcSky.level != null && event.getCamera() != null) {
                    updateSunShadowsForFrame(mcSky.level, event.getCamera().getPosition(), true);
                } else {
                    shadowPipeline.clearFrameState();
                }
                return;
            }
            shadowPipeline.clearFrameState();
        } else if (stage == RenderLevelStageEvent.Stage.AFTER_CUTOUT_BLOCKS) {
            if (!selection.usesAfterCutoutStage()) {
                return;
            }
        } else if (stage == RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
            if (!cutoutRenderedThisFrame || cutoutSelectionThisFrame == null) {
                return;
            }
            cutoutSelectionThisFrame.pipeline().renderTranslucent(
                    expandedQuadArena, event.getProjectionMatrix(), event.getModelViewMatrix(), gpuProfiler);
            return;
        } else if (stage == RenderLevelStageEvent.Stage.AFTER_LEVEL) {
            if (!shaderActive) {
                return;
            }
            if (cutoutRenderedThisFrame && cutoutSelectionThisFrame != null) {
                if (cutoutSelectionThisFrame.mode() == PipelineSelector.Mode.IRIS_GBUFFER
                        && !IrisSodiumShadowPatcher.isSodiumHookActive()
                        && irisLodRenderer.isReadyForRealChunkShadowOverlay()) {
                    shadowPipeline.renderRealChunkOverlay(
                            irisLodRenderer.getVanillaRealDepthTex(),
                            irisLodRenderer.getDepthWidth(),
                            irisLodRenderer.getDepthHeight(),
                            irisLodRenderer.getLastIrisDepthTexId(),
                            irisLodRenderer.getLastIrisNoHandDepthTexId(),
                            irisLodRenderer.getFrameVanillaViewProj(),
                            event.getProjectionMatrix(),
                            irisLodRenderer.getFrameCamPos(),
                            IrisCompat.getActiveTaaRenderScale());
                }
                return;
            }
        } else {
            return;
        }
        if (!supported || !Config.SEEDGEN_ENABLED.get()) {
            FrameState.setUniversalGbufferActive(false);
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            FrameState.setUniversalGbufferActive(false);
            return;
        }

        if (!selection.usesAfterCutoutStage()) {
            FrameState.setUniversalGbufferActive(false);
        }

        if (!initialized) {
            initGl();
            if (!supported) {
                return;
            }
        }

        long cpuTotalStartNs = System.nanoTime();
        gpuProfiler.beginFrame();

        long cpuUploadStartNs = System.nanoTime();
        meshWorker.drainGpuEvictions(arena, 512, touchedColumns::add);
        meshWorker.scheduleDirtySections(touchedColumns::add);
        meshWorker.drainReadyMeshesWithinBudget(
                arena,
                UPLOAD_CPU_BUDGET_NS,
                MAX_UPLOADS_PER_FRAME,
                touchedColumns::add
        );
        syncTouchedColumnsIntoQuadTree();
        gpuProfiler.recordCpuUploadNs(System.nanoTime() - cpuUploadStartNs);

        int sectionCount = arena.getSectionCount();
        if (sectionCount == 0) {
            vanillaPipeline.resetFallbackDraws();
            hiZValid = false;
            return;
        }

        Camera camera = event.getCamera();
        Vec3 camPos = camera.getPosition();
        if (camPos.distanceToSqr(prevCamPos) > 576.0) {
            hiZValid = false;
        }

        int lodDistChunks = Config.LOD_DISTANCE_CHUNKS.get();
        float maxLodDistBlocks = lodDistChunks * 16.0f;
        int vanillaDistChunks = mc.options.getEffectiveRenderDistance();
        float seaCutoffY = mc.level.getSeaLevel() + 96.0f;
        dev.seedgenlod.lod.GazeFocusTracker.HeightSampler activeSampler = this.gazeHeightSampler;
        int curCamChunkX = Mth.floor(camPos.x) >> 4;
        int curCamChunkZ = Mth.floor(camPos.z) >> 4;
        if (curCamChunkX != cachedGroundChunkX || curCamChunkZ != cachedGroundChunkZ) {
            cachedGroundChunkX = curCamChunkX;
            cachedGroundChunkZ = curCamChunkZ;
            cachedGroundY = (activeSampler != null)
                    ? activeSampler.sampleHeight(Mth.floor(camPos.x), Mth.floor(camPos.z))
                    : mc.level.getSeaLevel();
        }
        int groundYBelowCam = cachedGroundY;
        int camSkyLight = mc.level.getBrightness(net.minecraft.world.level.LightLayer.SKY, camera.getBlockPosition());
        boolean undergroundCam = (camSkyLight <= 2) || (camPos.y < (groundYBelowCam - 6.0));

        float vanillaCutoffBlocks = 0.0f;
        if (camPos.y <= seaCutoffY && vanillaDistChunks >= 5 && !undergroundCam) {
            int camChunkX = curCamChunkX;
            int camChunkZ = curCamChunkZ;
            long nowNs = System.nanoTime();
            if (camChunkX != cachedVanillaChunkX || camChunkZ != cachedVanillaChunkZ
                    || vanillaDistChunks != cachedVanillaDist
                    || (nowNs - cachedVanillaSampleNs) >= 200_000_000L) {
                cachedVanillaRadius = measureLoadedVanillaRadius(mc.level, camPos, vanillaDistChunks);
                cachedVanillaChunkX = camChunkX;
                cachedVanillaChunkZ = camChunkZ;
                cachedVanillaDist = vanillaDistChunks;
                cachedVanillaSampleNs = nowNs;
            }
            vanillaCutoffBlocks = Math.max(0.0f, (cachedVanillaRadius - 7.0f) * 16.0f);
        }

        // Extend vanilla's projection depth planes while preserving view bobbing, hurt shake, sprint FOV, and zoom
        Matrix4f vanillaProj = event.getProjectionMatrix();
        if (Math.abs(vanillaProj.m11() - prevProjM11) > 0.25f) {
            // Sudden FOV jumps (Spyglass / Zoom mod) invalidate prior-frame Hi-Z perspective alignment
            hiZValid = false;
        }
        prevProjM11 = vanillaProj.m11();
        float nearPlane = undergroundCam ? 1.0f : LodViewMath.computeAdaptiveLodNearPlane(vanillaCutoffBlocks, maxLodDistBlocks);
        float farPlane = Math.max(4096.0f, maxLodDistBlocks * 1.6f);
        ProjectionMath.extendProjectionDepth(vanillaProj, nearPlane, farPlane, extProj);

        viewProj.set(extProj).mul(event.getModelViewMatrix());
        extractFrustumPlanes(viewProj, frustumPlanes);

        // 1. Unified 3D Quadtree SSE + Altitude Degrade + Spyglass Gaze Focus + GPU Frustum/Hi-Z Culling
        long cpuCutStartNs = System.nanoTime();
        boolean isScoping = mc.player != null && mc.player.isScoping();
        Vector3f lookVec = camera.getLookVector();
        double altAboveGround = Math.max(0.0, camPos.y - groundYBelowCam);
        int viewportH = mc.getWindow() != null ? mc.getWindow().getScreenHeight() : 1080;
        long nowMs = System.currentTimeMillis();
        dev.seedgenlod.lod.LodQuadTree.FocusTarget focusTarget = gazeFocusTracker.update(
                Config.SPYGLASS_FOCUS_REFINEMENT.get(),
                isScoping,
                vanillaProj.m11(),
                camPos.x, camPos.y, camPos.z,
                lookVec.x(), lookVec.y(), lookVec.z(),
                maxLodDistBlocks,
                Config.SPYGLASS_FOCUS_RADIUS_CHUNKS.get(),
                activeSampler,
                nowMs,
                undergroundCam
        );
        boolean zoomGlobalCap = focusTarget.active() || isScoping || gazeFocusTracker.isZoomActiveNow();
        float baseFocal = dev.seedgenlod.lod.LodQuadTree.computeZoomSafeGlobalFocal(
                vanillaProj.m11(), viewportH, zoomGlobalCap);
        float effectiveFocal = focusTarget.active()
                ? baseFocal
                : dev.seedgenlod.lod.LodQuadTree.computeAltitudeEffectiveFocal(
                        baseFocal,
                        altAboveGround,
                        lookVec.y(),
                        Config.ALTITUDE_DEGRADE_THRESHOLD.get(),
                        Config.ALTITUDE_BIAS_STRENGTH.get()
                );
        quadTree.setFocusTelemetry(
                altAboveGround,
                focusTarget.active(),
                gazeFocusTracker.getPinnedChunkX(),
                gazeFocusTracker.getPinnedChunkZ(),
                gazeFocusTracker.getActivePinRadiusChunks(nowMs)
        );
        boolean terrainHas3dDensity = terrain3dDensitySupplier == null || terrain3dDensitySupplier.getAsBoolean();
        float maxLod0SplitDistBlocks = (undergroundCam && !terrainHas3dDensity)
                ? 208.0f
                : Float.POSITIVE_INFINITY;
        quadTree.evaluateCut(
                camPos.x, camPos.y, camPos.z,
                maxLodDistBlocks, vanillaCutoffBlocks, effectiveFocal,
                dev.seedgenlod.lod.LodQuadTree.DEFAULT_SPLIT_SSE,
                dev.seedgenlod.lod.LodQuadTree.DEFAULT_MERGE_SSE,
                frustumPlanes,
                focusTarget,
                maxLod0SplitDistBlocks,
                arena::setColumnCutDraw
        );
        gpuProfiler.recordCpuPhaseNs(LodGpuProfiler.CpuPhase.CUT, System.nanoTime() - cpuCutStartNs);
        long cpuCullStartNs = System.nanoTime();
        runFrustumCullCompute(camPos, vanillaCutoffBlocks, maxLodDistBlocks, sectionCount);
        gpuProfiler.recordCpuPhaseNs(LodGpuProfiler.CpuPhase.CULL, System.nanoTime() - cpuCullStartNs);
        if (!sunShadowsUpdatedThisFrame) {
            updateSunShadowsForFrame(mc.level, camPos, shaderActive);
        }

        boolean hasSunShadows = shaderActive
                && TerrainSunShadowClipmap.shouldRunSunShadows(shaderActive, !Config.SPEC.isLoaded() || Config.TERRAIN_SUN_SHADOWS.get())
                && shadowPipeline.getClipmap().isEnabledAndReady();
        float[] fogColor = shaderActive ? cachedFogColor : RenderSystem.getShaderFogColor();
        float rawSky = Math.max(0.0f, mc.level.getSkyDarken(1.0f));
        float skyBrightness = 0.22f + 0.78f * (float) Math.pow(rawSky, 0.35);
        float transitionWidth = Config.SPEC.isLoaded() ? Config.VANILLA_BORDER_DITHER_BLOCKS.get() : 16.0f;
        FrameContext frameCtx = new FrameContext(
                arena,
                expandedQuadArena,
                vanillaProj,
                event.getModelViewMatrix(),
                viewProj,
                camPos,
                nearPlane,
                farPlane,
                vanillaCutoffBlocks,
                maxLodDistBlocks,
                undergroundCam,
                shaderActive,
                hasSunShadows,
                fogColor,
                skyBrightness,
                (float) mc.level.getSeaLevel(),
                transitionWidth,
                sectionCount,
                gpuProfiler,
                shadowPipeline.getClipmap(),
                (depthTex, w, h) -> buildHiZPyramid(depthTex, w, h, viewProj, camPos)
        );

        long cpuDrawStartNs = System.nanoTime();
        if (stage == RenderLevelStageEvent.Stage.AFTER_CUTOUT_BLOCKS) {
            cutoutSelectionThisFrame = selection;
            cutoutRenderedThisFrame = selection.pipeline().renderOpaque(frameCtx);
            FrameState.setUniversalGbufferActive(
                    cutoutRenderedThisFrame && selection.mode() == PipelineSelector.Mode.IRIS_GBUFFER);
        } else {
            vanillaPipeline.renderOpaque(frameCtx);
        }
        long nowEndNs = System.nanoTime();
        gpuProfiler.recordCpuPhaseNs(LodGpuProfiler.CpuPhase.DRAW, nowEndNs - cpuDrawStartNs);
        gpuProfiler.recordCpuPhaseNs(LodGpuProfiler.CpuPhase.TOTAL, nowEndNs - cpuTotalStartNs);
    }

    public dev.seedgenlod.lod.LodQuadTree getQuadTree() {
        return quadTree;
    }

    public void setGazeHeightSampler(@Nullable dev.seedgenlod.lod.GazeFocusTracker.HeightSampler sampler) {
        this.gazeHeightSampler = sampler;
    }

    public void setTerrain3dDensitySupplier(@Nullable java.util.function.BooleanSupplier supplier) {
        this.terrain3dDensitySupplier = supplier;
    }

    private void syncTouchedColumnsIntoQuadTree() {
        if (touchedColumns.isEmpty()) {
            return;
        }
        var pyramid = meshWorker.getPyramid();
        var it = touchedColumns.iterator();
        while (it.hasNext()) {
            long colKey = it.nextLong();
            int level = dev.seedgenlod.lod.LodWorldPyramid.unpackLevel(colKey);
            int sx = dev.seedgenlod.lod.LodWorldPyramid.unpackSx(colKey);
            int sz = dev.seedgenlod.lod.LodWorldPyramid.unpackSz(colKey);
            boolean activeOnGpu = arena.hasActiveColumn(colKey);
            boolean readyNow;
            if (!activeOnGpu) {
                readyNow = false;
            } else if (quadTree.isColumnGpuReady(colKey)) {
                readyNow = true;
            } else {
                readyNow = !pyramid.hasPendingColumnMesh(colKey);
            }
            quadTree.setColumnGpuReady(level, sx, sz, readyNow);
            if (readyNow) {
                shadowPipeline.enqueueDirtyColumn(colKey);
                int[] yRange = pyramid.sampleColumnSurfaceYRange(level, sx, sz);
                if (yRange != null) {
                    quadTree.setColumnYBounds(level, sx, sz, yRange[0], yRange[1]);
                }
            }
        }
        touchedColumns.clear();
    }

    private void updateSunShadowsForFrame(net.minecraft.client.multiplayer.ClientLevel level, Vec3 camPos, boolean shaderActive) {
        sunShadowsUpdatedThisFrame = true;
        shadowPipeline.updateForFrame(
                meshWorker.getPyramid(),
                level,
                camPos,
                shaderActive,
                !Config.SPEC.isLoaded() || Config.TERRAIN_SUN_SHADOWS.get(),
                shaderActive ? IrisCompat.getSunPathRotation() : 0.0f,
                shaderActive ? IrisCompat.getActiveTaaRenderScale() : 1.0f
        );
    }

    public void clearWorld() {
        meshWorker.clearQueue();
        quadTree.clear();
        gazeFocusTracker.clear();
        touchedColumns.clear();
        shadowPipeline.clearWorld();
        if (arena != null) {
            arena.clearAll();
        }
        vanillaPipeline.resetFallbackDraws();
        cutoutSelectionThisFrame = null;
        cutoutRenderedThisFrame = false;
        sunShadowsUpdatedThisFrame = false;
        hiZValid = false;
        gpuProfiler.resetStats();
        FrameState.setUniversalGbufferActive(false);
    }

    public LodGpuProfiler getGpuProfiler() {
        return gpuProfiler;
    }

    private void runFrustumCullCompute(
            Vec3 camPos, float vanillaCutoffBlocks, float maxLodDistBlocks, int sectionCount
    ) {
        gpuProfiler.beginPass(LodGpuProfiler.Pass.CULL);
        runFrustumCullComputeForPlanes(camPos, vanillaCutoffBlocks, maxLodDistBlocks, sectionCount, frustumPlanes, true);
        gpuProfiler.endPass();
        gpuProfiler.recordCounterReadback(arena.getDrawCounterSsbo());
    }

    private void runFrustumCullComputeForPlanes(
            Vec3 camPos,
            float vanillaCutoffBlocks,
            float maxLodDistBlocks,
            int sectionCount,
            Vector4f[] planes,
            boolean allowHiZ
    ) {
        arena.resetDrawCounter();
        arena.bindStorageBuffers();

        cullShader.bind();
        GL20C.glUniform1i(cullShader.getUniformLocation("u_SectionCount"), sectionCount);
        GL20C.glUniform3f(cullShader.getUniformLocation("u_CameraPos"), (float) camPos.x, (float) camPos.y, (float) camPos.z);
        for (int i = 0; i < 6; i++) {
            Vector4f p = planes[i];
            GL20C.glUniform4f(cullShader.getUniformLocation("u_FrustumPlanes[" + i + "]"), p.x, p.y, p.z, p.w);
        }
        GL20C.glUniform1f(cullShader.getUniformLocation("u_VanillaCutoffSq"), vanillaCutoffBlocks);
        GL20C.glUniform1f(cullShader.getUniformLocation("u_MaxLodDistSq"), maxLodDistBlocks);

        boolean useHiZ = allowHiZ && hiZValid && hiZTex != 0 && hiZShader != null
                && (cutoutSelectionThisFrame == null || cutoutSelectionThisFrame.mode() != PipelineSelector.Mode.DH_COMPAT);
        GL20C.glUniform1i(cullShader.getUniformLocation("u_HiZEnabled"), useHiZ ? 1 : 0);
        if (useHiZ) {
            uploadMat4(cullShader.getUniformLocation("u_PrevViewProj"), prevViewProj);
            GL20C.glUniform3f(cullShader.getUniformLocation("u_PrevCameraPos"),
                    (float) prevCamPos.x, (float) prevCamPos.y, (float) prevCamPos.z);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE3);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, hiZTex);
            GL20C.glUniform1i(cullShader.getUniformLocation("u_HiZTex"), 3);
            GL20C.glUniform2i(cullShader.getUniformLocation("u_HiZSize"), hiZWidth, hiZHeight);
            GL20C.glUniform1i(cullShader.getUniformLocation("u_HiZMaxLevel"), Math.max(0, hiZMipCount - 1));
            float hiZRenderScale = IrisCompat.isShaderPackInUse() ? IrisCompat.getActiveTaaRenderScale() : 1.0f;
            GL20C.glUniform1f(cullShader.getUniformLocation("u_HiZRenderScale"), hiZRenderScale);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
        }

        int groups = (sectionCount + 63) / 64;
        GL43C.glDispatchCompute(groups, 1, 1);
        GL42C.glMemoryBarrier(GL42C.GL_COMMAND_BARRIER_BIT | GL43C.GL_SHADER_STORAGE_BARRIER_BIT);
        LodShaderProgram.unbind();
    }

    private void buildHiZPyramid(int depthTex, int srcW, int srcH, Matrix4f vp, Vec3 camPos) {
        if (hiZShader == null || depthTex <= 0 || srcW < 4 || srcH < 4) {
            return;
        }
        if (!ensureHiZTarget(srcW, srcH)) {
            return;
        }
        gpuProfiler.beginPass(LodGpuProfiler.Pass.HIZ);
        GL42C.glMemoryBarrier(GL42C.GL_ALL_BARRIER_BITS);

        int prevActive = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
        int prevTex0 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);

        hiZShader.bind();
        GL20C.glUniform1i(hiZShader.getUniformLocation("u_DepthSrc"), 0);

        // Mip 0: copy & downsample full-res opaque depth to half-res R32F Hi-Z base
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, depthTex);
        GL42C.glBindImageTexture(0, hiZTex, 0, false, 0, GL15C.GL_WRITE_ONLY, GL30C.GL_R32F);
        GL20C.glUniform1i(hiZShader.getUniformLocation("u_Pass"), 0);
        GL20C.glUniform1i(hiZShader.getUniformLocation("u_SrcMip"), 0);
        GL20C.glUniform2i(hiZShader.getUniformLocation("u_SrcSize"), srcW, srcH);
        GL20C.glUniform2i(hiZShader.getUniformLocation("u_DstSize"), hiZWidth, hiZHeight);
        GL43C.glDispatchCompute((hiZWidth + 7) / 8, (hiZHeight + 7) / 8, 1);
        GL42C.glMemoryBarrier(GL42C.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT | GL42C.GL_TEXTURE_FETCH_BARRIER_BIT);

        // Mip 1..N-1: MAX downsample pyramid
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, hiZTex);
        GL20C.glUniform1i(hiZShader.getUniformLocation("u_Pass"), 1);
        int prevW = hiZWidth;
        int prevH = hiZHeight;
        for (int mip = 1; mip < hiZMipCount; mip++) {
            int dstW = Math.max(1, prevW >> 1);
            int dstH = Math.max(1, prevH >> 1);
            GL42C.glBindImageTexture(0, hiZTex, mip, false, 0, GL15C.GL_WRITE_ONLY, GL30C.GL_R32F);
            GL20C.glUniform1i(hiZShader.getUniformLocation("u_SrcMip"), mip - 1);
            GL20C.glUniform2i(hiZShader.getUniformLocation("u_SrcSize"), prevW, prevH);
            GL20C.glUniform2i(hiZShader.getUniformLocation("u_DstSize"), dstW, dstH);
            GL43C.glDispatchCompute((dstW + 7) / 8, (dstH + 7) / 8, 1);
            GL42C.glMemoryBarrier(GL42C.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT | GL42C.GL_TEXTURE_FETCH_BARRIER_BIT);
            prevW = dstW;
            prevH = dstH;
        }
        LodShaderProgram.unbind();

        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex0);
        GL13C.glActiveTexture(prevActive);
        gpuProfiler.endPass();

        prevViewProj.set(vp);
        prevCamPos = camPos;
        hiZValid = true;
    }

    private boolean ensureHiZTarget(int srcW, int srcH) {
        if (hiZTex != 0 && hiZSrcW == srcW && hiZSrcH == srcH) {
            return true;
        }
        if (hiZTex != 0) {
            GL11C.glDeleteTextures(hiZTex);
            hiZTex = 0;
        }
        hiZSrcW = srcW;
        hiZSrcH = srcH;
        // Power-of-two Hi-Z dimensions guarantee exact texel alignment across all mip levels without NPOT drift.
        hiZWidth = Math.max(1, Integer.highestOneBit(srcW) >> 1);
        hiZHeight = Math.max(1, Integer.highestOneBit(srcH) >> 1);
        hiZMipCount = 1 + (int) Math.floor(Math.log(Math.max(hiZWidth, hiZHeight)) / Math.log(2.0));

        hiZTex = GL11C.glGenTextures();
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, hiZTex);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST_MIPMAP_NEAREST);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_S, GL12C.GL_CLAMP_TO_EDGE);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_T, GL12C.GL_CLAMP_TO_EDGE);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL12C.GL_TEXTURE_BASE_LEVEL, 0);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL12C.GL_TEXTURE_MAX_LEVEL, Math.max(0, hiZMipCount - 1));
        int w = hiZWidth;
        int h = hiZHeight;
        for (int mip = 0; mip < hiZMipCount; mip++) {
            GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, mip, GL30C.GL_R32F, w, h, 0,
                    GL11C.GL_RED, GL11C.GL_FLOAT, 0L);
            w = Math.max(1, w >> 1);
            h = Math.max(1, h >> 1);
        }
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, 0);
        hiZValid = false;
        return true;
    }

    public int getGpuSectionCount() {
        return arena != null ? arena.getSectionCount() : 0;
    }

    public long getGpuQuadMemoryBytes() {
        return arena != null ? arena.getUsedQuadMemoryBytes() : 0L;
    }

    public int getLastVisibleDraws() {
        return vanillaPipeline.getLastFallbackDraws();
    }

    private void initGl() {
        initialized = true;
        if (!GL.getCapabilities().OpenGL43) {
            supported = false;
            SeedgenLodMod.LOGGER.error("OpenGL 4.3+ is required for Seedgen LOD GPU-driven rendering.");
            return;
        }
        try {
            arena = new LodGpuArena();
            gpuProfiler.init();
            cullShader = LodShaderProgram.createCompute("/assets/seedgenlod/shaders/common/cull.comp");
            hiZShader = LodShaderProgram.createCompute("/assets/seedgenlod/shaders/common/hiz_downsample.comp");
            SeedgenLodMod.LOGGER.info("Seedgen LOD GPU renderer initialized (OpenGL 4.6 indirect count: {})",
                    GL.getCapabilities().OpenGL46);
        } catch (Exception e) {
            supported = false;
            SeedgenLodMod.LOGGER.error("Failed to initialize Seedgen LOD GPU renderer", e);
        }
    }

    private static int measureLoadedVanillaRadius(ClientLevel level, Vec3 camPos, int maxDistChunks) {
        int cx = Mth.floor(camPos.x) >> 4;
        int cz = Mth.floor(camPos.z) >> 4;
        var chunkSource = level.getChunkSource();
        int maxR = Math.min(maxDistChunks, 32);
        int completeSquare = 0;
        for (int r = 1; r <= maxR; r++) {
            for (int d = -r; d <= r; d++) {
                if (!isVanillaChunkReady(chunkSource.getChunkNow(cx + d, cz - r))
                        || !isVanillaChunkReady(chunkSource.getChunkNow(cx + d, cz + r))
                        || !isVanillaChunkReady(chunkSource.getChunkNow(cx - r, cz + d))
                        || !isVanillaChunkReady(chunkSource.getChunkNow(cx + r, cz + d))) {
                    return completeSquare;
                }
            }
            completeSquare = r;
        }
        return completeSquare;
    }

    private static boolean isVanillaChunkReady(LevelChunk chunk) {
        return chunk != null && !(chunk instanceof EmptyLevelChunk) && chunk.isLightCorrect();
    }

    private void uploadMat4(int location, Matrix4f mat) {
        mat4Scratch.clear();
        mat.get(mat4Scratch);
        GL20C.glUniformMatrix4fv(location, false, mat4Scratch);
    }


    private static void extractFrustumPlanes(Matrix4f m, Vector4f[] planes) {
        // Gribb-Hartmann frustum plane extraction from column-major Matrix4f
        planes[0].set(m.m03() + m.m00(), m.m13() + m.m10(), m.m23() + m.m20(), m.m33() + m.m30()); // Left
        planes[1].set(m.m03() - m.m00(), m.m13() - m.m10(), m.m23() - m.m20(), m.m33() - m.m30()); // Right
        planes[2].set(m.m03() + m.m01(), m.m13() + m.m11(), m.m23() + m.m21(), m.m33() + m.m31()); // Bottom
        planes[3].set(m.m03() - m.m01(), m.m13() - m.m11(), m.m23() - m.m21(), m.m33() - m.m31()); // Top
        planes[4].set(m.m03() + m.m02(), m.m13() + m.m12(), m.m23() + m.m22(), m.m33() + m.m32()); // Near
        planes[5].set(m.m03() - m.m02(), m.m13() - m.m12(), m.m23() - m.m22(), m.m33() - m.m32()); // Far

        for (Vector4f p : planes) {
            float len = (float) Math.sqrt(p.x * p.x + p.y * p.y + p.z * p.z);
            if (len > 1e-8f) {
                p.mul(1.0f / len);
            }
        }
    }
}

