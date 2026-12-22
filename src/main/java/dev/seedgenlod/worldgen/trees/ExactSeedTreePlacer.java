package dev.seedgenlod.worldgen.trees;

import dev.seedgenlod.worldgen.context.VoxelRegionContext;
import dev.seedgenlod.worldgen.decoration.DecorationFeatureSequence;

import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.visual.BiomeColorMap;
import dev.seedgenlod.visual.BlockPalette;
import dev.seedgenlod.bake.NoiseGraphCompiler;
import dev.seedgenlod.compat.common.CompatFlags;
import dev.seedgenlod.compat.streamsreflowing.StreamsReflowingRunner;
import dev.seedgenlod.worldgen.context.RegionWorldGenLevel;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.QuartPos;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.StructureManager;
import dev.seedgenlod.worldgen.terrain.SeedTerrainGenerator;
import net.minecraft.world.level.dimension.BuiltinDimensionTypes;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.feature.BambooFeature;
import net.minecraft.world.level.levelgen.feature.ChorusPlantFeature;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.HugeFungusFeature;
import net.minecraft.world.level.levelgen.feature.TreeFeature;
import net.minecraft.world.level.levelgen.feature.WeightedPlacedFeature;
import net.minecraft.world.level.levelgen.feature.configurations.FeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.HugeMushroomFeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.RandomBooleanFeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.RandomFeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.SimpleRandomFeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.TreeConfiguration;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;

import javax.annotation.Nullable;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Seed-exact LOD0 tree placer:
 * Executes only tree/woody PlacedFeatures from GenerationStep.Decoration.VEGETAL_DECORATION
 * with exact FeatureSorter indices and XoroshiroRandomSource seeds directly on primitive voxel sections.
 */
public final class ExactSeedTreePlacer {
    private static final int LOCAL_MOD_STEP = GenerationStep.Decoration.LOCAL_MODIFICATIONS.ordinal();
    private static final int UNDERGROUND_DECO_STEP = GenerationStep.Decoration.UNDERGROUND_DECORATION.ordinal();
    private static final int VEG_STEP = GenerationStep.Decoration.VEGETAL_DECORATION.ordinal();
    private static final AtomicInteger LOGGED_ERRORS = new AtomicInteger(0);

    private final long seed;
    private final ChunkGenerator generator;
    private final RegistryAccess registries;
    @Nullable
    private final ServerLevel serverLevel;
    private final LevelHeightAccessor heightAccessor;
    private final DimensionType dimensionType;
    private final Registry<Biome> biomeRegistry;
    private final BlockPalette palette;
    private final NoiseGraphCompiler.CompiledTerrainEvaluator terrain;
    private final BiomeColorMap biomeColorMap;
    private final DecorationFeatureSequence featureSequence;
    private final boolean[] isTreeIndex;
    private final boolean[] isLocalModVisualIndex;
    private final boolean[] isUndergroundVisualIndex;
    private final boolean[] isVegVisualIndex;
    private final boolean hasCustomApplyBiomeDecoration;
    private volatile boolean customDecoratorFailed = false;

