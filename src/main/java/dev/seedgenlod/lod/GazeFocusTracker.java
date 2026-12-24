package dev.seedgenlod.lod;

import javax.annotation.Nullable;

/**
 * Stage 8.2: Resolves the distant 3D world focus coordinate under the player's crosshair
 * during spyglass / extreme zoom and maintains a short eviction-protection pin.
 */
public final class GazeFocusTracker {
    public static final float BASE_TAN_HALF_FOV_M11 = 1.428148f; // 70 deg reference FOV
    public static final float DEFAULT_VIEW_ASPECT = 16.0f / 9.0f;
    public static final int DEFAULT_VIEWPORT_HEIGHT_PX = 1080;
    public static final float MIN_ZOOM_RATIO_FOR_FOCUS = 2.2f;
    public static final long POST_ZOOM_PIN_GRACE_MS = 7_000L;
    public static final long RAYMARCH_INTERVAL_MS = 160L;
    public static final long AIM_DWELL_FOR_LOD0_MS = 80L;
    public static final double AIM_DEADBAND_BLOCKS = 32.0;

    /**
     * Forward sightline view cone used to smoothly sharpen LOD corridors during zoom/spyglass
     * even when raymarching is sweeping or misses distant terrain.
     */
    public record ViewCone(
            double originX,
            double originY,
            double originZ,
            float dirX,
            float dirY,
            float dirZ,
            float halfAngleRad,
            float zoomFocalPx,
            boolean allowLod0
    ) {
        public static final ViewCone INACTIVE = new ViewCone(
                0.0, 0.0, 0.0, 0.0f, 0.0f, 1.0f, 0.0f, 0.0f, false);

        public boolean isActive() {
            double dirLenSq = (double) dirX * dirX + (double) dirY * dirY + (double) dirZ * dirZ;
            return Float.isFinite(halfAngleRad) && halfAngleRad > 0.0f
                    && Float.isFinite(zoomFocalPx) && zoomFocalPx > 0.0f
                    && dirLenSq > 1e-6;
        }

        /**
         * Conservative angular cone test against a world-space AABB using bounding sphere padding:
         * {@code dot >= cos(min(PI, halfAngle + asin(min(1, radius / dist))))}.
         */
        public boolean containsNode(
                double minX, double minY, double minZ,
                double maxX, double maxY, double maxZ
        ) {
            if (!isActive()) {
                return false;
            }
            double cx = (minX + maxX) * 0.5;
            double cy = (minY + maxY) * 0.5;
            double cz = (minZ + maxZ) * 0.5;
            double hx = Math.abs(maxX - minX) * 0.5;
            double hy = Math.abs(maxY - minY) * 0.5;
            double hz = Math.abs(maxZ - minZ) * 0.5;
            double radius = Math.sqrt(hx * hx + hy * hy + hz * hz);

            double rx = cx - originX;
            double ry = cy - originY;
            double rz = cz - originZ;
            double dist = Math.sqrt(rx * rx + ry * ry + rz * rz);
            if (dist <= radius || dist < 1e-5) {
                return true;
            }
            double dirLen = Math.sqrt((double) dirX * dirX + (double) dirY * dirY + (double) dirZ * dirZ);
            if (dirLen < 1e-6) {
                return false;
            }
            double dot = (rx * dirX + ry * dirY + rz * dirZ) / (dist * dirLen);
            double angularPad = Math.asin(Math.min(1.0, radius / dist));
            double totalHalfAngle = Math.min(Math.PI, halfAngleRad + angularPad);
            return dot >= Math.cos(totalHalfAngle);
        }

        public static ViewCone fromZoom(
                double camX, double camY, double camZ,
                float lookX, float lookY, float lookZ,
                float projM11, float aspect, int viewportHeightPx,
                boolean isScoping, boolean allowLod0
        ) {
            if (!isZoomActive(isScoping, projM11)) {
                return INACTIVE;
            }
            double lookLen = Math.sqrt((double) lookX * lookX + (double) lookY * lookY + (double) lookZ * lookZ);
            if (lookLen < 1e-5) {
                return INACTIVE;
            }
            float nx = (float) (lookX / lookLen);
            float ny = (float) (lookY / lookLen);
            float nz = (float) (lookZ / lookLen);

            float effectiveZoom = computeZoomFactor(isScoping, projM11);
            float effectiveM11 = effectiveZoom * BASE_TAN_HALF_FOV_M11;
            float safeAspect = (Float.isFinite(aspect) && aspect > 0.1f) ? aspect : DEFAULT_VIEW_ASPECT;
            float halfAngleRad = (float) Math.atan(Math.max(1.0f, safeAspect) / effectiveM11);
            float zoomFocalPx = LodQuadTree.computeFocusLocalFocal(effectiveM11, viewportHeightPx);
            return new ViewCone(camX, camY, camZ, nx, ny, nz, halfAngleRad, zoomFocalPx, allowLod0);
        }
    }

    @FunctionalInterface
    public interface HeightSampler {
        int sampleHeight(int wx, int wz);
    }

    private volatile LodQuadTree.FocusTarget activeFocus = LodQuadTree.FocusTarget.INACTIVE;
    private volatile ViewCone activeCone = ViewCone.INACTIVE;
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
            this.activeCone = ViewCone.INACTIVE;
            this.lastHit = null;
            this.anchorX = Double.NaN;
            return LodQuadTree.FocusTarget.INACTIVE;
        }
        boolean zooming = isZoomActive(isScoping, projM11);
        this.zoomActiveNow = zooming;
        if (!zooming) {
            this.activeFocus = LodQuadTree.FocusTarget.INACTIVE;
            this.activeCone = ViewCone.INACTIVE;
            this.lastHit = null;
            this.anchorX = Double.NaN;
            return LodQuadTree.FocusTarget.INACTIVE;
        }

        double lookLen = Math.sqrt((double) lookX * lookX + (double) lookY * lookY + (double) lookZ * lookZ);
        if (lookLen < 1e-5) {
            this.activeFocus = LodQuadTree.FocusTarget.INACTIVE;
            this.activeCone = ViewCone.INACTIVE;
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
            // Keep forward ViewCone active during sky/ridge sweeps without locking a stale pin or LOD0 focus
            this.activeCone = ViewCone.fromZoom(
                    camX, camY, camZ, normLookX, normLookY, normLookZ,
                    projM11, DEFAULT_VIEW_ASPECT, DEFAULT_VIEWPORT_HEIGHT_PX, isScoping, false);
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
        ViewCone cone = ViewCone.fromZoom(
                camX, camY, camZ, normLookX, normLookY, normLookZ,
                projM11, DEFAULT_VIEW_ASPECT, DEFAULT_VIEWPORT_HEIGHT_PX, isScoping, allowLod0);
        this.activeCone = cone;
        LodQuadTree.FocusTarget target = new LodQuadTree.FocusTarget(
                true, hit[0], hit[1], hit[2], normLookX, normLookY, normLookZ,
                zoomFactor, radiusBlocks, allowLod0, cone);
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

    public ViewCone getActiveCone() {
        return activeCone;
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
        activeCone = ViewCone.INACTIVE;
        pinnedRadiusChunks = 0;
        pinExpiresAtMs = 0L;
        zoomActiveNow = false;
        lastHit = null;
        lastRaymarchMs = 0L;
        anchorX = Double.NaN;
        anchorZ = Double.NaN;
    }
}

