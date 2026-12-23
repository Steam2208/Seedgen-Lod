package dev.seedgenlod.compat.dh;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexSorting;
import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.compat.iris.IrisCompat;
import dev.seedgenlod.lod.VanillaChunkCoverage;
import dev.seedgenlod.render.common.ExpandedQuadArena;
import dev.seedgenlod.render.common.FrustumHiZStage;
import dev.seedgenlod.render.common.GlTextureUtils;
import dev.seedgenlod.render.common.LodGpuArena;
import dev.seedgenlod.render.common.LodShaderProgram;
import dev.seedgenlod.render.shadow.ShadowResources;
import dev.seedgenlod.render.shadow.TerrainSunShadowClipmap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL31C;
import org.lwjgl.opengl.GL32C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.opengl.GL40C;
import org.lwjgl.opengl.GL42C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import javax.annotation.Nullable;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Renders LOD0 cross-quad foliage (grass, tall grass, ferns, flowers) via Iris's active
 * {@code TERRAIN_CUTOUT} shader during DH-compat mode, occluding cleanly against both vanilla
 * and DH terrain depth while preserving clean vanilla depth in {@code depthtex0}.
 */
final class DhCrossFoliagePass {
    private static final int TERRAIN_STRIDE_BYTES = IrisCompat.EXPECTED_TERRAIN_VERTEX_STRIDE; // 52 bytes
    private static final int INITIAL_CROSS_QUADS = 262_144;
    private static final int MAX_CROSS_QUADS_LIMIT = 1_048_576;
    private static final int DRAW_BUFFER_BYTES = 36; // uint count, 3*uint pad, 5*uint DrawElementsIndirectCommand
    private static final long DRAW_CMD_OFFSET = 16L;

    private LodShaderProgram expandCrossShader;
    private LodShaderProgram expandCutoutModelShader;
    private LodShaderProgram depthMergeShader;

    private int crossVbo = 0;
    private int crossDrawSsbo = 0;
    private int crossVao = 0;
    private int crossQuadCapacity = INITIAL_CROSS_QUADS;
    private int sharedEboId = 0;
    private VertexFormat builtTerrainFormat = null;

    private final int[] readbackBuffers = new int[2];
    private final long[] readbackFences = new long[2];
    private int readbackSlot = 0;
    private int shadowReadbackBuffer = 0;
    private long shadowReadbackFence = 0L;
    private ByteBuffer readbackScratch;
    private ByteBuffer zeroDrawBuffer;

    private int emptyFsVao = 0;
    private int crossAtlasSampler = 0;
    private int depthUpdateFbo = 0;
    private int attachedDepthTex = 0;
    private boolean depthUpdateFboComplete = false;
    private int savedVanillaDepthTex = 0;
    private int combinedMaskDepthTex = 0;
    private int postCrossDepthTex = 0;
    private int depthWidth = 0;
    private int depthHeight = 0;
    private int depthFormat = 0;
    private int cachedIrisDepthTex = 0;
    private int zeroCrossStreak = 0;
    private int zeroShadowCrossStreak = 0;
    private boolean loggedShadowOnce = false;
    private int lastLoggedCutoutProgId = 0;
    private int lastLoggedRuntimeProgId = 0;
    private final Matrix4f shadowProjScratch = new Matrix4f();
    private final Matrix4f shadowModelViewScratch = new Matrix4f();

