package dev.seedgenlod.lod;

/**
 * Stepper presets controlling LOD detail dropoff distance (how far each LOD ring extends
 * before stepping down to a coarser level).
 *
 * <p>A scale factor {@code k} stretches every LOD0..LOD7 ring boundary linearly by {@code k}
 * via Screen-Space Error thresholds ({@code SSE / k}) while keeping proactive generation rings
 * and fine-LOD RAM/VRAM eviction synchronized.</p>
 */
public enum LodDetailPreset {
    VERY_LOW(0.35f, "very_low"),
    LOW(0.60f, "low"),
    MEDIUM(1.00f, "medium"),
    HIGH(1.40f, "high"),
    ULTRA(2.00f, "ultra"),
    EXTREME(2.75f, "extreme");

    public static final float BASE_LOD0_NATURAL_DIST_BLOCKS = 320.0f;

    private final float distanceScale;
    private final String id;

    LodDetailPreset(float distanceScale, String id) {
        this.distanceScale = distanceScale;
        this.id = id;
    }

    public float distanceScale() {
        return distanceScale;
    }

    public String id() {
        return id;
    }

    public String translationKey() {
        return "seedgenlod.configuration.lodDetailQuality." + id;
    }

    public float splitSseThreshold() {
        return LodQuadTree.DEFAULT_SPLIT_SSE / distanceScale;
    }

    public float mergeSseThreshold() {
        return LodQuadTree.DEFAULT_MERGE_SSE / distanceScale;
    }

    public float maxNaturalLod0DistBlocks() {
        return scaleDistance(BASE_LOD0_NATURAL_DIST_BLOCKS, distanceScale);
    }

    public static float scaleDistance(float baseDistance, float scale) {
        return baseDistance * Math.max(0.1f, scale);
    }

    public static int scaleRadiusChunks(int baseChunks, float scale, int minChunks) {
        if (baseChunks == Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        long scaled = Math.round(baseChunks * (double) Math.max(0.1f, scale));
        if (scaled >= Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        return (int) Math.max(minChunks, scaled);
    }
}