    public ExactSeedTreePlacer(
            long seed,
            ChunkGenerator generator,
            RegistryAccess registries,
            @Nullable ServerLevel serverLevel,
            LevelHeightAccessor heightAccessor,
            BlockPalette palette,
            NoiseGraphCompiler.CompiledTerrainEvaluator terrain,
            BiomeColorMap biomeColorMap
    ) {
        this.seed = seed;
        this.generator = generator;
        this.registries = registries;
        this.serverLevel = serverLevel;
        this.heightAccessor = heightAccessor;
        if (serverLevel != null) {
            this.dimensionType = serverLevel.dimensionType();
        } else if (heightAccessor instanceof net.minecraft.world.level.Level level) {
            this.dimensionType = level.dimensionType();
        } else {
            this.dimensionType = registries.registryOrThrow(Registries.DIMENSION_TYPE)
                    .getOrThrow(BuiltinDimensionTypes.OVERWORLD);
        }
        this.biomeRegistry = registries.registryOrThrow(Registries.BIOME);
        this.palette = palette;
        this.terrain = terrain;
        this.biomeColorMap = biomeColorMap;
        this.featureSequence = new DecorationFeatureSequence(generator, registries, serverLevel);
        this.hasCustomApplyBiomeDecoration = detectCustomBiomeDecorator(generator);

        Registry<PlacedFeature> placedReg = registries.registryOrThrow(Registries.PLACED_FEATURE);
        FeatureSorter.StepFeatureData vegStepData = featureSequence.getStepData(VEG_STEP);
        List<PlacedFeature> vegStepFeatures = vegStepData != null ? vegStepData.features() : Collections.emptyList();
        if (!vegStepFeatures.isEmpty()) {
            this.isTreeIndex = new boolean[vegStepFeatures.size()];
            this.isVegVisualIndex = new boolean[vegStepFeatures.size()];
            int treeCount = 0;
            StringBuilder indexedList = new StringBuilder();
            StringBuilder skippedList = new StringBuilder();
            for (int i = 0; i < vegStepFeatures.size(); i++) {
                PlacedFeature pf = vegStepFeatures.get(i);
                ResourceLocation key = placedReg.getKey(pf);
                this.isVegVisualIndex[i] = classifyAsVisualVegFeature(key);
                if (classifyAsTreeFeature(pf, key, 0)) {
                    isTreeIndex[i] = true;
                    treeCount++;
                    if (indexedList.length() > 0) indexedList.append(", ");
                    indexedList.append(key != null ? key : ("#" + i));
                } else {
                    if (skippedList.length() > 0) skippedList.append(", ");
                    skippedList.append(key != null ? key : ("#" + i));
                }
            }
            SeedgenLodMod.LOGGER.info("ExactSeedTreePlacer indexed {}/{} VEGETAL_DECORATION features (bclibRot={}): [{}]",
                    treeCount, vegStepFeatures.size(), DecorationFeatureSequence.isBclibFeatureRotationActive(), indexedList);
            SeedgenLodMod.LOGGER.info("ExactSeedTreePlacer skipped sample: [{}]", skippedList);
        } else {
            this.isTreeIndex = new boolean[0];
            this.isVegVisualIndex = new boolean[0];
        }
        this.isLocalModVisualIndex = buildVisualMask(LOCAL_MOD_STEP, placedReg, false);
        this.isUndergroundVisualIndex = buildVisualMask(UNDERGROUND_DECO_STEP, placedReg, true);
    }

    private boolean[] buildVisualMask(int stepOrdinal, Registry<PlacedFeature> placedReg, boolean undergroundOnlyVisual) {
        FeatureSorter.StepFeatureData data = featureSequence.getStepData(stepOrdinal);
        List<PlacedFeature> features = data != null ? data.features() : Collections.emptyList();
        boolean[] mask = new boolean[features.size()];
        for (int i = 0; i < features.size(); i++) {
            ResourceLocation key = placedReg.getKey(features.get(i));
            if (stepOrdinal == LOCAL_MOD_STEP
                    && CompatFlags.HAS_STREAMS_REFLOWING
                    && key != null
                    && StreamsReflowingRunner.MOD_ID.equals(key.getNamespace())) {
                continue;
            }
            String path = key != null ? key.getPath().toLowerCase(Locale.ROOT) : "";
            if (path.contains("ore_") || path.contains("infested") || path.contains("spring_")
                    || path.contains("monster_room")) {
                continue;
            }
            if (undergroundOnlyVisual) {
                mask[i] = !path.contains("silverfish") && !path.contains("ancient_debris");
            } else {
                mask[i] = true;
            }
        }
        return mask;
    }

    private static boolean classifyAsVisualVegFeature(@Nullable ResourceLocation key) {
        if (key == null) {
            return true;
        }
        String path = key.getPath().toLowerCase(Locale.ROOT);
        return !path.contains("ore_");
    }

    public DecorationFeatureSequence getFeatureSequence() {
        return featureSequence;
    }

    public VoxelRegionContext createContext(
            int cx,
            int cz,
            int seaLevel,
            int[] centerSurfaceYs,
            int[] centerBiomeIds,
            Int2ObjectOpenHashMap<int[]> blockSections,
            Int2ObjectOpenHashMap<int[]> biomeSections
    ) {
        return new VoxelRegionContext(
                cx,
                cz,
                seed,
                seaLevel,
                centerSurfaceYs,
                centerBiomeIds,
                blockSections,
                biomeSections,
                generator,
                registries,
                serverLevel,
                dimensionType,
                biomeRegistry,
                heightAccessor,
                palette,
                terrain,
                biomeColorMap
        );
    }

