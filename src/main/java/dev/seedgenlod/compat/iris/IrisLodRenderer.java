package dev.seedgenlod.compat.iris;

import dev.seedgenlod.render.common.ProjectionMath;

import dev.seedgenlod.render.common.LodGpuArena;
import dev.seedgenlod.render.common.LodGpuProfiler;
import dev.seedgenlod.render.common.LodShaderProgram;
import dev.seedgenlod.render.shadow.TerrainSunShadowClipmap;

import dev.seedgenlod.compat.dh.SeedgenDhCompatBridge;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexSorting;
import dev.seedgenlod.Config;
import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.compat.iris.IrisCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL14C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL31C;
import org.lwjgl.opengl.GL32C;
import org.lwjgl.opengl.GL40C;
import org.lwjgl.opengl.GL42C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;

/**
 * Universal Iris G-buffer LOD renderer.
 * Expands compacted LOD/model quads on GPU into {@code IrisVertexFormats.TERRAIN}, draws through Iris's active
 * {@code TERRAIN_CUTOUT} / {@code TERRAIN_TRANSLUCENT} shaders into an isolated high-precision depth buffer,
 * and re-projects LOD depth into Iris {@code depthtex0} for composite/post-processing compatibility.
 */
public final class IrisLodRenderer {
    public static final int INITIAL_OPAQUE_QUADS = 2_097_152;
    public static final int MAX_OPAQUE_QUADS_LIMIT = 8_388_608;
    public static final int INITIAL_WATER_QUADS = 524_288;
    public static final int MAX_WATER_QUADS_LIMIT = 2_097_152;
    private static final int TERRAIN_STRIDE_BYTES = IrisCompat.EXPECTED_TERRAIN_VERTEX_STRIDE; // 52 bytes
    private static final int DRAW_BUFFER_BYTES = 64; // 4 uint counters/pad + 2 DrawElementsIndirectCommand (20B each)
    private static final long OPAQUE_CMD_OFFSET = 16L;
    private static final long WATER_CMD_OFFSET = 36L;

    private boolean initialized = false;
    private boolean supported = true;

    private LodShaderProgram expandTerrainShader;
    private LodShaderProgram expandModelShader;
    private LodShaderProgram expandDhTerrainShader;
    private LodShaderProgram expandDhModelShader;
    private LodShaderProgram depthMaskShader;
    private LodShaderProgram depthTransferShader;
    private LodShaderProgram realSunShadowShader;

    private int opaqueQuadCapacity = INITIAL_OPAQUE_QUADS;
    private int waterQuadCapacity = INITIAL_WATER_QUADS;
    private int eboQuadCapacity = INITIAL_OPAQUE_QUADS;

    private int opaqueVbo = 0;
    private int waterVbo = 0;
    private int sharedEbo = 0;
    private int irisDrawSsbo = 0;
    private int terrainVaoOpaque = 0;
    private int terrainVaoWater = 0;
    private int dhVaoOpaque = 0;
    private int dhVaoWater = 0;
    private int emptyFsVao = 0;
    private final int[] counterReadbackBuffers = new int[2];
    private final long[] counterReadbackFences = new long[2];
    private int readbackWriteSlot = 0;
    private ByteBuffer readbackScratch;

    private int lodDepthFbo = 0;
    private int lodDepthTex = 0;
    private int lodSolidDepthTex = 0;
    private int postLodOpaqueDepthTex = 0;
    private int vanillaRealDepthTex = 0;
    private int sceneColorCopyTex = 0;
    private int sceneColorW = 0;
    private int sceneColorH = 0;
    private int sceneColorFormat = 0;
    private int transferFbo = 0;
    private int attachedTransferDepthTex = 0;
    private int depthWidth = 0;
    private int depthHeight = 0;
    private int irisDepthFormat = 0;
    private int lastIrisDepthTexId = 0;
    private int lastIrisNoHandDepthTexId = 0;

    private ByteBuffer zeroDrawBuffer;

    private final Matrix4f frameExtProj = new Matrix4f();
    private final Matrix4f frameVanillaViewProj = new Matrix4f();
    private final Matrix4f invVanillaViewProjScratch = new Matrix4f();
    private final Matrix4f projInvScratch = new Matrix4f();
    private final FloatBuffer projUniformScratch = MemoryUtil.memAllocFloat(16);
    private Vec3 frameCamPos = Vec3.ZERO;
    private static final float SKY_SAFE_MAX_DEPTH_MARGIN = 3.0e-6f;
    private static final float MAX_SHADER_DEPTH_FAR = 12288.0f;

    private float frameLodNear = 1.0f;
    private float frameLodFar = 4096.0f;
    private float frameLodHorizon = 4096.0f;
    private float frameEffectiveFar = 4096.0f;
    private boolean frameRenderedViaDh = false;
    private int dhOriginX = 0;
    private int dhOriginY = -512;
    private int dhOriginZ = 0;
    private int dhWidth = 0;
    private int dhHeight = 0;
    private static volatile boolean universalGbufferActiveThisFrame = false;

    public boolean wasFrameRenderedViaDh() {
        return frameRenderedViaDh;
    }

    public void renderDhShadowPassFromArena(
            LodGpuArena arena,
            org.joml.Matrix4fc shadowProj,
            org.joml.Matrix4fc shadowModelView,
            Vec3 camPos,
            float lodHorizon,
            @javax.annotation.Nullable TerrainSunShadowClipmap sunShadowClipmap
    ) {
        if (!ensureReady() || expandDhTerrainShader == null || expandDhModelShader == null
                || dhVaoOpaque == 0 || !SeedgenDhCompatBridge.hasShadowProgram()) {
            return;
        }
        int halfSpan = Math.max(4096, ((int) Math.ceil(lodHorizon / 1024.0) + 2) * 1024);
        int shOriginX = net.minecraft.util.Mth.floor(camPos.x) - halfSpan;
        int shOriginY = -512;
        int shOriginZ = net.minecraft.util.Mth.floor(camPos.z) - halfSpan;
        int prevOriginX = dhOriginX;
        int prevOriginY = dhOriginY;
        int prevOriginZ = dhOriginZ;
        Vec3 prevCam = frameCamPos;

        int prevDrawFbo = GL11C.glGetInteger(GL30C.GL_DRAW_FRAMEBUFFER_BINDING);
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
            expandDhQuads(arena, sunShadowClipmap);
            SeedgenDhCompatBridge.renderShadowPassDirect(
                    shadowProj, shadowModelView, camPos,
                    shOriginX, shOriginY, shOriginZ,
                    dhVaoOpaque, irisDrawSsbo, OPAQUE_CMD_OFFSET
            );
        } finally {
            dhOriginX = prevOriginX;
            dhOriginY = prevOriginY;
            dhOriginZ = prevOriginZ;
            frameCamPos = prevCam;
            GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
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

    public static void setUniversalGbufferActiveThisFrame(boolean active) {
        universalGbufferActiveThisFrame = active;
    }

    public static boolean isUniversalGbufferActiveThisFrame() {
        return universalGbufferActiveThisFrame;
    }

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
        return computeExtendedShaderDepthFar(vanillaDepthFar, lodDistBlocks, shouldExtendShaderProjection());
    }

    public static float computeExtendedShaderDepthFar(float vanillaDepthFar, int lodDistBlocks, boolean enabled) {
        if (!enabled || lodDistBlocks <= 0) {
            return vanillaDepthFar;
        }
        return Math.max(vanillaDepthFar, Math.min(lodDistBlocks * 2.0f, MAX_SHADER_DEPTH_FAR));
    }

