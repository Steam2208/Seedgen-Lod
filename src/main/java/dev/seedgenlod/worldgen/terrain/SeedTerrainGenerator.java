package dev.seedgenlod.worldgen.terrain;

import dev.seedgenlod.worldgen.context.RegionWorldGenLevel;

import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.longs.LongSets;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderSet;
import net.minecraft.core.QuartPos;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.biome.TheEndBiomeSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.CarvingMask;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.dimension.BuiltinDimensionTypes;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.RandomSupport;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.carver.CarvingContext;
import net.minecraft.world.level.levelgen.carver.ConfiguredWorldCarver;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.synth.NormalNoise;

import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.bake.NoiseGraphCompiler;
import dev.seedgenlod.worldgen.AutonomousWorldGenEngine;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.ticks.ProtoChunkTicks;
import javax.annotation.Nullable;
import java.util.ArrayList;

/**
 * Generates vanilla terrain chunks (biomes + 3D noise + surface rules) directly from a world seed
 * without requiring a ServerLevel, chunk tickets, or disk region writes.
 */
public final class SeedTerrainGenerator {
    private final ResourceKey<Level> dimension;
    private final long seed;
    private final long obfuscatedSeed;
    private final RegistryAccess registries;
    @Nullable
    private final ServerLevel serverLevel;
    private final LevelHeightAccessor heightAccessor;
    private final Registry<Biome> biomeRegistry;
    private final DimensionType dimensionType;
    private final BiomeSource biomeSource;
    private final ChunkGenerator chunkGenerator;
    @Nullable
    private final NoiseBasedChunkGenerator noiseGenerator;
    private final LodTerrainProvider.Tier terrainTier;
    @Nullable
    private final LodTerrainProvider customTerrainProvider;
    private final RandomState randomState;
    private final WorldGenerationContext worldGenContext;
    private final StructureManager noOpStructureManager;
    private final int seaLevel;
    private final ConcurrentHashMap<Long, ProtoChunk> surfaceCache = new ConcurrentHashMap<>();
    private final Queue<Long> surfaceCacheOrder = new ConcurrentLinkedQueue<>();
    private final FastLodColumnGenerator fastLodGenerator = new FastLodColumnGenerator(this);
    private final int maxSurfaceCache;
    private static final int BASE_SURFACE_CACHE = 384;
    private static final AtomicInteger LOGGED_FEATURE_ERRORS = new AtomicInteger(0);
    private static final AtomicInteger LOGGED_FEATURE_SUMMARY = new AtomicInteger(0);

    public SeedTerrainGenerator(
            RegistryAccess registries,
            ResourceKey<Level> dimension,
            LevelHeightAccessor heightAccessor,
            long seed,
            @Nullable ChunkGenerator serverGenerator,
            @Nullable ServerLevel serverLevel) {
        this.dimension = dimension;
        this.seed = seed;
        this.obfuscatedSeed = BiomeManager.obfuscateSeed(seed);
        this.registries = registries;
        this.serverLevel = serverLevel;
        this.heightAccessor = heightAccessor;
        this.biomeRegistry = registries.registryOrThrow(Registries.BIOME);

        Registry<DimensionType> dimTypes = registries.registryOrThrow(Registries.DIMENSION_TYPE);
        if (dimension == Level.NETHER) {
            this.dimensionType = dimTypes.getOrThrow(BuiltinDimensionTypes.NETHER);
        } else if (dimension == Level.END) {
            this.dimensionType = dimTypes.getOrThrow(BuiltinDimensionTypes.END);
        } else {
            this.dimensionType = dimTypes.getOrThrow(BuiltinDimensionTypes.OVERWORLD);
        }

        HolderGetter<NoiseGeneratorSettings> noiseSettingsLookup =
                registries.lookupOrThrow(Registries.NOISE_SETTINGS);
        HolderGetter<NormalNoise.NoiseParameters> noiseParamsLookup =
                registries.lookupOrThrow(Registries.NOISE);
        HolderGetter<MultiNoiseBiomeSourceParameterList> multiNoiseParamsLookup =
                registries.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST);

        Holder<NoiseGeneratorSettings> settings;
        BiomeSource fallbackBiomeSource;

