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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.visual.BiomeColorMap;
import dev.seedgenlod.visual.BlockPalette;
import dev.seedgenlod.bake.NoiseGraphCompiler;
import dev.seedgenlod.compat.reterraforged.ReTerraForgedCompat;
import dev.seedgenlod.compat.streamsreflowing.StreamsReflowingRunner;
import dev.seedgenlod.lod.LodSection;
import dev.seedgenlod.worldgen.AutonomousWorldGenEngine;
import dev.seedgenlod.worldgen.structures.ExactSeedStructurePlacer;
import dev.seedgenlod.worldgen.trees.ExactSeedTreePlacer;
import dev.seedgenlod.worldgen.terrain.LodTerrainProvider;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.ticks.ProtoChunkTicks;
import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Locale;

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
    private static final ConcurrentHashMap<Class<?>, Boolean> FILL_OVERRIDE_CACHE = new ConcurrentHashMap<>();
    private static final int MAX_SURFACE_CACHE = 384;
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
    }

    public static boolean overridesTerrainFill(NoiseBasedChunkGenerator gen) {
        Class<?> cls = gen.getClass();
        if (cls == NoiseBasedChunkGenerator.class) {
            return false;
        }
        return FILL_OVERRIDE_CACHE.computeIfAbsent(cls, c -> {
            try {
                var m = c.getMethod("fillFromNoise", Blender.class, RandomState.class, StructureManager.class, net.minecraft.world.level.chunk.ChunkAccess.class);
                if (m.getDeclaringClass() != NoiseBasedChunkGenerator.class && m.getDeclaringClass() != ChunkGenerator.class) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
            try {
                var m2 = c.getMethod("getBaseHeight", int.class, int.class, Heightmap.Types.class, LevelHeightAccessor.class, RandomState.class);
                if (m2.getDeclaringClass() != NoiseBasedChunkGenerator.class && m2.getDeclaringClass() != ChunkGenerator.class) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
            return false;
        });
    }

    public static LodTerrainProvider.Tier detectCustomTier(
            ChunkGenerator gen,
            LevelHeightAccessor heightAccessor,
            RandomState rs
    ) {
        LodTerrainProvider custom = LodTerrainProvider.findCustomProvider(gen);
        if (custom != null) {
            return LodTerrainProvider.Tier.CUSTOM;
        }
        if (gen instanceof NoiseBasedChunkGenerator nb && !overridesTerrainFill(nb)) {
            return LodTerrainProvider.Tier.NOISE_ROUTER;
        }
        int minY = heightAccessor.getMinBuildHeight();
        int maxY = minY + heightAccessor.getHeight();
        int[][] probeCoords = {{0, 0}, {64, 64}, {-64, 48}};
        for (int[] xz : probeCoords) {
            try {
                int h = gen.getBaseHeight(xz[0], xz[1], Heightmap.Types.WORLD_SURFACE_WG, heightAccessor, rs);
                if (h > minY && h <= maxY) {
                    return LodTerrainProvider.Tier.BASE_COLUMN;
                }
            } catch (Throwable ignored) {
            }
        }
        return LodTerrainProvider.Tier.PROTO_SURFACE;
    }

    private static Holder<NoiseGeneratorSettings> stripOreVeins(Holder<NoiseGeneratorSettings> originalHolder) {
        NoiseGeneratorSettings orig = originalHolder.value();
        if (!orig.oreVeinsEnabled()) {
            return originalHolder;
        }
        NoiseRouter r = orig.noiseRouter();
        DensityFunction zero = DensityFunctions.zero();
        NoiseRouter strippedRouter = new NoiseRouter(
                r.barrierNoise(),
                r.fluidLevelFloodednessNoise(),
                r.fluidLevelSpreadNoise(),
                r.lavaNoise(),
                r.temperature(),
                r.vegetation(),
                r.continents(),
                r.erosion(),
                r.depth(),
                r.ridges(),
                r.initialDensityWithoutJaggedness(),
                r.finalDensity(),
                zero,
                zero,
                zero
        );
        NoiseGeneratorSettings stripped = new NoiseGeneratorSettings(
                orig.noiseSettings(),
                orig.defaultBlock(),
                orig.defaultFluid(),
                strippedRouter,
                orig.surfaceRule(),
                orig.spawnTarget(),
                orig.seaLevel(),
                orig.disableMobGeneration(),
                orig.aquifersEnabled(),
                false,
                orig.useLegacyRandomSource()
        );
        return Holder.direct(stripped);
    }

    public static boolean isSupportedDimension(ResourceKey<Level> dimension) {
        return dimension == Level.OVERWORLD || dimension == Level.NETHER || dimension == Level.END;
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

    /**
     * Ultra-fast 4x4 heightmap + biome surface sampler (16 column samples per chunk, no 3D caves).
     * Ideal for distant LODs with minimal CPU usage.
     */
    public FastSurfaceChunk generateFastSurfaceChunk(ChunkPos pos) {
        int baseX = pos.getMinBlockX();
        int baseZ = pos.getMinBlockZ();
        int[] heights = new int[16];
        BlockState[] topBlocks = new BlockState[16];
        BlockState[] subBlocks = new BlockState[16];
        Biome[] biomes = new Biome[16];

        for (int gz = 0; gz < 4; gz++) {
            int wz = baseZ + gz * 4 + 2;
            for (int gx = 0; gx < 4; gx++) {
                int wx = baseX + gx * 4 + 2;
                int idx = (gz << 2) | gx;
                int h = chunkGenerator.getBaseHeight(wx, wz, Heightmap.Types.WORLD_SURFACE_WG, heightAccessor, randomState);
                heights[idx] = h;

                Holder<Biome> biomeHolder = biomeSource.getNoiseBiome(wx >> 2, h >> 2, wz >> 2, randomState.sampler());
                Biome biome = biomeHolder != null ? biomeHolder.value() : null;
                biomes[idx] = biome;

                if (dimension == Level.NETHER) {
                    topBlocks[idx] = Blocks.NETHERRACK.defaultBlockState();
                    subBlocks[idx] = Blocks.NETHERRACK.defaultBlockState();
                } else if (dimension == Level.END) {
                    topBlocks[idx] = Blocks.END_STONE.defaultBlockState();
                    subBlocks[idx] = Blocks.END_STONE.defaultBlockState();
                } else {
                    BlockState top = pickOverworldSurfaceBlock(biomeHolder, biome, h, wx, wz);
                    topBlocks[idx] = top;
                    subBlocks[idx] = (top.is(Blocks.SAND) || top.is(Blocks.RED_SAND))
                            ? Blocks.SANDSTONE.defaultBlockState()
                            : (top.is(Blocks.GRASS_BLOCK) ? Blocks.DIRT.defaultBlockState() : Blocks.STONE.defaultBlockState());
                }
            }
        }
        return new FastSurfaceChunk(pos.x, pos.z, seaLevel, dimension == Level.OVERWORLD, heights, topBlocks, subBlocks, biomes);
    }

    private static BlockState pickOverworldSurfaceBlock(Holder<Biome> holder, Biome biome, int y, int wx, int wz) {
        if (y <= 62) {
            return Blocks.SAND.defaultBlockState();
        }
        if (holder != null) {
            if (holder.is(Biomes.DESERT) || holder.is(Biomes.BEACH)) {
                return Blocks.SAND.defaultBlockState();
            }
            if (holder.is(Biomes.BADLANDS) || holder.is(Biomes.WOODED_BADLANDS) || holder.is(Biomes.ERODED_BADLANDS)) {
                return Blocks.TERRACOTTA.defaultBlockState();
            }
            if (holder.is(Biomes.SNOWY_PLAINS) || holder.is(Biomes.SNOWY_TAIGA) || holder.is(Biomes.ICE_SPIKES)
                    || holder.is(Biomes.FROZEN_PEAKS) || holder.is(Biomes.JAGGED_PEAKS) || holder.is(Biomes.GROVE)) {
                return Blocks.SNOW_BLOCK.defaultBlockState();
            }
            if (holder.is(Biomes.STONY_PEAKS) || holder.is(Biomes.STONY_SHORE) || holder.is(Biomes.WINDSWEPT_HILLS)) {
                return y > 105 ? Blocks.STONE.defaultBlockState() : Blocks.GRASS_BLOCK.defaultBlockState();
            }
            if (holder.is(Biomes.MUSHROOM_FIELDS)) {
                return Blocks.MYCELIUM.defaultBlockState();
            }
        }
        if (y > 140) {
            return Blocks.SNOW_BLOCK.defaultBlockState();
        }
        if (biome != null && biome.coldEnoughToSnow(new BlockPos(wx, y, wz))) {
            return Blocks.SNOW_BLOCK.defaultBlockState();
        }
        return Blocks.GRASS_BLOCK.defaultBlockState();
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
        int scale = 1 << lodLevel;
        int baseWx = sx * 16 * scale;
        int baseWz = sz * 16 * scale;

        int[] heights = new int[64];
        BlockState[] topBlocks = new BlockState[64];
        BlockState[] subBlocks = new BlockState[64];
        BlockState[] treeLeaves = new BlockState[64];
        byte[] treeHeights = new byte[64];
        Biome[] biomes = new Biome[64];

        for (int gz = 0; gz < 8; gz++) {
            int wz = baseWz + (gz * 2 + 1) * scale;
            for (int gx = 0; gx < 8; gx++) {
                int wx = baseWx + (gx * 2 + 1) * scale;
                int idx = (gz << 3) | gx;
                int h = chunkGenerator.getBaseHeight(wx, wz, Heightmap.Types.WORLD_SURFACE_WG, heightAccessor, randomState);
                heights[idx] = h;

                Holder<Biome> biomeHolder = biomeSource.getNoiseBiome(wx >> 2, h >> 2, wz >> 2, randomState.sampler());
                Biome biome = biomeHolder != null ? biomeHolder.value() : null;
                biomes[idx] = biome;

                if (dimension == Level.NETHER) {
                    topBlocks[idx] = Blocks.NETHERRACK.defaultBlockState();
                    subBlocks[idx] = Blocks.NETHERRACK.defaultBlockState();
                } else if (dimension == Level.END) {
                    topBlocks[idx] = Blocks.END_STONE.defaultBlockState();
                    subBlocks[idx] = Blocks.END_STONE.defaultBlockState();
                } else {
                    BlockState top = pickOverworldSurfaceBlock(biomeHolder, biome, h, wx, wz);
                    topBlocks[idx] = top;
                    subBlocks[idx] = (top.is(Blocks.SAND) || top.is(Blocks.RED_SAND))
                            ? Blocks.SANDSTONE.defaultBlockState()
                            : (top.is(Blocks.GRASS_BLOCK) ? Blocks.DIRT.defaultBlockState() : Blocks.STONE.defaultBlockState());

                    if (lodLevel <= 4 && h > seaLevel && top.is(Blocks.GRASS_BLOCK)) {
                        int treeChance = getForestTreeDensity(biomeHolder);
                        if (treeChance > 0) {
                            long hash = (wx * 341873128712L) ^ (wz * 132897987541L) ^ seed;
                            hash = (hash ^ (hash >>> 30)) * 0xbf58476d1ce4e5b9L;
                            if ((Math.floorMod(hash, 100)) < treeChance) {
                                treeLeaves[idx] = pickTreeLeaves(biomeHolder);
                                treeHeights[idx] = (byte) (3 + Math.floorMod(hash >>> 8, 3));
                            }
                        }
                    }
                }
            }
        }

        return new FastLodSectionColumn(lodLevel, sx, sz, seaLevel, dimension == Level.OVERWORLD, heights, topBlocks, subBlocks, treeLeaves, treeHeights, biomes);
    }

    private static int getForestTreeDensity(Holder<Biome> holder) {
        if (holder == null) return 0;
        if (holder.is(Biomes.DARK_FOREST) || holder.is(Biomes.JUNGLE) || holder.is(Biomes.BAMBOO_JUNGLE)) return 38;
        if (holder.is(Biomes.FOREST) || holder.is(Biomes.BIRCH_FOREST) || holder.is(Biomes.OLD_GROWTH_BIRCH_FOREST)
                || holder.is(Biomes.TAIGA) || holder.is(Biomes.SNOWY_TAIGA) || holder.is(Biomes.OLD_GROWTH_PINE_TAIGA)
                || holder.is(Biomes.OLD_GROWTH_SPRUCE_TAIGA) || holder.is(Biomes.FLOWER_FOREST) || holder.is(Biomes.CHERRY_GROVE)) {
            return 24;
        }
        if (holder.is(Biomes.SWAMP) || holder.is(Biomes.MANGROVE_SWAMP) || holder.is(Biomes.GROVE)
                || holder.is(Biomes.WOODED_BADLANDS) || holder.is(Biomes.SPARSE_JUNGLE)) {
            return 14;
        }
        if (holder.is(Biomes.SAVANNA) || holder.is(Biomes.PLAINS) || holder.is(Biomes.MEADOW)) {
            return 3;
        }
        return 0;
    }

    private static BlockState pickTreeLeaves(Holder<Biome> holder) {
        if (holder == null) return Blocks.OAK_LEAVES.defaultBlockState();
        if (holder.is(Biomes.BIRCH_FOREST) || holder.is(Biomes.OLD_GROWTH_BIRCH_FOREST)) return Blocks.BIRCH_LEAVES.defaultBlockState();
        if (holder.is(Biomes.TAIGA) || holder.is(Biomes.SNOWY_TAIGA) || holder.is(Biomes.OLD_GROWTH_PINE_TAIGA)
                || holder.is(Biomes.OLD_GROWTH_SPRUCE_TAIGA) || holder.is(Biomes.GROVE)) return Blocks.SPRUCE_LEAVES.defaultBlockState();
        if (holder.is(Biomes.JUNGLE) || holder.is(Biomes.SPARSE_JUNGLE) || holder.is(Biomes.BAMBOO_JUNGLE)) return Blocks.JUNGLE_LEAVES.defaultBlockState();
        if (holder.is(Biomes.DARK_FOREST)) return Blocks.DARK_OAK_LEAVES.defaultBlockState();
        if (holder.is(Biomes.CHERRY_GROVE)) return Blocks.CHERRY_LEAVES.defaultBlockState();
        if (holder.is(Biomes.SAVANNA)) return Blocks.ACACIA_LEAVES.defaultBlockState();
        return Blocks.OAK_LEAVES.defaultBlockState();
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
        ChunkPos pos = new ChunkPos(cx, cz);
        ProtoChunk chunk = new ProtoChunk(pos, UpgradeData.EMPTY, heightAccessor, biomeRegistry, null);

        ExactSeedStructurePlacer structurePlacer = autoEngine.getExactStructurePlacer();
        StructureManager chunkStructureManager = structurePlacer != null
                ? structurePlacer.bindAndCreateStructureManager(chunk)
                : noOpStructureManager;

        chunkGenerator.createBiomes(randomState, Blender.empty(), chunkStructureManager, chunk).join();
        chunk.setPersistedStatus(ChunkStatus.BIOMES);
        chunkGenerator.fillFromNoise(Blender.empty(), randomState, chunkStructureManager, chunk).join();
        chunk.setPersistedStatus(ChunkStatus.NOISE);

        BiomeManager biomeManager = new BiomeManager(chunk, obfuscatedSeed);
        NoiseBasedChunkGenerator nbGen = this.noiseGenerator;
        if (nbGen != null) {
            nbGen.buildSurface(
                    chunk,
                    worldGenContext,
                    randomState,
                    chunkStructureManager,
                    biomeManager,
                    biomeRegistry,
                    Blender.empty()
            );
        }
        ReTerraForgedCompat.erodeChunk(registries, chunkGenerator, randomState, biomeManager, chunk);
        chunk.setPersistedStatus(ChunkStatus.SURFACE);
        applySurfaceCarvers(chunk, biomeManager);
        chunk.setPersistedStatus(ChunkStatus.CARVERS);

        Heightmap.primeHeightmaps(chunk, EnumSet.of(
                Heightmap.Types.WORLD_SURFACE_WG,
                Heightmap.Types.OCEAN_FLOOR_WG,
                Heightmap.Types.MOTION_BLOCKING,
                Heightmap.Types.MOTION_BLOCKING_NO_LEAVES
        ));

        NoiseGraphCompiler.CompiledTerrainEvaluator terrain = autoEngine.getTerrain();
        BiomeColorMap biomeMap = autoEngine.getBiomeColorMap();
        RegionWorldGenLevel genLevel = new RegionWorldGenLevel(
                new ProtoChunk[] {null, null, null, null, chunk, null, null, null, null},
                cx,
                cz,
                registries,
                serverLevel,
                dimensionType,
                biomeManager,
                new WorldgenRandom(new XoroshiroRandomSource(0L)),
                seed,
                seaLevel
        );
        genLevel.setVirtualNeighborTerrain(createVirtualNeighborBackend(chunk, terrain, biomeMap));

        int[] surfaceYs = new int[256];
        sampleCenterOceanFloor(chunk, surfaceYs);

        WorldgenRandom decoRandom = new WorldgenRandom(new XoroshiroRandomSource(0L));
        long decoSeed = decoRandom.setDecorationSeed(seed, pos.getMinBlockX(), pos.getMinBlockZ());

        StreamsReflowingRunner streamsRunner = autoEngine.getStreamsReflowingRunner();
        if (streamsRunner != null) {
            streamsRunner.runPreStructureSteps(genLevel, cx, cz, surfaceYs, decoRandom, decoSeed);
            sampleCenterOceanFloor(chunk, surfaceYs);
        }
        if (structurePlacer != null) {
            structurePlacer.placeSurfaceStructures(genLevel, cx, cz);
            sampleCenterOceanFloor(chunk, surfaceYs);
        }
        ExactSeedTreePlacer treePlacer = autoEngine.getExactTreePlacer();
        if (treePlacer != null) {
            treePlacer.placeVisualFeaturesOn(genLevel, cx, cz, surfaceYs, decoRandom, decoSeed, true);
        }
        if (streamsRunner != null) {
            streamsRunner.runPostDecorationSteps(genLevel, cx, cz, surfaceYs, decoRandom, decoSeed);
        }
        applySurfaceSnowPass(chunk, pos, biomeManager);

        List<AutonomousWorldGenEngine.GeneratedSectionData> sections = convertProtoChunkToLodSections(
                chunk, autoEngine.getPalette(), biomeMap, autoEngine.getVisualMapper()
        );
        return new AutonomousWorldGenEngine.GeneratedLodColumn(0, cx, cz, sections, genLevel.exportNeighborOverhangs());
    }

    private static void sampleCenterOceanFloor(ProtoChunk chunk, int[] outSurfaceYs) {
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                outSurfaceYs[(lz << 4) | lx] = chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, lx, lz);
            }
        }
    }

    private void applySurfaceSnowPass(
            ProtoChunk chunk,
            ChunkPos pos,
            BiomeManager biomeManager
    ) {
        BlockState snowState = Blocks.SNOW.defaultBlockState();
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        int baseWx = pos.getMinBlockX();
        int baseWz = pos.getMinBlockZ();
        int maxY = chunk.getMaxBuildHeight() - 1;
        for (int lz = 0; lz < 16; lz++) {
            int wz = baseWz + lz;
            for (int lx = 0; lx < 16; lx++) {
                int wx = baseWx + lx;
                int topY = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, lx, lz);
                if (topY < seaLevel - 1 || topY >= maxY) {
                    continue;
                }
                mpos.set(wx, topY + 1, wz);
                if (!biomeManager.getBiome(mpos).value().coldEnoughToSnow(mpos)) {
                    continue;
                }
                mpos.set(wx, topY, wz);
                BlockState below = chunk.getBlockState(mpos);
                if (below.isAir() || below.is(Blocks.WATER) || below.is(Blocks.ICE) || below.is(Blocks.SNOW)
                        || (!below.isCollisionShapeFullBlock(chunk, mpos) && !below.is(BlockTags.LEAVES))) {
                    continue;
                }
                mpos.set(wx, topY + 1, wz);
                if (chunk.getBlockState(mpos).isAir()) {
                    chunk.setBlockState(mpos, snowState, false);
                }
            }
        }
    }

    private RegionWorldGenLevel.VoxelBackend createVirtualNeighborBackend(
            ProtoChunk centerChunk,
            NoiseGraphCompiler.CompiledTerrainEvaluator terrain,
            BiomeColorMap biomeMap
    ) {
        int waterTopY = seaLevel - 1;
        return new RegionWorldGenLevel.VoxelBackend() {
            @Override
            public BlockState getCenterBlock(int lx, int wy, int lz) {
                return centerChunk.getBlockState(new BlockPos((centerChunk.getPos().x << 4) | lx, wy, (centerChunk.getPos().z << 4) | lz));
            }

            @Override
            public void setCenterBlock(int lx, int wy, int lz, BlockState state) {
                centerChunk.setBlockState(new BlockPos((centerChunk.getPos().x << 4) | lx, wy, (centerChunk.getPos().z << 4) | lz), state, false);
            }

            @Override
            public int getCenterHeight(Heightmap.Types type, int lx, int lz) {
                return centerChunk.getHeight(type, lx, lz) + 1;
            }

            @Override
            public BlockState getVirtualNeighborBlock(int wx, int wy, int wz) {
                int sy = terrain.sampleSurfaceY(wx, wz);
                if (wy > sy) {
                    return wy < seaLevel ? Blocks.WATER.defaultBlockState() : Blocks.AIR.defaultBlockState();
                }
                if (wy == sy) {
                    if (sy < seaLevel - 1) {
                        return Blocks.SAND.defaultBlockState();
                    }
                    int bId = terrain.sampleBiomeId(wx, sy, wz);
                    String bKey = biomeMap.getBiomeKey(bId).toLowerCase(Locale.ROOT);
                    if (bKey.contains("desert") || bKey.contains("beach")) {
                        return Blocks.SAND.defaultBlockState();
                    }
                    if (bKey.contains("badlands")) {
                        return Blocks.TERRACOTTA.defaultBlockState();
                    }
                    if (bKey.contains("snow") || bKey.contains("frozen") || bKey.contains("grove") || bKey.contains("jagged_peaks")) {
                        return Blocks.SNOW_BLOCK.defaultBlockState();
                    }
                    return Blocks.GRASS_BLOCK.defaultBlockState();
                }
                if (wy >= sy - 3) {
                    return Blocks.DIRT.defaultBlockState();
                }
                return wy < 0 ? Blocks.DEEPSLATE.defaultBlockState() : Blocks.STONE.defaultBlockState();
            }

            @Override
            public int getVirtualNeighborHeight(Heightmap.Types type, int wx, int wz) {
                int sy = terrain.sampleSurfaceY(wx, wz);
                if (type == Heightmap.Types.OCEAN_FLOOR || type == Heightmap.Types.OCEAN_FLOOR_WG) {
                    return sy + 1;
                }
                return Math.max(sy, waterTopY) + 1;
            }

            @Override
            public Holder<Biome> getNoiseBiomeQuart(int qx, int qy, int qz) {
                return terrain.sampleBiomeHolderQuart(qx, qy, qz);
            }

            @Override
            public int getMinBuildHeight() {
                return heightAccessor.getMinBuildHeight();
            }

            @Override
            public int getBuildHeight() {
                return heightAccessor.getHeight();
            }
        };
    }

    private static List<AutonomousWorldGenEngine.GeneratedSectionData> convertProtoChunkToLodSections(
            ProtoChunk chunk,
            BlockPalette palette,
            BiomeColorMap biomeMap,
            AutonomousWorldGenEngine.VoxelVisualMapper visualMapper
    ) {
        LevelChunkSection[] chunkSections = chunk.getSections();
        int minSectionY = chunk.getMinSection();
        int baseWx = chunk.getPos().getMinBlockX();
        int baseWz = chunk.getPos().getMinBlockZ();
        List<AutonomousWorldGenEngine.GeneratedSectionData> out = new ArrayList<>(8);

        BlockState[] stateGrid = new BlockState[LodSection.VOLUME];
        boolean[] opaqueMask = new boolean[LodSection.VOLUME];
        int[] quartBiomes = new int[64];

        for (int i = 0; i < chunkSections.length; i++) {
            int sy = minSectionY + i;
            if (sy < -2) {
                continue;
            }
            LevelChunkSection sec = chunkSections[i];
            if (sec == null || sec.hasOnlyAir()) {
                continue;
            }
            for (int y = 0; y < 16; y++) {
                int yOff = y << 8;
                for (int z = 0; z < 16; z++) {
                    int zOff = yOff | (z << 4);
                    for (int x = 0; x < 16; x++) {
                        int idx = zOff | x;
                        BlockState s = sec.getBlockState(x, y, z);
                        stateGrid[idx] = s;
                        opaqueMask[idx] = !s.isAir() && s.canOcclude() && BlockPalette.isFullBlockGeometry(s);
                    }
                }
            }

            for (int qy = 0; qy < 4; qy++) {
                for (int qz = 0; qz < 4; qz++) {
                    for (int qx = 0; qx < 4; qx++) {
                        Holder<Biome> bh = sec.getNoiseBiome(qx, qy, qz);
                        int bId = bh != null ? biomeMap.getBiomeId(bh.unwrapKey().map(ResourceKey::location).orElse(null)) : 0;
                        quartBiomes[(qy << 4) | (qz << 2) | qx] = Math.max(0, bId);
                    }
                }
            }

            int[] colors = new int[LodSection.VOLUME];
            long[] uvs = new long[LodSection.VOLUME];
            int[] subBoxes = null;
            int[] blockIds = null;
            boolean anyVisible = false;

            for (int y = 0; y < 16; y++) {
                int yOff = y << 8;
                int qyOff = (y >> 2) << 4;
                for (int z = 0; z < 16; z++) {
                    int zOff = yOff | (z << 4);
                    int qzOff = qyOff | ((z >> 2) << 2);
                    int wz = baseWz + z;
                    for (int x = 0; x < 16; x++) {
                        int idx = zOff | x;
                        BlockState s = stateGrid[idx];
                        if (s.isAir()) {
                            continue;
                        }
                        if (x > 0 && x < 15 && y > 0 && y < 15 && z > 0 && z < 15
                                && opaqueMask[idx]
                                && opaqueMask[idx + 1] && opaqueMask[idx - 1]
                                && opaqueMask[idx + 16] && opaqueMask[idx - 16]
                                && opaqueMask[idx + 256] && opaqueMask[idx - 256]) {
                            colors[idx] = LodSection.SOLID_INTERIOR_SENTINEL;
                            continue;
                        }
                        int pId = palette.toInternalId(s);
                        if (pId == BlockPalette.AIR_ID) {
                            continue;
                        }
                        int bId = quartBiomes[qzOff | (x >> 2)];
                        int c = visualMapper.resolveColor(pId, bId, baseWx + x, wz);
                        if (c != 0) {
                            colors[idx] = c;
                            uvs[idx] = visualMapper.resolveAtlasUv(pId);
                            int sb = visualMapper.resolveSubBox(pId);
                            if (sb != 0) {
                                if (subBoxes == null) {
                                    subBoxes = new int[LodSection.VOLUME];
                                }
                                subBoxes[idx] = sb;
                            }
                            if (visualMapper.needsModelId(pId)) {
                                if (blockIds == null) {
                                    blockIds = new int[LodSection.VOLUME];
                                }
                                blockIds[idx] = pId;
                            }
                            anyVisible = true;
                        }
                    }
                }
            }
            if (anyVisible) {
                out.add(new AutonomousWorldGenEngine.GeneratedSectionData(sy, colors, uvs, subBoxes, blockIds));
            }
        }
        return out;
    }

    private static boolean hasAnyNonOccludingY(LevelChunkSection section, int y) {
        if (section == null || section.hasOnlyAir()) {
            return true;
        }
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                if (!section.getBlockState(x, y, z).canOcclude()) {
                    return true;
                }
            }
        }
        return false;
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

        if (surfaceCache.size() > MAX_SURFACE_CACHE) {
            surfaceCache.clear();
        }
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

        if (surfaceCache.size() > MAX_SURFACE_CACHE) {
            surfaceCache.clear();
        }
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
        return existing != null ? existing : chunk;
    }

    private void applySurfaceCarvers(ProtoChunk chunk, BiomeManager biomeManager) {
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
        public NoOpStructureManager(long seed) {
            super(null, new WorldOptions(seed, false, false), null);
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