    public static float computeCompressedMaxDist(float vanNear, float vanFar) {
        float vanSpan = Math.max(vanFar - vanNear, 1.0f);
        float safeSkyMaxDist = (vanFar * vanNear) / (vanNear + vanSpan * SKY_SAFE_MAX_DEPTH_MARGIN);
        return Math.min(vanFar * 0.97f, safeSkyMaxDist * 0.95f);
    }

    public static float computeCompressedStartDist(float vanFar, float cMax) {
        return Math.min(cMax * 0.85f, Math.max(vanFar * 0.25f, cMax * 0.75f));
    }

    /**
     * Computes the effective Iris `far` uniform in blocks matching our depthtex0 horizon so
     * border fog and cloud culling align consistently across deferred, composite, and G-buffer passes.
     */
    public static int computeEffectiveIrisFarBlocks(int vanillaBlocks) {
        if (SeedgenDhCompatBridge.isActive()) {
            return vanillaBlocks;
        }
        boolean enabled = (universalGbufferActiveThisFrame || IrisCompat.isShaderPackInUse())
                && IrisCompat.isUniversalGbufferSupported()
                && Config.SPEC.isLoaded()
                && Config.SEEDGEN_ENABLED.get()
                && Config.PUSH_VANILLA_FOG.get();
        int lodDistBlocks = Config.SPEC.isLoaded() ? Config.LOD_DISTANCE_CHUNKS.get() * 16 : vanillaBlocks;
        return computeEffectiveIrisFarBlocks(vanillaBlocks, lodDistBlocks, enabled);
    }

    public static int computeEffectiveIrisFarBlocks(int vanillaBlocks, int lodDistBlocks, boolean enabled) {
        if (!enabled || lodDistBlocks <= vanillaBlocks) {
            return vanillaBlocks;
        }
        float vanFar = computeExtendedShaderDepthFar(vanillaBlocks * 4.0f, lodDistBlocks, true);
        float cMax = computeCompressedMaxDist(0.05f, vanFar);
        return Math.max(vanillaBlocks, Math.min(lodDistBlocks, Math.round(cMax * 0.98f)));
    }

    public static int computeNextBufferCapacity(int currentCap, long neededQuads, int maxLimit) {
        if (neededQuads <= currentCap || currentCap >= maxLimit) {
            return currentCap;
        }
        int cap = Math.max(1, currentCap);
        while (cap < neededQuads && cap < maxLimit) {
            int next = cap << 1;
            if (next <= cap || next > maxLimit) {
                return maxLimit;
            }
            cap = next;
        }
        return Math.min(cap, maxLimit);
    }

    /**
     * Re-projects high-precision LOD depth [lodNear..lodFar] to Vanilla [vanNear..vanFar] depth,
     * preserving 1:1 perspective near the vanilla border and compressing monotonically below 1.0 sky.
     */
    public static float reprojectLodDepthToVanilla(
            float lodDepth, float lodNear, float lodFar, float vanNear, float vanFar
    ) {
        return reprojectLodDepthToVanilla(lodDepth, lodNear, lodFar, vanNear, vanFar, lodFar);
    }

    /**
     * Re-projects high-precision LOD depth [lodNear..lodFar] to Vanilla [vanNear..vanFar] depth,
     * preserving 1:1 perspective across vanilla render distance and compressing monotonically to 0.965 * vanFar at lodHorizon.
     */
    public static float reprojectLodDepthToVanilla(
            float lodDepth, float lodNear, float lodFar, float vanNear, float vanFar, float lodHorizon
    ) {
        if (lodDepth <= 0.000001f || lodDepth >= 0.999999f) {
            return lodDepth;
        }
        float denom = Math.max(1e-6f, lodFar - lodDepth * (lodFar - lodNear));
        float linDist = (lodNear * lodFar) / denom;

        float cMax = computeCompressedMaxDist(vanNear, vanFar);
        float cStart = computeCompressedStartDist(vanFar, cMax);
        float mappedDist = linDist;
        if (lodHorizon > cStart && linDist > cStart && cMax > cStart + 1.0f) {
            float t = linDist - cStart;
            float tMax = Math.max(1.0f, lodHorizon - cStart);
            float k = 0.35f * tMax;
            float norm = (t / (t + k)) / (tMax / (tMax + k));
            mappedDist = cStart + (cMax - cStart) * Math.min(1.0f, norm);
        }
        mappedDist = Math.max(vanNear * 1.01f, Math.min(cMax, mappedDist));

        float vanDepth = 1.0f - (vanNear * (vanFar - mappedDist)) / (mappedDist * (vanFar - vanNear));
        return Math.max(0.0f, Math.min(0.999998f, vanDepth));
    }

    public interface DepthConsumer {
        void accept(int depthTex, int width, int height);
    }

    public boolean prepareAndRenderOpaque(
            LodGpuArena arena,
            Matrix4f vanillaProj,
            Matrix4f modelView,
            Vec3 camPos,
            float lodNear,
            float lodFar,
            float lodHorizon,
            LodGpuProfiler profiler,
            DepthConsumer hiZConsumer,
            @javax.annotation.Nullable TerrainSunShadowClipmap sunShadowClipmap
    ) {
        return prepareAndRenderOpaque(
                arena, vanillaProj, modelView, camPos, lodNear, lodFar, lodHorizon,
                false, profiler, hiZConsumer, sunShadowClipmap);
    }

