package dev.seedgenlod.worldgen.decoration;

import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.bake.NoiseGraphCompiler;
import dev.seedgenlod.worldgen.context.RegionWorldGenLevel;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.objects.ObjectArraySet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.QuartPos;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.structure.Structure;

import javax.annotation.Nullable;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shared ChunkGenerator.applyBiomeDecoration step-sequencing and seed helper.
 * Collects 3D biomes across the 3x3 chunk neighborhood (matching LevelChunkSection biome palettes)
 * and reproduces BCLib's ChunkGeneratorMixin feature-iterator seed rotation when active at runtime.
 */
public final class DecorationFeatureSequence {
    public static final int MAX_CONSECUTIVE_FAILURES = 3;
    private static final int MAX_CHUNK_BIOME_CACHE = 8192;
    private static final boolean BCLIB_ROTATION_ACTIVE = detectBclibFeatureRotation();

    private final ChunkGenerator generator;
    private final List<FeatureSorter.StepFeatureData> featuresPerStep;
    private final int[] structuresPerStep;
    private final Set<Holder<Biome>> possibleBiomes;
    private final boolean bclibRotationActive;
    private final ConcurrentHashMap<Biome, int[][]> biomeStepIndices = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Set<Holder<Biome>>> chunkBiomesCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<PlacedFeature, AtomicInteger> consecutiveFeatureFailures = new ConcurrentHashMap<>();
    private final Set<PlacedFeature> blacklistedFeatures = ConcurrentHashMap.newKeySet();

    public DecorationFeatureSequence(
            ChunkGenerator generator,
            RegistryAccess registries,
            @Nullable ServerLevel serverLevel
    ) {
        this(generator, registries, resolveGenerateStructures(serverLevel), BCLIB_ROTATION_ACTIVE);
    }

    public DecorationFeatureSequence(
            ChunkGenerator generator,
            RegistryAccess registries,
            boolean generateStructures,
            boolean bclibRotationActive
    ) {
        this.generator = generator;
        this.featuresPerStep = generator.featuresPerStep.get();
        this.possibleBiomes = generator.getBiomeSource().possibleBiomes();
        this.bclibRotationActive = bclibRotationActive;

        int maxSteps = Math.max(GenerationStep.Decoration.values().length, featuresPerStep.size());
        this.structuresPerStep = new int[maxSteps];
        if (generateStructures) {
            Registry<Structure> structureReg = registries.registryOrThrow(Registries.STRUCTURE);
            for (Structure structure : structureReg) {
                int stepOrd = structure.step().ordinal();
                if (stepOrd >= 0 && stepOrd < structuresPerStep.length) {
                    structuresPerStep[stepOrd]++;
                }
            }
        }
    }

    public static boolean isBclibFeatureRotationActive() {
        return BCLIB_ROTATION_ACTIVE;
    }

    /**
     * Mirrors BCLib's {@code ChunkGeneratorMixin.bclib_updateFeatureSeed} (@ModifyArg on setFeatureSeed).
     */
    public static long effectiveDecorationSeed(long decorationSeed, int featureIteratorSeed, boolean bclibRotation) {
        return bclibRotation ? Long.rotateRight(decorationSeed, featureIteratorSeed) : decorationSeed;
    }

    /**
     * Counts all {@code WorldgenRandom.setFeatureSeed} invocations in {@code ChunkGenerator.applyBiomeDecoration}
     * prior to the first placed feature of {@code targetStep}.
     */
    public static int countPriorSeedCalls(
            int targetStep,
            int[] structuresPerStep,
            int[] activeFeaturesPerStep
    ) {
        int count = 0;
        for (int step = 0; step < targetStep; step++) {
            if (step < structuresPerStep.length) {
                count += structuresPerStep[step];
            }
            if (step < activeFeaturesPerStep.length) {
                count += activeFeaturesPerStep[step];
            }
        }
        if (targetStep >= 0 && targetStep < structuresPerStep.length) {
            count += structuresPerStep[targetStep];
        }
        return count;
    }

    public List<FeatureSorter.StepFeatureData> getFeaturesPerStep() {
        return featuresPerStep;
    }

    public int stepCount() {
        return featuresPerStep.size();
    }

    @Nullable
    public FeatureSorter.StepFeatureData getStepData(int stepOrdinal) {
        return stepOrdinal >= 0 && stepOrdinal < featuresPerStep.size() ? featuresPerStep.get(stepOrdinal) : null;
    }

