package dev.seedgenlod.render.vanilla;

import dev.seedgenlod.render.common.LodGpuArena;
import dev.seedgenlod.render.common.LodGpuProfiler;
import dev.seedgenlod.render.common.LodMeshWorker;
import dev.seedgenlod.render.common.LodShaderProgram;
import dev.seedgenlod.render.shadow.TerrainSunShadowClipmap;

import dev.seedgenlod.compat.iris.IrisLodRenderer;
import dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher;

import dev.seedgenlod.compat.dh.SeedgenDhCompatBridge;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.seedgenlod.Config;
import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.compat.iris.IrisCompat;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.inventory.InventoryMenu;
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
import org.lwjgl.opengl.GL40C;
import org.lwjgl.opengl.GL42C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.opengl.GL46C;
import org.lwjgl.system.MemoryUtil;

import java.nio.FloatBuffer;

/**
 * GPU-driven LOD renderer using Compute Shader frustum + Hi-Z occlusion culling and Multi-Draw Indirect.
 */
public final class LodRenderer {
    private static final int MAX_UPLOADS_PER_FRAME = 512;
    private static final long UPLOAD_CPU_BUDGET_NS = 4_000_000L; // 4.0 ms frame budget (min 32 meshes/frame)
    private static final float BASE_TAN_HALF_FOV_M11 = 1.428148f; // 1 / tan(35 deg) -> 70 deg reference FOV

    private final LodMeshWorker meshWorker;
    private LodGpuArena arena;
    private LodShaderProgram cullShader;
    private LodShaderProgram hiZShader;
    private LodShaderProgram renderShader;
    private LodShaderProgram modelRenderShader;
    private boolean initialized = false;
    private boolean supported = true;

    private final Matrix4f extProj = new Matrix4f();
    private final Matrix4f viewProj = new Matrix4f();
    private final Matrix4f prevViewProj = new Matrix4f();
    private final Matrix4f shadowViewProjScratch = new Matrix4f();
    private Vec3 prevCamPos = Vec3.ZERO;
    private float prevProjM11 = BASE_TAN_HALF_FOV_M11;
    private final Vector4f[] frustumPlanes = new Vector4f[6];
    private final Vector4f[] shadowFrustumPlanes = new Vector4f[6];
    private final FloatBuffer mat4Scratch = MemoryUtil.memAllocFloat(16);
    @Nullable
    private static volatile LodRenderer activeInstance;

    private int lastVisibleDraws = 0;

    private int hiZTex = 0;
    private int hiZWidth = 0;
    private int hiZHeight = 0;
    private int hiZMipCount = 0;
    private int hiZSrcW = 0;
    private int hiZSrcH = 0;
    private boolean hiZValid = false;

    private final LodGpuProfiler gpuProfiler = new LodGpuProfiler();

    private final float[] cachedFogColor = new float[] {0.72f, 0.84f, 1.0f, 1.0f};
    private int vanillaDepthFbo = 0;
    private int vanillaDepthTex = 0;
    private int vanillaDepthW = 0;
    private int vanillaDepthH = 0;
    private int vanillaDepthFormat = 0;
    private boolean vanillaDepthFboComplete = false;

