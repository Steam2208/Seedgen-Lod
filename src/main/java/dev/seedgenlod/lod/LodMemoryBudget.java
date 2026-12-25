package dev.seedgenlod.lod;

/**
 * Pure, immutable VRAM/section budget calculator for LOD quadtree cut selection.
 * Derives safe section and active-column leaf limits dynamically from actual geometry arena
 * capacity and world build height bounds with no hardcoded Y limits or graphics dependencies.
 */
public final class LodMemoryBudget {
    public static final double DEFAULT_SAFETY_FACTOR = 0.75;
    public static final long DEFAULT_BYTES_PER_SECTION = 16_384L;
    public static final double DEFAULT_EXPANDED_MULTIPLIER = 1.25;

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

    /**
     * Smoothly updates measured bytes-per-section using an exponential moving average (EMA),
     * adapting automatically across flat worlds, dense mountains, and giant cave systems.
     */
    public static long updateBytesPerSectionEma(
            long currentEma,
            long usedBytes,
            int sectionCount,
            double alpha
    ) {
        if (usedBytes <= 0L || sectionCount <= 0) {
            return currentEma > 0L ? currentEma : DEFAULT_BYTES_PER_SECTION;
        }
        long sample = Math.max(256L, usedBytes / sectionCount);
        if (currentEma <= 0L) {
            return sample;
        }
        double a = Double.isFinite(alpha) ? Math.max(0.01, Math.min(1.0, alpha)) : 0.15;
        return Math.max(256L, Math.round(currentEma * (1.0 - a) + sample * a));
    }

    /**
     * Smoothly updates measured active vertical sections per horizontal leaf column (EMA),
     * avoiding over-conservative division by empty sky-air layers.
     */
    public static double updateSectionsPerLeafEma(
            double currentEma,
            int sectionCount,
            int activeLeafCount,
            double alpha
    ) {
        if (sectionCount <= 0 || activeLeafCount <= 0) {
            return (Double.isFinite(currentEma) && currentEma >= 1.0) ? currentEma : 4.0;
        }
        double sample = Math.max(1.0, (double) sectionCount / (double) activeLeafCount);
        if (!Double.isFinite(currentEma) || currentEma < 1.0) {
            return sample;
        }
        double a = Double.isFinite(alpha) ? Math.max(0.01, Math.min(1.0, alpha)) : 0.15;
        return Math.max(1.0, currentEma * (1.0 - a) + sample * a);
    }

    /**
     * Builds a runtime-calibrated budget {@link Snapshot} from driver-reported available VRAM,
     * current arena allocation, and EMA-measured geometry density. Returns {@link Snapshot#UNBOUNDED}
     * when {@code availableVramBytes <= 0} so unknown GPUs are never artificially capped.
     */
    public static Snapshot fromMeasuredRuntime(
            long availableVramBytes,
            long allocatedArenaBytes,
            long bytesPerSection,
            double sectionsPerLeaf,
            boolean expandedPipeline
    ) {
        return fromMeasuredRuntime(
                availableVramBytes,
                allocatedArenaBytes,
                0L,
                bytesPerSection,
                sectionsPerLeaf,
                expandedPipeline
        );
    }

    /**
     * Builds a runtime-calibrated budget {@link Snapshot} from driver-reported available VRAM,
     * current {@code LodGpuArena} allocation, current {@code ExpandedQuadArena} allocation,
     * and EMA-measured geometry density.
     *
     * <p>Adding both {@code allocatedArenaBytes} and {@code allocatedExpandedBytes} to
     * {@code availableVramBytes} yields an invariant total VRAM pool for SeedgenLOD so growth of
     * the expansion arena never triggers a runaway feedback loop. Subtracting
     * {@code allocatedExpandedBytes} from the safety-scaled pool ensures the section budget only
     * consumes the VRAM actually remaining for resident arena storage, while keeping
     * {@link #DEFAULT_EXPANDED_MULTIPLIER} as a modest margin for untracked shader scratch buffers.</p>
     *
     * <p>Returns {@link Snapshot#UNBOUNDED} when {@code availableVramBytes <= 0} so unknown GPUs
     * are never artificially capped.</p>
     */
    public static Snapshot fromMeasuredRuntime(
            long availableVramBytes,
            long allocatedArenaBytes,
            long allocatedExpandedBytes,
            long bytesPerSection,
            double sectionsPerLeaf,
            boolean expandedPipeline
    ) {
        if (availableVramBytes <= 0L) {
            return Snapshot.UNBOUNDED;
        }
        long safeArenaBytes = Math.max(0L, allocatedArenaBytes);
        long safeExpandedBytes = Math.max(0L, allocatedExpandedBytes);
        long totalBudgetBytes = availableVramBytes + safeArenaBytes + safeExpandedBytes;
        long totalUsableBytes = (long) Math.floor((double) totalBudgetBytes * DEFAULT_SAFETY_FACTOR);
        long arenaUsableBytes = Math.max(0L, totalUsableBytes - safeExpandedBytes);
        long safeBytesPerSection = bytesPerSection > 0L ? bytesPerSection : DEFAULT_BYTES_PER_SECTION;
        int effectiveLayers = (int) Math.max(1L, Math.round(
                (Double.isFinite(sectionsPerLeaf) && sectionsPerLeaf >= 1.0) ? sectionsPerLeaf : 4.0));
        double expansionMultiplier = expandedPipeline ? DEFAULT_EXPANDED_MULTIPLIER : 1.0;
        int maxSections = Math.max(1, computeMaxSections(
                arenaUsableBytes > 0L ? arenaUsableBytes : 1L,
                safeBytesPerSection,
                expansionMultiplier,
                1.0
        ));
        int maxActiveLeaves = Math.max(1, maxSections / effectiveLayers);
        return new Snapshot(
                maxSections,
                maxActiveLeaves,
                totalBudgetBytes,
                effectiveLayers,
                expansionMultiplier
        );
    }
}
