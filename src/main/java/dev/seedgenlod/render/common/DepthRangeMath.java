package dev.seedgenlod.render.common;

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

    /**
     * Exact 1:1 depth reprojection from extended LOD [lodNear..lodFar] to Vanilla [vanNear..vanFar]
     * without far-horizon compression (mirrors {@code vanilla/lod_depth_merge.frag}).
     * Returns {@code 1.0f} (sky / discard) for LODs beyond vanilla's far plane so closer vanilla
     * clouds render cleanly in front of distant mountains while nearer LODs occlude clouds behind them.
     */
    public static float reprojectLodDepthExactToVanilla(
            float lodDepth, float lodNear, float lodFar, float vanNear, float vanFar
    ) {
        if (lodDepth <= 0.000001f || lodDepth >= 0.999999f) {
            return 1.0f;
        }
        float denom = Math.max(1e-6f, lodFar - lodDepth * (lodFar - lodNear));
        float linDist = (lodNear * lodFar) / denom;
        if (linDist >= vanFar * 0.9995f) {
            return 1.0f;
        }
        float clampedDist = Math.max(vanNear * 1.001f, linDist);
        float vanDepth = 1.0f - (vanNear * (vanFar - clampedDist)) / (clampedDist * (vanFar - vanNear));
        return Math.max(0.0f, Math.min(0.999999f, vanDepth));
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
