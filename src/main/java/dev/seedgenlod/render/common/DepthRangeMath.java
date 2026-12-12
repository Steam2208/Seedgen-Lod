package dev.seedgenlod.render.common;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexSorting;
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

/** Pure depth-range / buffer-capacity math for extended LOD projections (no GL, no mod state). */
public final class DepthRangeMath {
    public static final float MAX_SHADER_DEPTH_FAR = 12288.0f;
    public static final float SKY_SAFE_MAX_DEPTH_MARGIN = 3.0e-6f;

    private DepthRangeMath() {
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

    public static int computeEffectiveIrisFarBlocks(int vanillaBlocks, int lodDistBlocks, boolean enabled) {
        if (!enabled || lodDistBlocks <= vanillaBlocks) {
            return vanillaBlocks;
        }
        float vanFar = computeExtendedShaderDepthFar(vanillaBlocks * 4.0f, lodDistBlocks, true);
        float cMax = computeCompressedMaxDist(0.05f, vanFar);
        return Math.max(vanillaBlocks, Math.min(lodDistBlocks, Math.round(cMax * 0.98f)));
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
}
