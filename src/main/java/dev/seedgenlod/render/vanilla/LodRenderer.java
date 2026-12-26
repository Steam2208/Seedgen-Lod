package dev.seedgenlod.render.vanilla;

import dev.seedgenlod.render.common.ExpandedQuadArena;
import dev.seedgenlod.render.common.FlightCutoffTracker;
import dev.seedgenlod.render.common.FrameContext;
import dev.seedgenlod.render.common.FrameState;
import dev.seedgenlod.render.common.FrustumHiZStage;
import dev.seedgenlod.render.common.LodViewMath;
import dev.seedgenlod.render.common.PipelineSelector;
import dev.seedgenlod.render.common.ProjectionMath;
import dev.seedgenlod.render.common.LodGpuArena;
import dev.seedgenlod.render.common.LodGpuProfiler;
import dev.seedgenlod.render.common.LodMeshWorker;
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

/**
 * GPU-driven LOD renderer using Compute Shader frustum + Hi-Z occlusion culling and Multi-Draw Indirect.
 */
public final class LodRenderer {
    private static final int MAX_UPLOADS_PER_FRAME = 512;
    private static final long UPLOAD_CPU_BUDGET_NS = 1_500_000L; // 1.5 ms frame budget (min 4 meshes/frame)

    private final LodMeshWorker meshWorker;
    private LodGpuArena arena;
    private boolean initialized = false;
    private boolean supported = true;

    private final Matrix4f extProj = new Matrix4f();
    private final Matrix4f viewProj = new Matrix4f();
    private final Matrix4f shadowViewProjScratch = new Matrix4f();
    private float prevProjM11 = LodViewMath.BASE_TAN_HALF_FOV_M11;
    private final Vector4f[] frustumPlanes = new Vector4f[6];
    private final Vector4f[] shadowFrustumPlanes = new Vector4f[6];
    @Nullable
    private static volatile LodRenderer activeInstance;

    private final LodGpuProfiler gpuProfiler = new LodGpuProfiler();
    private final FrustumHiZStage frustumHiZStage = new FrustumHiZStage();
    private final FlightCutoffTracker flightCutoffTracker = new FlightCutoffTracker();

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
    private final dev.seedgenlod.lod.DetailRequestQueue detailRequestQueue = new dev.seedgenlod.lod.DetailRequestQueue();
    private final dev.seedgenlod.lod.VanillaChunkCoverage vanillaCoverage = new dev.seedgenlod.lod.VanillaChunkCoverage();
    private final dev.seedgenlod.lod.GazeFocusTracker gazeFocusTracker = new dev.seedgenlod.lod.GazeFocusTracker();
    @Nullable
    private volatile dev.seedgenlod.lod.GazeFocusTracker.HeightSampler gazeHeightSampler;
    @Nullable
    private volatile java.util.function.BooleanSupplier terrain3dDensitySupplier;
    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet touchedColumns = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    @Nullable
    private PipelineSelector.Selection cutoutSelectionThisFrame;
    @Nullable
    private PipelineSelector.Mode lastOpaquePipelineMode;
    private boolean cutoutRenderedThisFrame = false;
    private boolean sunShadowsUpdatedThisFrame = false;
    private int cachedVanillaChunkX = Integer.MIN_VALUE;
    private int cachedVanillaChunkZ = Integer.MIN_VALUE;
    private double cachedVanillaCamX = Double.NaN;
    private double cachedVanillaCamY = Double.NaN;
    private double cachedVanillaCamZ = Double.NaN;
    private int cachedVanillaDist = -1;
    private double cachedVanillaSafeRad = -1.0;
    private int cachedVanillaNeighborRing = 1;
    private int cachedVanillaRadius = 0;
    private boolean cachedVanillaLocalReady = false;
    private long cachedVanillaSampleNs = 0L;
    private volatile int cachedVanillaCoveredCount = 0;
    private volatile int cachedVanillaLoadedCount = 0;
    private volatile float cachedVanillaCutoffBlocks = 0.0f;
    private int cachedGroundChunkX = Integer.MIN_VALUE;
    private int cachedGroundChunkZ = Integer.MIN_VALUE;
    private int cachedGroundY = 63;
    private double lastCutCamX = Double.NaN;
    private double lastCutCamY = Double.NaN;
    private double lastCutCamZ = Double.NaN;
    private float lastCutLookX = 0.0f;
    private float lastCutLookY = 0.0f;
    private float lastCutLookZ = 1.0f;
    private float lastCutEffectiveFocal = -1.0f;
    private float lastCutVanillaCutoff = -1.0f;
    private float lastCutMaxLodDist = -1.0f;
    private boolean lastCutFocusActive = false;
    private boolean lastCutCaveVertFallback = false;
    private int lastCutWorldMinY = Integer.MIN_VALUE;
    private int lastCutWorldMaxY = Integer.MAX_VALUE;
    private int framesSinceLastCut = 999;
    private int framesSinceBudgetSample = 999;
    private long lastBudgetCapacityBytes = -1L;
    private long lastBudgetExpandedBytes = -1L;
    private long emaBytesPerSection = 0L;
    private double emaSectionsPerLeaf = 0.0;
    private long lastAvailableVramBytes = -1L;
    private int lastBudgetMinY = Integer.MIN_VALUE;
    private int lastBudgetMaxY = Integer.MAX_VALUE;
    private boolean lastBudgetExpanded = false;

