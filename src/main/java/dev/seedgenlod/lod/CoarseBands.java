package dev.seedgenlod.lod;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure math helpers for fixed-width distant LOD bands, dynamic vertical layer counts,
 * and distance-based shadow cutoff / far fog fade.
 *
 * <p>Has zero OpenGL, rendering, or compatibility imports and imposes no hardcoded world Y caps.
 * Maximum LOD level is capped to {@link #MAX_KEY_LEVEL} (15) to match the 4-bit {@code level}
 * field of {@link LodWorldPyramid#packKey(int, int, int, int)}.
 */
public final class CoarseBands {
    /** Number of sections spanned across each coarse ring band (matches Voxy SeedGen CoarseLevels). */
    public static final int DEFAULT_SECTIONS_ACROSS_BAND = 14;
    /** Maximum LOD level encodable in the 4-bit level field of {@link LodWorldPyramid#packKey}. */
    public static final int MAX_KEY_LEVEL = 15;
    /** Voxels along each axis of a single LOD section. */
    public static final int VOXELS_PER_SECTION = 16;

    private CoarseBands() {
    }

    /**
     * Returns the world-space block width of one section at {@code lodLevel},
     * clamping {@code lodLevel} to {@code [0, MAX_KEY_LEVEL]} and using {@code long}
     * arithmetic to avoid integer overflow on high levels.
     */
    public static long sectionBlocks(int lodLevel) {
        int clamped = clampLevel(lodLevel);
        return (long) VOXELS_PER_SECTION << clamped;
    }

    /**
     * Computes {@code clamp(floor(log2(distBlocks / lod0ReachBlocks)), minLevel, maxLevel)}.
     * Safely handles non-positive, {@code NaN}, and infinite inputs.
     */
    public static int levelForDistance(double distBlocks, double lod0ReachBlocks, int minLevel, int maxLevel) {
        int minL = clampLevel(minLevel);
        int maxL = Math.max(minL, clampLevel(maxLevel));

        if (!Double.isFinite(lod0ReachBlocks) || lod0ReachBlocks <= 0.0) {
            return minL;
        }
        if (Double.isNaN(distBlocks) || distBlocks <= 0.0) {
            return minL;
        }
        if (Double.isInfinite(distBlocks)) {
            return maxL;
        }

        double ratio = distBlocks / lod0ReachBlocks;
        if (!Double.isFinite(ratio)) {
            return ratio > 0.0 ? maxL : minL;
        }
        if (ratio <= 1.0) {
            return minL;
        }

        int raw = Math.getExponent(ratio);
        if (raw < minL) {
            return minL;
        }
        return Math.min(raw, maxL);
    }

    /**
     * Computes contiguous, monotonically increasing {@code [start, end]} distance bands
     * covering {@code [startDistBlocks, targetHorizonBlocks]}. Each band spans at most
     * {@code sectionsAcrossBand * sectionBlocks(level)} blocks, stepping {@code level}
     * from {@code firstBandLevel} up to {@code lastBandLevel} and repeating at
     * {@code lastBandLevel} if additional rings are needed to reach {@code targetHorizonBlocks}.
     */
    public static double[][] computeBandRanges(
            double startDistBlocks,
            double targetHorizonBlocks,
            int firstBandLevel,
            int lastBandLevel,
            int sectionsAcrossBand
    ) {
        if (!Double.isFinite(startDistBlocks) || !Double.isFinite(targetHorizonBlocks)) {
            return new double[0][0];
        }
        double start = Math.max(0.0, startDistBlocks);
        if (targetHorizonBlocks <= start) {
            return new double[0][0];
        }

        int firstL = clampLevel(firstBandLevel);
        int lastL = Math.max(firstL, clampLevel(lastBandLevel));
        int sections = Math.max(1, sectionsAcrossBand);

        List<double[]> ranges = new ArrayList<>();
        double cursor = start;
        int level = firstL;
        while (cursor < targetHorizonBlocks) {
            long bandWidth = (long) sections * sectionBlocks(level);
            double bandEnd = Math.min(targetHorizonBlocks, cursor + (double) bandWidth);
            if (bandEnd <= cursor) {
                break;
            }
            ranges.add(new double[]{cursor, bandEnd});
            cursor = bandEnd;
            if (level < lastL) {
                level++;
            }
        }
        return ranges.toArray(new double[0][]);
    }

    /**
     * Computes the overflow-safe number of vertical LOD sections needed to span
     * {@code [minBuildY, maxBuildY]} at {@code lodLevel}. Returns {@code 0} when
     * {@code maxBuildY <= minBuildY}.
     */
    public static int computeVerticalLayers(int minBuildY, int maxBuildY, int lodLevel) {
        long minY = minBuildY;
        long maxY = maxBuildY;
        if (maxY <= minY) {
            return 0;
        }
        long heightBlocks = maxY - minY;
        long secBlocks = sectionBlocks(lodLevel);
        long layers = Math.floorDiv(heightBlocks - 1L, secBlocks) + 1L;
        if (layers > Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        return (int) layers;
    }

    /**
     * Returns {@code true} when shadows should be rendered at {@code horizontalDistBlocks}.
     * Always returns {@code false} when {@code shadowMaxDistBlocks <= 0}, non-finite, or when
     * the distance is invalid or exceeds {@code shadowMaxDistBlocks}.
     */
    public static boolean shouldRenderShadows(double horizontalDistBlocks, double shadowMaxDistBlocks) {
        if (!Double.isFinite(shadowMaxDistBlocks) || shadowMaxDistBlocks <= 0.0) {
            return false;
        }
        if (Double.isNaN(horizontalDistBlocks) || horizontalDistBlocks < 0.0) {
            return false;
        }
        return horizontalDistBlocks <= shadowMaxDistBlocks;
    }

    /**
     * Computes a smoothstep fog fade factor in {@code [0.0f, 1.0f]} over
     * {@code [fogStartBlocks, fogEndBlocks]}, clamped and guarded against {@code NaN},
     * infinities, and {@code fogEndBlocks <= fogStartBlocks}.
     */
    public static float computeFarFogFactor(double horizontalDistBlocks, double fogStartBlocks, double fogEndBlocks) {
        if (Double.isNaN(horizontalDistBlocks) || Double.isNaN(fogStartBlocks) || Double.isNaN(fogEndBlocks)) {
            return 0.0f;
        }
        if (fogEndBlocks <= fogStartBlocks) {
            return horizontalDistBlocks >= fogEndBlocks ? 1.0f : 0.0f;
        }
        if (horizontalDistBlocks <= fogStartBlocks) {
            return 0.0f;
        }
        if (horizontalDistBlocks >= fogEndBlocks) {
            return 1.0f;
        }
        double t = (horizontalDistBlocks - fogStartBlocks) / (fogEndBlocks - fogStartBlocks);
        if (t <= 0.0) {
            return 0.0f;
        }
        if (t >= 1.0) {
            return 1.0f;
        }
        return (float) (t * t * (3.0 - 2.0 * t));
    }

    private static int clampLevel(int lodLevel) {
        if (lodLevel < 0) {
            return 0;
        }
        return Math.min(lodLevel, MAX_KEY_LEVEL);
    }
}