    /**
     * Collects all unique possible biomes present across the 3x3 chunk neighborhood around (cx, cz),
     * matching Vanilla's {@code LevelChunkSection.getBiomes().getAll(...)} scan.
     */
    public Set<Holder<Biome>> collectRegionBiomes(
            RegionWorldGenLevel genLevel,
            @Nullable NoiseGraphCompiler.CompiledTerrainEvaluator terrain,
            int cx,
            int cz
    ) {
        ObjectArraySet<Holder<Biome>> regionBiomes = new ObjectArraySet<>();
        int minQy = QuartPos.fromBlock(genLevel.getMinBuildHeight());
        int maxQy = QuartPos.fromBlock(genLevel.getMinBuildHeight() + genLevel.getHeight() - 1);

        for (int dz = -1; dz <= 1; dz++) {
            int ccz = cz + dz;
            for (int dx = -1; dx <= 1; dx++) {
                int ccx = cx + dx;
                Set<Holder<Biome>> chunkBiomes = getOrSampleChunkBiomes(genLevel, terrain, ccx, ccz, minQy, maxQy);
                regionBiomes.addAll(chunkBiomes);
            }
        }
        return regionBiomes;
    }

    /**
     * Executes only features where {@code selectedMask[idx]} is true in {@code stepOrdinal},
     * while advancing the feature-iterator seed counter across every active feature from step 0.
     */
    public void runSelectedFeaturesInStep(
            int stepOrdinal,
            boolean[] selectedMask,
            RegionWorldGenLevel genLevel,
            @Nullable NoiseGraphCompiler.CompiledTerrainEvaluator terrain,
            int cx,
            int cz,
            WorldgenRandom random,
            long decorationSeed,
            AtomicInteger errorCounter,
            String logPrefix
    ) {
        if (stepOrdinal < 0 || stepOrdinal >= featuresPerStep.size() || selectedMask.length == 0) {
            return;
        }
        Set<Holder<Biome>> regionBiomes = collectRegionBiomes(genLevel, terrain, cx, cz);
        BitSet targetActive = collectActiveIndices(regionBiomes, stepOrdinal);
        if (targetActive.isEmpty()) {
            return;
        }

        int iter = 0;
        if (bclibRotationActive) {
            int[] activeCounts = new int[stepOrdinal];
            for (int s = 0; s < stepOrdinal; s++) {
                activeCounts[s] = collectActiveIndices(regionBiomes, s).cardinality();
            }
            iter = countPriorSeedCalls(stepOrdinal, structuresPerStep, activeCounts);
        }

        List<PlacedFeature> stepFeatures = featuresPerStep.get(stepOrdinal).features();
        ChunkPos chunkPos = new ChunkPos(cx, cz);
        BlockPos origin = SectionPos.of(chunkPos, genLevel.getMinSection()).origin();

        for (int idx = targetActive.nextSetBit(0); idx >= 0; idx = targetActive.nextSetBit(idx + 1)) {
            if (idx < selectedMask.length && selectedMask[idx] && idx < stepFeatures.size()) {
                PlacedFeature pf = stepFeatures.get(idx);
                if (blacklistedFeatures.contains(pf)) {
                    iter++;
                    continue;
                }
                long effectiveSeed = effectiveDecorationSeed(decorationSeed, iter, bclibRotationActive);
                random.setFeatureSeed(effectiveSeed, idx, stepOrdinal);
                try {
                    pf.placeWithBiomeCheck(genLevel, generator, random, origin);
                    recordFeatureSuccess(consecutiveFeatureFailures, pf);
                } catch (Throwable t) {
                    int streak = recordFeatureFailure(consecutiveFeatureFailures, blacklistedFeatures, pf);
                    if (errorCounter.incrementAndGet() <= 5) {
                        if (streak >= MAX_CONSECUTIVE_FAILURES) {
                            SeedgenLodMod.LOGGER.warn("{} step {} feature {} failed {} consecutive times & blacklisted for session at {}: {}",
                                    logPrefix, stepOrdinal, idx, streak, chunkPos, t.toString(), t);
                        } else {
                            SeedgenLodMod.LOGGER.warn("{} step {} feature {} failed ({}/{}) at {}: {}",
                                    logPrefix, stepOrdinal, idx, streak, MAX_CONSECUTIVE_FAILURES, chunkPos, t.toString());
                        }
                    }
                }
            }
            iter++;
        }
    }

    /**
     * Resets the consecutive failure streak for {@code feature} after a successful placement.
     */
    public static <T> void recordFeatureSuccess(
            ConcurrentHashMap<T, AtomicInteger> consecutiveFailures,
            T feature
    ) {
        AtomicInteger counter = consecutiveFailures.get(feature);
        if (counter != null) {
            counter.set(0);
        }
    }

    /**
     * Increments the consecutive failure streak for {@code feature} and blacklists it once the streak
     * reaches {@link #MAX_CONSECUTIVE_FAILURES}. Returns the updated consecutive failure count.
     */
    public static <T> int recordFeatureFailure(
            ConcurrentHashMap<T, AtomicInteger> consecutiveFailures,
            Set<T> blacklisted,
            T feature
    ) {
        int streak = consecutiveFailures
                .computeIfAbsent(feature, k -> new AtomicInteger(0))
                .incrementAndGet();
        if (streak >= MAX_CONSECUTIVE_FAILURES) {
            blacklisted.add(feature);
        }
        return streak;
    }

    public boolean isFeatureBlacklisted(PlacedFeature pf) {
        return blacklistedFeatures.contains(pf);
    }