        if (serverGenerator instanceof NoiseBasedChunkGenerator serverNoiseGen) {
            settings = serverNoiseGen.generatorSettings();
            fallbackBiomeSource = serverNoiseGen.getBiomeSource();
        } else if (dimension == Level.NETHER) {
            settings = noiseSettingsLookup.getOrThrow(NoiseGeneratorSettings.NETHER);
            fallbackBiomeSource = MultiNoiseBiomeSource.createFromPreset(
                    multiNoiseParamsLookup.getOrThrow(MultiNoiseBiomeSourceParameterLists.NETHER));
        } else if (dimension == Level.END) {
            settings = noiseSettingsLookup.getOrThrow(NoiseGeneratorSettings.END);
            fallbackBiomeSource = TheEndBiomeSource.create(registries.lookupOrThrow(Registries.BIOME));
        } else {
            settings = noiseSettingsLookup.getOrThrow(NoiseGeneratorSettings.OVERWORLD);
            fallbackBiomeSource = MultiNoiseBiomeSource.createFromPreset(
                    multiNoiseParamsLookup.getOrThrow(MultiNoiseBiomeSourceParameterLists.OVERWORLD));
        }

        if (serverLevel != null && serverGenerator != null) {
            this.chunkGenerator = serverGenerator;
            this.biomeSource = serverGenerator.getBiomeSource();
            this.randomState = serverLevel.getChunkSource().randomState();
            LodTerrainProvider custom = LodTerrainProvider.findCustomProvider(serverGenerator);
            this.customTerrainProvider = custom;
            if (serverGenerator instanceof NoiseBasedChunkGenerator serverNoiseGen && !overridesTerrainFill(serverNoiseGen)) {
                this.noiseGenerator = serverNoiseGen;
                this.seaLevel = serverNoiseGen.generatorSettings().value().seaLevel();
                this.terrainTier = (custom != null) ? LodTerrainProvider.Tier.CUSTOM : LodTerrainProvider.Tier.NOISE_ROUTER;
            } else {
                this.noiseGenerator = null;
                this.seaLevel = serverGenerator.getSeaLevel();
                this.terrainTier = (custom != null)
                        ? LodTerrainProvider.Tier.CUSTOM
                        : detectCustomTier(serverGenerator, heightAccessor, this.randomState);
            }
            SeedgenLodMod.LOGGER.info(
                    "SeedTerrainGenerator selected tier {} for ChunkGenerator {}",
                    this.terrainTier, serverGenerator.getClass().getSimpleName()
            );
        } else {
            Holder<NoiseGeneratorSettings> optimizedSettings = stripOreVeins(settings);
            this.biomeSource = fallbackBiomeSource;
            NoiseBasedChunkGenerator localNoiseGen = new NoiseBasedChunkGenerator(fallbackBiomeSource, optimizedSettings);
            this.chunkGenerator = localNoiseGen;
            this.noiseGenerator = localNoiseGen;
            this.customTerrainProvider = null;
            this.terrainTier = LodTerrainProvider.Tier.NOISE_ROUTER;
            this.seaLevel = optimizedSettings.value().seaLevel();
            this.randomState = RandomState.create(optimizedSettings.value(), noiseParamsLookup, seed);
        }
        this.worldGenContext = new WorldGenerationContext(this.chunkGenerator, heightAccessor);
        this.noOpStructureManager = new NoOpStructureManager(seed);
        int secCount = Math.max(1, heightAccessor.getSectionsCount());
        this.maxSurfaceCache = Math.max(48, Math.min(BASE_SURFACE_CACHE, (BASE_SURFACE_CACHE * 24) / secCount));
    }

    public static boolean overridesTerrainFill(NoiseBasedChunkGenerator gen) {
        return SeedTierDetector.overridesTerrainFill(gen);
    }

    public static LodTerrainProvider.Tier detectCustomTier(
            ChunkGenerator gen,
            LevelHeightAccessor heightAccessor,
            RandomState rs
    ) {
        return SeedTierDetector.detectCustomTier(gen, heightAccessor, rs);
    }

    private static Holder<NoiseGeneratorSettings> stripOreVeins(Holder<NoiseGeneratorSettings> originalHolder) {
        return SeedTierDetector.stripOreVeins(originalHolder);
    }

    public static boolean isSupportedDimension(ResourceKey<Level> dimension) {
        return SeedTierDetector.isSupportedDimension(dimension);
    }

    public long getSeed() {
        return seed;
    }

    public ChunkGenerator getChunkGenerator() {
        return chunkGenerator;
    }

    @Nullable
    public NoiseBasedChunkGenerator getNoiseGenerator() {
        return noiseGenerator;
    }

    public LodTerrainProvider.Tier getTerrainTier() {
        return terrainTier;
    }

    @Nullable
    public LodTerrainProvider getCustomTerrainProvider() {
        return customTerrainProvider;
    }

    public RandomState getRandomState() {
        return randomState;
    }

    public Registry<Biome> getBiomeRegistry() {
        return biomeRegistry;
    }

    public RegistryAccess getRegistries() {
        return registries;
    }

    @Nullable
    public ServerLevel getServerLevel() {
        return serverLevel;
    }

    public ResourceKey<Level> getDimension() {
        return dimension;
    }

    long getObfuscatedSeed() {
        return obfuscatedSeed;
    }

    BiomeSource getBiomeSource() {
        return biomeSource;
    }

    LevelHeightAccessor getHeightAccessor() {
        return heightAccessor;
    }

    DimensionType getDimensionType() {
        return dimensionType;
    }

    WorldGenerationContext getWorldGenContext() {
        return worldGenContext;
    }

    StructureManager getNoOpStructureManager() {
        return noOpStructureManager;
    }

    int getSeaLevel() {
        return seaLevel;
    }

    /**
     * Ultra-fast 4x4 heightmap + biome surface sampler (16 column samples per chunk, no 3D caves).
     * Ideal for distant LODs with minimal CPU usage.
     */
    public FastSurfaceChunk generateFastSurfaceChunk(ChunkPos pos) {
        return fastLodGenerator.generateFastSurfaceChunk(pos);
    }

    public record FastSurfaceChunk(
            int chunkX,
            int chunkZ,
            int seaLevel,
            boolean hasWaterSea,
            int[] heights4x4,
            BlockState[] topBlocks4x4,
            BlockState[] subBlocks4x4,
            Biome[] biomes4x4
    ) {
    }

    /**
     * Generates a 16x16 voxel-column surface directly at the target LOD level (0..4)
     * using an 8x8 heightmap+biome sample grid (64 samples cover up to 256x256 blocks at lod4!).
     */
    public FastLodSectionColumn generateFastLodColumn(int lodLevel, int sx, int sz) {
        return fastLodGenerator.generateFastLodColumn(lodLevel, sx, sz);
    }

    public record FastLodSectionColumn(
            int lodLevel,
            int sx,
            int sz,
            int seaLevel,
            boolean hasWaterSea,
            int[] heights8x8,
            BlockState[] topBlocks8x8,
            BlockState[] subBlocks8x8,
            BlockState[] treeLeaves8x8,
            byte[] treeHeights8x8,
            Biome[] biomes8x8
    ) {
    }

    public record GeneratedChunkResult(
            ProtoChunk centerChunk,
            Map<Long, List<RegionWorldGenLevel.OverhangBlock>> neighborOverhangs
    ) {
    }

    /**
     * Exact 1:1 LOD0 column pipeline matching vanilla ChunkGenerator:
     * createBiomes -> fillFromNoise (with real Beardifier) -> buildSurface (with ReTerraForged ErodeFeature)
     * -> applyCarvers -> StreamsReflowing -> ExactSeedStructurePlacer -> ExactSeedTreePlacer -> Snow.
     * Avoids generating 8 neighbor ProtoChunks by backing neighbor queries with CompiledTerrainEvaluator.
     */
    public AutonomousWorldGenEngine.GeneratedLodColumn generateExactLod0Column(
            int cx,
            int cz,
            AutonomousWorldGenEngine autoEngine
    ) {
        return fastLodGenerator.generateExactLod0Column(cx, cz, autoEngine);
    }

    /**
     * Generates a 1:1 ProtoChunk with biomes, 3D noise, surface rules, caves, rivers/lakes, and 3x3 vegetation
     * (real trees, giant mushrooms, snow, StreamsReflowing) using cached 3x3 neighbor surface chunks.
     */
    public ProtoChunk generateChunk(ChunkPos pos) {
        return generateChunkWithOverhangs(pos).centerChunk();
    }

    /**
     * Generates a decorated carved 1:1 ProtoChunk (BIOMES -> NOISE -> SURFACE -> CARVERS -> cave/biome decoration)
     * ideal for upgrading underground cave geometry and Alpine/lush/dripstone features.
     */
    public ProtoChunk generateCarvedChunk(ChunkPos pos) {
        return generateCarvedChunkWithOverhangs(pos).centerChunk();
    }

    /**
     * Generates a decorated carved 1:1 ProtoChunk along with cross-chunk feature overhangs
     * (underground lush trees, vines, amethyst/dripstone clusters, and surface canopy).
     */
    public GeneratedChunkResult generateCarvedChunkWithOverhangs(ChunkPos pos) {
        ProtoChunk[] grid3x3 = new ProtoChunk[9];
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                ChunkPos nPos = new ChunkPos(pos.x + dx, pos.z + dz);
                grid3x3[(dz + 1) * 3 + (dx + 1)] = getOrCreateSurfaceChunk(nPos);
            }
        }

        ProtoChunk centerCopy = cloneSurfaceChunk(grid3x3[4]);
        grid3x3[4] = centerCopy;

        BiomeManager biomeManager = new BiomeManager(centerCopy, obfuscatedSeed);
        Map<Long, List<RegionWorldGenLevel.OverhangBlock>> overhangs = placeDecorationSteps(
                grid3x3, pos.x, pos.z, biomeManager, CARVED_DECORATION_STEPS);
        centerCopy.setPersistedStatus(ChunkStatus.FEATURES);
        return new GeneratedChunkResult(centerCopy, overhangs);
    }

    /**
     * Generates a 1:1 ProtoChunk along with feature blocks that spilled into neighboring chunks (e.g. tree canopies).
     */
    public GeneratedChunkResult generateChunkWithOverhangs(ChunkPos pos) {
        ProtoChunk[] grid3x3 = new ProtoChunk[9];
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                ChunkPos nPos = new ChunkPos(pos.x + dx, pos.z + dz);
                grid3x3[(dz + 1) * 3 + (dx + 1)] = getOrCreateSurfaceChunk(nPos);
            }
        }

        ProtoChunk centerCopy = cloneSurfaceChunk(grid3x3[4]);
        grid3x3[4] = centerCopy;

        BiomeManager biomeManager = new BiomeManager(centerCopy, obfuscatedSeed);
        Map<Long, List<RegionWorldGenLevel.OverhangBlock>> overhangs = placeSurfaceFeatures(grid3x3, pos.x, pos.z, biomeManager);
        centerCopy.setPersistedStatus(ChunkStatus.FEATURES);
        return new GeneratedChunkResult(centerCopy, overhangs);
    }

    private ProtoChunk getOrCreateSurfaceChunk(ChunkPos pos) {
        long key = pos.toLong();
        ProtoChunk cached = surfaceCache.get(key);
        if (cached != null) {
            return cached;
        }
        ProtoChunk chunk = new ProtoChunk(pos, UpgradeData.EMPTY, heightAccessor, biomeRegistry, null);
        chunkGenerator.createBiomes(randomState, Blender.empty(), noOpStructureManager, chunk).join();
        chunk.setPersistedStatus(ChunkStatus.BIOMES);
        chunkGenerator.fillFromNoise(Blender.empty(), randomState, noOpStructureManager, chunk).join();
        chunk.setPersistedStatus(ChunkStatus.NOISE);
        BiomeManager biomeManager = new BiomeManager(chunk, obfuscatedSeed);
        NoiseBasedChunkGenerator nbGen = this.noiseGenerator;
        if (nbGen != null) {
            nbGen.buildSurface(
                    chunk,
                    worldGenContext,
                    randomState,
                    noOpStructureManager,
                    biomeManager,
                    biomeRegistry,
                    Blender.empty()
            );
        }
        chunk.setPersistedStatus(ChunkStatus.SURFACE);
        applySurfaceCarvers(chunk, biomeManager);
        chunk.setPersistedStatus(ChunkStatus.CARVERS);
        Heightmap.primeHeightmaps(chunk, EnumSet.of(
                Heightmap.Types.WORLD_SURFACE_WG,
                Heightmap.Types.OCEAN_FLOOR_WG,
                Heightmap.Types.MOTION_BLOCKING,
                Heightmap.Types.MOTION_BLOCKING_NO_LEAVES
        ));
        ProtoChunk existing = surfaceCache.putIfAbsent(key, chunk);
        if (existing == null) {
            NoiseGraphCompiler.recordAndTrimMap(surfaceCache, surfaceCacheOrder, key, maxSurfaceCache);
        }
        return existing != null ? existing : chunk;
    }

    void applySurfaceCarvers(ProtoChunk chunk, BiomeManager biomeManager) {
        NoiseBasedChunkGenerator nbGen = this.noiseGenerator;
        ChunkPos pos = chunk.getPos();
        if (nbGen == null) {
            if (serverLevel == null) {
                return;
            }
            try {
                StaticCache2D<GenerationChunkHolder> cache = StaticCache2D.create(
                        pos.x, pos.z, 0,
                        (gx, gz) -> new GenerationChunkHolder(new ChunkPos(gx, gz)) {
                            @Override
                            public ChunkAccess getLatestChunk() {
                                return chunk;
                            }

                            @Override
                            public ChunkAccess getChunkIfPresentUnchecked(ChunkStatus status) {
                                return chunk;
                            }

                            @Override
                            public int getTicketLevel() {
                                return 0;
                            }

                            @Override
                            public int getQueueLevel() {
                                return 0;
                            }
                        }
                );
                WorldGenRegion region = new WorldGenRegion(
                        serverLevel,
                        cache,
                        ChunkPyramid.GENERATION_PYRAMID.getStepTo(ChunkStatus.CARVERS),
                        chunk
                );
                chunkGenerator.applyCarvers(
                        region, seed, randomState, biomeManager, noOpStructureManager, chunk, GenerationStep.Carving.AIR
                );
            } catch (Throwable t) {
                if (LOGGED_FEATURE_ERRORS.incrementAndGet() <= 5) {
                    SeedgenLodMod.LOGGER.warn("Custom carver error at {}", pos, t);
                }
            }
            return;
        }
        BiomeManager carverBiomeManager = biomeManager.withDifferentSource(
                (qx, qy, qz) -> biomeSource.getNoiseBiome(qx, qy, qz, randomState.sampler())
        );
        WorldgenRandom random = new WorldgenRandom(new LegacyRandomSource(RandomSupport.generateUniqueSeed()));
        NoiseGeneratorSettings settings = nbGen.generatorSettings().value();
        int lavaThresholdY = Math.min(-54, settings.seaLevel());
        Aquifer.FluidStatus lavaStatus = new Aquifer.FluidStatus(-54, Blocks.LAVA.defaultBlockState());
        Aquifer.FluidStatus seaStatus = new Aquifer.FluidStatus(settings.seaLevel(), settings.defaultFluid());
        Aquifer.FluidPicker fluidPicker = (x, y, z) -> y < lavaThresholdY ? lavaStatus : seaStatus;

        NoiseChunk noiseChunk = chunk.getOrCreateNoiseChunk(c -> NoiseChunk.forChunk(
                c, randomState, Beardifier.forStructuresInChunk(noOpStructureManager, pos), settings, fluidPicker, Blender.empty()
        ));
        Aquifer aquifer = noiseChunk.aquifer();
        CarvingContext carvingContext = new CarvingContext(
                nbGen,
                registries,
                chunk.getHeightAccessorForGeneration(),
                noiseChunk,
                randomState,
                settings.surfaceRule()
        );
        CarvingMask carvingMask = chunk.getOrCreateCarvingMask(GenerationStep.Carving.AIR);

        for (int dx = -8; dx <= 8; dx++) {
            for (int dz = -8; dz <= 8; dz++) {
                ChunkPos startPos = new ChunkPos(pos.x + dx, pos.z + dz);
                Holder<Biome> startBiome = biomeSource.getNoiseBiome(
                        QuartPos.fromBlock(startPos.getMinBlockX()),
                        0,
                        QuartPos.fromBlock(startPos.getMinBlockZ()),
                        randomState.sampler()
                );
                int carverIdx = 0;
                for (Holder<ConfiguredWorldCarver<?>> holder : startBiome.value().getGenerationSettings().getCarvers(GenerationStep.Carving.AIR)) {
                    ConfiguredWorldCarver<?> carver = holder.value();
                    random.setLargeFeatureSeed(seed + carverIdx, startPos.x, startPos.z);
                    if (carver.isStartChunk(random)) {
                        try {
                            carver.carve(carvingContext, chunk, carverBiomeManager::getBiome, random, aquifer, startPos, carvingMask);
                        } catch (Throwable t) {
                            if (LOGGED_FEATURE_ERRORS.incrementAndGet() <= 5) {
                                SeedgenLodMod.LOGGER.warn("Carver error at {}", pos, t);
                            }
                        }
                    }
                    carverIdx++;
                }
            }
        }
    }

    private ProtoChunk cloneSurfaceChunk(ProtoChunk src) {
        LevelChunkSection[] srcSections = src.getSections();
        LevelChunkSection[] clonedSections = new LevelChunkSection[srcSections.length];
        for (int i = 0; i < srcSections.length; i++) {
            LevelChunkSection s = srcSections[i];
            if (s != null) {
                LevelChunkSection freshSec = new LevelChunkSection(biomeRegistry);
                if (!s.hasOnlyAir()) {
                    synchronized (s) {
                        for (int y = 0; y < 16; y++) {
                            for (int z = 0; z < 16; z++) {
                                for (int x = 0; x < 16; x++) {
                                    BlockState st = s.getBlockState(x, y, z);
                                    if (!st.isAir()) {
                                        freshSec.setBlockState(x, y, z, st, false);
                                    }
                                }
                            }
                        }
                    }
                }
                clonedSections[i] = new LevelChunkSection(freshSec.getStates(), s.getBiomes());
            }
        }
        ProtoChunk copy = new ProtoChunk(
                src.getPos(),
                UpgradeData.EMPTY,
                clonedSections,
                new ProtoChunkTicks<>(),
                new ProtoChunkTicks<>(),
                heightAccessor,
                biomeRegistry,
                null
        );
        copy.setPersistedStatus(ChunkStatus.CARVERS);
        Heightmap.primeHeightmaps(copy, EnumSet.of(
                Heightmap.Types.WORLD_SURFACE_WG,
                Heightmap.Types.OCEAN_FLOOR_WG,
                Heightmap.Types.MOTION_BLOCKING,
                Heightmap.Types.MOTION_BLOCKING_NO_LEAVES
        ));
        return copy;
    }

    private static final int[] SURFACE_DECORATION_STEPS = {
            GenerationStep.Decoration.LAKES.ordinal(),
            GenerationStep.Decoration.LOCAL_MODIFICATIONS.ordinal(),
            GenerationStep.Decoration.SURFACE_STRUCTURES.ordinal(),
            GenerationStep.Decoration.VEGETAL_DECORATION.ordinal(),
            GenerationStep.Decoration.TOP_LAYER_MODIFICATION.ordinal()
    };

    private static final int[] CARVED_DECORATION_STEPS = {
            GenerationStep.Decoration.LOCAL_MODIFICATIONS.ordinal(),
            GenerationStep.Decoration.UNDERGROUND_STRUCTURES.ordinal(),
            GenerationStep.Decoration.UNDERGROUND_DECORATION.ordinal(),
            GenerationStep.Decoration.VEGETAL_DECORATION.ordinal()
    };

    private Map<Long, List<RegionWorldGenLevel.OverhangBlock>> placeSurfaceFeatures(ProtoChunk[] grid3x3, int cx, int cz, BiomeManager biomeManager) {
        return placeDecorationSteps(grid3x3, cx, cz, biomeManager, SURFACE_DECORATION_STEPS);
    }

    private Map<Long, List<RegionWorldGenLevel.OverhangBlock>> placeDecorationSteps(
            ProtoChunk[] grid3x3, int cx, int cz, BiomeManager biomeManager, int[] steps) {
        ProtoChunk chunk = grid3x3[4];
        ChunkPos pos = chunk.getPos();
        Set<Holder<Biome>> chunkBiomes = new LinkedHashSet<>();
        for (LevelChunkSection section : chunk.getSections()) {
            if (section == null) continue;
            section.getBiomes().getAll(chunkBiomes::add);
        }
        if (chunkBiomes.isEmpty()) {
            return Collections.emptyMap();
        }

        WorldgenRandom random = new WorldgenRandom(new XoroshiroRandomSource(0L));
        long decorationSeed = random.setDecorationSeed(seed, pos.getMinBlockX(), pos.getMinBlockZ());
        RegionWorldGenLevel genLevel = new RegionWorldGenLevel(
                grid3x3, cx, cz, registries, serverLevel, dimensionType, biomeManager, random, seed, seaLevel
        );
        BlockPos origin = pos.getWorldPosition();

        int placedSuccess = 0;
        for (int stepIdx : steps) {
            int featureIdx = 0;
            for (Holder<Biome> biomeHolder : chunkBiomes) {
                List<HolderSet<PlacedFeature>> biomeFeatures = biomeHolder.value().getGenerationSettings().features();
                if (stepIdx >= biomeFeatures.size()) {
                    continue;
                }
                for (Holder<PlacedFeature> placed : biomeFeatures.get(stepIdx)) {
                    random.setFeatureSeed(decorationSeed, featureIdx++, stepIdx);
                    try {
                        if (placed.value().placeWithBiomeCheck(genLevel, chunkGenerator, random, origin)) {
                            placedSuccess++;
                        }
                    } catch (Throwable t) {
                        if (LOGGED_FEATURE_ERRORS.incrementAndGet() <= 5) {
                            SeedgenLodMod.LOGGER.warn("Feature placement error in {} at {}",
                                    placed.unwrapKey().map(k -> k.location().toString()).orElse("unknown"),
                                    pos, t);
                        }
                    }
                }
            }
        }
        if (placedSuccess > 0 && LOGGED_FEATURE_SUMMARY.incrementAndGet() <= 3) {
            SeedgenLodMod.LOGGER.info("Placed {} surface features (3x3) in chunk {} (biomes: {})",
                    placedSuccess, pos, chunkBiomes.size());
        }
        return genLevel.exportNeighborOverhangs();
    }

    /**
     * Minimal StructureManager stub that avoids touching any ServerLevel or ChunkAccess for structures.
     */
    public static final class NoOpStructureManager extends StructureManager {
        @Nullable
        private final RegistryAccess registries;

        public NoOpStructureManager(long seed) {
            this(seed, null);
        }

        public NoOpStructureManager(long seed, @Nullable RegistryAccess registries) {
            super(null, new WorldOptions(seed, false, false), null);
            this.registries = registries;
        }

        @Override
        public RegistryAccess registryAccess() {
            return registries != null ? registries : super.registryAccess();
        }

        @Override
        public List<StructureStart> startsForStructure(ChunkPos chunkPos, Predicate<Structure> predicate) {
            return Collections.emptyList();
        }

        @Override
        public List<StructureStart> startsForStructure(SectionPos sectionPos, Structure structure) {
            return Collections.emptyList();
        }

        @Override
        public Map<Structure, LongSet> getAllStructuresAt(BlockPos pos) {
            return Collections.emptyMap();
        }

        @Override
        public boolean hasAnyStructureAt(BlockPos pos) {
            return false;
        }

        @Override
        public StructureStart getStructureAt(BlockPos pos, Structure structure) {
            return StructureStart.INVALID_START;
        }

        @Override
        public boolean shouldGenerateStructures() {
            return false;
        }

        @Override
        public void addReferenceForStructure(SectionPos sectionPos, Structure structure, long chunkKey, net.minecraft.world.level.chunk.StructureAccess access) {
        }
    }
}
