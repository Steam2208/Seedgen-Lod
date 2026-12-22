package dev.seedgenlod.lod;

import javax.annotation.Nullable;

/**
 * Stage 8.2: Resolves the distant 3D world focus coordinate under the player's crosshair
 * during spyglass / extreme zoom and maintains a short eviction-protection pin.
 */
public final class GazeFocusTracker {
    public static final float BASE_TAN_HALF_FOV_M11 = 1.428148f; // 70 deg reference FOV
    public static final float MIN_ZOOM_RATIO_FOR_FOCUS = 2.2f;
    public static final long POST_ZOOM_PIN_GRACE_MS = 7_000L;
    public static final long RAYMARCH_INTERVAL_MS = 160L;
    public static final long AIM_DWELL_FOR_LOD0_MS = 80L;
    public static final double AIM_DEADBAND_BLOCKS = 32.0;

    @FunctionalInterface
    public interface HeightSampler {
        int sampleHeight(int wx, int wz);
    }

    private volatile LodQuadTree.FocusTarget activeFocus = LodQuadTree.FocusTarget.INACTIVE;
    private volatile int pinnedChunkX;
    private volatile int pinnedChunkZ;
    private volatile int pinnedRadiusChunks;
    private volatile long pinExpiresAtMs;
    private volatile boolean zoomActiveNow;

    private long lastRaymarchMs = 0L;
    private double lastRayLookX = 0.0;
    private double lastRayLookY = 0.0;
    private double lastRayLookZ = 0.0;
    private double[] lastHit = null;
    private long stableAimStartMs = 0L;
    private double anchorX = Double.NaN;
    private double anchorZ = Double.NaN;

    public static boolean isZoomActive(boolean isScoping, float projM11) {
        if (isScoping) {
            return true;
        }
        return Float.isFinite(projM11) && (projM11 / BASE_TAN_HALF_FOV_M11) >= MIN_ZOOM_RATIO_FOR_FOCUS;
    }

    public static float computeZoomFactor(boolean isScoping, float projM11) {
        float ratio = Float.isFinite(projM11) ? (projM11 / BASE_TAN_HALF_FOV_M11) : 1.0f;
        if (isScoping) {
            return Math.max(8.0f, ratio);
        }
        return Math.max(1.0f, ratio);
    }

    /**
     * Marches along the camera gaze ray until intersecting sampled terrain height, with binary refinement.
     * Returns null when looking into open sky above terrain.
     */
    @Nullable
    public static double[] raymarchTerrainPoint(
            double camX, double camY, double camZ,
            float lookX, float lookY, float lookZ,
            float maxDistBlocks,
            @Nullable HeightSampler sampler
    ) {
        return raymarchTerrainPoint(camX, camY, camZ, lookX, lookY, lookZ, maxDistBlocks, -64, sampler);
    }

    /**
     * Marches along the camera gaze ray until intersecting sampled terrain height, bounded dynamically
     * by {@code maxDistBlocks} and {@code minWorldY}.
     */
    @Nullable
    public static double[] raymarchTerrainPoint(
            double camX, double camY, double camZ,
            float lookX, float lookY, float lookZ,
            float maxDistBlocks,
            int minWorldY,
            @Nullable HeightSampler sampler
    ) {
        double len = Math.sqrt((double) lookX * lookX + (double) lookY * lookY + (double) lookZ * lookZ);
        if (len < 1e-5 || sampler == null) {
            return null;
        }
        double dx = lookX / len;
        double dy = lookY / len;
        double dz = lookZ / len;
        if (dy > 0.35) {
            return null;
        }

        double maxT = Float.isFinite(maxDistBlocks)
                ? Math.min(Math.max(128.0, (double) maxDistBlocks), 1_048_576.0)
                : 128.0;
        double prevT = 32.0;
        double t = 32.0;
        while (t <= maxT) {
            double rx = camX + dx * t;
            double ry = camY + dy * t;
            double rz = camZ + dz * t;
            if (ry < minWorldY) {
                break;
            }
            int surfY = sampler.sampleHeight((int) Math.floor(rx), (int) Math.floor(rz));
            if (ry <= surfY) {
                double lo = prevT;
                double hi = t;
                for (int i = 0; i < 6; i++) {
                    double mid = (lo + hi) * 0.5;
                    double mx = camX + dx * mid;
                    double my = camY + dy * mid;
                    double mz = camZ + dz * mid;
                    int mSurf = sampler.sampleHeight((int) Math.floor(mx), (int) Math.floor(mz));
                    if (my <= mSurf) {
                        hi = mid;
                    } else {
                        lo = mid;
                    }
                }
                double hx = camX + dx * hi;
                double hz = camZ + dz * hi;
                int hy = sampler.sampleHeight((int) Math.floor(hx), (int) Math.floor(hz));
                return new double[]{hx, hy, hz};
            }
            prevT = t;
            t += Math.max(16.0, t * 0.05);
        }
        return null;
    }