    public boolean prepareAndRenderOpaque(
            LodGpuArena arena,
            Matrix4f vanillaProj,
            Matrix4f modelView,
            Vec3 camPos,
            float lodNear,
            float lodFar,
            float lodHorizon,
            boolean undergroundCam,
            LodGpuProfiler profiler,
            DepthConsumer hiZConsumer,
            @javax.annotation.Nullable TerrainSunShadowClipmap sunShadowClipmap
    ) {
        frameRenderedViaDh = false;
        if (!ensureReady()) {
            return false;
        }
        int irisDepthTex = IrisCompat.getIrisDepthTextureId();

        if (SeedgenDhCompatBridge.isActive() && expandDhTerrainShader != null && expandDhModelShader != null) {
            Minecraft mc = Minecraft.getInstance();
            int w = 0;
            int h = 0;
            if (irisDepthTex > 0) {
                int[] dims = queryTextureInfo(irisDepthTex);
                w = dims[0];
                h = dims[1];
            } else if (mc.getMainRenderTarget() != null) {
                w = mc.getMainRenderTarget().width;
                h = mc.getMainRenderTarget().height;
            }
            if (w <= 0 || h <= 0) {
                return false;
            }
            float vanillaFar = mc.gameRenderer != null ? mc.gameRenderer.getDepthFar() : 384.0f;
            SeedgenDhCompatBridge.updateFrameMatrices(vanillaProj, vanillaFar, lodHorizon, undergroundCam);
            int halfSpan = Math.max(4096, ((int) Math.ceil(lodHorizon / 1024.0) + 2) * 1024);
            dhOriginX = net.minecraft.util.Mth.floor(camPos.x) - halfSpan;
            dhOriginY = -512;
            dhOriginZ = net.minecraft.util.Mth.floor(camPos.z) - halfSpan;
            frameCamPos = camPos;
            dhWidth = w;
            dhHeight = h;

            GlStateSnapshot saved = GlStateSnapshot.capture();
            try {
                if (profiler != null) profiler.beginPass(LodGpuProfiler.Pass.EXPAND);
                expandDhQuads(arena, sunShadowClipmap);
                if (profiler != null) profiler.endPass();

                if (profiler != null) profiler.beginPass(LodGpuProfiler.Pass.OPAQUE);
                boolean rendered = SeedgenDhCompatBridge.renderOpaquePass(
                        modelView, camPos, dhOriginX, dhOriginY, dhOriginZ,
                        dhVaoOpaque, irisDrawSsbo, OPAQUE_CMD_OFFSET, w, h, irisDepthTex
                );
                if (profiler != null) profiler.endPass();
                frameRenderedViaDh = rendered;
                // Do NOT feed vanilla-projected irisDepthTex (0.05..vanillaFar) into Hi-Z when
                // rendering via DH: cull.comp tests bounds projected with dhProjection (near..far).
                return rendered;
            } finally {
                saved.restore(vanillaProj);
            }
        }

        ShaderInstance cutoutShader = IrisCompat.getTerrainCutoutShader();
        VertexFormat terrainFormat = IrisCompat.getTerrainVertexFormat();
        if (cutoutShader == null || terrainFormat == null || irisDepthTex <= 0) {
            return false;
        }

        int[] dims = queryTextureInfo(irisDepthTex);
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
        frameEffectiveFar = computeEffectiveIrisFarBlocks(vanillaBlocks, Math.round(lodHorizon), extendFog);

        GlStateSnapshot saved = GlStateSnapshot.capture();
        try {
            GL43C.glCopyImageSubData(
                    irisDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                    vanillaRealDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                    dims[0], dims[1], 1
            );
            if (profiler != null) profiler.beginPass(LodGpuProfiler.Pass.EXPAND);
            expandQuads(arena, camPos, terrainFormat, sunShadowClipmap);
            if (profiler != null) profiler.endPass();

            if (profiler != null) profiler.beginPass(LodGpuProfiler.Pass.DEPTH);
            runDepthMaskPass(0, irisDepthTex, 0, 0);
            if (profiler != null) profiler.endPass();

            if (profiler != null) profiler.beginPass(LodGpuProfiler.Pass.OPAQUE);
            boolean rendered = drawThroughIrisShader(
                    cutoutShader, terrainFormat, terrainVaoOpaque, OPAQUE_CMD_OFFSET,
                    vanillaProj, modelView, dims[0], dims[1], false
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
                int[] ntDims = queryTextureInfo(noTranslucentsDepthTex);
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

    public void renderTranslucentWater(Matrix4f vanillaProj, Matrix4f modelView, LodGpuProfiler profiler) {
        if (!supported || !initialized) {
            return;
        }
        if (frameRenderedViaDh && SeedgenDhCompatBridge.isActive()) {
            if (dhWidth <= 0 || dhHeight <= 0 || dhVaoWater == 0) {
                return;
            }
            GlStateSnapshot saved = GlStateSnapshot.capture();
            try {
                if (profiler != null) profiler.beginPass(LodGpuProfiler.Pass.WATER);
                int irisDepthTex = IrisCompat.getIrisDepthTextureId();
                SeedgenDhCompatBridge.renderWaterPass(
                        modelView, frameCamPos, dhOriginX, dhOriginY, dhOriginZ,
                        dhVaoWater, irisDrawSsbo, WATER_CMD_OFFSET, dhWidth, dhHeight, irisDepthTex
                );
                if (profiler != null) profiler.endPass();
            } finally {
                saved.restore(vanillaProj);
            }
            return;
        }
        if (depthWidth <= 0 || depthHeight <= 0 || postLodOpaqueDepthTex == 0) {
            return;
        }
        ShaderInstance waterShader = IrisCompat.getTerrainTranslucentShader();
        VertexFormat terrainFormat = IrisCompat.getTerrainVertexFormat();
        int irisDepthTex = IrisCompat.getIrisDepthTextureId();
        if (waterShader == null || terrainFormat == null || irisDepthTex <= 0) {
            return;
        }

        int[] dims = queryTextureInfo(irisDepthTex);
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
                    waterShader, terrainFormat, terrainVaoWater, WATER_CMD_OFFSET,
                    vanillaProj, modelView, dims[0], dims[1], true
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

    /**
     * Projects long-range heightfield mountain shadows onto loaded real vanilla/Sodium chunks in AFTER_LEVEL
     * (after Iris composite/final) so shadows cross the LOD-to-vanilla chunk seam seamlessly.
     */
    public void renderRealChunkSunShadowOverlay(
            @javax.annotation.Nullable TerrainSunShadowClipmap sunShadowClipmap,
            Matrix4f vanillaProj,
            LodGpuProfiler profiler
    ) {
        if (!supported || !initialized || realSunShadowShader == null || sunShadowClipmap == null
                || !sunShadowClipmap.isEnabledAndReady() || vanillaRealDepthTex == 0
                || depthWidth <= 0 || depthHeight <= 0) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        RenderTarget mainTarget = mc.getMainRenderTarget();
        if (mainTarget == null || mainTarget.getColorTextureId() <= 0
                || mainTarget.width <= 0 || mainTarget.height <= 0) {
            return;
        }
        int sceneColorTex = mainTarget.getColorTextureId();
        int[] colorInfo = queryTextureInfo(sceneColorTex);
        if (colorInfo[0] <= 0 || colorInfo[1] <= 0 || colorInfo[2] <= 0
                || !ensureSceneColorCopyTarget(colorInfo[0], colorInfo[1], colorInfo[2])) {
            return;
        }

        int prevActive = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE3);
        int prevTex3 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE4);
        int prevTex4 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE5);
        int prevTex5 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        GL13C.glActiveTexture(prevActive);

        GlStateSnapshot saved = GlStateSnapshot.capture();
        boolean prevSrgb = GL11C.glIsEnabled(GL30C.GL_FRAMEBUFFER_SRGB);
        try {
            GL11C.glDisable(GL30C.GL_FRAMEBUFFER_SRGB);
            // Copy final mainTarget color via FBO read so unsized/driver-specific color formats always copy cleanly
            GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, mainTarget.frameBufferId);
            GL11C.glReadBuffer(GL30C.GL_COLOR_ATTACHMENT0);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, sceneColorCopyTex);
            GL11C.glCopyTexSubImage2D(GL11C.GL_TEXTURE_2D, 0, 0, 0, 0, 0, colorInfo[0], colorInfo[1]);

            mainTarget.bindWrite(false);
            GL11C.glDrawBuffer(GL30C.GL_COLOR_ATTACHMENT0);
            GL11C.glViewport(0, 0, mainTarget.width, mainTarget.height);
            RenderSystem.disableScissor();
            GL11C.glDisable(GL11C.GL_STENCIL_TEST);
            RenderSystem.colorMask(true, true, true, true);
            RenderSystem.disableBlend();
            RenderSystem.disableCull();
            RenderSystem.disableDepthTest();
            RenderSystem.depthMask(false);

            realSunShadowShader.bind();
            RenderSystem.activeTexture(GL13C.GL_TEXTURE0);
            RenderSystem.bindTexture(sceneColorCopyTex);
            GL20C.glUniform1i(realSunShadowShader.getUniformLocation("u_SceneColor"), 0);

            RenderSystem.activeTexture(GL13C.GL_TEXTURE1);
            RenderSystem.bindTexture(vanillaRealDepthTex);
            GL20C.glUniform1i(realSunShadowShader.getUniformLocation("u_VanillaRealDepth"), 1);

            boolean hasHandMask = lastIrisDepthTexId > 0
                    && lastIrisNoHandDepthTexId > 0
                    && GL11C.glIsTexture(lastIrisDepthTexId)
                    && GL11C.glIsTexture(lastIrisNoHandDepthTexId);
            GL20C.glUniform1i(realSunShadowShader.getUniformLocation("u_HasHandDepthMask"), hasHandMask ? 1 : 0);
            if (hasHandMask) {
                RenderSystem.activeTexture(GL13C.GL_TEXTURE2);
                RenderSystem.bindTexture(lastIrisDepthTexId);
                GL20C.glUniform1i(realSunShadowShader.getUniformLocation("u_IrisCurrentDepth"), 2);

                GL13C.glActiveTexture(GL13C.GL_TEXTURE5);
                GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, lastIrisNoHandDepthTexId);
                GL20C.glUniform1i(realSunShadowShader.getUniformLocation("u_IrisNoHandDepth"), 5);
            }

