package dev.seedgenlod.render.common;

import dev.seedgenlod.lod.VanillaChunkCoverage;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.opengl.GL42C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.system.MemoryUtil;

import java.nio.FloatBuffer;

/**
 * Shared GPU frustum culling and Hi-Z occlusion pyramid stage ({@code cull.comp} +
 * {@code hiz_downsample.comp}). Pure {@code render.common} with zero mod-compat dependencies.
 */
public final class FrustumHiZStage {
    private LodShaderProgram cullShader;
    private LodShaderProgram hiZShader;

    private final Matrix4f prevViewProj = new Matrix4f();
    private Vec3 prevCamPos = Vec3.ZERO;
    private FloatBuffer mat4Scratch = MemoryUtil.memAllocFloat(16);

    private int hiZTex = 0;
    private int hiZWidth = 0;
    private int hiZHeight = 0;
    private int hiZMipCount = 0;
    private int hiZSrcW = 0;
    private int hiZSrcH = 0;
    private boolean hiZValid = false;

    public void init() {
        if (mat4Scratch == null) {
            mat4Scratch = MemoryUtil.memAllocFloat(16);
        }
        cullShader = LodShaderProgram.createCompute("/assets/seedgenlod/shaders/common/cull.comp");
        hiZShader = LodShaderProgram.createCompute("/assets/seedgenlod/shaders/common/hiz_downsample.comp");
    }

    public boolean isReady() {
        return cullShader != null;
    }

    public void invalidateHiZ() {
        hiZValid = false;
    }

    public void invalidateIfMovedFar(Vec3 camPos) {
        if (camPos.distanceToSqr(prevCamPos) > 576.0) {
            hiZValid = false;
        }
    }

    public void runFrustumCull(
            LodGpuArena arena,
            LodGpuProfiler gpuProfiler,
            Vec3 camPos,
            float vanillaCutoffBlocks,
            float maxLodDistBlocks,
            int sectionCount,
            Vector4f[] planes,
            boolean allowHiZ,
            float hiZRenderScale
    ) {
        runFrustumCull(
                arena, gpuProfiler, camPos, vanillaCutoffBlocks, maxLodDistBlocks,
                sectionCount, planes, allowHiZ, hiZRenderScale, null);
    }

    public void runFrustumCull(
            LodGpuArena arena,
            LodGpuProfiler gpuProfiler,
            Vec3 camPos,
            float vanillaCutoffBlocks,
            float maxLodDistBlocks,
            int sectionCount,
            Vector4f[] planes,
            boolean allowHiZ,
            float hiZRenderScale,
            @Nullable VanillaChunkCoverage vanillaCoverage
    ) {
        runFrustumCull(
                arena, gpuProfiler, camPos, vanillaCutoffBlocks, maxLodDistBlocks, 0.0f,
                sectionCount, planes, allowHiZ, hiZRenderScale, vanillaCoverage);
    }

    public void runFrustumCull(
            LodGpuArena arena,
            LodGpuProfiler gpuProfiler,
            Vec3 camPos,
            float vanillaCutoffBlocks,
            float maxLodDistBlocks,
            float modelMaxDistBlocks,
            int sectionCount,
            Vector4f[] planes,
            boolean allowHiZ,
            float hiZRenderScale,
            @Nullable VanillaChunkCoverage vanillaCoverage
    ) {
        runFrustumCull(
                arena, gpuProfiler, camPos, vanillaCutoffBlocks, 0.0f, maxLodDistBlocks, modelMaxDistBlocks,
                sectionCount, planes, allowHiZ, hiZRenderScale, vanillaCoverage);
    }

    public void runFrustumCull(
            LodGpuArena arena,
            LodGpuProfiler gpuProfiler,
            Vec3 camPos,
            float vanillaCutoffBlocks,
            float vanillaVertCutoffBlocks,
            float maxLodDistBlocks,
            float modelMaxDistBlocks,
            int sectionCount,
            Vector4f[] planes,
            boolean allowHiZ,
            float hiZRenderScale,
            @Nullable VanillaChunkCoverage vanillaCoverage
    ) {
        gpuProfiler.beginPass(LodGpuProfiler.Pass.CULL);
        runFrustumCullForPlanes(
                arena, camPos, vanillaCutoffBlocks, vanillaVertCutoffBlocks, maxLodDistBlocks, modelMaxDistBlocks,
                sectionCount, planes, allowHiZ, hiZRenderScale, vanillaCoverage, false);
        gpuProfiler.endPass();
        gpuProfiler.recordCounterReadback(arena.getDrawCounterSsbo());
    }