    public LodQuadTree.FocusTarget update(
            boolean enabled,
            boolean isScoping,
            float projM11,
            double camX, double camY, double camZ,
            float lookX, float lookY, float lookZ,
            float maxDistBlocks,
            int focusRadiusChunks,
            @Nullable HeightSampler sampler,
            long nowMs
    ) {
        return update(enabled, isScoping, projM11, camX, camY, camZ, lookX, lookY, lookZ,
                maxDistBlocks, focusRadiusChunks, sampler, nowMs, false, -64, 320);
    }

    public LodQuadTree.FocusTarget update(
            boolean enabled,
            boolean isScoping,
            float projM11,
            double camX, double camY, double camZ,
            float lookX, float lookY, float lookZ,
            float maxDistBlocks,
            int focusRadiusChunks,
            @Nullable HeightSampler sampler,
            long nowMs,
            boolean undergroundCam
    ) {
        return update(enabled, isScoping, projM11, camX, camY, camZ, lookX, lookY, lookZ,
                maxDistBlocks, focusRadiusChunks, sampler, nowMs, undergroundCam, -64, 320);
    }

    public LodQuadTree.FocusTarget update(
            boolean enabled,
            boolean isScoping,
            float projM11,
            double camX, double camY, double camZ,
            float lookX, float lookY, float lookZ,
            float maxDistBlocks,
            int focusRadiusChunks,
            @Nullable HeightSampler sampler,
            long nowMs,
            boolean undergroundCam,
            int minWorldY,
            int maxWorldY
    ) {
        if (!enabled) {
            this.zoomActiveNow = false;
            this.activeFocus = LodQuadTree.FocusTarget.INACTIVE;
            this.lastHit = null;
            this.anchorX = Double.NaN;
            return LodQuadTree.FocusTarget.INACTIVE;
        }
        boolean zooming = isZoomActive(isScoping, projM11);
        this.zoomActiveNow = zooming;
        if (!zooming) {
            this.activeFocus = LodQuadTree.FocusTarget.INACTIVE;
            this.lastHit = null;
            this.anchorX = Double.NaN;
            return LodQuadTree.FocusTarget.INACTIVE;
        }

        double lookLen = Math.sqrt((double) lookX * lookX + (double) lookY * lookY + (double) lookZ * lookZ);
        if (lookLen < 1e-5) {
            this.activeFocus = LodQuadTree.FocusTarget.INACTIVE;
            this.anchorX = Double.NaN;
            return LodQuadTree.FocusTarget.INACTIVE;
        }
        float normLookX = (float) (lookX / lookLen);
        float normLookY = (float) (lookY / lookLen);
        float normLookZ = (float) (lookZ / lookLen);
        int clampedMinY = Math.min(minWorldY, maxWorldY);
        int clampedMaxY = Math.max(minWorldY, maxWorldY);

        double[] hit;
        if (undergroundCam) {
            // Underground caves cannot rely on surface-height raymarching (returns null looking up or hits at t=32)
            double caveFocusDist = Math.min(160.0, Math.max(48.0, maxDistBlocks * 0.45));
            double ty = Math.max((double) clampedMinY, Math.min((double) clampedMaxY, camY + normLookY * caveFocusDist));
            hit = new double[]{camX + normLookX * caveFocusDist, ty, camZ + normLookZ * caveFocusDist};
            this.lastHit = hit;
            this.lastRaymarchMs = nowMs;
            this.lastRayLookX = normLookX;
            this.lastRayLookY = normLookY;
            this.lastRayLookZ = normLookZ;
        } else {
            boolean needRaymarch = (lastHit == null)
                    || (nowMs - lastRaymarchMs >= RAYMARCH_INTERVAL_MS);
            hit = this.lastHit;
            if (needRaymarch) {
                hit = raymarchTerrainPoint(
                        camX, camY, camZ, normLookX, normLookY, normLookZ, maxDistBlocks, clampedMinY, sampler);
                this.lastHit = hit;
                this.lastRaymarchMs = nowMs;
                this.lastRayLookX = normLookX;
                this.lastRayLookY = normLookY;
                this.lastRayLookZ = normLookZ;
            }
        }
        if (hit == null) {
            this.activeFocus = LodQuadTree.FocusTarget.INACTIVE;
            this.anchorX = Double.NaN;
            return LodQuadTree.FocusTarget.INACTIVE;
        }

        // Hysteresis deadband + dwell timer: sweeping the spyglass only streams fast LOD1;
        // steady aim over a point (~220ms) unlocks localized LOD0 textures without thrashing.
        if (Double.isNaN(anchorX)
                || Math.hypot(hit[0] - anchorX, hit[2] - anchorZ) > AIM_DEADBAND_BLOCKS) {
            this.anchorX = hit[0];
            this.anchorZ = hit[2];
            this.stableAimStartMs = nowMs;
        }
        boolean allowLod0 = (nowMs - stableAimStartMs) >= AIM_DWELL_FOR_LOD0_MS;

        float zoomFactor = computeZoomFactor(isScoping, projM11);
        float radiusBlocks = Math.max(24.0f, focusRadiusChunks * 16.0f);
        LodQuadTree.FocusTarget target = new LodQuadTree.FocusTarget(
                true, hit[0], hit[1], hit[2], normLookX, normLookY, normLookZ, zoomFactor, radiusBlocks, allowLod0);
        this.activeFocus = target;
        this.pinnedChunkX = ((int) Math.floor(hit[0])) >> 4;
        this.pinnedChunkZ = ((int) Math.floor(hit[2])) >> 4;
        this.pinnedRadiusChunks = Math.max(6, focusRadiusChunks + 3);
        this.pinExpiresAtMs = nowMs + POST_ZOOM_PIN_GRACE_MS;
        return target;
    }

    public LodQuadTree.FocusTarget getActiveFocus() {
        return activeFocus;
    }

    public boolean isZoomActiveNow() {
        return zoomActiveNow;
    }

    public int getPinnedChunkX() {
        return pinnedChunkX;
    }

    public int getPinnedChunkZ() {
        return pinnedChunkZ;
    }

    public int getActivePinRadiusChunks(long nowMs) {
        if (zoomActiveNow || nowMs <= pinExpiresAtMs) {
            return pinnedRadiusChunks;
        }
        return 0;
    }

    public void clear() {
        activeFocus = LodQuadTree.FocusTarget.INACTIVE;
        pinnedRadiusChunks = 0;
        pinExpiresAtMs = 0L;
        zoomActiveNow = false;
        lastHit = null;
        lastRaymarchMs = 0L;
        anchorX = Double.NaN;
        anchorZ = Double.NaN;
    }
}

