package dev.seedgenlod.compat.streamsreflowing;

import dev.seedgenlod.compat.common.CompatFlags;
import dev.seedgenlod.compat.common.ModCompat;

import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.bake.NoiseGraphCompiler;
import dev.seedgenlod.worldgen.context.RegionWorldGenLevel;
import dev.seedgenlod.worldgen.decoration.DecorationFeatureSequence;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Optional StreamsReflowing integration for LOD0 chunk generation.
 * Discovers PlacedFeatures in namespace "streamsreflowing" at LAKES,
 * LOCAL_MODIFICATIONS, and TOP_LAYER_MODIFICATION steps without compile-time
 * references to StreamsReflowing classes. Self-disables when mod is absent.
 */
public final class StreamsReflowingRunner implements ModCompat {
    public static final String MOD_ID = "streamsreflowing";

    private static final int LAKES_STEP = GenerationStep.Decoration.LAKES.ordinal();
    private static final int LOCAL_MOD_STEP = GenerationStep.Decoration.LOCAL_MODIFICATIONS.ordinal();
    private static final int TOP_LAYER_STEP = GenerationStep.Decoration.TOP_LAYER_MODIFICATION.ordinal();
    private static final AtomicInteger LOGGED_ERRORS = new AtomicInteger(0);

    private final NoiseGraphCompiler.CompiledTerrainEvaluator terrain;
    private final DecorationFeatureSequence featureSequence;
    private final StepMask lakesMask;
    private final StepMask localModMask;
    private final StepMask topLayerMask;

    public StreamsReflowingRunner(
            ChunkGenerator generator,
            RegistryAccess registries,
            NoiseGraphCompiler.CompiledTerrainEvaluator terrain
    ) {
        this(generator, registries, terrain, new DecorationFeatureSequence(generator, registries, null));
    }

    public StreamsReflowingRunner(
            ChunkGenerator generator,
            RegistryAccess registries,
            NoiseGraphCompiler.CompiledTerrainEvaluator terrain,
            DecorationFeatureSequence featureSequence
    ) {
        this.terrain = terrain;
        this.featureSequence = featureSequence;

        Registry<PlacedFeature> placedReg = registries.registryOrThrow(Registries.PLACED_FEATURE);
        List<FeatureSorter.StepFeatureData> steps = generator.featuresPerStep.get();

        this.lakesMask = buildMask(LAKES_STEP, steps, placedReg);
        this.localModMask = buildMask(LOCAL_MOD_STEP, steps, placedReg);
        this.topLayerMask = buildMask(TOP_LAYER_STEP, steps, placedReg);

        SeedgenLodMod.LOGGER.info(
                "StreamsReflowingRunner indexed features (lakes={}, local_mod={}, top_layer={})",
                lakesMask.activeCount, localModMask.activeCount, topLayerMask.activeCount
        );
    }

    @Override
    public String modId() {
        return MOD_ID;
    }

    @Override
    public boolean isAvailable() {
        return CompatFlags.HAS_STREAMS_REFLOWING && hasAnyFeatures();
    }

    public boolean hasAnyFeatures() {
        return lakesMask.activeCount > 0 || localModMask.activeCount > 0 || topLayerMask.activeCount > 0;
    }

    /**
     * Evaluates macro water surface elevation for LOD2..LOD5 mountain rivers & streams:
     * preserves continuous river/stream channels above sea level so high-elevation rivers
     * don't break into dry stone beds past LOD1.
     */
    public int sampleMacroRiverWaterTopY(
            int surfaceY,
            String lowerBiomeKey,
            int seaLevel,
            int minNeighborY,
            int maxNeighborY
    ) {
        return estimateMacroRiverWaterTopY(
                CompatFlags.HAS_STREAMS_REFLOWING && hasAnyFeatures(),
                surfaceY, lowerBiomeKey, seaLevel, minNeighborY, maxNeighborY
        );
    }

    public static int estimateMacroRiverWaterTopY(
            boolean streamsModActive,
            int surfaceY,
            String lowerBiomeKey,
            int seaLevel,
            int minNeighborY,
            int maxNeighborY
    ) {
        if (surfaceY < seaLevel) {
            return seaLevel - 1;
        }
        boolean isRiverBiome = lowerBiomeKey.contains("river") || lowerBiomeKey.contains("stream");
        if (!isRiverBiome) {
            return Integer.MIN_VALUE;
        }
        // High-altitude river/stream channels sit recessed below surrounding valley banks
        int bankDiff = maxNeighborY - surfaceY;
        if (streamsModActive) {
            if (bankDiff >= 1 || surfaceY <= seaLevel + 2) {
                return Math.max(seaLevel - 1, surfaceY);
            }
            if (minNeighborY <= surfaceY && maxNeighborY >= surfaceY) {
                return Math.max(seaLevel - 1, surfaceY);
            }
        } else if (bankDiff >= 2 || surfaceY <= seaLevel + 1) {
            return Math.max(seaLevel - 1, surfaceY);
        }
        return Integer.MIN_VALUE;
    }

    /**
     * Runs LAKES (river carver) and LOCAL_MODIFICATIONS (water_skin) BEFORE structures & trees.
     */
    public void runPreStructureSteps(
            RegionWorldGenLevel genLevel,
            int cx,
            int cz,
            int[] centerSurfaceYs,
            WorldgenRandom random,
            long decorationSeed
    ) {
        if (!CompatFlags.HAS_STREAMS_REFLOWING || genLevel.getLevel() == null) {
            return;
        }
        runStep(lakesMask, genLevel, cx, cz, random, decorationSeed);
        runStep(localModMask, genLevel, cx, cz, random, decorationSeed);
    }

    /**
     * Runs TOP_LAYER_MODIFICATION (river_flow, snow_cleanup) AFTER trees.
     */
    public void runPostDecorationSteps(
            RegionWorldGenLevel genLevel,
            int cx,
            int cz,
            int[] centerSurfaceYs,
            WorldgenRandom random,
            long decorationSeed
    ) {
        if (!CompatFlags.HAS_STREAMS_REFLOWING || genLevel.getLevel() == null) {
            return;
        }
        runStep(topLayerMask, genLevel, cx, cz, random, decorationSeed);
    }

    private void runStep(
            StepMask stepMask,
            RegionWorldGenLevel genLevel,
            int cx,
            int cz,
            WorldgenRandom random,
            long decorationSeed
    ) {
        if (stepMask.activeCount == 0) {
            return;
        }
        featureSequence.runSelectedFeaturesInStep(
                stepMask.stepOrdinal,
                stepMask.mask,
                genLevel,
                terrain,
                cx,
                cz,
                random,
                decorationSeed,
                LOGGED_ERRORS,
                "StreamsReflowing"
        );
    }

    private static StepMask buildMask(
            int stepOrdinal,
            List<FeatureSorter.StepFeatureData> steps,
            Registry<PlacedFeature> placedReg
    ) {
        if (stepOrdinal >= steps.size()) {
            return StepMask.EMPTY;
        }
        List<PlacedFeature> features = steps.get(stepOrdinal).features();
        boolean[] mask = new boolean[features.size()];
        int count = 0;
        for (int i = 0; i < features.size(); i++) {
            ResourceLocation key = placedReg.getKey(features.get(i));
            if (key != null && MOD_ID.equals(key.getNamespace())) {
                mask[i] = true;
                count++;
            }
        }
        return count == 0 ? StepMask.EMPTY : new StepMask(stepOrdinal, mask, count);
    }

    private record StepMask(int stepOrdinal, boolean[] mask, int activeCount) {
        static final StepMask EMPTY = new StepMask(-1, new boolean[0], 0);
    }
}