    public void runFrustumCullForPlanes(
            LodGpuArena arena,
            Vec3 camPos,
            float vanillaCutoffBlocks,
            float maxLodDistBlocks,
            int sectionCount,
            Vector4f[] planes,
            boolean allowHiZ,
            float hiZRenderScale
    ) {
        runFrustumCullForPlanes(
                arena, camPos, vanillaCutoffBlocks, maxLodDistBlocks,
                sectionCount, planes, allowHiZ, hiZRenderScale, null);
    }

    public void runFrustumCullForPlanes(
            LodGpuArena arena,
            Vec3 camPos,
            float vanillaCutoffBlocks,
            float maxLodDistBlocks,
            int sectionCount,
            Vector4f[] planes,
            boolean allowHiZ,
            float hiZRenderScale,
            @Nullable VanillaChunkCoverage vanillaCoverage
    ) {
        runFrustumCullForPlanes(
                arena, camPos, vanillaCutoffBlocks, maxLodDistBlocks, 0.0f,
                sectionCount, planes, allowHiZ, hiZRenderScale, vanillaCoverage);
    }

    public void runFrustumCullForPlanes(
            LodGpuArena arena,
            Vec3 camPos,
            float vanillaCutoffBlocks,
            float maxLodDistBlocks,
            float modelMaxDistBlocks,
            int sectionCount,
            Vector4f[] planes,
            boolean allowHiZ,
            float hiZRenderScale,
            @Nullable VanillaChunkCoverage vanillaCoverage
    ) {
        runFrustumCullForPlanes(
                arena, camPos, vanillaCutoffBlocks, maxLodDistBlocks, modelMaxDistBlocks,
                sectionCount, planes, allowHiZ, hiZRenderScale, vanillaCoverage, false);
    }

    public void runFrustumCullForPlanes(
            LodGpuArena arena,
            Vec3 camPos,
            float vanillaCutoffBlocks,
            float maxLodDistBlocks,
            float modelMaxDistBlocks,
            int sectionCount,
            Vector4f[] planes,
            boolean allowHiZ,
            float hiZRenderScale,
            @Nullable VanillaChunkCoverage vanillaCoverage,
            boolean strictBorderCull
    ) {
        runFrustumCullForPlanes(
                arena, camPos, vanillaCutoffBlocks, 0.0f, maxLodDistBlocks, modelMaxDistBlocks,
                sectionCount, planes, allowHiZ, hiZRenderScale, vanillaCoverage, strictBorderCull);
    }

    public void runFrustumCullForPlanes(
            LodGpuArena arena,
            Vec3 camPos,
            float vanillaCutoffBlocks,
            float vanillaVertCutoffBlocks,
            float maxLodDistBlocks,
            float modelMaxDistBlocks,
            int sectionCount,
            Vector4f[] planes,
            boolean allowHiZ,
            float hiZRenderScale,
            @Nullable VanillaChunkCoverage vanillaCoverage,
            boolean strictBorderCull
    ) {
        arena.resetDrawCounter();
        arena.bindStorageBuffers();

        boolean useHiZ = allowHiZ && hiZValid && hiZTex != 0 && hiZShader != null;
        int prevActive = 0;
        int prevTex3 = 0;
        int prevSampler3 = 0;
        if (useHiZ) {
            prevActive = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE3);
            prevTex3 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
            prevSampler3 = GL11C.glGetInteger(GL33C.GL_SAMPLER_BINDING);
            GL13C.glActiveTexture(prevActive);
        }
        try {
            cullShader.bind();
            GL20C.glUniform1i(cullShader.getUniformLocation("u_SectionCount"), sectionCount);
            GL20C.glUniform3f(cullShader.getUniformLocation("u_CameraPos"), (float) camPos.x, (float) camPos.y, (float) camPos.z);
            for (int i = 0; i < 6; i++) {
                Vector4f p = planes[i];
                GL20C.glUniform4f(cullShader.getUniformLocation("u_FrustumPlanes[" + i + "]"), p.x, p.y, p.z, p.w);
            }
            GL20C.glUniform1f(cullShader.getUniformLocation("u_VanillaCutoffSq"), vanillaCutoffBlocks);
            GL20C.glUniform1f(cullShader.getUniformLocation("u_MaxLodDistSq"), maxLodDistBlocks);
            int modelMaxLoc = cullShader.getUniformLocation("u_ModelMaxDist");
            if (modelMaxLoc >= 0) {
                GL20C.glUniform1f(modelMaxLoc, modelMaxDistBlocks);
            }
            int strictLoc = cullShader.getUniformLocation("u_StrictVanillaShadowCull");
            if (strictLoc >= 0) {
                GL20C.glUniform1i(strictLoc, strictBorderCull ? 1 : 0);
            }
            uploadVanillaChunkMask(cullShader, vanillaCoverage);
            int vertCutoffLoc = cullShader.getUniformLocation("u_VanillaVertCutoff");
            if (vertCutoffLoc >= 0) {
                GL20C.glUniform1f(vertCutoffLoc, vanillaVertCutoffBlocks);
            }

            GL20C.glUniform1i(cullShader.getUniformLocation("u_HiZEnabled"), useHiZ ? 1 : 0);
            if (useHiZ) {
                uploadMat4(cullShader.getUniformLocation("u_PrevViewProj"), prevViewProj);
                GL20C.glUniform3f(cullShader.getUniformLocation("u_PrevCameraPos"),
                        (float) prevCamPos.x, (float) prevCamPos.y, (float) prevCamPos.z);
                GL13C.glActiveTexture(GL13C.GL_TEXTURE3);
                GL33C.glBindSampler(3, 0);
                GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, hiZTex);
                GL20C.glUniform1i(cullShader.getUniformLocation("u_HiZTex"), 3);
                GL20C.glUniform2i(cullShader.getUniformLocation("u_HiZSize"), hiZWidth, hiZHeight);
                GL20C.glUniform1i(cullShader.getUniformLocation("u_HiZMaxLevel"), Math.max(0, hiZMipCount - 1));
                GL20C.glUniform1f(cullShader.getUniformLocation("u_HiZRenderScale"), hiZRenderScale);
            }