            GL13C.glActiveTexture(GL13C.GL_TEXTURE3);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, sunShadowClipmap.getVisNearTex());
            GL20C.glUniform1i(realSunShadowShader.getUniformLocation("u_SunShadowNear"), 3);

            GL13C.glActiveTexture(GL13C.GL_TEXTURE4);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, sunShadowClipmap.getVisFarTex());
            GL20C.glUniform1i(realSunShadowShader.getUniformLocation("u_SunShadowFar"), 4);

            GL20C.glUniform1f(realSunShadowShader.getUniformLocation("u_DepthScale"),
                    IrisCompat.getActiveTaaRenderScale());

            projUniformScratch.clear();
            frameVanillaViewProj.invert(invVanillaViewProjScratch).get(projUniformScratch);
            GL20C.glUniformMatrix4fv(realSunShadowShader.getUniformLocation("u_InvVanillaViewProj"), false, projUniformScratch);
            GL20C.glUniform3f(realSunShadowShader.getUniformLocation("u_CameraPos"),
                    (float) frameCamPos.x, (float) frameCamPos.y, (float) frameCamPos.z);
            GL20C.glUniform2f(realSunShadowShader.getUniformLocation("u_ShadowNearOrigin"),
                    sunShadowClipmap.getNearOriginX(), sunShadowClipmap.getNearOriginZ());
            GL20C.glUniform2f(realSunShadowShader.getUniformLocation("u_ShadowFarOrigin"),
                    sunShadowClipmap.getFarOriginX(), sunShadowClipmap.getFarOriginZ());
            GL20C.glUniform1f(realSunShadowShader.getUniformLocation("u_ShadowNearSpan"), TerrainSunShadowClipmap.NEAR_SPAN);
            GL20C.glUniform1f(realSunShadowShader.getUniformLocation("u_ShadowFarSpan"), TerrainSunShadowClipmap.FAR_SPAN);

            GL30C.glBindVertexArray(emptyFsVao);
            GL11C.glDrawArrays(GL11C.GL_TRIANGLES, 0, 3);
            GL30C.glBindVertexArray(0);
            LodShaderProgram.unbind();
        } finally {
            GL13C.glActiveTexture(GL13C.GL_TEXTURE3);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex3);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE4);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex4);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE5);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex5);
            GL13C.glActiveTexture(prevActive);
            if (prevSrgb) {
                GL11C.glEnable(GL30C.GL_FRAMEBUFFER_SRGB);
            } else {
                GL11C.glDisable(GL30C.GL_FRAMEBUFFER_SRGB);
            }
            saved.restore(vanillaProj);
        }
    }

    private void expandDhQuads(
            LodGpuArena arena,
            @javax.annotation.Nullable TerrainSunShadowClipmap sunShadowClipmap
    ) {
        pollAsyncCapacityFeedback(IrisCompat.getTerrainVertexFormat());

        zeroDrawBuffer.clear();
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, irisDrawSsbo);
        GL15C.glBufferSubData(GL43C.GL_SHADER_STORAGE_BUFFER, 0L, zeroDrawBuffer);

        Minecraft mc = Minecraft.getInstance();
        float seaLevel = mc.level != null ? (float) mc.level.getSeaLevel() : 63.0f;

        bindTerrainExpandBuffers(arena);
        int atlasTexId = mc.getTextureManager().getTexture(InventoryMenu.BLOCK_ATLAS).getId();
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, atlasTexId);

        expandDhTerrainShader.bind();
        GL20C.glUniform3f(expandDhTerrainShader.getUniformLocation("u_CameraPos"),
                (float) frameCamPos.x, (float) frameCamPos.y, (float) frameCamPos.z);
        GL30C.glUniform3i(expandDhTerrainShader.getUniformLocation("u_DhRenderOrigin"),
                dhOriginX, dhOriginY, dhOriginZ);
        GL30C.glUniform1ui(expandDhTerrainShader.getUniformLocation("u_MaxOpaqueQuads"), opaqueQuadCapacity);
        GL30C.glUniform1ui(expandDhTerrainShader.getUniformLocation("u_MaxWaterQuads"), waterQuadCapacity);
        GL20C.glUniform1i(expandDhTerrainShader.getUniformLocation("u_Finalize"), 0);
        GL20C.glUniform1f(expandDhTerrainShader.getUniformLocation("u_SeaLevel"), seaLevel);
        GL20C.glUniform1i(expandDhTerrainShader.getUniformLocation("u_BlockAtlas"), 0);

        int[] savedShadowTex = bindSunShadowUniforms(expandDhTerrainShader, sunShadowClipmap);

        GL15C.glBindBuffer(GL43C.GL_DISPATCH_INDIRECT_BUFFER, arena.getDrawCounterSsbo());
        GL43C.glDispatchComputeIndirect(4L);
        GL42C.glMemoryBarrier(GL43C.GL_SHADER_STORAGE_BARRIER_BIT);

        // Pass B: Expand Baked/Curved ModelQuads into DH vertices (reusing bound shadow clipmap textures)
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 0, arena.getSectionMetaSsbo());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 1, arena.getModelIndirectCmdSsbo());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 2, arena.getModelDrawCounterSsbo());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 3, arena.getModelQuadSsbo());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 4, opaqueVbo);
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 5, irisDrawSsbo);

        expandDhModelShader.bind();
        GL30C.glUniform3i(expandDhModelShader.getUniformLocation("u_DhRenderOrigin"),
                dhOriginX, dhOriginY, dhOriginZ);
        GL30C.glUniform1ui(expandDhModelShader.getUniformLocation("u_MaxOpaqueQuads"), opaqueQuadCapacity);
        uploadSunShadowUniforms(expandDhModelShader, sunShadowClipmap);

        GL15C.glBindBuffer(GL43C.GL_DISPATCH_INDIRECT_BUFFER, arena.getModelDrawCounterSsbo());
        GL43C.glDispatchComputeIndirect(4L);
        GL42C.glMemoryBarrier(GL43C.GL_SHADER_STORAGE_BARRIER_BIT);

        restoreSunShadowTextures(savedShadowTex);

        // Pass C: Finalize DrawElementsIndirectCommand structs inside irisDrawSsbo
        bindTerrainExpandBuffers(arena);
        expandDhTerrainShader.bind();
        GL20C.glUniform1i(expandDhTerrainShader.getUniformLocation("u_Finalize"), 1);
        GL43C.glDispatchCompute(1, 1, 1);

        GL15C.glBindBuffer(GL43C.GL_DISPATCH_INDIRECT_BUFFER, 0);
        GL42C.glMemoryBarrier(GL42C.GL_COMMAND_BARRIER_BIT
                | GL43C.GL_VERTEX_ATTRIB_ARRAY_BARRIER_BIT
                | GL43C.GL_SHADER_STORAGE_BARRIER_BIT);
        LodShaderProgram.unbind();
        recordAsyncCounterReadback();
        arena.bindStorageBuffers();
    }

    private int[] bindSunShadowUniforms(
            LodShaderProgram shader,
            @javax.annotation.Nullable TerrainSunShadowClipmap sunShadowClipmap
    ) {
        int prevActiveTex = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE1);
        int prevTex1 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE2);
        int prevTex2 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        if (sunShadowClipmap != null && sunShadowClipmap.isEnabledAndReady()) {
            GL13C.glActiveTexture(GL13C.GL_TEXTURE1);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, sunShadowClipmap.getVisNearTex());
            GL13C.glActiveTexture(GL13C.GL_TEXTURE2);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, sunShadowClipmap.getVisFarTex());
        }
        GL13C.glActiveTexture(prevActiveTex);
        uploadSunShadowUniforms(shader, sunShadowClipmap);
        return new int[]{prevActiveTex, prevTex1, prevTex2};
    }

    private void uploadSunShadowUniforms(
            LodShaderProgram shader,
            @javax.annotation.Nullable TerrainSunShadowClipmap sunShadowClipmap
    ) {
        boolean hasShadows = sunShadowClipmap != null && sunShadowClipmap.isEnabledAndReady();
        GL20C.glUniform1i(shader.getUniformLocation("u_SunShadowEnabled"), hasShadows ? 1 : 0);
        if (hasShadows) {
            GL20C.glUniform1i(shader.getUniformLocation("u_SunShadowNear"), 1);
            GL20C.glUniform1i(shader.getUniformLocation("u_SunShadowFar"), 2);
            GL20C.glUniform2f(shader.getUniformLocation("u_ShadowNearOrigin"),
                    sunShadowClipmap.getNearOriginX(), sunShadowClipmap.getNearOriginZ());
            GL20C.glUniform2f(shader.getUniformLocation("u_ShadowFarOrigin"),
                    sunShadowClipmap.getFarOriginX(), sunShadowClipmap.getFarOriginZ());
            GL20C.glUniform1f(shader.getUniformLocation("u_ShadowNearSpan"), TerrainSunShadowClipmap.NEAR_SPAN);
            GL20C.glUniform1f(shader.getUniformLocation("u_ShadowFarSpan"), TerrainSunShadowClipmap.FAR_SPAN);
        }
    }

    private void restoreSunShadowTextures(int[] saved) {
        GL13C.glActiveTexture(GL13C.GL_TEXTURE1);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, saved[1]);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE2);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, saved[2]);
        GL13C.glActiveTexture(saved[0]);
    }

    private void expandQuads(
            LodGpuArena arena,
            Vec3 camPos,
            VertexFormat terrainFormat,
            @javax.annotation.Nullable TerrainSunShadowClipmap sunShadowClipmap
    ) {
        pollAsyncCapacityFeedback(terrainFormat);

        zeroDrawBuffer.clear();
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, irisDrawSsbo);
        GL15C.glBufferSubData(GL43C.GL_SHADER_STORAGE_BUFFER, 0L, zeroDrawBuffer);

        int waterEntityId = IrisCompat.getWaterBlockEntityId();
        int lavaEntityId = IrisCompat.getLavaBlockEntityId();
        int emissiveEntityId = IrisCompat.getEmissiveBlockEntityId();

        Minecraft mc = Minecraft.getInstance();
        float seaLevel = mc.level != null ? (float) mc.level.getSeaLevel() : 63.0f;

        // Pass A: Expand Terrain & SubBox & Cross quads from QuadBuffer -> opaqueVbo + waterVbo
        bindTerrainExpandBuffers(arena);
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
        GL30C.glUniform1ui(expandTerrainShader.getUniformLocation("u_MaxOpaqueQuads"), opaqueQuadCapacity);
        GL30C.glUniform1ui(expandTerrainShader.getUniformLocation("u_MaxWaterQuads"), waterQuadCapacity);
        GL20C.glUniform1i(expandTerrainShader.getUniformLocation("u_WaterEntityId"), waterEntityId);
        GL20C.glUniform1i(expandTerrainShader.getUniformLocation("u_LavaEntityId"), lavaEntityId);
        GL20C.glUniform1i(expandTerrainShader.getUniformLocation("u_EmissiveEntityId"), emissiveEntityId);
        GL20C.glUniform1i(expandTerrainShader.getUniformLocation("u_Finalize"), 0);
        GL20C.glUniform1f(expandTerrainShader.getUniformLocation("u_SeaLevel"), seaLevel);
        GL20C.glUniform1i(expandTerrainShader.getUniformLocation("u_BlockAtlas"), 0);
        GL20C.glUniform2f(expandTerrainShader.getUniformLocation("u_SolidUv"), solidU, solidV);

        boolean hasShadows = sunShadowClipmap != null && sunShadowClipmap.isEnabledAndReady();
        GL20C.glUniform1i(expandTerrainShader.getUniformLocation("u_SunShadowEnabled"), hasShadows ? 1 : 0);
        int prevActiveTex = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE1);
        int prevTex1 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE2);
        int prevTex2 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        if (hasShadows) {
            GL13C.glActiveTexture(GL13C.GL_TEXTURE1);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, sunShadowClipmap.getVisNearTex());
            GL20C.glUniform1i(expandTerrainShader.getUniformLocation("u_SunShadowNear"), 1);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE2);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, sunShadowClipmap.getVisFarTex());
            GL20C.glUniform1i(expandTerrainShader.getUniformLocation("u_SunShadowFar"), 2);
            GL20C.glUniform2f(expandTerrainShader.getUniformLocation("u_ShadowNearOrigin"),
                    sunShadowClipmap.getNearOriginX(), sunShadowClipmap.getNearOriginZ());
            GL20C.glUniform2f(expandTerrainShader.getUniformLocation("u_ShadowFarOrigin"),
                    sunShadowClipmap.getFarOriginX(), sunShadowClipmap.getFarOriginZ());
            GL20C.glUniform1f(expandTerrainShader.getUniformLocation("u_ShadowNearSpan"), TerrainSunShadowClipmap.NEAR_SPAN);
            GL20C.glUniform1f(expandTerrainShader.getUniformLocation("u_ShadowFarSpan"), TerrainSunShadowClipmap.FAR_SPAN);
        }
        GL13C.glActiveTexture(prevActiveTex);

        GL15C.glBindBuffer(GL43C.GL_DISPATCH_INDIRECT_BUFFER, arena.getDrawCounterSsbo());
        GL43C.glDispatchComputeIndirect(4L);
        GL42C.glMemoryBarrier(GL43C.GL_SHADER_STORAGE_BARRIER_BIT);

        GL13C.glActiveTexture(GL13C.GL_TEXTURE1);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex1);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE2);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex2);
        GL13C.glActiveTexture(prevActiveTex);

        // Pass B: Expand Baked/Curved ModelQuads -> opaqueVbo
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 0, arena.getSectionMetaSsbo());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 1, arena.getModelIndirectCmdSsbo());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 2, arena.getModelDrawCounterSsbo());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 3, arena.getModelQuadSsbo());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 4, opaqueVbo);
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 5, irisDrawSsbo);

        expandModelShader.bind();
        GL20C.glUniform3f(expandModelShader.getUniformLocation("u_CameraPos"),
                (float) camPos.x, (float) camPos.y, (float) camPos.z);
        GL30C.glUniform1ui(expandModelShader.getUniformLocation("u_MaxOpaqueQuads"), opaqueQuadCapacity);
        GL20C.glUniform1i(expandModelShader.getUniformLocation("u_EmissiveEntityId"), emissiveEntityId);

        GL15C.glBindBuffer(GL43C.GL_DISPATCH_INDIRECT_BUFFER, arena.getModelDrawCounterSsbo());
        GL43C.glDispatchComputeIndirect(4L);
        GL42C.glMemoryBarrier(GL43C.GL_SHADER_STORAGE_BARRIER_BIT);

        // Pass C: Finalize DrawElementsIndirectCommand structs inside irisDrawSsbo
        bindTerrainExpandBuffers(arena);
        expandTerrainShader.bind();
        GL20C.glUniform1i(expandTerrainShader.getUniformLocation("u_Finalize"), 1);
        GL43C.glDispatchCompute(1, 1, 1);

        GL15C.glBindBuffer(GL43C.GL_DISPATCH_INDIRECT_BUFFER, 0);
        GL42C.glMemoryBarrier(GL42C.GL_COMMAND_BARRIER_BIT
                | GL43C.GL_VERTEX_ATTRIB_ARRAY_BARRIER_BIT
                | GL43C.GL_SHADER_STORAGE_BARRIER_BIT);
        LodShaderProgram.unbind();
        recordAsyncCounterReadback();
        arena.bindStorageBuffers();
    }

    private void pollAsyncCapacityFeedback(VertexFormat terrainFormat) {
        long maxOpaqueNeeded = 0L;
        long maxWaterNeeded = 0L;
        for (int i = 0; i < 2; i++) {
            long fence = counterReadbackFences[i];
            if (fence == 0L) {
                continue;
            }
            int status = GL32C.glClientWaitSync(fence, 0, 0L);
            if (status == GL32C.GL_ALREADY_SIGNALED || status == GL32C.GL_CONDITION_SATISFIED) {
                GL32C.glDeleteSync(fence);
                counterReadbackFences[i] = 0L;
                if (readbackScratch != null && counterReadbackBuffers[i] != 0) {
                    readbackScratch.clear();
                    GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, counterReadbackBuffers[i]);
                    GL15C.glGetBufferSubData(GL31C.GL_COPY_READ_BUFFER, 0L, readbackScratch);
                    GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, 0);
                    maxOpaqueNeeded = Math.max(maxOpaqueNeeded, Integer.toUnsignedLong(readbackScratch.getInt(0)));
                    maxWaterNeeded = Math.max(maxWaterNeeded, Integer.toUnsignedLong(readbackScratch.getInt(4)));
                }
            }
        }

        int newOpaqueCap = computeNextBufferCapacity(opaqueQuadCapacity, maxOpaqueNeeded, MAX_OPAQUE_QUADS_LIMIT);
        int newWaterCap = computeNextBufferCapacity(waterQuadCapacity, maxWaterNeeded, MAX_WATER_QUADS_LIMIT);
        if (newOpaqueCap == opaqueQuadCapacity && newWaterCap == waterQuadCapacity) {
            return;
        }

        int neededEboCap = Math.max(newOpaqueCap, newWaterCap);
        boolean eboChanged = neededEboCap > eboQuadCapacity;
        if (eboChanged) {
            if (sharedEbo != 0) {
                GL15C.glDeleteBuffers(sharedEbo);
            }
            sharedEbo = createSharedQuadIndexBuffer(neededEboCap);
            eboQuadCapacity = neededEboCap;
        }

        boolean opaqueChanged = newOpaqueCap != opaqueQuadCapacity;
        if (opaqueChanged) {
            if (opaqueVbo != 0) {
                GL15C.glDeleteBuffers(opaqueVbo);
            }
            opaqueVbo = GL15C.glGenBuffers();
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, opaqueVbo);
            GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, (long) newOpaqueCap * 4L * TERRAIN_STRIDE_BYTES, GL15C.GL_DYNAMIC_DRAW);
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);
            opaqueQuadCapacity = newOpaqueCap;
            SeedgenLodMod.LOGGER.info("Expanded Iris opaque LOD buffer to {} quads (scene needed {})", newOpaqueCap, maxOpaqueNeeded);
        }

        boolean waterChanged = newWaterCap != waterQuadCapacity;
        if (waterChanged) {
            if (waterVbo != 0) {
                GL15C.glDeleteBuffers(waterVbo);
            }
            waterVbo = GL15C.glGenBuffers();
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, waterVbo);
            GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, (long) newWaterCap * 4L * TERRAIN_STRIDE_BYTES, GL15C.GL_DYNAMIC_DRAW);
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);
            waterQuadCapacity = newWaterCap;
            SeedgenLodMod.LOGGER.info("Expanded Iris water LOD buffer to {} quads (scene needed {})", newWaterCap, maxWaterNeeded);
        }

        if (opaqueChanged || eboChanged) {
            if (terrainVaoOpaque != 0) {
                GL30C.glDeleteVertexArrays(terrainVaoOpaque);
            }
            terrainVaoOpaque = terrainFormat != null ? buildTerrainVao(opaqueVbo, sharedEbo, terrainFormat) : 0;
            if (dhVaoOpaque != 0) {
                GL30C.glDeleteVertexArrays(dhVaoOpaque);
            }
            dhVaoOpaque = buildDhVao(opaqueVbo, sharedEbo);
        }
        if (waterChanged || eboChanged) {
            if (terrainVaoWater != 0) {
                GL30C.glDeleteVertexArrays(terrainVaoWater);
            }
            terrainVaoWater = terrainFormat != null ? buildTerrainVao(waterVbo, sharedEbo, terrainFormat) : 0;
            if (dhVaoWater != 0) {
                GL30C.glDeleteVertexArrays(dhVaoWater);
            }
            dhVaoWater = buildDhVao(waterVbo, sharedEbo);
        }
    }

    private void recordAsyncCounterReadback() {
        if (counterReadbackFences[readbackWriteSlot] != 0L || counterReadbackBuffers[readbackWriteSlot] == 0) {
            return;
        }
        GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, irisDrawSsbo);
        GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, counterReadbackBuffers[readbackWriteSlot]);
        GL31C.glCopyBufferSubData(GL31C.GL_COPY_READ_BUFFER, GL31C.GL_COPY_WRITE_BUFFER, 0L, 0L, 8L);
        GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, 0);
        GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, 0);
        counterReadbackFences[readbackWriteSlot] = GL32C.glFenceSync(GL32C.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        readbackWriteSlot ^= 1;
    }

    private void bindTerrainExpandBuffers(LodGpuArena arena) {
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 0, arena.getSectionMetaSsbo());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 1, arena.getIndirectCmdSsbo());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 2, arena.getDrawCounterSsbo());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 3, arena.getQuadSsbo());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 4, arena.getSubBoxSsbo());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 5, opaqueVbo);
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 6, waterVbo);
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 7, irisDrawSsbo);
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
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, irisDrawSsbo);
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
        VertexFormat terrainFormat = IrisCompat.getTerrainVertexFormat();
        if (terrainFormat == null || terrainFormat.getVertexSize() != TERRAIN_STRIDE_BYTES) {
            supported = false;
            return false;
        }

        try {
            expandTerrainShader = LodShaderProgram.createCompute("/assets/seedgenlod/shaders/iris/expand_iris_terrain.comp");
            expandModelShader = LodShaderProgram.createCompute("/assets/seedgenlod/shaders/iris/expand_iris_model.comp");
            expandDhTerrainShader = LodShaderProgram.createCompute("/assets/seedgenlod/shaders/dh/expand_dh_terrain.comp");
            expandDhModelShader = LodShaderProgram.createCompute("/assets/seedgenlod/shaders/dh/expand_dh_model.comp");
            depthMaskShader = LodShaderProgram.createGraphics(
                    "/assets/seedgenlod/shaders/common/fullscreen.vert",
                    "/assets/seedgenlod/shaders/iris/iris_depth_mask.frag");
            depthTransferShader = LodShaderProgram.createGraphics(
                    "/assets/seedgenlod/shaders/common/fullscreen.vert",
                    "/assets/seedgenlod/shaders/iris/iris_depth_transfer.frag");
            realSunShadowShader = LodShaderProgram.createGraphics(
                    "/assets/seedgenlod/shaders/common/fullscreen.vert",
                    "/assets/seedgenlod/shaders/shadow/real_sun_shadow.frag");

            zeroDrawBuffer = MemoryUtil.memCalloc(DRAW_BUFFER_BYTES);
            readbackScratch = MemoryUtil.memAlloc(8).order(ByteOrder.nativeOrder());
            opaqueQuadCapacity = INITIAL_OPAQUE_QUADS;
            waterQuadCapacity = INITIAL_WATER_QUADS;
            eboQuadCapacity = Math.max(opaqueQuadCapacity, waterQuadCapacity);

            long opaqueBytes = (long) opaqueQuadCapacity * 4L * TERRAIN_STRIDE_BYTES;
            long waterBytes = (long) waterQuadCapacity * 4L * TERRAIN_STRIDE_BYTES;

            opaqueVbo = GL15C.glGenBuffers();
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, opaqueVbo);
            GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, opaqueBytes, GL15C.GL_DYNAMIC_DRAW);

            waterVbo = GL15C.glGenBuffers();
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, waterVbo);
            GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, waterBytes, GL15C.GL_DYNAMIC_DRAW);
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);

            sharedEbo = createSharedQuadIndexBuffer(eboQuadCapacity);

            irisDrawSsbo = GL15C.glGenBuffers();
            GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, irisDrawSsbo);
            GL15C.glBufferData(GL43C.GL_SHADER_STORAGE_BUFFER, DRAW_BUFFER_BYTES, GL15C.GL_DYNAMIC_DRAW);
            GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, 0);

            for (int i = 0; i < 2; i++) {
                counterReadbackBuffers[i] = GL15C.glGenBuffers();
                GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, counterReadbackBuffers[i]);
                GL15C.glBufferData(GL31C.GL_COPY_WRITE_BUFFER, 8L, GL15C.GL_STREAM_READ);
            }
            GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, 0);

            terrainVaoOpaque = buildTerrainVao(opaqueVbo, sharedEbo, terrainFormat);
            terrainVaoWater = buildTerrainVao(waterVbo, sharedEbo, terrainFormat);
            dhVaoOpaque = buildDhVao(opaqueVbo, sharedEbo);
            dhVaoWater = buildDhVao(waterVbo, sharedEbo);
            emptyFsVao = GL30C.glGenVertexArrays();

            SeedgenLodMod.LOGGER.info(
                    "Iris universal G-buffer LOD bridge initialized (opaque={}..{} quads, water={}..{} quads)",
                    opaqueQuadCapacity, MAX_OPAQUE_QUADS_LIMIT, waterQuadCapacity, MAX_WATER_QUADS_LIMIT);
            return true;
        } catch (Throwable t) {
            supported = false;
            SeedgenLodMod.LOGGER.warn("Disabling Iris universal G-buffer bridge cleanly, falling back to composite pass", t);
            destroy();
            supported = false;
            return false;
        }
    }

    private static int createSharedQuadIndexBuffer(int maxQuads) {
        int ebo = GL15C.glGenBuffers();
        long indexBytes = (long) maxQuads * 6L * 4L;
        GL15C.glBindBuffer(GL15C.GL_ELEMENT_ARRAY_BUFFER, ebo);
        GL15C.glBufferData(GL15C.GL_ELEMENT_ARRAY_BUFFER, indexBytes, GL15C.GL_STATIC_DRAW);

        final int chunkQuads = 65_536;
        IntBuffer batch = MemoryUtil.memAllocInt(chunkQuads * 6);
        try {
            int offsetQuads = 0;
            while (offsetQuads < maxQuads) {
                int count = Math.min(chunkQuads, maxQuads - offsetQuads);
                batch.clear();
                for (int i = 0; i < count; i++) {
                    int base = (offsetQuads + i) * 4;
                    batch.put(base).put(base + 1).put(base + 2)
                         .put(base + 2).put(base + 3).put(base);
                }
                batch.flip();
                GL15C.glBufferSubData(GL15C.GL_ELEMENT_ARRAY_BUFFER, (long) offsetQuads * 6L * 4L, batch);
                offsetQuads += count;
            }
        } finally {
            MemoryUtil.memFree(batch);
            GL15C.glBindBuffer(GL15C.GL_ELEMENT_ARRAY_BUFFER, 0);
        }
        return ebo;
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

    private static int[] queryTextureInfo(int texId) {
        int prevTex = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, texId);
        int w = GL11C.glGetTexLevelParameteri(GL11C.GL_TEXTURE_2D, 0, GL11C.GL_TEXTURE_WIDTH);
        int h = GL11C.glGetTexLevelParameteri(GL11C.GL_TEXTURE_2D, 0, GL11C.GL_TEXTURE_HEIGHT);
        int fmt = GL11C.glGetTexLevelParameteri(GL11C.GL_TEXTURE_2D, 0, GL30C.GL_TEXTURE_INTERNAL_FORMAT);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex);
        return new int[]{w, h, fmt};
    }

    private boolean ensureSceneColorCopyTarget(int w, int h, int internalFormat) {
        int sizedFormat = (internalFormat == GL11C.GL_RGBA) ? GL11C.GL_RGBA8 : internalFormat;
        if (sceneColorCopyTex != 0 && sceneColorW == w && sceneColorH == h && sceneColorFormat == sizedFormat) {
            return true;
        }
        if (sceneColorCopyTex != 0) {
            GL11C.glDeleteTextures(sceneColorCopyTex);
            sceneColorCopyTex = 0;
        }
        int fmt = GL11C.GL_RGBA;
        int type = (sizedFormat == GL30C.GL_RGBA16F) ? GL30C.GL_HALF_FLOAT : GL11C.GL_UNSIGNED_BYTE;
        int tex = GL11C.glGenTextures();
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, tex);
        GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, sizedFormat, w, h, 0, fmt, type, 0L);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_S, GL12C.GL_CLAMP_TO_EDGE);
        GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_T, GL12C.GL_CLAMP_TO_EDGE);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, 0);
        sceneColorCopyTex = tex;
        sceneColorW = w;
        sceneColorH = h;
        sceneColorFormat = sizedFormat;
        return true;
    }

    private void releaseDepthTargets() {
        if (lodDepthFbo != 0) { GL30C.glDeleteFramebuffers(lodDepthFbo); lodDepthFbo = 0; }
        if (lodDepthTex != 0) { GL11C.glDeleteTextures(lodDepthTex); lodDepthTex = 0; }
        if (lodSolidDepthTex != 0) { GL11C.glDeleteTextures(lodSolidDepthTex); lodSolidDepthTex = 0; }
        if (postLodOpaqueDepthTex != 0) { GL11C.glDeleteTextures(postLodOpaqueDepthTex); postLodOpaqueDepthTex = 0; }
        if (vanillaRealDepthTex != 0) { GL11C.glDeleteTextures(vanillaRealDepthTex); vanillaRealDepthTex = 0; }
        if (sceneColorCopyTex != 0) { GL11C.glDeleteTextures(sceneColorCopyTex); sceneColorCopyTex = 0; }
        if (transferFbo != 0) { GL30C.glDeleteFramebuffers(transferFbo); transferFbo = 0; }
        attachedTransferDepthTex = 0;
        depthWidth = 0;
        depthHeight = 0;
        irisDepthFormat = 0;
        sceneColorW = 0;
        sceneColorH = 0;
        sceneColorFormat = 0;
        lastIrisDepthTexId = 0;
        lastIrisNoHandDepthTexId = 0;
    }

    public void destroy() {
        releaseDepthTargets();
        if (expandTerrainShader != null) { expandTerrainShader.destroy(); expandTerrainShader = null; }
        if (expandModelShader != null) { expandModelShader.destroy(); expandModelShader = null; }
        if (expandDhTerrainShader != null) { expandDhTerrainShader.destroy(); expandDhTerrainShader = null; }
        if (expandDhModelShader != null) { expandDhModelShader.destroy(); expandDhModelShader = null; }
        if (depthMaskShader != null) { depthMaskShader.destroy(); depthMaskShader = null; }
        if (depthTransferShader != null) { depthTransferShader.destroy(); depthTransferShader = null; }
        if (realSunShadowShader != null) { realSunShadowShader.destroy(); realSunShadowShader = null; }
        if (terrainVaoOpaque != 0) { GL30C.glDeleteVertexArrays(terrainVaoOpaque); terrainVaoOpaque = 0; }
        if (terrainVaoWater != 0) { GL30C.glDeleteVertexArrays(terrainVaoWater); terrainVaoWater = 0; }
        if (dhVaoOpaque != 0) { GL30C.glDeleteVertexArrays(dhVaoOpaque); dhVaoOpaque = 0; }
        if (dhVaoWater != 0) { GL30C.glDeleteVertexArrays(dhVaoWater); dhVaoWater = 0; }
        if (emptyFsVao != 0) { GL30C.glDeleteVertexArrays(emptyFsVao); emptyFsVao = 0; }
        if (opaqueVbo != 0) { GL15C.glDeleteBuffers(opaqueVbo); opaqueVbo = 0; }
        if (waterVbo != 0) { GL15C.glDeleteBuffers(waterVbo); waterVbo = 0; }
        if (sharedEbo != 0) { GL15C.glDeleteBuffers(sharedEbo); sharedEbo = 0; }
        if (irisDrawSsbo != 0) { GL15C.glDeleteBuffers(irisDrawSsbo); irisDrawSsbo = 0; }
        for (int i = 0; i < 2; i++) {
            if (counterReadbackFences[i] != 0L) {
                GL32C.glDeleteSync(counterReadbackFences[i]);
                counterReadbackFences[i] = 0L;
            }
            if (counterReadbackBuffers[i] != 0) {
                GL15C.glDeleteBuffers(counterReadbackBuffers[i]);
                counterReadbackBuffers[i] = 0;
            }
        }
        if (zeroDrawBuffer != null) { MemoryUtil.memFree(zeroDrawBuffer); zeroDrawBuffer = null; }
        if (readbackScratch != null) { MemoryUtil.memFree(readbackScratch); readbackScratch = null; }
        initialized = false;
    }

    private record GlStateSnapshot(
            int drawFbo, int readFbo, int program, int vao, int activeTex,
            int tex0, int tex1, int tex2,
            int depthFunc, boolean depthTest, boolean depthMask, boolean cullFace, boolean blend,
            boolean scissorTest, boolean stencilTest,
            int[] viewport
    ) {
        static GlStateSnapshot capture() {
            int[] vp = new int[4];
            GL11C.glGetIntegerv(GL11C.GL_VIEWPORT, vp);
            int curActive = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
            RenderSystem.activeTexture(GL13C.GL_TEXTURE0);
            int t0 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
            RenderSystem.activeTexture(GL13C.GL_TEXTURE1);
            int t1 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
            RenderSystem.activeTexture(GL13C.GL_TEXTURE2);
            int t2 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
            RenderSystem.activeTexture(curActive);
            return new GlStateSnapshot(
                    GL11C.glGetInteger(GL30C.GL_DRAW_FRAMEBUFFER_BINDING),
                    GL11C.glGetInteger(GL30C.GL_READ_FRAMEBUFFER_BINDING),
                    GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM),
                    GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING),
                    curActive,
                    t0, t1, t2,
                    GL11C.glGetInteger(GL11C.GL_DEPTH_FUNC),
                    GL11C.glIsEnabled(GL11C.GL_DEPTH_TEST),
                    GL11C.glGetBoolean(GL11C.GL_DEPTH_WRITEMASK),
                    GL11C.glIsEnabled(GL11C.GL_CULL_FACE),
                    GL11C.glIsEnabled(GL11C.GL_BLEND),
                    GL11C.glIsEnabled(GL11C.GL_SCISSOR_TEST),
                    GL11C.glIsEnabled(GL11C.GL_STENCIL_TEST),
                    vp
            );
        }

        void restore(Matrix4f vanillaProj) {
            RenderSystem.setProjectionMatrix(vanillaProj, VertexSorting.DISTANCE_TO_ORIGIN);
            GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, drawFbo);
            GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, readFbo);
            GL11C.glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
            GL20C.glUseProgram(program);
            GL30C.glBindVertexArray(vao);
            RenderSystem.activeTexture(GL13C.GL_TEXTURE0);
            RenderSystem.bindTexture(0);
            RenderSystem.bindTexture(tex0);
            RenderSystem.activeTexture(GL13C.GL_TEXTURE1);
            RenderSystem.bindTexture(0);
            RenderSystem.bindTexture(tex1);
            RenderSystem.activeTexture(GL13C.GL_TEXTURE2);
            RenderSystem.bindTexture(0);
            RenderSystem.bindTexture(tex2);
            RenderSystem.activeTexture(activeTex);
            RenderSystem.depthFunc(depthFunc);
            if (depthTest) RenderSystem.enableDepthTest(); else RenderSystem.disableDepthTest();
            RenderSystem.depthMask(depthMask);
            if (cullFace) RenderSystem.enableCull(); else RenderSystem.disableCull();
            if (blend) RenderSystem.enableBlend(); else RenderSystem.disableBlend();
            if (scissorTest) GL11C.glEnable(GL11C.GL_SCISSOR_TEST); else RenderSystem.disableScissor();
            if (stencilTest) GL11C.glEnable(GL11C.GL_STENCIL_TEST); else GL11C.glDisable(GL11C.GL_STENCIL_TEST);
            RenderSystem.colorMask(true, true, true, true);
        }
    }
}