    public Map<Long, List<RegionWorldGenLevel.OverhangBlock>> placeExactTrees(
            int cx,
            int cz,
            int seaLevel,
            int[] centerSurfaceYs,
            int[] centerBiomeIds,
            Int2ObjectOpenHashMap<int[]> blockSections,
            Int2ObjectOpenHashMap<int[]> biomeSections
    ) {
        if (isTreeIndex.length == 0) {
            return Collections.emptyMap();
        }
        VoxelRegionContext ctx = createContext(
                cx, cz, seaLevel, centerSurfaceYs, centerBiomeIds, blockSections, biomeSections
        );
        placeExactTreesOn(ctx, cx, cz);
        return ctx.getGenLevel().exportNeighborOverhangs();
    }

    private static boolean detectCustomBiomeDecorator(ChunkGenerator generator) {
        if (generator.getClass() == NoiseBasedChunkGenerator.class) {
            return false;
        }
        try {
            var m = generator.getClass().getMethod(
                    "applyBiomeDecoration",
                    WorldGenLevel.class,
                    ChunkAccess.class,
                    StructureManager.class
            );
            Class<?> decl = m.getDeclaringClass();
            return decl != ChunkGenerator.class && decl != NoiseBasedChunkGenerator.class;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public boolean hasCustomBiomeDecorator() {
        return hasCustomApplyBiomeDecoration;
    }

    public void placeVisualFeaturesOn(VoxelRegionContext ctx, int cx, int cz, boolean includeDetailsAndCaves) {
        placeVisualFeaturesOn(ctx, cx, cz, includeDetailsAndCaves, null);
    }

    public void placeVisualFeaturesOn(
            VoxelRegionContext ctx,
            int cx,
            int cz,
            boolean includeDetailsAndCaves,
            @Nullable StructureManager customStructureManager
    ) {
        placeVisualFeaturesOn(
                ctx.getGenLevel(), cx, cz, ctx.getCenterSurfaceYs(),
                ctx.getRandom(), ctx.getDecorationSeed(), includeDetailsAndCaves, includeDetailsAndCaves,
                customStructureManager
        );
    }

    public void placeVisualFeaturesOn(
            VoxelRegionContext ctx,
            int cx,
            int cz,
            boolean includeSurfaceFlora,
            boolean includeUndergroundCaves,
            @Nullable StructureManager customStructureManager
    ) {
        placeVisualFeaturesOn(
                ctx.getGenLevel(), cx, cz, ctx.getCenterSurfaceYs(),
                ctx.getRandom(), ctx.getDecorationSeed(), includeSurfaceFlora, includeUndergroundCaves,
                customStructureManager
        );
    }

    public void placeVisualFeaturesOn(
            RegionWorldGenLevel genLevel,
            int cx,
            int cz,
            int[] centerSurfaceYs,
            WorldgenRandom random,
            long decorationSeed,
            boolean includeDetailsAndCaves
    ) {
        placeVisualFeaturesOn(
                genLevel, cx, cz, centerSurfaceYs, random, decorationSeed,
                includeDetailsAndCaves, includeDetailsAndCaves, null);
    }

    public void placeVisualFeaturesOn(
            RegionWorldGenLevel genLevel,
            int cx,
            int cz,
            int[] centerSurfaceYs,
            WorldgenRandom random,
            long decorationSeed,
            boolean includeSurfaceFlora,
            boolean includeUndergroundCaves,
            @Nullable StructureManager customStructureManager
    ) {
        if (hasCustomApplyBiomeDecoration && !customDecoratorFailed) {
            runCustomBiomeDecorator(genLevel, cx, cz, centerSurfaceYs, customStructureManager);
            return;
        }
        if (isLocalModVisualIndex.length > 0) {
            featureSequence.runSelectedFeaturesInStep(
                    LOCAL_MOD_STEP, isLocalModVisualIndex, genLevel, terrain, cx, cz,
                    random, decorationSeed, LOGGED_ERRORS, "LocalMod"
            );
        }
        if (includeUndergroundCaves && isUndergroundVisualIndex.length > 0) {
            featureSequence.runSelectedFeaturesInStep(
                    UNDERGROUND_DECO_STEP, isUndergroundVisualIndex, genLevel, terrain, cx, cz,
                    random, decorationSeed, LOGGED_ERRORS, "UndergroundDeco"
            );
        }
        boolean[] vegMask = includeSurfaceFlora ? isVegVisualIndex : isTreeIndex;
        if (vegMask.length > 0) {
            featureSequence.runSelectedFeaturesInStep(
                    VEG_STEP, vegMask, genLevel, terrain, cx, cz,
                    random, decorationSeed, LOGGED_ERRORS, "VegDeco"
            );
        }
    }

    public void placeExactTreesOn(VoxelRegionContext ctx, int cx, int cz) {
        if (hasCustomApplyBiomeDecoration && !customDecoratorFailed) {
            runCustomBiomeDecorator(ctx.getGenLevel(), cx, cz, ctx.getCenterSurfaceYs());
            return;
        }
        featureSequence.runSelectedFeaturesInStep(
                VEG_STEP,
                isTreeIndex,
                ctx.getGenLevel(),
                terrain,
                cx,
                cz,
                ctx.getRandom(),
                ctx.getDecorationSeed(),
                LOGGED_ERRORS,
                "Tree"
        );
    }

    public void placeExactTreesOn(
            RegionWorldGenLevel genLevel,
            int cx,
            int cz,
            int[] centerSurfaceYs,
            WorldgenRandom random,
            long decorationSeed
    ) {
        if (hasCustomApplyBiomeDecoration && !customDecoratorFailed) {
            runCustomBiomeDecorator(genLevel, cx, cz, centerSurfaceYs);
            return;
        }
        featureSequence.runSelectedFeaturesInStep(
                VEG_STEP,
                isTreeIndex,
                genLevel,
                terrain,
                cx,
                cz,
                random,
                decorationSeed,
                LOGGED_ERRORS,
                "Tree"
        );
    }

    private void runCustomBiomeDecorator(
            RegionWorldGenLevel genLevel,
            int cx,
            int cz,
            int[] centerSurfaceYs
    ) {
        runCustomBiomeDecorator(genLevel, cx, cz, centerSurfaceYs, null);
    }

    private void runCustomBiomeDecorator(
            RegionWorldGenLevel genLevel,
            int cx,
            int cz,
            int[] centerSurfaceYs,
            @Nullable StructureManager customStructureManager
    ) {
        ProtoChunk carrier = genLevel.getCenterChunk();
        if (carrier == null) {
            carrier = new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.EMPTY, heightAccessor, biomeRegistry, null);
        }
        StructureManager activeStructures = customStructureManager != null
                ? customStructureManager
                : new SeedTerrainGenerator.NoOpStructureManager(seed, registries);
        genLevel.setDecorationWriteFilter(true, centerSurfaceYs);
        try {
            generator.applyBiomeDecoration(genLevel, carrier, activeStructures);
        } catch (Throwable t) {
            if (LOGGED_ERRORS.incrementAndGet() <= 5) {
                SeedgenLodMod.LOGGER.warn("Custom ChunkGenerator.applyBiomeDecoration failed on chunk ({}, {})", cx, cz, t);
            }
        } finally {
            genLevel.setDecorationWriteFilter(false, null);
        }
    }

    private static boolean classifyAsTreeFeature(PlacedFeature pf, @Nullable ResourceLocation key, int depth) {
        if (depth > 12) {
            return false;
        }
        if (key != null) {
            if (CompatFlags.HAS_STREAMS_REFLOWING && StreamsReflowingRunner.MOD_ID.equals(key.getNamespace())) {
                return true;
            }
            String path = key.getPath().toLowerCase(Locale.ROOT);
            if (isNonTreeGroundPlantKey(path)) {
                return false;
            }
        }
        ConfiguredFeature<?, ?> cf = pf.feature().value();
        ResourceLocation cfKey = pf.feature().unwrapKey().map(k -> k.location()).orElse(null);
        if (cfKey != null && isNonTreeGroundPlantKey(cfKey.getPath().toLowerCase(Locale.ROOT))) {
            return false;
        }
        Feature<?> feature = cf.feature();
        FeatureConfiguration config = cf.config();

        if (config instanceof TreeConfiguration
                || config instanceof HugeMushroomFeatureConfiguration
                || feature instanceof TreeFeature
                || feature instanceof BambooFeature
                || feature instanceof HugeFungusFeature
                || feature instanceof ChorusPlantFeature) {
            return true;
        }
        if (config instanceof RandomFeatureConfiguration rfc) {
            if (classifyAsTreeFeature(rfc.defaultFeature.value(),
                    rfc.defaultFeature.unwrapKey().map(k -> k.location()).orElse(null), depth + 1)) {
                return true;
            }
            for (WeightedPlacedFeature wpf : rfc.features) {
                if (classifyAsTreeFeature(wpf.feature.value(),
                        wpf.feature.unwrapKey().map(k -> k.location()).orElse(null), depth + 1)) {
                    return true;
                }
            }
            return false;
        }
        if (config instanceof SimpleRandomFeatureConfiguration srfc) {
            for (Holder<PlacedFeature> child : srfc.features) {
                if (classifyAsTreeFeature(child.value(),
                        child.unwrapKey().map(k -> k.location()).orElse(null), depth + 1)) {
                    return true;
                }
            }
            return false;
        }
        if (config instanceof RandomBooleanFeatureConfiguration rbfc) {
            return classifyAsTreeFeature(rbfc.featureTrue.value(),
                    rbfc.featureTrue.unwrapKey().map(k -> k.location()).orElse(null), depth + 1)
                    || classifyAsTreeFeature(rbfc.featureFalse.value(),
                    rbfc.featureFalse.unwrapKey().map(k -> k.location()).orElse(null), depth + 1);
        }

        // Catch custom modded tree Feature classes (BetterTrees, ReTerraForged TemplateFeature/ChanceFeature/BushFeature, etc.)
        String featClassName = feature.getClass().getName();
        if (featClassName.endsWith(".TemplateFeature") || featClassName.endsWith(".BushFeature")) {
            String path = key != null ? key.getPath().toLowerCase(Locale.ROOT) : "";
            return !path.contains("rock") && !path.contains("boulder") && !path.contains("stone");
        }
        if (featClassName.endsWith(".ChanceFeature")) {
            if (checkChanceConfigEntries(config, depth)) {
                return true;
            }
        }
        ResourceLocation featId = BuiltInRegistries.FEATURE.getKey(feature);
        String combined = ((key != null ? key.toString() : "") + " "
                + (cfKey != null ? cfKey.toString() : "") + " "
                + (featId != null ? featId.toString() : "") + " "
                + featClassName).toLowerCase(Locale.ROOT);
        return combined.contains("tree") || combined.contains("oak") || combined.contains("birch")
                || combined.contains("spruce") || combined.contains("pine") || combined.contains("fir")
                || combined.contains("cedar") || combined.contains("larch") || combined.contains("redwood")
                || combined.contains("sequoia") || combined.contains("willow") || combined.contains("cypress")
                || combined.contains("baobab") || combined.contains("maple") || combined.contains("palm")
                || combined.contains("acacia") || combined.contains("jungle") || combined.contains("cherry")
                || combined.contains("mangrove") || combined.contains("azalea") || combined.contains("kapok")
                || combined.contains("eucalyptus") || combined.contains("magnolia") || combined.contains("jacaranda")
                || combined.contains("joshua") || combined.contains("shrub") || combined.contains("canopy");
    }

    private static boolean checkChanceConfigEntries(FeatureConfiguration config, int depth) {
        try {
            var entriesField = config.getClass().getField("entries");
            Object val = entriesField.get(config);
            if (val instanceof List<?> list) {
                for (Object item : list) {
                    if (item == null) continue;
                    var featField = item.getClass().getField("feature");
                    Object holderObj = featField.get(item);
                    if (holderObj instanceof Holder<?> holder && holder.value() instanceof PlacedFeature childPf) {
                        ResourceLocation childKey = holder.unwrapKey().map(k -> k.location()).orElse(null);
                        if (classifyAsTreeFeature(childPf, childKey, depth + 1)) {
                            return true;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean isNonTreeGroundPlantKey(String path) {
        if (path.endsWith("_trees") || path.startsWith("trees_")) {
            return false;
        }
        return path.contains("patch_grass") || path.contains("tall_grass") || path.contains("fern")
                || path.contains("flower") || path.contains("seagrass") || path.contains("kelp")
                || path.contains("mushroom_normal") || path.contains("sugar_cane")
                || path.contains("pumpkin") || path.contains("melon") || path.contains("berry")
                || path.contains("glow_lichen") || path.contains("vine") || path.contains("dripleaf")
                || path.contains("lily") || path.contains("cactus") || path.contains("dead_bush")
                || path.contains("pink_petals") || path.contains("sea_pickle") || path.contains("moss");
    }
}