    private final IrisLodRenderer irisLodRenderer = new IrisLodRenderer();
    private final TerrainSunShadowClipmap sunShadowClipmap = new TerrainSunShadowClipmap();
    private final dev.seedgenlod.lod.LodQuadTree quadTree = new dev.seedgenlod.lod.LodQuadTree();
    private final dev.seedgenlod.lod.GazeFocusTracker gazeFocusTracker = new dev.seedgenlod.lod.GazeFocusTracker();
    @Nullable
    private volatile dev.seedgenlod.lod.GazeFocusTracker.HeightSampler gazeHeightSampler;
    @Nullable
    private volatile java.util.function.BooleanSupplier terrain3dDensitySupplier;
    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet touchedColumns = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    private boolean irisGbufferRenderedThisFrame = false;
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
        irisLodRenderer.renderDhShadowPassFromArena(
                arena, shadowProj, shadowModelView, camPos, maxShadowDist, sunShadowClipmap);
    }

    public void onRenderLevelStage(RenderLevelStageEvent event) {
        RenderLevelStageEvent.Stage stage = event.getStage();
        boolean shaderActive = IrisCompat.isShaderPackInUse();
        if (shaderActive && IrisCompat.isRenderingShadowPass()) {
            return;
        }
        boolean universalIris = shaderActive && (SeedgenDhCompatBridge.isActive() || IrisCompat.isUniversalGbufferSupported());
        if (stage == RenderLevelStageEvent.Stage.AFTER_SKY) {
            irisGbufferRenderedThisFrame = false;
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
                    IrisSodiumShadowPatcher.clearFrameState();
                }
                return;
            }
            IrisSodiumShadowPatcher.clearFrameState();
        } else if (stage == RenderLevelStageEvent.Stage.AFTER_CUTOUT_BLOCKS) {
            if (!universalIris) {
                return;
            }
        } else if (stage == RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
            if (!universalIris || !irisGbufferRenderedThisFrame) {
                return;
            }
            irisLodRenderer.renderTranslucentWater(event.getProjectionMatrix(), event.getModelViewMatrix(), gpuProfiler);
            return;
        } else if (stage == RenderLevelStageEvent.Stage.AFTER_LEVEL) {
            if (!shaderActive) {
                return;
            }
            if (irisGbufferRenderedThisFrame && !irisLodRenderer.wasFrameRenderedViaDh() && !IrisSodiumShadowPatcher.isSodiumHookActive()) {
                irisLodRenderer.renderRealChunkSunShadowOverlay(
                        sunShadowClipmap, event.getProjectionMatrix(), gpuProfiler);
                return;
            }
        } else {
            return;
        }
        if (!supported || !Config.SEEDGEN_ENABLED.get()) {
            IrisLodRenderer.setUniversalGbufferActiveThisFrame(false);
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            IrisLodRenderer.setUniversalGbufferActiveThisFrame(false);
            return;
        }

        if (!shaderActive || !universalIris) {
            IrisLodRenderer.setUniversalGbufferActiveThisFrame(false);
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
            lastVisibleDraws = 0;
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
        float nearPlane = undergroundCam ? 1.0f : computeAdaptiveLodNearPlane(vanillaCutoffBlocks, maxLodDistBlocks);
        float farPlane = Math.max(4096.0f, maxLodDistBlocks * 1.6f);
        extendProjectionDepth(vanillaProj, nearPlane, farPlane, extProj);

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

        if (stage == RenderLevelStageEvent.Stage.AFTER_CUTOUT_BLOCKS) {
            long cpuIrisDrawStartNs = System.nanoTime();
            irisGbufferRenderedThisFrame = irisLodRenderer.prepareAndRenderOpaque(
                    arena, vanillaProj, event.getModelViewMatrix(), camPos, nearPlane, farPlane, maxLodDistBlocks,
                    undergroundCam, gpuProfiler, (depthTex, w, h) -> buildHiZPyramid(depthTex, w, h, viewProj, camPos),
                    sunShadowClipmap);
            IrisLodRenderer.setUniversalGbufferActiveThisFrame(
                    irisGbufferRenderedThisFrame && !irisLodRenderer.wasFrameRenderedViaDh());
            long nowNs = System.nanoTime();
            gpuProfiler.recordCpuPhaseNs(LodGpuProfiler.CpuPhase.DRAW, nowNs - cpuIrisDrawStartNs);
            gpuProfiler.recordCpuPhaseNs(LodGpuProfiler.CpuPhase.TOTAL, nowNs - cpuTotalStartNs);
            return;
        }

        long cpuDrawStartNs = System.nanoTime();

        // 2. Render LOD pass (Vanilla or Iris fallback) with clean RenderSystem state save/restore for HUD/spyglass
        int prevActiveTex = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
        int prevTex0 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE1);
        int prevTex1 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE2);
        int prevTex2 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE3);
        int prevTex3 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE4);
        int prevTex4 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        GL13C.glActiveTexture(prevActiveTex);

        boolean clipWithCopiedVanillaDepth = false;
        RenderTarget mainTarget = mc.getMainRenderTarget();
        int prevDrawFbo = GL11C.glGetInteger(GL30C.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadFbo = GL11C.glGetInteger(GL30C.GL_READ_FRAMEBUFFER_BINDING);
        if (shaderActive && mainTarget != null && mainTarget.getDepthTextureId() > 0) {
            clipWithCopiedVanillaDepth = copyMainDepthToScratch(mainTarget);
        }

        if (shaderActive && mainTarget != null) {
            mainTarget.bindWrite(false);
        }

        GL11C.glClear(GL11C.GL_DEPTH_BUFFER_BIT);
        RenderSystem.enableDepthTest();
        RenderSystem.depthFunc(GL11C.GL_LEQUAL);
        RenderSystem.depthMask(true);
        RenderSystem.enableCull();
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();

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

        float[] fogColor = shaderActive ? cachedFogColor : RenderSystem.getShaderFogColor();
        float fogStart = maxLodDistBlocks * 0.75f;
        float fogEnd = maxLodDistBlocks * 0.98f;
        GL20C.glUniform4f(renderShader.getUniformLocation("u_FogColor"), fogColor[0], fogColor[1], fogColor[2], fogColor[3]);
        GL20C.glUniform1f(renderShader.getUniformLocation("u_FogStart"), fogStart);
        GL20C.glUniform1f(renderShader.getUniformLocation("u_FogEnd"), fogEnd);
        float rawSky = Math.max(0.0f, mc.level.getSkyDarken(1.0f));
        float skyBrightness = 0.22f + 0.78f * (float) Math.pow(rawSky, 0.35);
        GL20C.glUniform1f(renderShader.getUniformLocation("u_SkyBrightness"), skyBrightness);
        GL20C.glUniform1f(renderShader.getUniformLocation("u_SeaLevel"), (float) mc.level.getSeaLevel());
        float transitionWidth = Config.SPEC.isLoaded() ? Config.VANILLA_BORDER_DITHER_BLOCKS.get() : 16.0f;
        GL20C.glUniform1f(renderShader.getUniformLocation("u_VanillaCutoff"), vanillaCutoffBlocks);
        GL20C.glUniform1f(renderShader.getUniformLocation("u_TransitionWidth"), transitionWidth);
        int zoomLoc = renderShader.getUniformLocation("u_ZoomScale");
        if (zoomLoc >= 0) {
            float zScale = Math.max(1.0f, Math.min(12.0f, vanillaProj.m11() / BASE_TAN_HALF_FOV_M11));
            GL20C.glUniform1f(zoomLoc, zScale);
        }
        boolean hasSunShadows = shaderActive
                && TerrainSunShadowClipmap.shouldRunSunShadows(shaderActive, !Config.SPEC.isLoaded() || Config.TERRAIN_SUN_SHADOWS.get())
                && sunShadowClipmap.isEnabledAndReady();
        GL20C.glUniform1i(renderShader.getUniformLocation("u_SunShadowEnabled"), hasSunShadows ? 1 : 0);
        if (hasSunShadows) {
            GL13C.glActiveTexture(GL13C.GL_TEXTURE3);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, sunShadowClipmap.getVisNearTex());
            GL20C.glUniform1i(renderShader.getUniformLocation("u_SunShadowNear"), 3);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE4);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, sunShadowClipmap.getVisFarTex());
            GL20C.glUniform1i(renderShader.getUniformLocation("u_SunShadowFar"), 4);
            GL20C.glUniform2f(renderShader.getUniformLocation("u_ShadowNearOrigin"),
                    sunShadowClipmap.getNearOriginX(), sunShadowClipmap.getNearOriginZ());
            GL20C.glUniform2f(renderShader.getUniformLocation("u_ShadowFarOrigin"),
                    sunShadowClipmap.getFarOriginX(), sunShadowClipmap.getFarOriginZ());
            GL20C.glUniform1f(renderShader.getUniformLocation("u_ShadowNearSpan"), TerrainSunShadowClipmap.NEAR_SPAN);
            GL20C.glUniform1f(renderShader.getUniformLocation("u_ShadowFarSpan"), TerrainSunShadowClipmap.FAR_SPAN);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
        }

        GL30C.glBindVertexArray(arena.getEmptyVao());
        GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, arena.getIndirectCmdSsbo());

        int renderPassLoc = renderShader.getUniformLocation("u_RenderPass");
        if (GL.getCapabilities().OpenGL46) {
            GL15C.glBindBuffer(GL46C.GL_PARAMETER_BUFFER, arena.getDrawCounterSsbo());
            // Pass 0: All opaque/partial terrain & lakebeds with depth writes enabled
            gpuProfiler.beginPass(LodGpuProfiler.Pass.OPAQUE);
            GL20C.glUniform1i(renderPassLoc, 0);
            GL11C.glDepthMask(true);
            GL46C.glMultiDrawArraysIndirectCount(GL11C.GL_TRIANGLES, 0L, 0L, sectionCount, 0);

            // Pass 0b: Exact BakedQuad models & Create curved track meshes (cutout alpha, depth write on)
            drawModelPass(true, sectionCount, camPos, clipWithCopiedVanillaDepth, fogColor, fogStart, fogEnd, skyBrightness, hasLightMap);
            gpuProfiler.endPass();

            // Pass 1: Translucent water surface over full lakebed & model depth buffer (polygon offset prevents far Z-fighting)
            gpuProfiler.beginPass(LodGpuProfiler.Pass.WATER);
            renderShader.bind();
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, arena.getIndirectCmdSsbo());
            GL15C.glBindBuffer(GL46C.GL_PARAMETER_BUFFER, arena.getDrawCounterSsbo());
            GL20C.glUniform1i(renderPassLoc, 1);
            GL11C.glDepthMask(false);
            GL11C.glEnable(GL11C.GL_POLYGON_OFFSET_FILL);
            GL11C.glPolygonOffset(-0.5f, -2.0f);
            GL46C.glMultiDrawArraysIndirectCount(GL11C.GL_TRIANGLES, 0L, 0L, sectionCount, 0);
            GL11C.glDisable(GL11C.GL_POLYGON_OFFSET_FILL);
            GL11C.glPolygonOffset(0.0f, 0.0f);
            GL11C.glDepthMask(true);
            gpuProfiler.endPass();
            GL15C.glBindBuffer(GL46C.GL_PARAMETER_BUFFER, 0);
        } else {
            int drawCount = arena.readDrawCounterFallback();
            lastVisibleDraws = drawCount;
            gpuProfiler.beginPass(LodGpuProfiler.Pass.OPAQUE);
            if (drawCount > 0) {
                GL20C.glUniform1i(renderPassLoc, 0);
                GL11C.glDepthMask(true);
                GL43C.glMultiDrawArraysIndirect(GL11C.GL_TRIANGLES, 0L, drawCount, 0);
            }

            drawModelPass(false, sectionCount, camPos, clipWithCopiedVanillaDepth, fogColor, fogStart, fogEnd, skyBrightness, hasLightMap);
            gpuProfiler.endPass();

            if (drawCount > 0) {
                gpuProfiler.beginPass(LodGpuProfiler.Pass.WATER);
                renderShader.bind();
                GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, arena.getIndirectCmdSsbo());
                GL20C.glUniform1i(renderPassLoc, 1);
                GL11C.glDepthMask(false);
                GL11C.glEnable(GL11C.GL_POLYGON_OFFSET_FILL);
                GL11C.glPolygonOffset(-0.5f, -2.0f);
                GL43C.glMultiDrawArraysIndirect(GL11C.GL_TRIANGLES, 0L, drawCount, 0);
                GL11C.glDisable(GL11C.GL_POLYGON_OFFSET_FILL);
                GL11C.glPolygonOffset(0.0f, 0.0f);
                GL11C.glDepthMask(true);
                gpuProfiler.endPass();
            }
        }

        GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, 0);
        GL30C.glBindVertexArray(0);
        LodShaderProgram.unbind();

        // Sync RenderSystem texture & state shadow cache cleanly before GUI/Spyglass overlay draws
        RenderSystem.activeTexture(GL13C.GL_TEXTURE0);
        RenderSystem.bindTexture(0);
        RenderSystem.bindTexture(prevTex0);
        RenderSystem.activeTexture(GL13C.GL_TEXTURE1);
        RenderSystem.bindTexture(0);
        RenderSystem.bindTexture(prevTex1);
        RenderSystem.activeTexture(GL13C.GL_TEXTURE2);
        RenderSystem.bindTexture(0);
        RenderSystem.bindTexture(prevTex2);
        RenderSystem.activeTexture(GL13C.GL_TEXTURE3);
        RenderSystem.bindTexture(0);
        RenderSystem.bindTexture(prevTex3);
        RenderSystem.activeTexture(GL13C.GL_TEXTURE4);
        RenderSystem.bindTexture(0);
        RenderSystem.bindTexture(prevTex4);
        RenderSystem.activeTexture(prevActiveTex);

        if (clipWithCopiedVanillaDepth && mainTarget != null) {
            restoreMainDepthFromScratch(mainTarget, prevDrawFbo, prevReadFbo);
        } else {
            if (mainTarget != null && mainTarget.getDepthTextureId() > 0) {
                // Build Hi-Z pyramid from opaque LOD depth even in non-shader mode to cull occluded forest/mountain quads
                buildHiZPyramid(mainTarget.getDepthTextureId(), mainTarget.width, mainTarget.height, viewProj, camPos);
            }
            // Clear depth so vanilla terrain renders on top with its native 0.05..far precision
            GL11C.glClear(GL11C.GL_DEPTH_BUFFER_BIT);
        }
        long nowEndNs = System.nanoTime();
        gpuProfiler.recordCpuPhaseNs(LodGpuProfiler.CpuPhase.DRAW, nowEndNs - cpuDrawStartNs);
        gpuProfiler.recordCpuPhaseNs(LodGpuProfiler.CpuPhase.TOTAL, nowEndNs - cpuTotalStartNs);
    }

    private boolean copyMainDepthToScratch(RenderTarget mainTarget) {
        int w = mainTarget.width;
        int h = mainTarget.height;
        int mainDepthTex = mainTarget.getDepthTextureId();
        if (w <= 0 || h <= 0 || mainDepthTex <= 0) {
            return false;
        }
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, mainDepthTex);
        int fmt = GL11C.glGetTexLevelParameteri(GL11C.GL_TEXTURE_2D, 0, GL30C.GL_TEXTURE_INTERNAL_FORMAT);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, 0);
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
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, 0);

            vanillaDepthFbo = GL30C.glGenFramebuffers();
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, vanillaDepthFbo);
            int attachment = (depthStencil24 || depthStencil32f)
                    ? GL30C.GL_DEPTH_STENCIL_ATTACHMENT
                    : GL30C.GL_DEPTH_ATTACHMENT;
            GL30C.glFramebufferTexture2D(GL30C.GL_FRAMEBUFFER, attachment, GL11C.GL_TEXTURE_2D, vanillaDepthTex, 0);
            vanillaDepthFboComplete = GL30C.glCheckFramebufferStatus(GL30C.GL_FRAMEBUFFER) == GL30C.GL_FRAMEBUFFER_COMPLETE;
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
            vanillaDepthW = w;
            vanillaDepthH = h;
            vanillaDepthFormat = fmt;
        }
        if (!vanillaDepthFboComplete) {
            return false;
        }
        GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, mainTarget.frameBufferId);
        GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, vanillaDepthFbo);
        GL30C.glBlitFramebuffer(0, 0, w, h, 0, 0, w, h, GL11C.GL_DEPTH_BUFFER_BIT, GL11C.GL_NEAREST);
        GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, 0);
        GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, 0);
        return true;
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
        vanillaDepthFboComplete = false;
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
                sunShadowClipmap.enqueueDirtyColumn(colKey);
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
        boolean runSunShadows = TerrainSunShadowClipmap.shouldRunSunShadows(
                shaderActive, !Config.SPEC.isLoaded() || Config.TERRAIN_SUN_SHADOWS.get());
        if (!runSunShadows) {
            IrisSodiumShadowPatcher.clearFrameState();
            return;
        }
        sunShadowClipmap.update(meshWorker.getPyramid(), camPos, level);
        int camSkyLight = level.getBrightness(
                net.minecraft.world.level.LightLayer.SKY,
                net.minecraft.core.BlockPos.containing(camPos));
        float caveSuppressFactor = (camSkyLight <= 1)
                ? 1.0f
                : ((camSkyLight >= 5) ? 0.0f : (5.0f - camSkyLight) / 4.0f);
        IrisSodiumShadowPatcher.updateFrameState(
                sunShadowClipmap.isEnabledAndReady(),
                sunShadowClipmap.getVisNearTex(),
                sunShadowClipmap.getVisFarTex(),
                camPos.x,
                camPos.y,
                camPos.z,
                sunShadowClipmap.getNearOriginX(),
                sunShadowClipmap.getNearOriginZ(),
                sunShadowClipmap.getFarOriginX(),
                sunShadowClipmap.getFarOriginZ(),
                TerrainSunShadowClipmap.NEAR_SPAN,
                TerrainSunShadowClipmap.FAR_SPAN,
                caveSuppressFactor
        );
    }

    public void clearWorld() {
        meshWorker.clearQueue();
        quadTree.clear();
        gazeFocusTracker.clear();
        touchedColumns.clear();
        sunShadowClipmap.clearWorld();
        if (arena != null) {
            arena.clearAll();
        }
        lastVisibleDraws = 0;
        irisGbufferRenderedThisFrame = false;
        sunShadowsUpdatedThisFrame = false;
        hiZValid = false;
        gpuProfiler.resetStats();
        IrisLodRenderer.setUniversalGbufferActiveThisFrame(false);
        IrisSodiumShadowPatcher.clearFrameState();
    }

    public LodGpuProfiler getGpuProfiler() {
        return gpuProfiler;
    }

    public static float computeAdaptiveLodNearPlane(float vanillaCutoffBlocks, float maxLodDistBlocks) {
        if (vanillaCutoffBlocks < 48.0f) {
            return 1.0f;
        }
        float cap = maxLodDistBlocks >= 8192.0f ? 12.0f : 8.0f;
        return Math.max(1.0f, Math.min(cap, (vanillaCutoffBlocks - 16.0f) * 0.30f));
    }

    public static float computeFovRingScale(float projM11) {
        if (!Float.isFinite(projM11) || projM11 <= 0.1f) {
            return 1.0f;
        }
        float ratio = projM11 / BASE_TAN_HALF_FOV_M11;
        return Math.max(0.85f, Math.min(2.50f, ratio));
    }

    public static int[] computeRingHalfExtents(int vanillaDistChunks) {
        return computeRingHalfExtents(vanillaDistChunks, 1.0f);
    }

    public static int[] computeRingHalfExtents(int vanillaDistChunks, float fovScale) {
        // Keep each ring ~4-6 sections deep in its own scale (1x..64x), scaled conservatively by camera zoom/FOV.
        int[] baseExtents = {160, 384, 768, 1280, 2560, 5120, 10240};
        float clampedScale = Math.max(0.85f, Math.min(2.50f, fovScale));
        int ring0 = Math.max(160, Math.min(288, (((vanillaDistChunks + 3) * 16 + 31) & ~31)));
        int[] result = new int[7];
        result[0] = ring0;
        for (int k = 1; k < 7; k++) {
            int step = 16 << (k + 1);
            int scaled = Math.round(baseExtents[k] * clampedScale);
            int snapped = ((scaled + step / 2) / step) * step;
            int minMonotonic = ((result[k - 1] + step) / step) * step;
            result[k] = Math.max(minMonotonic, snapped);
        }
        return result;
    }

    /**
     * Pure CPU mirror of the conservative Hi-Z 8-corner AABB occlusion check used for unit verification.
     */
    public static boolean isBoxOccludedByHiZSample(
            float minX, float minY, float minZ,
            float maxX, float maxY, float maxZ,
            Matrix4f prevVp,
            Vec3 prevCam,
            float hiZMaxDepth
    ) {
        float px0 = (float) (minX - prevCam.x) - 0.5f;
        float py0 = (float) (minY - prevCam.y) - 0.5f;
        float pz0 = (float) (minZ - prevCam.z) - 0.5f;
        float px1 = (float) (maxX - prevCam.x) + 0.5f;
        float py1 = (float) (maxY - prevCam.y) + 0.5f;
        float pz1 = (float) (maxZ - prevCam.z) + 0.5f;

        float minNdcX = Float.POSITIVE_INFINITY, maxNdcX = Float.NEGATIVE_INFINITY;
        float minNdcY = Float.POSITIVE_INFINITY, maxNdcY = Float.NEGATIVE_INFINITY;
        float minNdcZ = Float.POSITIVE_INFINITY;
        Vector4f v = new Vector4f();
        for (int c = 0; c < 8; c++) {
            v.set((c & 1) != 0 ? px1 : px0, (c & 2) != 0 ? py1 : py0, (c & 4) != 0 ? pz1 : pz0, 1.0f);
            prevVp.transform(v);
            if (v.w <= 0.001f) {
                return false;
            }
            float invW = 1.0f / v.w;
            float nx = v.x * invW;
            float ny = v.y * invW;
            float nz = v.z * invW;
            if (nx < minNdcX) minNdcX = nx;
            if (nx > maxNdcX) maxNdcX = nx;
            if (ny < minNdcY) minNdcY = ny;
            if (ny > maxNdcY) maxNdcY = ny;
            if (nz < minNdcZ) minNdcZ = nz;
        }
        if (minNdcX < -0.99f || maxNdcX > 0.99f || minNdcY < -0.99f || maxNdcY > 0.99f || minNdcZ <= -1.0f) {
            return false;
        }
        float boxMinZ = minNdcZ * 0.5f + 0.5f;
        return boxMinZ > hiZMaxDepth + 0.0004f;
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
                && (irisLodRenderer == null || !irisLodRenderer.wasFrameRenderedViaDh());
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
        return lastVisibleDraws;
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
            renderShader = LodShaderProgram.createGraphics(
                    "/assets/seedgenlod/shaders/vanilla/lod.vert",
                    "/assets/seedgenlod/shaders/vanilla/lod.frag"
            );
            modelRenderShader = LodShaderProgram.createGraphics(
                    "/assets/seedgenlod/shaders/vanilla/lod_model.vert",
                    "/assets/seedgenlod/shaders/vanilla/lod_model.frag"
            );
            SeedgenLodMod.LOGGER.info("Seedgen LOD GPU renderer initialized (OpenGL 4.6 indirect count: {})",
                    GL.getCapabilities().OpenGL46);
        } catch (Exception e) {
            supported = false;
            SeedgenLodMod.LOGGER.error("Failed to initialize Seedgen LOD GPU renderer", e);
        }
    }

    private void drawModelPass(
            boolean gl46,
            int sectionCount,
            Vec3 camPos,
            boolean clipWithCopiedVanillaDepth,
            float[] fogColor,
            float fogStart,
            float fogEnd,
            float skyBrightness,
            boolean hasLightMap
    ) {
        if (modelRenderShader == null) {
            return;
        }
        int modelDraws = gl46 ? -1 : arena.readModelDrawCounterFallback();
        if (!gl46 && modelDraws <= 0) {
            return;
        }
        modelRenderShader.bind();
        GL20C.glUniform1i(modelRenderShader.getUniformLocation("u_BlockAtlas"), 0);
        GL20C.glUniform1i(modelRenderShader.getUniformLocation("u_VanillaDepth"), 1);
        GL20C.glUniform1i(modelRenderShader.getUniformLocation("u_ClipVanillaDepth"), clipWithCopiedVanillaDepth ? 1 : 0);
        GL20C.glUniform1i(modelRenderShader.getUniformLocation("u_LightMap"), 2);
        GL20C.glUniform1i(modelRenderShader.getUniformLocation("u_HasLightMap"), hasLightMap ? 1 : 0);
        uploadMat4(modelRenderShader.getUniformLocation("u_ViewProj"), viewProj);
        GL20C.glUniform3f(modelRenderShader.getUniformLocation("u_CameraPos"), (float) camPos.x, (float) camPos.y, (float) camPos.z);
        GL20C.glUniform4f(modelRenderShader.getUniformLocation("u_FogColor"), fogColor[0], fogColor[1], fogColor[2], fogColor[3]);
        GL20C.glUniform1f(modelRenderShader.getUniformLocation("u_FogStart"), fogStart);
        GL20C.glUniform1f(modelRenderShader.getUniformLocation("u_FogEnd"), fogEnd);
        GL20C.glUniform1f(modelRenderShader.getUniformLocation("u_SkyBrightness"), skyBrightness);

        GL11C.glDepthMask(true);
        GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, arena.getModelIndirectCmdSsbo());
        if (gl46) {
            GL15C.glBindBuffer(GL46C.GL_PARAMETER_BUFFER, arena.getModelDrawCounterSsbo());
            GL46C.glMultiDrawArraysIndirectCount(GL11C.GL_TRIANGLES, 0L, 0L, sectionCount, 0);
        } else {
            GL43C.glMultiDrawArraysIndirect(GL11C.GL_TRIANGLES, 0L, modelDraws, 0);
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

    /**
     * Remaps depth planes of a Vanilla perspective*bob/shake projection matrix to [nearExt, farExt]
     * without disturbing XY screen projection (view bobbing, hurt tilt, nausea, zoom, or sprint FOV).
     */
    public static void extendProjectionDepth(Matrix4f vanillaProj, float nearExt, float farExt, Matrix4f out) {
        float r3x = vanillaProj.m03();
        float r3y = vanillaProj.m13();
        float r3z = vanillaProj.m23();
        float r3Dot = r3x * r3x + r3y * r3y + r3z * r3z;
        if (r3Dot > 1e-6f) {
            float r2DotR3 = vanillaProj.m02() * r3x + vanillaProj.m12() * r3y + vanillaProj.m22() * r3z;
            float aVan = -r2DotR3 / r3Dot;
            float bVan = vanillaProj.m32() + aVan * vanillaProj.m33();
            if (Math.abs(bVan) > 1e-6f) {
                float aExt = -(farExt + nearExt) / (farExt - nearExt);
                float bExt = -(2.0f * farExt * nearExt) / (farExt - nearExt);
                float scale = bExt / bVan;
                out.set(vanillaProj);
                out.m02(-aExt * r3x + scale * (vanillaProj.m02() + aVan * r3x));
                out.m12(-aExt * r3y + scale * (vanillaProj.m12() + aVan * r3y));
                out.m22(-aExt * r3z + scale * (vanillaProj.m22() + aVan * r3z));
                out.m32(-aExt * vanillaProj.m33() + scale * (vanillaProj.m32() + aVan * vanillaProj.m33()));
                return;
            }
        }
        float m00 = vanillaProj.m00();
        float m11 = vanillaProj.m11();
        float aspect = m11 / Math.max(1e-6f, m00);
        float fovY = (float) (2.0 * Math.atan(1.0 / Math.max(1e-6f, m11)));
        out.setPerspective(fovY, aspect, nearExt, farExt);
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