    public int getConsecutiveFailureCount(PlacedFeature pf) {
        AtomicInteger counter = consecutiveFeatureFailures.get(pf);
        return counter != null ? counter.get() : 0;
    }

    public int getBlacklistedFeatureCount() {
        return blacklistedFeatures.size();
    }

    public BitSet collectActiveIndices(Set<Holder<Biome>> regionBiomes, int stepOrdinal) {
        if (stepOrdinal < 0 || stepOrdinal >= featuresPerStep.size()) {
            return new BitSet(0);
        }
        BitSet active = new BitSet(featuresPerStep.get(stepOrdinal).features().size());
        for (Holder<Biome> holder : regionBiomes) {
            for (int idx : getIndicesForBiomeStep(holder.value(), stepOrdinal)) {
                active.set(idx);
            }
        }
        return active;
    }

    private int[] getIndicesForBiomeStep(Biome biome, int stepOrdinal) {
        int[][] perStep = biomeStepIndices.get(biome);
        if (perStep == null) {
            perStep = buildBiomeStepIndices(biome);
            biomeStepIndices.putIfAbsent(biome, perStep);
        }
        return stepOrdinal >= 0 && stepOrdinal < perStep.length ? perStep[stepOrdinal] : new int[0];
    }

    private int[][] buildBiomeStepIndices(Biome biome) {
        List<HolderSet<PlacedFeature>> featuresByStep = biome.getGenerationSettings().features();
        int stepTotal = featuresPerStep.size();
        int[][] result = new int[stepTotal][];
        for (int s = 0; s < stepTotal; s++) {
            if (s >= featuresByStep.size()) {
                result[s] = new int[0];
                continue;
            }
            var indexMapping = featuresPerStep.get(s).indexMapping();
            IntArrayList list = new IntArrayList();
            for (Holder<PlacedFeature> holder : featuresByStep.get(s)) {
                int idx = indexMapping.applyAsInt(holder.value());
                if (idx >= 0) {
                    list.add(idx);
                }
            }
            int[] arr = list.toIntArray();
            Arrays.sort(arr);
            result[s] = arr;
        }
        return result;
    }

    private Set<Holder<Biome>> getOrSampleChunkBiomes(
            RegionWorldGenLevel genLevel,
            @Nullable NoiseGraphCompiler.CompiledTerrainEvaluator terrain,
            int ccx,
            int ccz,
            int minQy,
            int maxQy
    ) {
        long chunkKey = ChunkPos.asLong(ccx, ccz);
        Set<Holder<Biome>> cached = chunkBiomesCache.get(chunkKey);
        if (cached != null) {
            return cached;
        }

        ObjectArraySet<Holder<Biome>> collected = new ObjectArraySet<>();
        ChunkAccess chunk = !genLevel.hasVoxelBackend() ? genLevel.getChunk(ccx, ccz, ChunkStatus.BIOMES, false) : null;
        if (chunk != null && chunk.getPersistedStatus().isOrAfter(ChunkStatus.BIOMES)) {
            for (LevelChunkSection section : chunk.getSections()) {
                section.getBiomes().getAll(collected::add);
            }
        } else if (terrain != null) {
            int baseQx = ccx << 2;
            int baseQz = ccz << 2;
            for (int qy = minQy; qy <= maxQy; qy++) {
                for (int qz = 0; qz < 4; qz++) {
                    for (int qx = 0; qx < 4; qx++) {
                        Holder<Biome> holder = terrain.sampleBiomeHolderQuart(baseQx + qx, qy, baseQz + qz);
                        if (holder != null) {
                            collected.add(holder);
                        }
                    }
                }
            }
        } else {
            int baseQx = ccx << 2;
            int baseQz = ccz << 2;
            for (int qy = minQy; qy <= maxQy; qy++) {
                for (int qz = 0; qz < 4; qz++) {
                    for (int qx = 0; qx < 4; qx++) {
                        Holder<Biome> holder = genLevel.getUncachedNoiseBiome(baseQx + qx, qy, baseQz + qz);
                        if (holder != null) {
                            collected.add(holder);
                        }
                    }
                }
            }
        }
        collected.retainAll(possibleBiomes);
        Set<Holder<Biome>> frozen = collected.isEmpty() ? Collections.emptySet() : Set.copyOf(collected);
        if (chunkBiomesCache.size() >= MAX_CHUNK_BIOME_CACHE) {
            chunkBiomesCache.clear();
        }
        chunkBiomesCache.putIfAbsent(chunkKey, frozen);
        return frozen;
    }

    private static boolean resolveGenerateStructures(@Nullable ServerLevel serverLevel) {
        if (serverLevel == null || serverLevel.getServer() == null) {
            return true;
        }
        try {
            return serverLevel.getServer().getWorldData().worldGenOptions().generateStructures();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static boolean detectBclibFeatureRotation() {
        try {
            ChunkGenerator.class.getDeclaredField("bclib_featureIteratorSeed");
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}

