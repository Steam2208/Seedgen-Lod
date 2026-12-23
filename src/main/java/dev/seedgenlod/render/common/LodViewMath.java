package dev.seedgenlod.render.common;

import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector4f;

/** Pure LOD view/ring/occlusion math (no GL, no state). */
public final class LodViewMath {
    public static final float BASE_TAN_HALF_FOV_M11 = 1.428148f; // 1 / tan(35 deg) -> 70 deg reference FOV

    private LodViewMath() {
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

    /**
     * Checks whether a chunk column's surface vertical span {@code [surfaceMinY, surfaceMaxY]}
     * lies within vanilla/Sodium's cylindrical and far-plane 3D render distance from {@code cam}.
     */
    public static boolean isChunkColumnInVanillaRenderRange(
            double camX,
            double camY,
            double camZ,
            int chunkX,
            int chunkZ,
            int surfaceMinY,
            int surfaceMaxY,
            double maxHorizDistBlocks,
            double maxVertDistBlocks,
            double maxDepthFarBlocks
    ) {
        double minX = chunkX * 16.0;
        double maxX = minX + 16.0;
        double minZ = chunkZ * 16.0;
        double maxZ = minZ + 16.0;
        double dx = camX < minX ? (minX - camX) : (camX > maxX ? (camX - maxX) : 0.0);
        double dz = camZ < minZ ? (minZ - camZ) : (camZ > maxZ ? (camZ - maxZ) : 0.0);
        if (dx * dx + dz * dz > maxHorizDistBlocks * maxHorizDistBlocks) {
            return false;
        }
        double loY = Math.min(surfaceMinY, surfaceMaxY);
        double hiY = Math.max(surfaceMinY, surfaceMaxY);
        double dy = camY < loY ? (loY - camY) : (camY > hiY ? (camY - hiY) : 0.0);
        if (dy > maxVertDistBlocks) {
            return false;
        }
        return maxDepthFarBlocks <= 0.0 || (dx * dx + dy * dy + dz * dz) <= maxDepthFarBlocks * maxDepthFarBlocks;
    }

    /**
     * Resolves a safe vertical cutoff when at least one vanilla-covered chunk has an air-separated
     * lower terrain layer (e.g. ground under a floating island) that is unbuilt or beyond vanilla's
     * vertical render range. Places the cutoff strictly between the farthest upper-layer extent
     * ({@code maxUpperVertDist}) and the closest unrendered lower layer ({@code minUnbuiltLowerVertDist})
     * so vanilla floating islands never overlap LODs while ground holes below them close cleanly.
     */
    public static float resolveLowerGapVerticalCutoff(
            boolean hasUnrenderedLowerLayer,
            float maxUpperVertDist,
            float minUnbuiltLowerVertDist,
            float safeVanillaVertDist
    ) {
        if (!hasUnrenderedLowerLayer || !Float.isFinite(safeVanillaVertDist) || safeVanillaVertDist <= 0.0f) {
            return 0.0f;
        }
        float safeMax = Math.max(24.0f, safeVanillaVertDist);
        if (Float.isFinite(minUnbuiltLowerVertDist)
                && minUnbuiltLowerVertDist > maxUpperVertDist + 8.0f) {
            float mid = 0.5f * (Math.max(0.0f, maxUpperVertDist) + minUnbuiltLowerVertDist);
            return Math.max(24.0f, Math.min(safeMax, mid));
        }
        return safeMax;
    }
}
