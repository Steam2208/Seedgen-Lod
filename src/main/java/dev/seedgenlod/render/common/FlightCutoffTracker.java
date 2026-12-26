package dev.seedgenlod.render.common;

/**
 * Tracks camera flight velocity (EMA-smoothed) and computes dynamic vanilla-to-LOD cutoff
 * margins and coverage refresh intervals so fast flight leaves an overlap ring under vanilla
 * chunks instead of exposing chunk-border gaps.
 */
public final class FlightCutoffTracker {
    private static final double MIN_DT_SEC = 0.005;
    private static final double MAX_DT_SEC = 2.0;
    private static final double TELEPORT_DIST_SQ = 512.0 * 512.0;
    private static final double RAMP_UP_TAU_SEC = 0.12;
    private static final double RAMP_DOWN_TAU_SEC = 0.65;
    private static final double WALK_SPEED_THRESHOLD_BPS = 7.5;
    private static final double BASE_VANILLA_MARGIN_CHUNKS = 1.5;
    private static final double MARGIN_CHUNKS_PER_BPS = 0.045;
    private static final long BASE_REFRESH_INTERVAL_NS = 50_000_000L;
    private static final long MIN_REFRESH_INTERVAL_NS = 8_000_000L;

    private boolean initialized = false;
    private double prevX = 0.0;
    private double prevY = 0.0;
    private double prevZ = 0.0;
    private long prevTimeNs = 0L;
    private double emaHorizSpeedBps = 0.0;
    private double emaVertSpeedBps = 0.0;

    public void reset() {
        initialized = false;
        prevX = 0.0;
        prevY = 0.0;
        prevZ = 0.0;
        prevTimeNs = 0L;
        emaHorizSpeedBps = 0.0;
        emaVertSpeedBps = 0.0;
    }

    public void update(double camX, double camY, double camZ, long nowNs) {
        if (!Double.isFinite(camX) || !Double.isFinite(camY) || !Double.isFinite(camZ)) {
            return;
        }
        if (!initialized) {
            initialized = true;
            prevX = camX;
            prevY = camY;
            prevZ = camZ;
            prevTimeNs = nowNs;
            return;
        }
        if (nowNs <= prevTimeNs) {
            return;
        }
        double dtSec = (nowNs - prevTimeNs) / 1_000_000_000.0;
        if (dtSec < MIN_DT_SEC) {
            return;
        }

        double dx = camX - prevX;
        double dy = camY - prevY;
        double dz = camZ - prevZ;
        double distSq = dx * dx + dy * dy + dz * dz;
        prevX = camX;
        prevY = camY;
        prevZ = camZ;
        prevTimeNs = nowNs;

        if (dtSec > MAX_DT_SEC || distSq > TELEPORT_DIST_SQ) {
            emaHorizSpeedBps = 0.0;
            emaVertSpeedBps = 0.0;
            return;
        }

        double instHoriz = Math.hypot(dx, dz) / dtSec;
        double instVert = Math.abs(dy) / dtSec;
        emaHorizSpeedBps = smoothAsymmetric(emaHorizSpeedBps, instHoriz, dtSec);
        emaVertSpeedBps = smoothAsymmetric(emaVertSpeedBps, instVert, dtSec);
    }

    private static double smoothAsymmetric(double current, double sample, double dtSec) {
        double tau = sample >= current ? RAMP_UP_TAU_SEC : RAMP_DOWN_TAU_SEC;
        double alpha = 1.0 - Math.exp(-dtSec / tau);
        return current + (sample - current) * alpha;
    }

    public double getSmoothedHorizontalSpeedBps() {
        return emaHorizSpeedBps;
    }

    public double getSmoothedVerticalSpeedBps() {
        return emaVertSpeedBps;
    }

    public double getEffectiveSpeedBps() {
        return Math.max(emaHorizSpeedBps, emaVertSpeedBps * 0.75);
    }

    public float computeFlightMarginChunks(int vanillaDistChunks) {
        return computeFlightMarginChunks(getEffectiveSpeedBps(), vanillaDistChunks);
    }

    public static float computeFlightMarginChunks(double effectiveSpeedBps, int vanillaDistChunks) {
        if (vanillaDistChunks < 3 || !Double.isFinite(effectiveSpeedBps)) {
            return 0.0f;
        }
        double excessSpeed = Math.max(0.0, effectiveSpeedBps - WALK_SPEED_THRESHOLD_BPS);
        if (excessSpeed <= 0.0) {
            return 0.0f;
        }
        double rawMargin = excessSpeed * MARGIN_CHUNKS_PER_BPS;
        double maxDynamicMargin = Math.max(0.0, (vanillaDistChunks - 2.25) * 0.5);
        return (float) Math.min(maxDynamicMargin, rawMargin);
    }

    public double computeEffectiveSafeRadiusChunks(int vanillaDistChunks) {
        return computeEffectiveSafeRadiusChunks(getEffectiveSpeedBps(), vanillaDistChunks);
    }

    public static double computeEffectiveSafeRadiusChunks(double effectiveSpeedBps, int vanillaDistChunks) {
        float flightMargin = computeFlightMarginChunks(effectiveSpeedBps, vanillaDistChunks);
        return Math.max(1.25, vanillaDistChunks - (BASE_VANILLA_MARGIN_CHUNKS + flightMargin));
    }

    public int computeNeighborCoverRing(int vanillaDistChunks) {
        return computeFlightMarginChunks(vanillaDistChunks) >= 0.6f ? 2 : 1;
    }

    public long computeRefreshIntervalNs() {
        return computeRefreshIntervalNs(getEffectiveSpeedBps());
    }

    public static long computeRefreshIntervalNs(double effectiveSpeedBps) {
        if (!Double.isFinite(effectiveSpeedBps)) {
            return BASE_REFRESH_INTERVAL_NS;
        }
        double excessSpeed = Math.max(0.0, effectiveSpeedBps - WALK_SPEED_THRESHOLD_BPS);
        if (excessSpeed <= 0.0) {
            return BASE_REFRESH_INTERVAL_NS;
        }
        long interval = Math.round(BASE_REFRESH_INTERVAL_NS / (1.0 + excessSpeed * 0.15));
        return Math.max(MIN_REFRESH_INTERVAL_NS, Math.min(BASE_REFRESH_INTERVAL_NS, interval));
    }

    public double computeMovedRefreshThresholdBlocks() {
        return computeMovedRefreshThresholdBlocks(getEffectiveSpeedBps());
    }

    public static double computeMovedRefreshThresholdBlocks(double effectiveSpeedBps) {
        if (!Double.isFinite(effectiveSpeedBps)) {
            return 8.0;
        }
        double excessSpeed = Math.max(0.0, effectiveSpeedBps - WALK_SPEED_THRESHOLD_BPS);
        if (excessSpeed <= 0.0) {
            return 8.0;
        }
        return Math.max(3.0, 8.0 / (1.0 + excessSpeed * 0.08));
    }
}