    public LodRenderer(LodMeshWorker meshWorker) {
        this.meshWorker = meshWorker;
        this.quadTree.setDetailRequestQueue(this.detailRequestQueue);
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
        if (!initialized || !supported || arena == null || !frustumHiZStage.isReady()
                || shadowProj == null || shadowModelView == null
                || !Config.SPEC.isLoaded() || !Config.SEEDGEN_ENABLED.get()
                || !Config.NEAR_LOD_SHADOWS.get()
                || !SeedgenDhCompatBridge.hasShadowProgram()) {
            return;
        }
        int sectionCount = arena.getSectionCount();
        if (sectionCount <= 0) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        float vanillaCutoffBlocks = 0.0f;
        if (mc.level != null) {
            vanillaCutoffBlocks = refreshVanillaCoverage(
                    mc, mc.level, camPos, mc.options.getEffectiveRenderDistance());
        }
        float maxShadowDist = computeShadowPassMaxDistance(shadowProj, Config.LOD_DISTANCE_CHUNKS.get() * 16.0f);
        if (maxShadowDist <= vanillaCutoffBlocks && vanillaCutoffBlocks > 0.0f) {
            gpuProfiler.recordCpuPhaseNs(LodGpuProfiler.CpuPhase.DH_SHADOW, 0L);
            return;
        }
        long dhShStart = System.nanoTime();
        shadowViewProjScratch.set(shadowProj).mul(shadowModelView);
        extractShadowFrustumPlanes(shadowViewProjScratch, shadowFrustumPlanes);
        frustumHiZStage.runFrustumCullForPlanes(
                arena, camPos, vanillaCutoffBlocks, maxShadowDist, maxShadowDist,
                sectionCount, shadowFrustumPlanes, false, 1.0f, vanillaCoverage, true);
        gpuProfiler.beginPass(LodGpuProfiler.Pass.DH_SHADOW);
        try {
            dhCompatPipeline.renderShadowPass(
                    arena, expandedQuadArena, shadowProj, shadowModelView, camPos,
                    maxShadowDist, shadowPipeline.getClipmap(), vanillaCoverage);
        } finally {
            gpuProfiler.endPass();
        }
        gpuProfiler.recordCpuPhaseNs(LodGpuProfiler.CpuPhase.DH_SHADOW, System.nanoTime() - dhShStart);
    }