            int groups = (sectionCount + 63) / 64;
            GL43C.glDispatchCompute(groups, 1, 1);
            GL42C.glMemoryBarrier(
                    GL42C.GL_COMMAND_BARRIER_BIT
                            | GL43C.GL_SHADER_STORAGE_BARRIER_BIT
                            | GL42C.GL_BUFFER_UPDATE_BARRIER_BIT);
        } finally {
            LodShaderProgram.unbind();
            if (useHiZ) {
                GL13C.glActiveTexture(GL13C.GL_TEXTURE3);
                GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex3);
                GL33C.glBindSampler(3, prevSampler3);
                GL13C.glActiveTexture(prevActive);
            }
        }
    }

    public void buildHiZPyramid(LodGpuProfiler gpuProfiler, int depthTex, int srcW, int srcH, Matrix4f vp, Vec3 camPos) {
        buildHiZPyramid(gpuProfiler, depthTex, srcW, srcH, vp, camPos, 0, 1.0f, 4096.0f, 0.05f, 384.0f);
    }

    /**
     * Builds the conservative MAX Hi-Z depth pyramid from {@code depthTex}. When
     * {@code vanillaDepthTex > 0} (DH-compat mode where {@code DhDepthMaskPass} mode 1 resets
     * vanilla-covered pixels to {@code 1.0}), pass 0 reprojects solid vanilla terrain depth into
     * DH's {@code [dhNear, dhFar]} space so closer vanilla hills and walls keep occluding distant
     * LODs instead of punching {@code 1.0} sky holes into the pyramid.
     */
    public void buildHiZPyramid(
            LodGpuProfiler gpuProfiler,
            int depthTex,
            int srcW,
            int srcH,
            Matrix4f vp,
            Vec3 camPos,
            int vanillaDepthTex,
            float dhNear,
            float dhFar,
            float vanNear,
            float vanFar
    ) {
        if (hiZShader == null || depthTex <= 0 || srcW < 4 || srcH < 4) {
            return;
        }
        int prevActive = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
        int prevTex0 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        int prevSampler0 = GL11C.glGetInteger(GL33C.GL_SAMPLER_BINDING);
        boolean useVanillaDepth = vanillaDepthTex > 0
                && Float.isFinite(dhNear) && Float.isFinite(dhFar) && dhNear > 0.0f && dhFar > dhNear
                && Float.isFinite(vanNear) && Float.isFinite(vanFar) && vanNear > 0.0f && vanFar > vanNear;
        int prevTex1 = 0;
        int prevSampler1 = 0;
        if (useVanillaDepth) {
            GL13C.glActiveTexture(GL13C.GL_TEXTURE1);
            prevTex1 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
            prevSampler1 = GL11C.glGetInteger(GL33C.GL_SAMPLER_BINDING);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
        }
        boolean passBegun = false;
        try {
            if (!ensureHiZTarget(srcW, srcH)) {
                return;
            }
            gpuProfiler.beginPass(LodGpuProfiler.Pass.HIZ);
            passBegun = true;
            GL42C.glMemoryBarrier(GL42C.GL_TEXTURE_FETCH_BARRIER_BIT | GL42C.GL_FRAMEBUFFER_BARRIER_BIT);

            hiZShader.bind();
            GL20C.glUniform1i(hiZShader.getUniformLocation("u_DepthSrc"), 0);
            int hasVanLoc = hiZShader.getUniformLocation("u_HasVanillaDepth");
            if (hasVanLoc >= 0) {
                GL20C.glUniform1i(hasVanLoc, useVanillaDepth ? 1 : 0);
            }
            if (useVanillaDepth) {
                GL13C.glActiveTexture(GL13C.GL_TEXTURE1);
                GL33C.glBindSampler(1, 0);
                GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, vanillaDepthTex);
                GL20C.glUniform1i(hiZShader.getUniformLocation("u_VanillaDepthSrc"), 1);
                GL20C.glUniform1f(hiZShader.getUniformLocation("u_DhNear"), dhNear);
                GL20C.glUniform1f(hiZShader.getUniformLocation("u_DhFar"), dhFar);
                GL20C.glUniform1f(hiZShader.getUniformLocation("u_VanNear"), vanNear);
                GL20C.glUniform1f(hiZShader.getUniformLocation("u_VanFar"), vanFar);
                GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
            }

            // Mip 0: copy & downsample full-res opaque depth to half-res R32F Hi-Z base
            GL33C.glBindSampler(0, 0);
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

            prevViewProj.set(vp);
            prevCamPos = camPos;
            hiZValid = true;
        } finally {
            GL42C.glBindImageTexture(0, 0, 0, false, 0, GL15C.GL_READ_ONLY, GL30C.GL_R32F);
            LodShaderProgram.unbind();
            if (useVanillaDepth) {
                GL13C.glActiveTexture(GL13C.GL_TEXTURE1);
                GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex1);
                GL33C.glBindSampler(1, prevSampler1);
            }
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex0);
            GL33C.glBindSampler(0, prevSampler0);
            GL13C.glActiveTexture(prevActive);
            if (passBegun) {
                gpuProfiler.endPass();
            }
        }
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

    public static void uploadVanillaChunkMask(
            LodShaderProgram shader,
            @Nullable VanillaChunkCoverage vanillaCoverage
    ) {
        int enabledLoc = shader.getUniformLocation("u_VanillaMaskEnabled");
        if (enabledLoc < 0) {
            return;
        }
        if (vanillaCoverage != null && vanillaCoverage.isActive()) {
            GL20C.glUniform1i(enabledLoc, 1);
            int originLoc = shader.getUniformLocation("u_VanillaMaskOrigin");
            if (originLoc >= 0) {
                GL20C.glUniform2i(originLoc, vanillaCoverage.getOriginChunkX(), vanillaCoverage.getOriginChunkZ());
            }
            int maskLoc = shader.getUniformLocation("u_VanillaChunkMask");
            if (maskLoc >= 0) {
                GL30C.glUniform1uiv(maskLoc, vanillaCoverage.getMaskWords());
            }
            int loadedLoc = shader.getUniformLocation("u_VanillaLoadedMask");
            if (loadedLoc >= 0) {
                GL30C.glUniform1uiv(loadedLoc, vanillaCoverage.getLoadedWords());
            }
        } else {
            GL20C.glUniform1i(enabledLoc, 0);
        }
        int vertCutoffLoc = shader.getUniformLocation("u_VanillaVertCutoff");
        if (vertCutoffLoc >= 0) {
            GL20C.glUniform1f(vertCutoffLoc, vanillaCoverage != null ? vanillaCoverage.getVerticalCutoffBlocks() : 0.0f);
        }
    }

    private void uploadMat4(int location, Matrix4f mat) {
        mat4Scratch.clear();
        mat.get(mat4Scratch);
        GL20C.glUniformMatrix4fv(location, false, mat4Scratch);
    }

    public void destroy() {
        if (cullShader != null) { cullShader.destroy(); cullShader = null; }
        if (hiZShader != null) { hiZShader.destroy(); hiZShader = null; }
        if (hiZTex != 0) { GL11C.glDeleteTextures(hiZTex); hiZTex = 0; }
        if (mat4Scratch != null) {
            MemoryUtil.memFree(mat4Scratch);
            mat4Scratch = null;
        }
        hiZValid = false;
    }
}