    void init(int sharedEbo) {
        expandCrossShader = LodShaderProgram.createCompute("/assets/seedgenlod/shaders/dh/expand_dh_cross.comp");
        expandCutoutModelShader = LodShaderProgram.createCompute("/assets/seedgenlod/shaders/dh/expand_dh_cutout_model.comp");
        depthMergeShader = LodShaderProgram.createGraphics(
                "/assets/seedgenlod/shaders/common/fullscreen.vert",
                "/assets/seedgenlod/shaders/dh/dh_cross_depth_merge.frag");

        zeroDrawBuffer = MemoryUtil.memCalloc(DRAW_BUFFER_BYTES);
        readbackScratch = MemoryUtil.memAlloc(4).order(ByteOrder.nativeOrder());
        crossQuadCapacity = INITIAL_CROSS_QUADS;
        sharedEboId = sharedEbo;

        crossVbo = ExpandedQuadArena.allocateDeviceLocalVbo((long) crossQuadCapacity * 4L * TERRAIN_STRIDE_BYTES);

        crossDrawSsbo = GL15C.glGenBuffers();
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, crossDrawSsbo);
        GL15C.glBufferData(GL43C.GL_SHADER_STORAGE_BUFFER, DRAW_BUFFER_BYTES, GL15C.GL_DYNAMIC_DRAW);
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, 0);

        for (int i = 0; i < 2; i++) {
            readbackBuffers[i] = GL15C.glGenBuffers();
            GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, readbackBuffers[i]);
            GL15C.glBufferData(GL31C.GL_COPY_WRITE_BUFFER, 4L, GL15C.GL_STREAM_READ);
        }
        shadowReadbackBuffer = GL15C.glGenBuffers();
        GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, shadowReadbackBuffer);
        GL15C.glBufferData(GL31C.GL_COPY_WRITE_BUFFER, 4L, GL15C.GL_STREAM_READ);
        GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, 0);
        emptyFsVao = GL30C.glGenVertexArrays();

        crossAtlasSampler = GL33C.glGenSamplers();
        GL33C.glSamplerParameteri(crossAtlasSampler, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST_MIPMAP_NEAREST);
        GL33C.glSamplerParameteri(crossAtlasSampler, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
        GL33C.glSamplerParameterf(crossAtlasSampler, GL12C.GL_TEXTURE_MAX_LOD, 1.0f);
        GL33C.glSamplerParameteri(crossAtlasSampler, GL11C.GL_TEXTURE_WRAP_S, GL12C.GL_CLAMP_TO_EDGE);
        GL33C.glSamplerParameteri(crossAtlasSampler, GL11C.GL_TEXTURE_WRAP_T, GL12C.GL_CLAMP_TO_EDGE);
    }

    void expand(
            LodGpuArena arena,
            int sharedEbo,
            Vec3 camPos,
            float minCrossDist,
            float loadedExcludeDist,
            float maxCrossDist,
            boolean includeCrossPlants,
            @Nullable TerrainSunShadowClipmap sunShadowClipmap,
            @Nullable VanillaChunkCoverage vanillaCoverage
    ) {
        if (expandCrossShader == null || crossDrawSsbo == 0) {
            return;
        }
        pollCapacityFeedback(sharedEbo);
        if (!syncVao(sharedEbo)) {
            return;
        }

        zeroDrawBuffer.clear();
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, crossDrawSsbo);
        GL15C.glBufferSubData(GL43C.GL_SHADER_STORAGE_BUFFER, 0L, zeroDrawBuffer);

        GL43C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 0, arena.getSectionMetaSsbo());
        GL43C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 5, crossVbo);
        GL43C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 6, crossDrawSsbo);

        int[] savedShadowTex = null;
        if (includeCrossPlants) {
            GL43C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 1, arena.getIndirectCmdSsbo());
            GL43C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 2, arena.getDrawCounterSsbo());
            GL43C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 3, arena.getQuadSsbo());
            GL43C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 4, arena.getSubBoxSsbo());

            expandCrossShader.bind();
            GL20C.glUniform3f(expandCrossShader.getUniformLocation("u_CameraPos"),
                    (float) camPos.x, (float) camPos.y, (float) camPos.z);
            GL30C.glUniform1ui(expandCrossShader.getUniformLocation("u_MaxCrossQuads"), crossQuadCapacity);
            GL20C.glUniform1f(expandCrossShader.getUniformLocation("u_MinCrossDist"), minCrossDist);
            GL20C.glUniform1f(expandCrossShader.getUniformLocation("u_LoadedExcludeDist"), loadedExcludeDist);
            GL20C.glUniform1f(expandCrossShader.getUniformLocation("u_MaxCrossDist"), maxCrossDist);
            GL20C.glUniform1i(expandCrossShader.getUniformLocation("u_Finalize"), 0);
            GL20C.glUniform1i(expandCrossShader.getUniformLocation("u_ShadowPass"), 0);
            GL20C.glUniform1i(expandCrossShader.getUniformLocation("u_FoliageEntityId"), IrisCompat.getFoliageBlockEntityId());
            GL20C.glUniform1i(expandCrossShader.getUniformLocation("u_EmissiveEntityId"), IrisCompat.getEmissiveBlockEntityId());
            FrustumHiZStage.uploadVanillaChunkMask(expandCrossShader, vanillaCoverage);

            savedShadowTex = ShadowResources.bindClipmapUniforms(expandCrossShader, sunShadowClipmap, 1, 2);

            GL15C.glBindBuffer(GL43C.GL_DISPATCH_INDIRECT_BUFFER, arena.getDrawCounterSsbo());
            GL43C.glDispatchComputeIndirect(4L);
            GL42C.glMemoryBarrier(GL43C.GL_SHADER_STORAGE_BARRIER_BIT);
        }

        if (expandCutoutModelShader != null) {
            GL43C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 1, arena.getModelIndirectCmdSsbo());
            GL43C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 2, arena.getModelDrawCounterSsbo());
            GL43C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 3, arena.getModelQuadSsbo());

            expandCutoutModelShader.bind();
            GL20C.glUniform3f(expandCutoutModelShader.getUniformLocation("u_CameraPos"),
                    (float) camPos.x, (float) camPos.y, (float) camPos.z);
            GL30C.glUniform1ui(expandCutoutModelShader.getUniformLocation("u_MaxCrossQuads"), crossQuadCapacity);
            GL20C.glUniform1f(expandCutoutModelShader.getUniformLocation("u_MinCrossDist"), minCrossDist);
            GL20C.glUniform1f(expandCutoutModelShader.getUniformLocation("u_LoadedExcludeDist"), loadedExcludeDist);
            GL20C.glUniform1f(expandCutoutModelShader.getUniformLocation("u_MaxCrossDist"), maxCrossDist);
            GL20C.glUniform1i(expandCutoutModelShader.getUniformLocation("u_EmissiveEntityId"), IrisCompat.getEmissiveBlockEntityId());
            FrustumHiZStage.uploadVanillaChunkMask(expandCutoutModelShader, vanillaCoverage);
            if (savedShadowTex == null) {
                savedShadowTex = ShadowResources.bindClipmapUniforms(expandCutoutModelShader, sunShadowClipmap, 1, 2);
            } else {
                ShadowResources.uploadClipmapUniforms(expandCutoutModelShader, sunShadowClipmap, 1, 2);
            }

            GL15C.glBindBuffer(GL43C.GL_DISPATCH_INDIRECT_BUFFER, arena.getModelDrawCounterSsbo());
            GL43C.glDispatchComputeIndirect(4L);
            GL42C.glMemoryBarrier(GL43C.GL_SHADER_STORAGE_BARRIER_BIT);
        }

        if (savedShadowTex != null) {
            ShadowResources.restoreClipmapTextures(savedShadowTex, 1, 2);
        }

        expandCrossShader.bind();
        GL30C.glUniform1ui(expandCrossShader.getUniformLocation("u_MaxCrossQuads"), crossQuadCapacity);
        GL20C.glUniform1i(expandCrossShader.getUniformLocation("u_Finalize"), 1);
        GL43C.glDispatchCompute(1, 1, 1);

        GL15C.glBindBuffer(GL43C.GL_DISPATCH_INDIRECT_BUFFER, 0);
        GL42C.glMemoryBarrier(GL43C.GL_COMMAND_BARRIER_BIT
                | GL43C.GL_VERTEX_ATTRIB_ARRAY_BARRIER_BIT
                | GL43C.GL_SHADER_STORAGE_BARRIER_BIT);
        LodShaderProgram.unbind();
        recordAsyncCapacityReadback();
        arena.bindStorageBuffers();
    }

    void render(
            int irisDrawFbo,
            int irisDepthTex,
            int dhDepthTex,
            Matrix4f vanillaProj,
            Matrix4f modelView,
            float dhNear,
            float dhFar,
            float vanFar,
            int width,
            int height
    ) {
        ShaderInstance cutoutShader = IrisCompat.getTerrainCutoutShader();
        if (zeroCrossStreak >= 2 || cutoutShader == null || crossVao == 0 || irisDrawFbo <= 0 || irisDepthTex <= 0 || dhDepthTex <= 0) {
            return;
        }
        if (irisDepthTex != cachedIrisDepthTex || width != depthWidth || height != depthHeight || savedVanillaDepthTex == 0) {
            int[] dims = GlTextureUtils.queryTexture2DInfo(irisDepthTex);
            if (dims[0] != width || dims[1] != height || dims[2] <= 0 || !ensureDepthTargets(width, height, dims[2])) {
                return;
            }
            cachedIrisDepthTex = irisDepthTex;
        }

        GL43C.glCopyImageSubData(
                irisDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                savedVanillaDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                width, height, 1
        );

        runDepthMergePass(0, irisDepthTex, savedVanillaDepthTex, dhDepthTex, 0, 0, dhNear, dhFar, 0.05f, vanFar, width, height);

        GL43C.glCopyImageSubData(
                irisDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                combinedMaskDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                width, height, 1
        );

        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, irisDrawFbo);
        GL11C.glViewport(0, 0, width, height);

        Minecraft mc = Minecraft.getInstance();
        int atlasTexId = mc.getTextureManager().getTexture(InventoryMenu.BLOCK_ATLAS).getId();
        RenderSystem.activeTexture(GL13C.GL_TEXTURE0);
        RenderSystem.bindTexture(atlasTexId);
        RenderSystem.setShaderTexture(0, atlasTexId);
        mc.gameRenderer.lightTexture().turnOnLightLayer();

        RenderSystem.setProjectionMatrix(vanillaProj, VertexSorting.DISTANCE_TO_ORIGIN);
        cutoutShader.setDefaultUniforms(VertexFormat.Mode.TRIANGLES, modelView, vanillaProj, mc.getWindow());
        cutoutShader.apply();
        int farLoc = -1;
        float prevFar = vanFar;
        boolean savedFar = false;
        int prevSampler0 = 0;
        boolean savedSampler0 = false;
        try {
            int cutoutProgId = cutoutShader.getId();
            if (cutoutProgId != lastLoggedCutoutProgId) {
                lastLoggedCutoutProgId = cutoutProgId;
                SeedgenLodMod.LOGGER.info(
                        "Iris DH LOD0 cross-foliage cutout shader uniforms (prog={}, shadowEnabledLoc={}, shadowNearLoc={}, camPosLoc={})",
                        cutoutProgId,
                        GL20C.glGetUniformLocation(cutoutProgId, "u_SeedgenShadowEnabled"),
                        GL20C.glGetUniformLocation(cutoutProgId, "u_SeedgenShadowNear"),
                        GL20C.glGetUniformLocation(cutoutProgId, "u_SeedgenCamPos"));
            }
            if (cutoutProgId != lastLoggedRuntimeProgId && ShadowResources.getShadowEnabledInt() == 1) {
                lastLoggedRuntimeProgId = cutoutProgId;
                logRuntimeClipmapState(cutoutProgId);
            }
            // Override Iris's vanilla 'far' uniform for LOD0 cross-foliage so shaderpack DH-blending
            // fadeouts (e.g. Complementary #ifdef DH_BLENDING discard near vanilla far) do not clip
            // LOD0 grass in a tight vanilla-radius ring around the player.
            farLoc = GL20C.glGetUniformLocation(cutoutProgId, "far");
            if (farLoc >= 0) {
                prevFar = GL20C.glGetUniformf(cutoutProgId, farLoc);
                savedFar = true;
                GL20C.glUniform1f(farLoc, Math.max(4096.0f, vanFar * 4.0f));
            }
            if (cutoutShader.CHUNK_OFFSET != null) {
                cutoutShader.CHUNK_OFFSET.set(0.0f, 0.0f, 0.0f);
                cutoutShader.CHUNK_OFFSET.upload();
            }

            RenderSystem.disableScissor();
            GL11C.glDisable(GL11C.GL_STENCIL_TEST);
            RenderSystem.enableDepthTest();
            RenderSystem.depthFunc(GL11C.GL_LEQUAL);
            RenderSystem.depthMask(true);
            RenderSystem.enableCull();
            GL11C.glCullFace(GL11C.GL_BACK);

            RenderSystem.activeTexture(GL13C.GL_TEXTURE0);
            prevSampler0 = GL11C.glGetInteger(GL33C.GL_SAMPLER_BINDING);
            savedSampler0 = true;
            if (crossAtlasSampler != 0) {
                GL33C.glBindSampler(0, crossAtlasSampler);
            }
            GL30C.glBindVertexArray(crossVao);
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, crossDrawSsbo);
            GL40C.glDrawElementsIndirect(GL11C.GL_TRIANGLES, GL11C.GL_UNSIGNED_INT, DRAW_CMD_OFFSET);
        } finally {
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, 0);
            GL30C.glBindVertexArray(0);
            // Restore original 'far' uniform so Iris's cached FloatUniform does not leak the inflated value to later draws.
            if (savedFar && farLoc >= 0) {
                GL20C.glUniform1f(farLoc, prevFar);
            }
            if (savedSampler0) {
                RenderSystem.activeTexture(GL13C.GL_TEXTURE0);
                GL33C.glBindSampler(0, prevSampler0);
            }
            cutoutShader.clear();
            RenderSystem.setProjectionMatrix(vanillaProj, VertexSorting.DISTANCE_TO_ORIGIN);
        }

        GL43C.glCopyImageSubData(
                irisDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                postCrossDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                width, height, 1
        );

        runDepthMergePass(1, irisDepthTex, savedVanillaDepthTex, 0, combinedMaskDepthTex, postCrossDepthTex,
                dhNear, dhFar, 0.05f, vanFar, width, height);
    }

    /**
     * Expands and renders LOD0 cross-quad foliage into Iris's active shadow pass via
     * {@code SHADOW_TERRAIN_CUTOUT} so near-ring LOD grass/flowers cast alpha-tested shadows
     * and self-shadow properly inside {@code shadowtex0}/{@code shadowtex1}.
     */
    void renderShadow(
            LodGpuArena arena,
            int sharedEbo,
            Matrix4fc shadowProj,
            Matrix4fc shadowModelView,
            Vec3 camPos,
            float maxShadowDist,
            @Nullable VanillaChunkCoverage vanillaCoverage
    ) {
        ShaderInstance shadowCutout = IrisCompat.getShadowTerrainCutoutShader();
        if (shadowCutout == null || expandCrossShader == null || crossDrawSsbo == 0 || maxShadowDist <= 0.0f) {
            return;
        }
        if (!syncVao(sharedEbo) || crossVao == 0) {
            return;
        }

        // Scale cross-foliage shadow range with shaderpack shadowDistance so sub-pixel distant grass
        // blades do not flood SHADOW_TERRAIN_CUTOUT while near-border grass shadows remain crisp.
        float effectiveShadowDist = Math.min(maxShadowDist, Math.max(48.0f, maxShadowDist * 0.45f));

        zeroDrawBuffer.clear();
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, crossDrawSsbo);
        GL15C.glBufferSubData(GL43C.GL_SHADER_STORAGE_BUFFER, 0L, zeroDrawBuffer);

        GL43C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 0, arena.getSectionMetaSsbo());
        GL43C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 1, arena.getIndirectCmdSsbo());
        GL43C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 2, arena.getDrawCounterSsbo());
        GL43C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 3, arena.getQuadSsbo());
        GL43C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 4, arena.getSubBoxSsbo());
        GL43C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 5, crossVbo);
        GL43C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 6, crossDrawSsbo);

        expandCrossShader.bind();
        GL20C.glUniform3f(expandCrossShader.getUniformLocation("u_CameraPos"),
                (float) camPos.x, (float) camPos.y, (float) camPos.z);
        GL30C.glUniform1ui(expandCrossShader.getUniformLocation("u_MaxCrossQuads"), crossQuadCapacity);
        GL20C.glUniform1f(expandCrossShader.getUniformLocation("u_MinCrossDist"), 0.0f);
        GL20C.glUniform1f(expandCrossShader.getUniformLocation("u_LoadedExcludeDist"), effectiveShadowDist);
        GL20C.glUniform1f(expandCrossShader.getUniformLocation("u_MaxCrossDist"), effectiveShadowDist);
        GL20C.glUniform1i(expandCrossShader.getUniformLocation("u_Finalize"), 0);
        GL20C.glUniform1i(expandCrossShader.getUniformLocation("u_ShadowPass"), 1);
        GL20C.glUniform1i(expandCrossShader.getUniformLocation("u_FoliageEntityId"), IrisCompat.getFoliageBlockEntityId());
        GL20C.glUniform1i(expandCrossShader.getUniformLocation("u_EmissiveEntityId"), IrisCompat.getEmissiveBlockEntityId());
        GL20C.glUniform1i(expandCrossShader.getUniformLocation("u_SunShadowEnabled"), 0);
        FrustumHiZStage.uploadVanillaChunkMask(expandCrossShader, vanillaCoverage);

        GL15C.glBindBuffer(GL43C.GL_DISPATCH_INDIRECT_BUFFER, arena.getDrawCounterSsbo());
        GL43C.glDispatchComputeIndirect(4L);
        GL42C.glMemoryBarrier(GL43C.GL_SHADER_STORAGE_BARRIER_BIT);

        GL20C.glUniform1i(expandCrossShader.getUniformLocation("u_Finalize"), 1);
        GL43C.glDispatchCompute(1, 1, 1);

        GL15C.glBindBuffer(GL43C.GL_DISPATCH_INDIRECT_BUFFER, 0);
        GL42C.glMemoryBarrier(GL43C.GL_COMMAND_BARRIER_BIT
                | GL43C.GL_VERTEX_ATTRIB_ARRAY_BARRIER_BIT
                | GL43C.GL_SHADER_STORAGE_BARRIER_BIT);
        LodShaderProgram.unbind();
        recordShadowCapacityReadback();
        arena.bindStorageBuffers();

        if (zeroShadowCrossStreak >= 2) {
            return;
        }

        int prevDrawFbo = GL11C.glGetInteger(GL30C.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadFbo = GL11C.glGetInteger(GL30C.GL_READ_FRAMEBUFFER_BINDING);
        int prevVao = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
        int prevDrawIndirectBuf = GL11C.glGetInteger(GL40C.GL_DRAW_INDIRECT_BUFFER_BINDING);
        int prevActiveTex = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
        int prevTex0 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        int prevSampler0 = GL11C.glGetInteger(GL33C.GL_SAMPLER_BINDING);
        int prevShaderTex0 = RenderSystem.getShaderTexture(0);
        Matrix4f prevProj = new Matrix4f(RenderSystem.getProjectionMatrix());
        VertexSorting prevSorting = RenderSystem.getVertexSorting();
        boolean prevScissor = GL11C.glIsEnabled(GL11C.GL_SCISSOR_TEST);
        boolean prevDepthTest = GL11C.glIsEnabled(GL11C.GL_DEPTH_TEST);
        int prevDepthFunc = GL11C.glGetInteger(GL11C.GL_DEPTH_FUNC);
        boolean prevDepthMask = GL11C.glGetBoolean(GL11C.GL_DEPTH_WRITEMASK);
        boolean prevDepthClamp = GL11C.glIsEnabled(GL32C.GL_DEPTH_CLAMP);
        boolean prevCull = GL11C.glIsEnabled(GL11C.GL_CULL_FACE);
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

        Minecraft mc = Minecraft.getInstance();
        int atlasTexId = mc.getTextureManager().getTexture(InventoryMenu.BLOCK_ATLAS).getId();
        boolean shaderApplied = false;
        try {
            RenderSystem.activeTexture(GL13C.GL_TEXTURE0);
            RenderSystem.bindTexture(atlasTexId);
            RenderSystem.setShaderTexture(0, atlasTexId);

            shadowProjScratch.set(shadowProj);
            shadowModelViewScratch.set(shadowModelView);
            RenderSystem.setProjectionMatrix(shadowProjScratch, VertexSorting.DISTANCE_TO_ORIGIN);
            shadowCutout.setDefaultUniforms(VertexFormat.Mode.TRIANGLES, shadowModelViewScratch, shadowProjScratch, mc.getWindow());
            shadowCutout.apply();
            shaderApplied = true;
            if (shadowCutout.CHUNK_OFFSET != null) {
                shadowCutout.CHUNK_OFFSET.set(0.0f, 0.0f, 0.0f);
                shadowCutout.CHUNK_OFFSET.upload();
            }

            GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
            GL11C.glColorMask(true, true, true, true);
            GL11C.glEnable(GL11C.GL_DEPTH_TEST);
            GL11C.glDepthFunc(GL11C.GL_LEQUAL);
            GL11C.glDepthMask(true);
            GL11C.glEnable(GL32C.GL_DEPTH_CLAMP);
            GL11C.glDisable(GL11C.GL_CULL_FACE);

            RenderSystem.activeTexture(GL13C.GL_TEXTURE0);
            if (crossAtlasSampler != 0) {
                GL33C.glBindSampler(0, crossAtlasSampler);
            }

            GL30C.glBindVertexArray(crossVao);
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, crossDrawSsbo);
            GL40C.glDrawElementsIndirect(GL11C.GL_TRIANGLES, GL11C.GL_UNSIGNED_INT, DRAW_CMD_OFFSET);
            if (!loggedShadowOnce) {
                loggedShadowOnce = true;
                SeedgenLodMod.LOGGER.info("Iris DH LOD0 cross-foliage shadow pass active (maxShadowDist={})",
                        Math.round(maxShadowDist));
            }
        } finally {
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, prevDrawIndirectBuf);
            GL30C.glBindVertexArray(prevVao);
            RenderSystem.activeTexture(GL13C.GL_TEXTURE0);
            GL33C.glBindSampler(0, prevSampler0);
            if (shaderApplied) {
                shadowCutout.clear();
            }
            RenderSystem.activeTexture(GL13C.GL_TEXTURE0);
            RenderSystem.setShaderTexture(0, prevShaderTex0);
            RenderSystem.bindTexture(prevTex0);
            RenderSystem.activeTexture(prevActiveTex);
            RenderSystem.setProjectionMatrix(prevProj, prevSorting);
            GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
            GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, prevReadFbo);
            GL11C.glColorMask(prevColorMaskR, prevColorMaskG, prevColorMaskB, prevColorMaskA);
            if (prevScissor) GL11C.glEnable(GL11C.GL_SCISSOR_TEST); else GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
            if (prevDepthTest) GL11C.glEnable(GL11C.GL_DEPTH_TEST); else GL11C.glDisable(GL11C.GL_DEPTH_TEST);
            GL11C.glDepthFunc(prevDepthFunc);
            GL11C.glDepthMask(prevDepthMask);
            if (prevDepthClamp) GL11C.glEnable(GL32C.GL_DEPTH_CLAMP); else GL11C.glDisable(GL32C.GL_DEPTH_CLAMP);
            if (prevCull) GL11C.glEnable(GL11C.GL_CULL_FACE); else GL11C.glDisable(GL11C.GL_CULL_FACE);
        }
    }

    private void runDepthMergePass(
            int mode,
            int targetIrisDepthTex,
            int vanillaTex,
            int dhDepthTex,
            int combinedTex,
            int postCrossTex,
            float dhNear,
            float dhFar,
            float vanNear,
            float vanFar,
            int width,
            int height
    ) {
        if (depthUpdateFbo == 0) {
            depthUpdateFbo = GL30C.glGenFramebuffers();
            attachedDepthTex = 0;
            depthUpdateFboComplete = false;
        }
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, depthUpdateFbo);
        if (attachedDepthTex != targetIrisDepthTex) {
            GL30C.glFramebufferTexture2D(GL30C.GL_FRAMEBUFFER, GL30C.GL_DEPTH_ATTACHMENT, GL11C.GL_TEXTURE_2D, targetIrisDepthTex, 0);
            GL11C.glDrawBuffer(GL11C.GL_NONE);
            GL11C.glReadBuffer(GL11C.GL_NONE);
            attachedDepthTex = targetIrisDepthTex;
            depthUpdateFboComplete =
                    GL30C.glCheckFramebufferStatus(GL30C.GL_FRAMEBUFFER) == GL30C.GL_FRAMEBUFFER_COMPLETE;
        }
        if (!depthUpdateFboComplete) {
            return;
        }

        GL11C.glViewport(0, 0, width, height);
        RenderSystem.disableScissor();
        GL11C.glDisable(GL11C.GL_STENCIL_TEST);
        RenderSystem.colorMask(false, false, false, false);
        RenderSystem.disableBlend();
        RenderSystem.disableCull();
        RenderSystem.enableDepthTest();
        RenderSystem.depthFunc(GL11C.GL_ALWAYS);
        RenderSystem.depthMask(true);

        depthMergeShader.bind();
        GL20C.glUniform1i(depthMergeShader.getUniformLocation("u_Mode"), mode);
        GL20C.glUniform1f(depthMergeShader.getUniformLocation("u_DhNear"), dhNear);
        GL20C.glUniform1f(depthMergeShader.getUniformLocation("u_DhFar"), dhFar);
        GL20C.glUniform1f(depthMergeShader.getUniformLocation("u_VanNear"), vanNear);
        GL20C.glUniform1f(depthMergeShader.getUniformLocation("u_VanFar"), vanFar);

        RenderSystem.activeTexture(GL13C.GL_TEXTURE0);
        RenderSystem.bindTexture(vanillaTex);
        GL20C.glUniform1i(depthMergeShader.getUniformLocation("u_VanillaDepth"), 0);

        RenderSystem.activeTexture(GL13C.GL_TEXTURE1);
        RenderSystem.bindTexture(dhDepthTex);
        GL20C.glUniform1i(depthMergeShader.getUniformLocation("u_DhDepth"), 1);

        RenderSystem.activeTexture(GL13C.GL_TEXTURE2);
        RenderSystem.bindTexture(combinedTex);
        GL20C.glUniform1i(depthMergeShader.getUniformLocation("u_CombinedMaskDepth"), 2);

        RenderSystem.activeTexture(GL13C.GL_TEXTURE3);
        RenderSystem.bindTexture(postCrossTex);
        GL20C.glUniform1i(depthMergeShader.getUniformLocation("u_PostCrossDepth"), 3);

        GL30C.glBindVertexArray(emptyFsVao);
        GL11C.glDrawArrays(GL11C.GL_TRIANGLES, 0, 3);
        GL30C.glBindVertexArray(0);
        LodShaderProgram.unbind();
        RenderSystem.activeTexture(GL13C.GL_TEXTURE0);
        RenderSystem.colorMask(true, true, true, true);
    }

    private boolean syncVao(int sharedEbo) {
        VertexFormat terrainFormat = IrisCompat.getTerrainVertexFormat();
        if (terrainFormat == null || terrainFormat.getVertexSize() != TERRAIN_STRIDE_BYTES) {
            return false;
        }
        if (crossVao != 0 && terrainFormat == builtTerrainFormat && sharedEbo == sharedEboId) {
            return true;
        }
        if (crossVao != 0) {
            GL30C.glDeleteVertexArrays(crossVao);
        }
        int prevVao = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
        int vao = GL30C.glGenVertexArrays();
        GL30C.glBindVertexArray(vao);
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, crossVbo);
        terrainFormat.setupBufferState();
        GL15C.glBindBuffer(GL15C.GL_ELEMENT_ARRAY_BUFFER, sharedEbo);
        GL30C.glBindVertexArray(prevVao);
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);
        crossVao = vao;
        builtTerrainFormat = terrainFormat;
        sharedEboId = sharedEbo;
        return true;
    }

    private void pollCapacityFeedback(int sharedEbo) {
        long maxCameraNeeded = 0L;
        long maxShadowNeeded = 0L;
        boolean anyCameraSignaled = false;
        for (int i = 0; i < 2; i++) {
            long fence = readbackFences[i];
            if (fence == 0L) {
                continue;
            }
            int status = GL32C.glClientWaitSync(fence, 0, 0L);
            if (status == GL32C.GL_ALREADY_SIGNALED || status == GL32C.GL_CONDITION_SATISFIED) {
                GL32C.glDeleteSync(fence);
                readbackFences[i] = 0L;
                if (readbackScratch != null && readbackBuffers[i] != 0) {
                    GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, readbackBuffers[i]);
                    readbackScratch.clear();
                    GL15C.glGetBufferSubData(GL31C.GL_COPY_READ_BUFFER, 0L, readbackScratch);
                    GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, 0);
                    maxCameraNeeded = Math.max(maxCameraNeeded, Integer.toUnsignedLong(readbackScratch.getInt(0)));
                    anyCameraSignaled = true;
                }
            }
        }
        boolean anyShadowSignaled = false;
        if (shadowReadbackFence != 0L) {
            int status = GL32C.glClientWaitSync(shadowReadbackFence, 0, 0L);
            if (status == GL32C.GL_ALREADY_SIGNALED || status == GL32C.GL_CONDITION_SATISFIED) {
                GL32C.glDeleteSync(shadowReadbackFence);
                shadowReadbackFence = 0L;
                if (readbackScratch != null && shadowReadbackBuffer != 0) {
                    GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, shadowReadbackBuffer);
                    readbackScratch.clear();
                    GL15C.glGetBufferSubData(GL31C.GL_COPY_READ_BUFFER, 0L, readbackScratch);
                    GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, 0);
                    maxShadowNeeded = Integer.toUnsignedLong(readbackScratch.getInt(0));
                    anyShadowSignaled = true;
                }
            }
        }
        if (anyCameraSignaled) {
            zeroCrossStreak = (maxCameraNeeded == 0L) ? Math.min(8, zeroCrossStreak + 1) : 0;
        }
        if (anyShadowSignaled) {
            zeroShadowCrossStreak = (maxShadowNeeded == 0L) ? Math.min(8, zeroShadowCrossStreak + 1) : 0;
        }
        long maxNeeded = Math.max(maxCameraNeeded, maxShadowNeeded);
        if (maxNeeded > crossQuadCapacity && crossQuadCapacity < MAX_CROSS_QUADS_LIMIT) {
            int nextCap = Math.min(MAX_CROSS_QUADS_LIMIT, Math.max(crossQuadCapacity * 2, (int) (maxNeeded + 8192L)));
            if (crossVbo != 0) {
                GL15C.glDeleteBuffers(crossVbo);
            }
            crossVbo = ExpandedQuadArena.allocateDeviceLocalVbo((long) nextCap * 4L * TERRAIN_STRIDE_BYTES);
            crossQuadCapacity = nextCap;
            if (crossVao != 0) {
                GL30C.glDeleteVertexArrays(crossVao);
                crossVao = 0;
            }
            SeedgenLodMod.LOGGER.info("Expanded DH cross-foliage buffer to {} quads (cam={}, shadow={})",
                    crossQuadCapacity, maxCameraNeeded, maxShadowNeeded);
        }
        sharedEboId = sharedEbo;
    }

    private void recordAsyncCapacityReadback() {
        int slot = readbackSlot;
        readbackSlot = 1 - slot;
        if (readbackFences[slot] != 0L) {
            return;
        }
        GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, crossDrawSsbo);
        GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, readbackBuffers[slot]);
        GL31C.glCopyBufferSubData(GL31C.GL_COPY_READ_BUFFER, GL31C.GL_COPY_WRITE_BUFFER, 0L, 0L, 4L);
        GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, 0);
        GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, 0);
        readbackFences[slot] = GL32C.glFenceSync(GL32C.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
    }

    private void recordShadowCapacityReadback() {
        if (shadowReadbackFence != 0L || shadowReadbackBuffer == 0) {
            return;
        }
        GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, crossDrawSsbo);
        GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, shadowReadbackBuffer);
        GL31C.glCopyBufferSubData(GL31C.GL_COPY_READ_BUFFER, GL31C.GL_COPY_WRITE_BUFFER, 0L, 0L, 4L);
        GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, 0);
        GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, 0);
        shadowReadbackFence = GL32C.glFenceSync(GL32C.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
    }

    private static void logRuntimeClipmapState(int progId) {
        int enabledLoc = GL20C.glGetUniformLocation(progId, "u_SeedgenShadowEnabled");
        int nearLoc = GL20C.glGetUniformLocation(progId, "u_SeedgenShadowNear");
        int nearSpanLoc = GL20C.glGetUniformLocation(progId, "u_SeedgenNearSpan");
        int enabledVal = enabledLoc >= 0 ? GL20C.glGetUniformi(progId, enabledLoc) : -1;
        int nearUnit = nearLoc >= 0 ? GL20C.glGetUniformi(progId, nearLoc) : -1;
        float nearSpan = nearSpanLoc >= 0 ? GL20C.glGetUniformf(progId, nearSpanLoc) : -1.0f;
        int boundTex = -1;
        if (nearUnit >= 0) {
            int prevActive = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + nearUnit);
            boundTex = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
            GL13C.glActiveTexture(prevActive);
        }
        SeedgenLodMod.LOGGER.info(
                "Iris DH LOD0 cross-foliage runtime clipmap state (prog={}, enabled={}, nearUnit={}, boundNearTex={}, expectedNearTex={}, nearSpan={})",
                progId, enabledVal, nearUnit, boundTex, ShadowResources.getVisNearTexId(), nearSpan);
    }

    private boolean ensureDepthTargets(int w, int h, int fmt) {
        if (savedVanillaDepthTex != 0 && w == depthWidth && h == depthHeight && fmt == depthFormat) {
            return true;
        }
        releaseDepthTargets();
        savedVanillaDepthTex = GlTextureUtils.createMatchingDepthTexture(w, h, fmt);
        combinedMaskDepthTex = GlTextureUtils.createMatchingDepthTexture(w, h, fmt);
        postCrossDepthTex = GlTextureUtils.createMatchingDepthTexture(w, h, fmt);
        depthWidth = w;
        depthHeight = h;
        depthFormat = fmt;
        return savedVanillaDepthTex != 0 && combinedMaskDepthTex != 0 && postCrossDepthTex != 0;
    }

    private void releaseDepthTargets() {
        if (savedVanillaDepthTex != 0) { GL11C.glDeleteTextures(savedVanillaDepthTex); savedVanillaDepthTex = 0; }
        if (combinedMaskDepthTex != 0) { GL11C.glDeleteTextures(combinedMaskDepthTex); combinedMaskDepthTex = 0; }
        if (postCrossDepthTex != 0) { GL11C.glDeleteTextures(postCrossDepthTex); postCrossDepthTex = 0; }
        if (depthUpdateFbo != 0) { GL30C.glDeleteFramebuffers(depthUpdateFbo); depthUpdateFbo = 0; }
        attachedDepthTex = 0;
        depthUpdateFboComplete = false;
        depthWidth = 0;
        depthHeight = 0;
        depthFormat = 0;
        cachedIrisDepthTex = 0;
        zeroCrossStreak = 0;
        zeroShadowCrossStreak = 0;
    }

    void destroy() {
        releaseDepthTargets();
        for (int i = 0; i < 2; i++) {
            if (readbackFences[i] != 0L) { GL32C.glDeleteSync(readbackFences[i]); readbackFences[i] = 0L; }
            if (readbackBuffers[i] != 0) { GL15C.glDeleteBuffers(readbackBuffers[i]); readbackBuffers[i] = 0; }
        }
        if (shadowReadbackFence != 0L) { GL32C.glDeleteSync(shadowReadbackFence); shadowReadbackFence = 0L; }
        if (shadowReadbackBuffer != 0) { GL15C.glDeleteBuffers(shadowReadbackBuffer); shadowReadbackBuffer = 0; }
        if (zeroDrawBuffer != null) { MemoryUtil.memFree(zeroDrawBuffer); zeroDrawBuffer = null; }
        if (readbackScratch != null) { MemoryUtil.memFree(readbackScratch); readbackScratch = null; }
        if (expandCrossShader != null) { expandCrossShader.destroy(); expandCrossShader = null; }
        if (expandCutoutModelShader != null) { expandCutoutModelShader.destroy(); expandCutoutModelShader = null; }
        if (depthMergeShader != null) { depthMergeShader.destroy(); depthMergeShader = null; }
        if (crossVao != 0) { GL30C.glDeleteVertexArrays(crossVao); crossVao = 0; }
        if (crossVbo != 0) { GL15C.glDeleteBuffers(crossVbo); crossVbo = 0; }
        if (crossDrawSsbo != 0) { GL15C.glDeleteBuffers(crossDrawSsbo); crossDrawSsbo = 0; }
        if (emptyFsVao != 0) { GL30C.glDeleteVertexArrays(emptyFsVao); emptyFsVao = 0; }
        if (crossAtlasSampler != 0) { GL33C.glDeleteSamplers(crossAtlasSampler); crossAtlasSampler = 0; }
        builtTerrainFormat = null;
        sharedEboId = 0;
    }
}

