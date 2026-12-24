package dev.seedgenlod.lod;

/**
 * Pure, immutable VRAM/section budget calculator for LOD quadtree cut selection.
 * Derives safe section and active-column leaf limits dynamically from actual geometry arena
 * capacity and world build height bounds with no hardcoded Y limits or graphics dependencies.
 */
public final class LodMemoryBudget {
    public static final double DEFAULT_SAFETY_FACTOR = 0.75;
    public static final long DEFAULT_BYTES_PER_SECTION = 16_384L;
    public static final double DEFAULT_EXPANDED_MULTIPLIER = 4.0;

    /**
     * Immutable snapshot of derived memory budgets for a given arena capacity and world height.
     */
    public record Snapshot(
            int maxSections,
            int maxActiveLeaves,
            long geometryCapacityBytes,
            int verticalLayers,
            double expansionMultiplier
    ) {
        public static final Snapshot UNBOUNDED = new Snapshot(
                Integer.MAX_VALUE,
                Integer.MAX_VALUE,
                0L,
                1,
                1.0
        );

        public boolean isUnbounded() {
            return geometryCapacityBytes <= 0L
                    || maxSections == Integer.MAX_VALUE
                    || maxActiveLeaves == Integer.MAX_VALUE;
        }
    }

    private LodMemoryBudget() {
    }

    /**
     * Computes the number of 16-block-scaled vertical section layers needed to span
     * {@code [minBuildY, maxBuildY]} inclusively without integer overflow.
     */
    public static int computeVerticalLayers(int minBuildY, int maxBuildY, int scaleY) {
        long safeScaleY = Math.max(1L, scaleY);
        long span = Math.max(0L, (long) maxBuildY - (long) minBuildY) + 1L;
        long layerHeight = 16L * safeScaleY;
        long layers = (span + layerHeight - 1L) / layerHeight;
        return (int) Math.max(1L, Math.min(Integer.MAX_VALUE, layers));
    }

    /**
     * Computes the safe maximum number of resident GPU sections from actual arena capacity.
     * Returns {@link Integer#MAX_VALUE} when {@code geometryCapacityBytes <= 0}.
     */
    public static int computeMaxSections(
            long geometryCapacityBytes,
            long bytesPerSection,
            double expansionMultiplier,
            double safetyFactor
    ) {
        if (geometryCapacityBytes <= 0L) {
            return Integer.MAX_VALUE;
        }
        long safeBytesPerSection = Math.max(1L, bytesPerSection);
        double safeExpansion = (Double.isFinite(expansionMultiplier) && expansionMultiplier > 0.0)
                ? expansionMultiplier
                : 1.0;
        double safeFactor = Double.isFinite(safetyFactor)
                ? Math.max(0.0, Math.min(1.0, safetyFactor))
                : DEFAULT_SAFETY_FACTOR;
        double effectiveBytesPerSection = (double) safeBytesPerSection * safeExpansion;
        double usableBytes = (double) geometryCapacityBytes * safeFactor;
        double rawSections = Math.floor(usableBytes / effectiveBytesPerSection);
        if (!Double.isFinite(rawSections) || rawSections >= Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        return (int) Math.max(0.0, rawSections);
    }

    /**
     * Computes the safe horizontal column leaf budget given the derived section budget and
     * vertical layer count. Returns {@link Integer#MAX_VALUE} when {@code geometryCapacityBytes <= 0}.
     */
    public static int computeMaxActiveLeaves(
            long geometryCapacityBytes,
            long bytesPerSection,
            double expansionMultiplier,
            double safetyFactor,
            int verticalLayers
    ) {
        if (geometryCapacityBytes <= 0L) {
            return Integer.MAX_VALUE;
        }
        int maxSections = computeMaxSections(
                geometryCapacityBytes,
                bytesPerSection,
                expansionMultiplier,
                safetyFactor
        );
        if (maxSections == Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        int safeLayers = Math.max(1, verticalLayers);
        return Math.max(0, maxSections / safeLayers);
    }

    /**
     * Builds a budget {@link Snapshot} from actual geometry arena bytes and world Y bounds.
     * Returns {@link Snapshot#UNBOUNDED} when {@code capacityBytes <= 0}.
     */
    public static Snapshot fromArenaBytes(
            long capacityBytes,
            int minBuildY,
            int maxBuildY,
            boolean expandedPipeline
    ) {
        if (capacityBytes <= 0L) {
            return Snapshot.UNBOUNDED;
        }
        int verticalLayers = computeVerticalLayers(minBuildY, maxBuildY, 1);
        double expansionMultiplier = expandedPipeline ? DEFAULT_EXPANDED_MULTIPLIER : 1.0;
        int maxSections = computeMaxSections(
                capacityBytes,
                DEFAULT_BYTES_PER_SECTION,
                expansionMultiplier,
                DEFAULT_SAFETY_FACTOR
        );
        int maxActiveLeaves = computeMaxActiveLeaves(
                capacityBytes,
                DEFAULT_BYTES_PER_SECTION,
                expansionMultiplier,
                DEFAULT_SAFETY_FACTOR,
                verticalLayers
        );
        return new Snapshot(maxSections, maxActiveLeaves, capacityBytes, verticalLayers, expansionMultiplier);
    }
}