    /**
     * Derives the active shadow-pass cutoff in blocks directly from Iris's orthographic
     * shadow projection matrix so near-ring LOD shadows stay bounded to {@code shadowDistance}.
     */
    public static float computeShadowPassMaxDistance(
            org.joml.Matrix4fc shadowProj,
            float maxLodDistBlocks
    ) {
        float halfPlane = 256.0f;
        if (Math.abs(shadowProj.m33() - 1.0f) < 1e-3f && Math.abs(shadowProj.m00()) > 1e-5f) {
            halfPlane = 1.0f / Math.abs(shadowProj.m00());
        }
        // Account for sqrt(2) diagonal of the light-aligned orthographic box while bounding distant rings.
        float bounded = Math.max(32.0f, Math.min(1024.0f, halfPlane * 1.42f));
        return Math.min(Math.max(32.0f, maxLodDistBlocks), bounded);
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
            vanillaPipeline.clearFrameDepthState();
            float[] fog = RenderSystem.getShaderFogColor();
            if (fog != null && fog.length >= 4) {
                System.arraycopy(fog, 0, cachedFogColor, 0, 4);
            }
            if (shaderActive) {
                Minecraft mcSky = Minecraft.getInstance();
                if (mcSky.level != null && event.getCamera() != null) {
                    long shStart = System.nanoTime();
                    updateSunShadowsForFrame(mcSky.level, event.getCamera().getPosition(), true);
                    gpuProfiler.recordCpuPhaseNs(LodGpuProfiler.CpuPhase.SHADOW, System.nanoTime() - shStart);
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
            long trStart = System.nanoTime();
            cutoutSelectionThisFrame.pipeline().renderTranslucent(
                    expandedQuadArena, event.getProjectionMatrix(), event.getModelViewMatrix(), gpuProfiler);
            gpuProfiler.recordCpuPhaseNs(LodGpuProfiler.CpuPhase.TRANSLUCENT, System.nanoTime() - trStart);
            return;
        } else if (stage == RenderLevelStageEvent.Stage.AFTER_PARTICLES) {
            if (!shaderActive && initialized && supported && arena != null && Config.SEEDGEN_ENABLED.get()) {
                vanillaPipeline.mergeLodDepthIntoMainDepth(arena.getEmptyVao(), event.getProjectionMatrix());
            }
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
        boolean hadTouchedColumns = !touchedColumns.isEmpty();
        syncTouchedColumnsIntoQuadTree();
        gpuProfiler.recordCpuUploadNs(System.nanoTime() - cpuUploadStartNs);

        int sectionCount = arena.getSectionCount();
        if (sectionCount == 0) {
            vanillaPipeline.resetFallbackDraws();
            frustumHiZStage.invalidateHiZ();
            return;
        }

        Camera camera = event.getCamera();
        Vec3 camPos = camera.getPosition();
        frustumHiZStage.invalidateIfMovedFar(camPos);

        int lodDistChunks = Config.LOD_DISTANCE_CHUNKS.get();
        float maxLodDistBlocks = lodDistChunks * 16.0f;
        int vanillaDistChunks = mc.options.getEffectiveRenderDistance();
        float seaCutoffY = mc.level.getSeaLevel() + 96.0f;
        dev.seedgenlod.lod.GazeFocusTracker.HeightSampler activeSampler = this.gazeHeightSampler;
        int curCamChunkX = Mth.floor(camPos.x) >> 4;
        int curCamChunkZ = Mth.floor(camPos.z) >> 4;
        int blockX = Mth.floor(camPos.x);
        int blockZ = Mth.floor(camPos.z);
        if (curCamChunkX != cachedGroundChunkX || curCamChunkZ != cachedGroundChunkZ) {
            int sampledGround = sampleGroundYBelowCam(mc.level, blockX, blockZ, activeSampler);
            if (sampledGround != Integer.MIN_VALUE) {
                cachedGroundChunkX = curCamChunkX;
                cachedGroundChunkZ = curCamChunkZ;
                cachedGroundY = sampledGround;
            } else {
                cachedGroundY = mc.level.getSeaLevel();
            }
        }
        int groundYBelowCam = cachedGroundY;
        int camSkyLight = ShadowPipeline.sampleEffectiveSkyLight(mc.level, camera.getBlockPosition());
        boolean inWater = mc.level.getFluidState(camera.getBlockPosition()).is(net.minecraft.tags.FluidTags.WATER);
        boolean inOpenAir = ShadowPipeline.computeCaveSuppressFactor(
                mc.level, camera.getBlockPosition(), camSkyLight, vanillaDistChunks * 16.0f) <= 0.25f;
        boolean undergroundCam = !inOpenAir
                && ((camSkyLight <= 2) || (!inWater && camPos.y < (groundYBelowCam - 6.0)));

        float vanillaCutoffBlocks = refreshVanillaCoverage(mc, mc.level, camPos, vanillaDistChunks);

        // Extend vanilla's projection depth planes while preserving view bobbing, hurt shake, sprint FOV, and zoom
        Matrix4f vanillaProj = event.getProjectionMatrix();
        if (Math.abs(vanillaProj.m11() - prevProjM11) > 0.25f) {
            // Sudden FOV jumps (Spyglass / Zoom mod) invalidate prior-frame Hi-Z perspective alignment
            frustumHiZStage.invalidateHiZ();
        }
        prevProjM11 = vanillaProj.m11();
        float nearPlane = undergroundCam ? 1.0f : LodViewMath.computeAdaptiveLodNearPlane(vanillaCutoffBlocks, maxLodDistBlocks);
        float farPlane = Math.max(4096.0f, maxLodDistBlocks * 1.6f);
        ProjectionMath.extendProjectionDepth(vanillaProj, nearPlane, farPlane, extProj);

        viewProj.set(extProj).mul(event.getModelViewMatrix());
        extractFrustumPlanes(viewProj, frustumPlanes);

        // 1. Unified 3D Quadtree SSE + Altitude Degrade + Spyglass Gaze Focus + GPU Frustum/Hi-Z Culling
        long cpuCutStartNs = System.nanoTime();
        var pyramid = meshWorker.getPyramid();
        int worldMinY = Math.min(mc.level.getMinBuildHeight(), pyramid.getMinWorldY());
        int worldMaxY = Math.max(mc.level.getMaxBuildHeight(), pyramid.getMaxWorldY());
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
                undergroundCam,
                worldMinY,
                worldMaxY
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
        dev.seedgenlod.lod.LodDetailPreset detailPreset = Config.getActiveDetailPreset();
        float detailScale = detailPreset.distanceScale();
        float safeVanillaVertDist = Math.max(24.0f, (vanillaDistChunks - 1.75f) * 16.0f);
        boolean caveVerticalFallback = computeCaveVerticalFallback(
                vanillaDistChunks, altAboveGround, undergroundCam, camPos.y, groundYBelowCam);
        float vanillaVertCutoff = caveVerticalFallback ? safeVanillaVertDist : 0.0f;
        vanillaCoverage.setVerticalCutoffBlocks(vanillaVertCutoff);
        boolean needsCutReeval = hadTouchedColumns
                || Double.isNaN(lastCutCamX)
                || focusTarget.active()
                || lastCutFocusActive
                || caveVerticalFallback != lastCutCaveVertFallback
                || worldMinY != lastCutWorldMinY
                || worldMaxY != lastCutWorldMaxY
                || framesSinceLastCut >= 6
                || camPos.distanceToSqr(lastCutCamX, lastCutCamY, lastCutCamZ) >= 1.0
                || (lookVec.x() * lastCutLookX + lookVec.y() * lastCutLookY + lookVec.z() * lastCutLookZ) < 0.9994f
                || Math.abs(effectiveFocal - lastCutEffectiveFocal) > 4.0f
                || Math.abs(vanillaCutoffBlocks - lastCutVanillaCutoff) > 0.5f
                || Math.abs(maxLodDistBlocks - lastCutMaxLodDist) > 1.0f;
        updateQuadTreeMemoryBudget(selection.mode(), worldMinY, worldMaxY);
        if (needsCutReeval) {
            quadTree.evaluateCut(
                    camPos.x, camPos.y, camPos.z,
                    maxLodDistBlocks, vanillaCutoffBlocks, effectiveFocal,
                    detailPreset.splitSseThreshold(),
                    detailPreset.mergeSseThreshold(),
                    frustumPlanes,
                    focusTarget,
                    maxLod0SplitDistBlocks,
                    caveVerticalFallback ? null : vanillaCoverage,
                    worldMinY,
                    worldMaxY,
                    (dev.seedgenlod.lod.LodQuadTree.MaskedCutDrawConsumer) arena::setColumnCutDraw
            );
            lastCutCamX = camPos.x;
            lastCutCamY = camPos.y;
            lastCutCamZ = camPos.z;
            lastCutLookX = lookVec.x();
            lastCutLookY = lookVec.y();
            lastCutLookZ = lookVec.z();
            lastCutEffectiveFocal = effectiveFocal;
            lastCutVanillaCutoff = vanillaCutoffBlocks;
            lastCutMaxLodDist = maxLodDistBlocks;
            lastCutFocusActive = focusTarget.active();
            lastCutCaveVertFallback = caveVerticalFallback;
            lastCutWorldMinY = worldMinY;
            lastCutWorldMaxY = worldMaxY;
            framesSinceLastCut = 0;
        } else {
            framesSinceLastCut++;
        }
        gpuProfiler.recordCpuPhaseNs(LodGpuProfiler.CpuPhase.CUT, System.nanoTime() - cpuCutStartNs);
        long cpuCullStartNs = System.nanoTime();
        if (lastOpaquePipelineMode != null && lastOpaquePipelineMode != selection.mode()) {
            frustumHiZStage.invalidateHiZ();
        }
        lastOpaquePipelineMode = selection.mode();
        boolean allowHiZ = !Config.SPEC.isLoaded() || Config.ENABLE_HIZ_CULLING.get();
        if (!allowHiZ) {
            frustumHiZStage.invalidateHiZ();
        }
        float hiZRenderScale = (shaderActive && selection.mode() != PipelineSelector.Mode.DH_COMPAT)
                ? IrisCompat.getActiveTaaRenderScale()
                : 1.0f;
        float modelMaxDist = computeModelMaxDist(
                vanillaCutoffBlocks, effectiveFocal, focusTarget.active(), focusTarget.zoomFactor(), detailScale);
        frustumHiZStage.runFrustumCull(
                arena, gpuProfiler, camPos, vanillaCutoffBlocks, vanillaVertCutoff, maxLodDistBlocks, modelMaxDist,
                sectionCount, frustumPlanes, allowHiZ, hiZRenderScale, vanillaCoverage);
        gpuProfiler.recordCpuPhaseNs(LodGpuProfiler.CpuPhase.CULL, System.nanoTime() - cpuCullStartNs);
        long nestedShadowNs = 0L;
        if (!sunShadowsUpdatedThisFrame) {
            long shStart = System.nanoTime();
            updateSunShadowsForFrame(mc.level, camPos, shaderActive);
            nestedShadowNs = System.nanoTime() - shStart;
            gpuProfiler.recordCpuPhaseNs(LodGpuProfiler.CpuPhase.SHADOW, nestedShadowNs);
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
                (depthTex, w, h, customViewProj) -> {
                    if (!allowHiZ) {
                        return;
                    }
                    Matrix4f vp = customViewProj != null ? customViewProj : viewProj;
                    if (selection.mode() == PipelineSelector.Mode.DH_COMPAT) {
                        frustumHiZStage.buildHiZPyramid(
                                gpuProfiler, depthTex, w, h, vp, camPos,
                                dhCompatPipeline.getLastVanillaDepthTex(),
                                dhCompatPipeline.getLastDhNearPlane(),
                                dhCompatPipeline.getLastDhFarPlane(),
                                0.05f,
                                dhCompatPipeline.getLastVanillaFarPlane());
                    } else {
                        frustumHiZStage.buildHiZPyramid(gpuProfiler, depthTex, w, h, vp, camPos);
                    }
                },
                vanillaCoverage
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
        gpuProfiler.recordCpuPhaseNs(
                LodGpuProfiler.CpuPhase.TOTAL,
                Math.max(0L, (nowEndNs - cpuTotalStartNs) - nestedShadowNs));
    }

    public static float computeModelMaxDist(
            float vanillaCutoffBlocks,
            float effectiveFocal,
            boolean focusActive,
            float zoomFactor
    ) {
        return computeModelMaxDist(vanillaCutoffBlocks, effectiveFocal, focusActive, zoomFactor, 1.0f);
    }

    public static float computeModelMaxDist(
            float vanillaCutoffBlocks,
            float effectiveFocal,
            boolean focusActive,
            float zoomFactor,
            float detailScale
    ) {
        float safeDetailScale = Math.max(0.1f, detailScale);
        float zoomBoost = Math.max(1.0f, effectiveFocal / dev.seedgenlod.lod.LodQuadTree.REFERENCE_FOCAL_PIXELS);
        if (focusActive) {
            return Math.max(vanillaCutoffBlocks + 160.0f * safeDetailScale, 384.0f * safeDetailScale)
                    * Math.min(8.0f, Math.max(1.0f, zoomFactor));
        }
        return Math.max(vanillaCutoffBlocks + 96.0f * safeDetailScale, 160.0f * safeDetailScale) * zoomBoost;
    }

    public PipelineSelector.Mode getActivePipelineMode() {
        return pipelineSelector.select(IrisCompat.isShaderPackInUse()).mode();
    }

    public dev.seedgenlod.lod.LodQuadTree getQuadTree() {
        return quadTree;
    }

    private void updateQuadTreeMemoryBudget(PipelineSelector.Mode mode, int worldMinY, int worldMaxY) {
        boolean expandedPipeline = (mode == PipelineSelector.Mode.IRIS_GBUFFER
                || mode == PipelineSelector.Mode.DH_COMPAT);
        long expandedBytes = expandedPipeline ? expandedQuadArena.getAllocatedMemoryBytes() : 0L;
        framesSinceBudgetSample++;
        boolean pipelineOrBoundsChanged = (worldMinY != lastBudgetMinY
                || worldMaxY != lastBudgetMaxY
                || expandedPipeline != lastBudgetExpanded
                || expandedBytes != lastBudgetExpandedBytes);
        if (!pipelineOrBoundsChanged && framesSinceBudgetSample < 60) {
            return;
        }
        framesSinceBudgetSample = 0;

        long availVram = LodGpuArena.queryAvailableVramBytes();
        lastAvailableVramBytes = availVram;
        long usedBytes = arena.getUsedQuadMemoryBytes();
        int secCount = arena.getSectionCount();
        int residentColumns = arena.getColumnCount();
        if (secCount > 0 && usedBytes > 0L) {
            emaBytesPerSection = dev.seedgenlod.lod.LodMemoryBudget.updateBytesPerSectionEma(
                    emaBytesPerSection, usedBytes, secCount, 0.15);
            if (residentColumns > 0) {
                emaSectionsPerLeaf = dev.seedgenlod.lod.LodMemoryBudget.updateSectionsPerLeafEma(
                        emaSectionsPerLeaf, secCount, residentColumns, 0.15);
            }
        }

        long allocatedArenaBytes = arena.getAllocatedMemoryBytes();
        dev.seedgenlod.lod.LodMemoryBudget.Snapshot budget = (availVram <= 0L)
                ? dev.seedgenlod.lod.LodMemoryBudget.Snapshot.UNBOUNDED
                : dev.seedgenlod.lod.LodMemoryBudget.fromMeasuredRuntime(
                        availVram, allocatedArenaBytes, expandedBytes,
                        emaBytesPerSection, emaSectionsPerLeaf, expandedPipeline);
        quadTree.setMemoryBudget(budget);
        lastBudgetCapacityBytes = budget.geometryCapacityBytes();
        lastBudgetExpandedBytes = expandedBytes;
        lastBudgetMinY = worldMinY;
        lastBudgetMaxY = worldMaxY;
        lastBudgetExpanded = expandedPipeline;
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
            if (activeOnGpu) {
                if (quadTree.isColumnGpuReady(colKey) || level == 0) {
                    readyNow = true;
                } else {
                    // Never lock a coarse parent as ready from a partial propagateUpward corner stub,
                    // and never deadlock a complete GPU-uploaded parent while background propagation runs.
                    readyNow = pyramid.hasAllFourQuadrantsContent(level, sx, sz);
                }
            } else {
                boolean presentInRam = (level == 0)
                        ? (pyramid.hasAnyNonEmptySection(0, sx, sz) || pyramid.isChunkAuthored(sx, sz))
                        : pyramid.hasAllFourQuadrantsContent(level, sx, sz);
                readyNow = presentInRam && !pyramid.hasPendingColumnMesh(colKey);
            }
            quadTree.setColumnGpuReady(level, sx, sz, readyNow);
            if (readyNow && activeOnGpu) {
                shadowPipeline.enqueueDirtyColumn(colKey);
                long yRange = pyramid.sampleColumnSurfaceYRangePacked(level, sx, sz);
                if (yRange != Long.MIN_VALUE) {
                    quadTree.setColumnYBounds(level, sx, sz, (int) (yRange >> 32), (int) yRange);
                }
            }
        }
        touchedColumns.clear();
    }

    private void updateSunShadowsForFrame(net.minecraft.client.multiplayer.ClientLevel level, Vec3 camPos, boolean shaderActive) {
        sunShadowsUpdatedThisFrame = true;
        Minecraft mc = Minecraft.getInstance();
        float vanillaCutoffBlocks = refreshVanillaCoverage(
                mc,
                level,
                camPos,
                mc.options.getEffectiveRenderDistance());
        float shadowVanillaCutoff = cachedVanillaLocalReady
                ? Math.max(vanillaCutoffBlocks, 32.0f)
                : vanillaCutoffBlocks;
        shadowPipeline.updateForFrame(
                meshWorker.getPyramid(),
                level,
                camPos,
                shaderActive,
                !Config.SPEC.isLoaded() || Config.TERRAIN_SUN_SHADOWS.get(),
                shaderActive ? IrisCompat.getSunPathRotation() : 0.0f,
                shaderActive ? IrisCompat.getActiveTaaRenderScale() : 1.0f,
                shadowVanillaCutoff,
                initialized ? gpuProfiler : null
        );
    }

    public void clearWorld() {
        if (!meshWorker.clearQueueAndQuiesce(2000L)) {
            SeedgenLodMod.LOGGER.warn("LodMeshWorker did not fully quiesce within 2000ms (activeWorkers={})",
                    meshWorker.getActiveWorkerCount());
        }
        quadTree.clear();
        detailRequestQueue.clear();
        quadTree.setMemoryBudget(dev.seedgenlod.lod.LodMemoryBudget.Snapshot.UNBOUNDED);
        framesSinceBudgetSample = 999;
        lastBudgetCapacityBytes = -1L;
        lastBudgetExpandedBytes = -1L;
        emaBytesPerSection = 0L;
        emaSectionsPerLeaf = 0.0;
        lastAvailableVramBytes = -1L;
        lastBudgetMinY = Integer.MIN_VALUE;
        lastBudgetMaxY = Integer.MAX_VALUE;
        lastBudgetExpanded = false;
        vanillaCoverage.clear();
        flightCutoffTracker.reset();
        cachedVanillaChunkX = Integer.MIN_VALUE;
        cachedVanillaChunkZ = Integer.MIN_VALUE;
        cachedVanillaCamX = Double.NaN;
        cachedVanillaCamY = Double.NaN;
        cachedVanillaCamZ = Double.NaN;
        cachedVanillaSafeRad = -1.0;
        cachedVanillaNeighborRing = 1;
        cachedVanillaRadius = 0;
        cachedVanillaLocalReady = false;
        lastCutCamX = Double.NaN;
        lastCutCaveVertFallback = false;
        lastCutWorldMinY = Integer.MIN_VALUE;
        lastCutWorldMaxY = Integer.MAX_VALUE;
        framesSinceLastCut = 999;
        gazeFocusTracker.clear();
        touchedColumns.clear();
        shadowPipeline.clearWorld();
        if (arena != null) {
            arena.clearAll();
            arena.shrinkToInitialBuffersIfOversized();
        }
        expandedQuadArena.shrinkToInitialCapacity();
        vanillaPipeline.resetFallbackDraws();
        cutoutSelectionThisFrame = null;
        cutoutRenderedThisFrame = false;
        sunShadowsUpdatedThisFrame = false;
        frustumHiZStage.invalidateHiZ();
        gpuProfiler.resetStats();
        FrameState.setUniversalGbufferActive(false);
    }

    public void destroy() {
        if (activeInstance == this) {
            activeInstance = null;
        }
        FrameState.setUniversalGbufferActive(false);
        cutoutSelectionThisFrame = null;
        cutoutRenderedThisFrame = false;
        sunShadowsUpdatedThisFrame = false;
        quadTree.clear();
        detailRequestQueue.clear();
        vanillaCoverage.clear();
        gazeFocusTracker.clear();
        touchedColumns.clear();
        destroyQuietly("ShadowPipeline", shadowPipeline::destroy);
        destroyQuietly("DhCompatPipeline", dhCompatPipeline::destroy);
        destroyQuietly("IrisLodRenderer", irisLodRenderer::destroy);
        destroyQuietly("VanillaLodPipeline", vanillaPipeline::destroy);
        destroyQuietly("FrustumHiZStage", frustumHiZStage::destroy);
        destroyQuietly("LodGpuProfiler", gpuProfiler::destroy);
        destroyQuietly("ExpandedQuadArena", expandedQuadArena::destroy);
        LodGpuArena currentArena = this.arena;
        this.arena = null;
        if (currentArena != null) {
            destroyQuietly("LodGpuArena", currentArena::destroy);
        }
        initialized = false;
    }

    private static void destroyQuietly(String name, Runnable action) {
        try {
            action.run();
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.warn("Error while destroying {}", name, t);
        }
    }

    public LodGpuProfiler getGpuProfiler() {
        return gpuProfiler;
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
            frustumHiZStage.init();
            SeedgenLodMod.LOGGER.info("Seedgen LOD GPU renderer initialized (OpenGL 4.6 indirect count: {})",
                    GL.getCapabilities().OpenGL46);
        } catch (Exception e) {
            supported = false;
            SeedgenLodMod.LOGGER.error("Failed to initialize Seedgen LOD GPU renderer", e);
        }
    }

    private record CoverageSampleResult(int radius, boolean localReady) {
    }

    private float refreshVanillaCoverage(
            Minecraft mc,
            ClientLevel level,
            Vec3 camPos,
            int vanillaDistChunks
    ) {
        if (vanillaDistChunks < 2) {
            vanillaCoverage.clear();
            flightCutoffTracker.reset();
            cachedVanillaRadius = 0;
            cachedVanillaLocalReady = false;
            return 0.0f;
        }
        int camChunkX = Mth.floor(camPos.x) >> 4;
        int camChunkZ = Mth.floor(camPos.z) >> 4;
        long nowNs = System.nanoTime();
        flightCutoffTracker.update(camPos.x, camPos.y, camPos.z, nowNs);
        double moveThreshold = flightCutoffTracker.computeMovedRefreshThresholdBlocks();
        long refreshIntervalNs = flightCutoffTracker.computeRefreshIntervalNs();
        double effectiveSafeRad = flightCutoffTracker.computeEffectiveSafeRadiusChunks(vanillaDistChunks);
        int neighborRing = flightCutoffTracker.computeNeighborCoverRing(vanillaDistChunks);
        boolean movedJump = Double.isNaN(cachedVanillaCamX)
                || Double.isNaN(cachedVanillaCamY)
                || Double.isNaN(cachedVanillaCamZ)
                || Math.abs(camPos.y - cachedVanillaCamY) >= moveThreshold
                || Math.hypot(camPos.x - cachedVanillaCamX, camPos.z - cachedVanillaCamZ) >= moveThreshold;
        if (camChunkX != cachedVanillaChunkX || camChunkZ != cachedVanillaChunkZ
                || movedJump
                || vanillaDistChunks != cachedVanillaDist
                || Math.abs(effectiveSafeRad - cachedVanillaSafeRad) >= 0.25
                || neighborRing != cachedVanillaNeighborRing
                || (nowNs - cachedVanillaSampleNs) >= refreshIntervalNs) {
            CoverageSampleResult result = sampleVanillaCoverageAndRadius(
                    mc, level, camPos, camChunkX, camChunkZ, vanillaDistChunks,
                    effectiveSafeRad, neighborRing, vanillaCoverage);
            cachedVanillaRadius = result.radius();
            cachedVanillaLocalReady = result.localReady();
            cachedVanillaChunkX = camChunkX;
            cachedVanillaChunkZ = camChunkZ;
            cachedVanillaCamX = camPos.x;
            cachedVanillaCamY = camPos.y;
            cachedVanillaCamZ = camPos.z;
            cachedVanillaDist = vanillaDistChunks;
            cachedVanillaSafeRad = effectiveSafeRad;
            cachedVanillaNeighborRing = neighborRing;
            cachedVanillaSampleNs = nowNs;
            float cutoffOut = computeVanillaCutoffBlocks(cachedVanillaRadius, effectiveSafeRad);
            cachedVanillaCutoffBlocks = cutoffOut;
            updateVanillaCoverageCounts(camChunkX, camChunkZ, vanillaDistChunks);
        }
        return computeVanillaCutoffBlocks(cachedVanillaRadius, effectiveSafeRad);
    }

    private static float computeVanillaCutoffBlocks(int completeRadius, double effectiveSafeRad) {
        if (completeRadius < 3) {
            return 0.0f;
        }
        double effectiveRadius = Math.min(completeRadius, Math.max(2.0, effectiveSafeRad - 0.5));
        return Math.max(0.0f, (float) (effectiveRadius - 2.0) * 16.0f);
    }

    public int getVanillaRadiusChunks() {
        return cachedVanillaRadius;
    }

    public int getVanillaCoveredCount() {
        return cachedVanillaCoveredCount;
    }

    public int getVanillaLoadedCount() {
        return cachedVanillaLoadedCount;
    }

    public float getVanillaCutoffBlocks() {
        return cachedVanillaCutoffBlocks;
    }

    public boolean isVanillaLocalReady() {
        return cachedVanillaLocalReady;
    }

    private void updateVanillaCoverageCounts(int camChunkX, int camChunkZ, int vanillaDistChunks) {
        int covered = 0;
        int loaded = 0;
        int maxR = Math.max(1, vanillaDistChunks);
        for (int dz = -maxR; dz <= maxR; dz++) {
            for (int dx = -maxR; dx <= maxR; dx++) {
                int cx = camChunkX + dx;
                int cz = camChunkZ + dz;
                if (vanillaCoverage.isChunkLoaded(cx, cz)) {
                    loaded++;
                }
                if (vanillaCoverage.isChunkCovered(cx, cz)) {
                    covered++;
                }
            }
        }
        cachedVanillaCoveredCount = covered;
        cachedVanillaLoadedCount = loaded;
    }

    private static CoverageSampleResult sampleVanillaCoverageAndRadius(
            Minecraft mc,
            ClientLevel level,
            Vec3 camPos,
            int camChunkX,
            int camChunkZ,
            int maxDistChunks,
            double safeRad,
            int neighborRing,
            dev.seedgenlod.lod.VanillaChunkCoverage outCoverage
    ) {
        var chunkSource = level.getChunkSource();
        int maxR = Math.max(1, maxDistChunks);
        outCoverage.resetCentered(camChunkX, camChunkZ, maxR);

        double safeDistBlocks = safeRad * 16.0;
        double safeDepthFarBlocks = (mc.gameRenderer != null && mc.gameRenderer.getDepthFar() > 32.0f)
                ? Math.max(24.0, mc.gameRenderer.getDepthFar() - 16.0)
                : 0.0;
        boolean useSodium = dev.seedgenlod.compat.sodium.SodiumCompat.INSTANCE.isAvailable();

        int ringMargin = Math.max(1, neighborRing);
        int padR = maxR + ringMargin;
        int gridSpan = padR * 2 + 1;
        boolean[] readyGrid = new boolean[gridSpan * gridSpan];
        boolean[] loadedGrid = new boolean[gridSpan * gridSpan];
        double safeRadSq = safeRad * safeRad;
        double maxRSq = (double) maxR * maxR;
        for (int dz = -padR; dz <= padR; dz++) {
            int row = (dz + padR) * gridSpan;
            for (int dx = -padR; dx <= padR; dx++) {
                int cx = camChunkX + dx;
                int cz = camChunkZ + dz;
                LevelChunk lc = chunkSource.getChunkNow(cx, cz);
                boolean loadedReady = isVanillaChunkReady(level, lc);
                if (loadedReady && (dx * dx + dz * dz) <= maxRSq) {
                    outCoverage.setChunkLoaded(cx, cz);
                }
                loadedGrid[row + (dx + padR)] = loadedReady;
                boolean ready = loadedReady && isVanillaChunkRenderedAndReady(
                        mc, level, lc, camPos, cx, cz, safeDistBlocks, safeDepthFarBlocks, useSodium);
                readyGrid[row + (dx + padR)] = ready;
            }
        }

        for (int dz = -maxR; dz <= maxR; dz++) {
            int rowIdx = dz + padR;
            int r0 = rowIdx * gridSpan;
            int rN = (rowIdx - 1) * gridSpan;
            int rS = (rowIdx + 1) * gridSpan;
            for (int dx = -maxR; dx <= maxR; dx++) {
                if (dx * dx + dz * dz > safeRadSq) {
                    continue;
                }
                int col = dx + padR;
                boolean covered = readyGrid[r0 + col]
                        && loadedGrid[r0 + col - 1]
                        && loadedGrid[r0 + col + 1]
                        && loadedGrid[rN + col]
                        && loadedGrid[rS + col];
                if (covered && ringMargin >= 2) {
                    int rN2 = (rowIdx - 2) * gridSpan;
                    int rS2 = (rowIdx + 2) * gridSpan;
                    covered = readyGrid[r0 + col - 1]
                            && readyGrid[r0 + col + 1]
                            && readyGrid[rN + col]
                            && readyGrid[rS + col]
                            && loadedGrid[rN + col - 1]
                            && loadedGrid[rN + col + 1]
                            && loadedGrid[rS + col - 1]
                            && loadedGrid[rS + col + 1]
                            && loadedGrid[r0 + col - 2]
                            && loadedGrid[r0 + col + 2]
                            && loadedGrid[rN2 + col]
                            && loadedGrid[rS2 + col];
                }
                if (covered) {
                    outCoverage.setChunkCovered(camChunkX + dx, camChunkZ + dz);
                }
            }
        }

        boolean localReady = readyGrid[padR * gridSpan + padR];
        int maxCircleR = Math.min(maxR, Mth.floor(safeRad));
        int completeRadius = 0;
        for (int r = 1; r <= maxCircleR; r++) {
            for (int d = -r; d <= r; d++) {
                if ((d * d + r * r) <= safeRadSq) {
                    if (!readyGrid[(d + padR) * gridSpan + (-r + padR)]
                            || !readyGrid[(d + padR) * gridSpan + (r + padR)]
                            || !readyGrid[(-r + padR) * gridSpan + (d + padR)]
                            || !readyGrid[(r + padR) * gridSpan + (d + padR)]) {
                        return new CoverageSampleResult(completeRadius, localReady);
                    }
                }
            }
            completeRadius = r;
        }
        return new CoverageSampleResult(completeRadius, localReady);
    }

    private static int sampleGroundYBelowCam(
            ClientLevel level,
            int blockX,
            int blockZ,
            @Nullable dev.seedgenlod.lod.GazeFocusTracker.HeightSampler fallbackSampler
    ) {
        int cx = blockX >> 4;
        int cz = blockZ >> 4;
        LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
        if (chunk != null && !(chunk instanceof EmptyLevelChunk)) {
            int surfY = chunk.getHeight(
                    net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE,
                    blockX & 15,
                    blockZ & 15) - 1;
            if (surfY >= level.getMinBuildHeight()) {
                return surfY;
            }
        }
        if (fallbackSampler != null) {
            int sea = level.getSeaLevel();
            int sampled = fallbackSampler.sampleHeight(blockX, blockZ);
            if (sampled != sea) {
                return sampled;
            }
        }
        return Integer.MIN_VALUE;
    }

    private static boolean isVanillaChunkRenderedAndReady(
            Minecraft mc,
            ClientLevel level,
            @Nullable LevelChunk chunk,
            Vec3 camPos,
            int chunkX,
            int chunkZ,
            double safeDistBlocks,
            double safeDepthFarBlocks,
            boolean useSodium
    ) {
        if (!isVanillaChunkReady(level, chunk)) {
            return false;
        }
        int minBuild = level.getMinBuildHeight();
        int maxBuild = level.getMaxBuildHeight() - 1;
        int hCenter = chunk.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, 8, 8) - 1;
        int h00 = chunk.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, 2, 2) - 1;
        int h10 = chunk.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, 13, 2) - 1;
        int h01 = chunk.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, 2, 13) - 1;
        int h11 = chunk.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, 13, 13) - 1;
        int minSurfY = Math.min(hCenter, Math.min(Math.min(h00, h10), Math.min(h01, h11)));
        int maxSurfY = Math.max(hCenter, Math.max(Math.max(h00, h10), Math.max(h01, h11)));
        int highestSecIdx = chunk.getHighestFilledSectionIndex();
        if (highestSecIdx < 0) {
            return LodViewMath.isChunkColumnInVanillaRenderRange(
                    camPos.x, camPos.y, camPos.z, chunkX, chunkZ,
                    Mth.clamp(minSurfY, minBuild, maxBuild), Mth.clamp(maxSurfY, minBuild, maxBuild),
                    safeDistBlocks, safeDistBlocks, safeDepthFarBlocks);
        }

        // Check Sodium/vanilla's horizontal cylinder first, then require visible surface sections
        // (and any camera-level section or ground below a floating-island air gap) within vertical
        // render range to be compiled. Do not require buried underground solid sections below botSec
        // to be built, because Sodium's occlusion culler leaves deep buried rock unbuilt on startup.
        double minX = chunkX * 16.0;
        double maxX = minX + 16.0;
        double minZ = chunkZ * 16.0;
        double maxZ = minZ + 16.0;
        double dx = camPos.x < minX ? (minX - camPos.x) : (camPos.x > maxX ? (camPos.x - maxX) : 0.0);
        double dz = camPos.z < minZ ? (minZ - camPos.z) : (camPos.z > maxZ ? (camPos.z - maxZ) : 0.0);
        if (dx * dx + dz * dz > safeDistBlocks * safeDistBlocks) {
            return false;
        }
        int minSec = level.getMinSection();
        int maxSec = minSec + highestSecIdx;
        var sections = chunk.getSections();
        if (maxSurfY < minBuild) {
            minSurfY = minBuild;
            maxSurfY = (maxSec << 4) + 15;
        }
        int botSec = Mth.clamp(Mth.clamp(minSurfY, minBuild, maxBuild) >> 4, minSec, maxSec);
        int topSec = Mth.clamp(Mth.clamp(maxSurfY, minBuild, maxBuild) >> 4, minSec, maxSec);
        int camSec = Mth.clamp(Mth.floor(camPos.y) >> 4, minSec, maxSec);

        int checkedInVertRange = 0;
        for (int sy = botSec; sy <= topSec; sy++) {
            int si = sy - minSec;
            if (si < 0 || si >= sections.length) {
                continue;
            }
            var sec = sections[si];
            if (sec == null || sec.hasOnlyAir()) {
                continue;
            }
            if (!isSectionInVanilla3dRange(camPos.y, sy, dx, dz, safeDistBlocks, safeDepthFarBlocks)) {
                continue;
            }
            checkedInVertRange++;
            if (!isClientSectionCompiled(mc, useSodium, chunkX, sy, chunkZ)) {
                return false;
            }
        }

        if (camSec < botSec) {
            int camSi = camSec - minSec;
            if (camSi >= 0 && camSi < sections.length && sections[camSi] != null && !sections[camSi].hasOnlyAir()
                    && isSectionInVanilla3dRange(camPos.y, camSec, dx, dz, safeDistBlocks, safeDepthFarBlocks)) {
                checkedInVertRange++;
                if (!isClientSectionCompiled(mc, useSodium, chunkX, camSec, chunkZ)) {
                    return false;
                }
            }
        }

        // If heightmap probes hit an upper overhang / floating island, verify the ground section
        // below any air gap is also within vertical range and compiled before hiding LODs.
        boolean sawAirGap = false;
        for (int si = botSec - minSec - 1; si >= 0 && si < sections.length; si--) {
            var sec = sections[si];
            boolean empty = (sec == null || sec.hasOnlyAir());
            if (!sawAirGap) {
                if (empty) {
                    sawAirGap = true;
                }
            } else if (!empty) {
                int lowerGroundSec = minSec + si;
                if (!isSectionInVanilla3dRange(camPos.y, lowerGroundSec, dx, dz, safeDistBlocks, safeDepthFarBlocks)
                        || !isClientSectionCompiled(mc, useSodium, chunkX, lowerGroundSec, chunkZ)) {
                    return false;
                }
                break;
            }
        }
        return checkedInVertRange > 0;
    }

    private static boolean isSectionInVanilla3dRange(
            double camY,
            int sy,
            double dx,
            double dz,
            double safeDistBlocks,
            double safeDepthFarBlocks
    ) {
        if (!isSectionWithinVerticalRange(camY, sy, safeDistBlocks)) {
            return false;
        }
        if (safeDepthFarBlocks > 0.0) {
            double secMinY = sy << 4;
            double secMaxY = secMinY + 15.0;
            double dy = camY < secMinY ? (secMinY - camY) : (camY > secMaxY ? (camY - secMaxY) : 0.0);
            if (dx * dx + dz * dz + dy * dy > safeDepthFarBlocks * safeDepthFarBlocks) {
                return false;
            }
        }
        return true;
    }

    private static boolean isClientSectionCompiled(
            Minecraft mc,
            boolean useSodium,
            int chunkX,
            int sy,
            int chunkZ
    ) {
        if (useSodium) {
            return dev.seedgenlod.compat.sodium.SodiumCompat.isSectionBuiltOrFallback(chunkX, sy, chunkZ);
        }
        if (mc.levelRenderer != null) {
            net.minecraft.core.BlockPos probe = new net.minecraft.core.BlockPos(
                    (chunkX << 4) + 8, (sy << 4) + 8, (chunkZ << 4) + 8);
            return mc.levelRenderer.isSectionCompiled(probe);
        }
        return true;
    }

    public static boolean computeCaveVerticalFallback(
            int vanillaDistChunks,
            double altAboveGround,
            boolean undergroundCam,
            double camY,
            int groundYBelowCam
    ) {
        if (vanillaDistChunks < 2) {
            return false;
        }
        float safeVanillaVertDist = Math.max(24.0f, (vanillaDistChunks - 1.75f) * 16.0f);
        return altAboveGround > safeVanillaVertDist
                || (undergroundCam && (groundYBelowCam - camY) > safeVanillaVertDist);
    }

    public static boolean isSectionWithinVerticalRange(double camY, int sectionY, double maxVertDistBlocks) {
        double secMinY = sectionY << 4;
        double secMaxY = secMinY + 15.0;
        double dy = camY < secMinY ? (secMinY - camY) : (camY > secMaxY ? (camY - secMaxY) : 0.0);
        return dy <= maxVertDistBlocks;
    }

    private static boolean isVanillaChunkReady(ClientLevel level, @Nullable LevelChunk chunk) {
        if (chunk == null || chunk instanceof EmptyLevelChunk) {
            return false;
        }
        int highestSecIdx = chunk.getHighestFilledSectionIndex();
        int surfaceSecY = highestSecIdx >= 0 ? (level.getMinSection() + highestSecIdx) : level.getMinSection();
        return isClientChunkLightReady(chunk.isLightCorrect(), level.getLightEngine(), chunk.getPos(), surfaceSecY);
    }

    /**
     * Checks whether a client-side chunk has lighting ready for vanilla rendering.
     * In Minecraft 1.21.1, {@link LevelChunk#isLightCorrect()} is only set on server chunks
     * and remains {@code false} on chunks synced over {@code ClientPacketListener}, where
     * readiness is tracked via {@link LevelLightEngine#lightOnInSection}.
     */
    public static boolean isClientChunkLightReady(
            boolean serverLightCorrect,
            @Nullable net.minecraft.world.level.lighting.LevelLightEngine lightEngine,
            net.minecraft.world.level.ChunkPos pos
    ) {
        return isClientChunkLightReady(serverLightCorrect, lightEngine, pos, 0);
    }

    public static boolean isClientChunkLightReady(
            boolean serverLightCorrect,
            @Nullable net.minecraft.world.level.lighting.LevelLightEngine lightEngine,
            net.minecraft.world.level.ChunkPos pos,
            int surfaceSectionY
    ) {
        if (serverLightCorrect || lightEngine == null) {
            return true;
        }
        return lightEngine.lightOnInSection(net.minecraft.core.SectionPos.of(pos, surfaceSectionY))
                || lightEngine.lightOnInSection(net.minecraft.core.SectionPos.of(pos, 0));
    }

    /**
     * Extracts orthographic shadow frustum planes for near-LOD shadow culling.
     *
     * <p>Keeps the 4 exact light-space side planes ({@code Left/Right/Bottom/Top} at
     * {@code ±halfPlaneLength}) and disables the un-scaled near/far Z planes: shaderpacks
     * using Iris's default {@code shadowNearPlane = -100.05} / {@code shadowFarPlane = +156.0}
     * (e.g. Complementary, Sildur's) compress {@code gl_Position.z} by {@code 0.2x} in
     * {@code shadow.vsh} so sunward occluders 100-500 blocks away cast shadows into vanilla
     * chunks; culling against the un-scaled near plane drops near-ring LODs past 100m.</p>
     */
    public static void extractShadowFrustumPlanes(Matrix4f m, Vector4f[] planes) {
        extractFrustumPlanes(m, planes);
        planes[4].set(0.0f, 0.0f, 0.0f, 1.0f);
        planes[5].set(0.0f, 0.0f, 0.0f, 1.0f);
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

