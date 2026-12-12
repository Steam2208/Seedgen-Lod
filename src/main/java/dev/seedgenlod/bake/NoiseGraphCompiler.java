package dev.seedgenlod.bake;

import dev.seedgenlod.visual.BiomeColorMap;
import dev.seedgenlod.visual.BlockPalette;

import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.worldgen.terrain.SeedTerrainGenerator;
import dev.seedgenlod.worldgen.terrain.LodTerrainProvider;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.Registry;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.SurfaceSystem;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.util.Mth;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Stage 1 Dynamic Noise Compiler:
 * Extracts the live NoiseGeneratorSettings and DensityFunction router graph from world registries
 * (automatically inheriting Terralith, Tectonic, and datapacks), providing lock-free surface-shell
 * elevation and biome evaluation without creating ProtoChunks or BlockStates.
 */
public final class NoiseGraphCompiler {
    public static final int SURFACE_SHELL_DEPTH = 16;

    private NoiseGraphCompiler() {
    }

    public static CompiledTerrainEvaluator compile(
            NoiseBasedChunkGenerator generator,
            RandomState randomState,
            BlockPalette palette,
            BiomeColorMap biomeColorMap
    ) {
        return compile(generator, randomState, palette, biomeColorMap, null, null);
    }

    public static CompiledTerrainEvaluator compile(
            NoiseBasedChunkGenerator generator,
            RandomState randomState,
            BlockPalette palette,
            BiomeColorMap biomeColorMap,
            @Nullable LevelHeightAccessor heightAccessor,
            @Nullable Registry<Biome> biomeRegistry
    ) {
        NoiseGeneratorSettings settings = generator.generatorSettings().value();
        NoiseRouter router = randomState.router();
        NoiseSettings noiseSettings = settings.noiseSettings();

        int minY = noiseSettings.minY();
        int maxY = minY + noiseSettings.height() - 1;
        int seaLevel = settings.seaLevel();
        int defaultBlockId = palette.toInternalId(settings.defaultBlock());
        int defaultFluidId = palette.toInternalId(settings.defaultFluid());

        ThreadLocal<MutablePointContext> prelimCtx = ThreadLocal.withInitial(MutablePointContext::new);
        ThreadLocal<MutablePointContext> finalCtx = ThreadLocal.withInitial(MutablePointContext::new);
        DensityFunction prelimFn = router.initialDensityWithoutJaggedness();
        DensityFunction finalFn = router.finalDensity();

        DensitySampler prelimSampler = (wx, wy, wz) -> {
            MutablePointContext ctx = prelimCtx.get();
            ctx.set(wx, wy, wz);
            return prelimFn.compute(ctx);
        };
        DensitySampler finalSampler = (wx, wy, wz) -> {
            MutablePointContext ctx = finalCtx.get();
            ctx.set(wx, wy, wz);
            return finalFn.compute(ctx);
        };

        SurfaceRuleCompiler surfaceRuleCompiler = (heightAccessor != null && biomeRegistry != null)
                ? new SurfaceRuleCompiler(
                        generator,
                        randomState,
                        settings,
                        generator.getBiomeSource(),
                        randomState.sampler(),
                        heightAccessor,
                        biomeRegistry,
                        palette
                )
                : null;

        return new CompiledTerrainEvaluator(
                prelimSampler,
                finalSampler,
                generator.getBiomeSource(),
                randomState.sampler(),
                biomeColorMap,
                minY,
                maxY,
                seaLevel,
                defaultBlockId,
                defaultFluidId,
                surfaceRuleCompiler,
                null,
                null
        );
    }

    /**
     * Builds a universal 3-tier CompiledTerrainEvaluator for any ChunkGenerator (Vanilla/Datapack,
     * custom getBaseHeight/getBaseColumn mods like Terra/Terrano/Realistic Tectonics, or full
     * virtual ProtoChunk SURFACE fallback) plus external {@link LodTerrainProvider} plugins.
     */
    public static CompiledTerrainEvaluator compileUniversal(
            ChunkGenerator generator,
            RandomState randomState,
            BlockPalette palette,
            BiomeColorMap biomeColorMap,
            LevelHeightAccessor heightAccessor,
            Registry<Biome> biomeRegistry,
            long seed,
            LodTerrainProvider.Tier tier,
            @Nullable LodTerrainProvider customProvider
    ) {
        return compileUniversal(generator, randomState, palette, biomeColorMap, heightAccessor,
                biomeRegistry, null, seed, tier, customProvider);
    }

    public static CompiledTerrainEvaluator compileUniversal(
            ChunkGenerator generator,
            RandomState randomState,
            BlockPalette palette,
            BiomeColorMap biomeColorMap,
            LevelHeightAccessor heightAccessor,
            Registry<Biome> biomeRegistry,
            @Nullable ServerLevel serverLevel,
            long seed,
            LodTerrainProvider.Tier tier,
            @Nullable LodTerrainProvider customProvider
    ) {
        if (tier == LodTerrainProvider.Tier.NOISE_ROUTER && generator instanceof NoiseBasedChunkGenerator nb) {
            return compile(nb, randomState, palette, biomeColorMap, heightAccessor, biomeRegistry);
        }
        int minY = heightAccessor.getMinBuildHeight();
        int maxY = minY + heightAccessor.getHeight() - 1;
        int seaLevel = generator.getSeaLevel();
        int defaultStoneId = palette.toInternalId(Blocks.STONE.defaultBlockState());
        int defaultWaterId = palette.toInternalId(Blocks.WATER.defaultBlockState());

        LodTerrainProvider activeProvider;
        if (customProvider != null) {
            activeProvider = customProvider;
        } else if (tier == LodTerrainProvider.Tier.BASE_COLUMN) {
            activeProvider = new BaseColumnTerrainProvider(generator, randomState, heightAccessor, palette, biomeColorMap, seaLevel);
        } else {
            activeProvider = new ProtoSurfaceTerrainProvider(generator, randomState, heightAccessor, biomeRegistry, serverLevel, palette, biomeColorMap, seed);
        }
        return compileForProvider(
                activeProvider,
                generator.getBiomeSource(),
                randomState.sampler(),
                biomeColorMap,
                minY,
                maxY,
                seaLevel,
                defaultStoneId,
                defaultWaterId,
                KarstCavesSampler.tryCreate(generator, seed)
        );
    }

    public static CompiledTerrainEvaluator compileForProvider(
            LodTerrainProvider provider,
            @Nullable BiomeSource biomeSource,
            @Nullable Climate.Sampler climateSampler,
            BiomeColorMap biomeColorMap,
            int minY,
            int maxY,
            int seaLevel,
            int defaultBlockId,
            int defaultFluidId
    ) {
        return compileForProvider(
                provider, biomeSource, climateSampler, biomeColorMap, minY, maxY,
                seaLevel, defaultBlockId, defaultFluidId, null
        );
    }

    private static CompiledTerrainEvaluator compileForProvider(
            LodTerrainProvider provider,
            @Nullable BiomeSource biomeSource,
            @Nullable Climate.Sampler climateSampler,
            BiomeColorMap biomeColorMap,
            int minY,
            int maxY,
            int seaLevel,
            int defaultBlockId,
            int defaultFluidId,
            @Nullable KarstCavesSampler karstSampler
    ) {
        DensitySampler nullDensity = (wx, wy, wz) -> 0.0;
        return new CompiledTerrainEvaluator(
                nullDensity,
                nullDensity,
                biomeSource,
                climateSampler,
                biomeColorMap,
                minY,
                maxY,
                seaLevel,
                defaultBlockId,
                defaultFluidId,
                null,
                provider,
                karstSampler
        );
    }

    @FunctionalInterface
    public interface DensitySampler {
        double compute(int wx, int wy, int wz);
    }

    /**
     * Thread-safe, zero-allocation primitive terrain & biome evaluator with Surface Shell cave cutoff.
     */
    public static final class CompiledTerrainEvaluator {
        private final DensitySampler preliminaryDensity;
        private final DensitySampler finalDensity;
        private final BiomeSource biomeSource;
        private final Climate.Sampler climateSampler;
        private final BiomeColorMap biomeColorMap;
        private final int minY;
        private final int maxY;
        private final int seaLevel;
        private final int defaultBlockId;
        private final int defaultFluidId;
        @Nullable
        private final SurfaceRuleCompiler surfaceRuleCompiler;
        @Nullable
        private final LodTerrainProvider terrainProvider;
        @Nullable
        private final KarstCavesSampler karstSampler;
        @Nullable
        private final ConcurrentHashMap<Long, ChunkSurfaceSample> providerChunkCache;
        private final ThreadLocal<BlockPos.MutableBlockPos> snowPos = ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

        private record ChunkSurfaceSample(int[] heights256, int[] topIds256, int[] subIds256, int[] biomeIds256) {
        }

        public CompiledTerrainEvaluator(
                DensitySampler preliminaryDensity,
                DensitySampler finalDensity,
                BiomeSource biomeSource,
                Climate.Sampler climateSampler,
                BiomeColorMap biomeColorMap,
                int minY,
                int maxY,
                int seaLevel,
                int defaultBlockId,
                int defaultFluidId
        ) {
            this(preliminaryDensity, finalDensity, biomeSource, climateSampler, biomeColorMap,
                    minY, maxY, seaLevel, defaultBlockId, defaultFluidId, null, null, null);
        }

        private CompiledTerrainEvaluator(
                DensitySampler preliminaryDensity,
                DensitySampler finalDensity,
                BiomeSource biomeSource,
                Climate.Sampler climateSampler,
                BiomeColorMap biomeColorMap,
                int minY,
                int maxY,
                int seaLevel,
                int defaultBlockId,
                int defaultFluidId,
                @Nullable SurfaceRuleCompiler surfaceRuleCompiler,
                @Nullable LodTerrainProvider terrainProvider,
                @Nullable KarstCavesSampler karstSampler
        ) {
            this.preliminaryDensity = preliminaryDensity;
            this.finalDensity = finalDensity;
            this.biomeSource = biomeSource;
            this.climateSampler = climateSampler;
            this.biomeColorMap = biomeColorMap;
            this.minY = minY;
            this.maxY = maxY;
            this.seaLevel = seaLevel;
            this.defaultBlockId = defaultBlockId;
            this.defaultFluidId = defaultFluidId;
            this.surfaceRuleCompiler = surfaceRuleCompiler;
            this.terrainProvider = terrainProvider;
            this.karstSampler = karstSampler;
            this.providerChunkCache = terrainProvider != null ? new ConcurrentHashMap<>(512) : null;
        }

        @Nullable
        public LodTerrainProvider getTerrainProvider() {
            return terrainProvider;
        }

        public boolean hasSurfaceRules() {
            return surfaceRuleCompiler != null || terrainProvider != null;
        }

        @Nullable
        public Climate.Sampler getClimateSampler() {
            return climateSampler;
        }

        public boolean has3dDensity() {
            return terrainProvider == null;
        }

        public boolean hasGeneratorForestCover() {
            return karstSampler != null && karstSampler.hasForestCover();
        }

        public double sampleGeneratorForestCover(int wx, int wy, int wz) {
            return karstSampler != null ? karstSampler.sampleForestCover(wx, wy, wz) : -1.0;
        }

        public boolean supportsCoarseCaves() {
            return terrainProvider == null || karstSampler != null;
        }

        public boolean hasAnyCoarseCave(int minWx, int minWz, int spanBlocks, Map<Long, Object> planCache) {
            if (karstSampler != null) {
                return karstSampler.hasAnyCaveNear(minWx, minWz, spanBlocks, planCache);
            }
            return terrainProvider == null;
        }

        public void sampleCoarseCaveColumn(
                int wx,
                int wz,
                int yMin,
                int yMax,
                int stepY,
                byte[] outTypes,
                Map<Long, Object> planCache
        ) {
            if (yMax < yMin) {
                return;
            }
            int len = yMax - yMin + 1;
            Arrays.fill(outTypes, 0, len, (byte) 0);
            if (karstSampler != null) {
                karstSampler.sampleColumn(wx, wz, yMin, yMax, outTypes, planCache);
                return;
            }
            if (terrainProvider == null) {
                int yStep = Math.max(1, stepY);
                for (int wy = yMin; wy <= yMax; wy += yStep) {
                    byte b = finalDensity.compute(wx, wy, wz) > 0.0
                            ? (byte) 0
                            : (wy < -54 ? (byte) 20 : (byte) 1);
                    if (b != 0) {
                        int end = Math.min(yMax, wy + yStep - 1);
                        for (int y = wy; y <= end; y++) {
                            outTypes[y - yMin] = b;
                        }
                    }
                }
            }
        }

        public boolean hasAnyFormations() {
            return karstSampler != null && karstSampler.hasFormations();
        }

        public void overlayCoarseCaveFormations(
                int originWx,
                int originWz,
                int scaleXZ,
                int scaleY,
                int sampleOffset,
                int floorVY,
                int maxCaveVY,
                int[] colSealVY,
                byte[] cells,
                byte[] outFormationParts
        ) {
            if (karstSampler != null) {
                karstSampler.overlayFormations(
                        originWx, originWz, scaleXZ, scaleY, sampleOffset,
                        floorVY, maxCaveVY, colSealVY, cells, outFormationParts
                );
            }
        }

        public double sampleDensity(int wx, int wy, int wz) {
            return finalDensity.compute(wx, wy, wz);
        }

        private ChunkSurfaceSample getOrComputeProviderSample(int chunkX, int chunkZ) {
            long key = ChunkPos.asLong(chunkX, chunkZ);
            ChunkSurfaceSample cached = providerChunkCache.get(key);
            if (cached != null) {
                return cached;
            }
            if (providerChunkCache.size() > 16384) {
                providerChunkCache.clear();
            }
            int[] h = new int[256];
            int[] t = new int[256];
            int[] s = new int[256];
            int[] b = new int[256];
            terrainProvider.sampleGrid(chunkX << 4, chunkZ << 4, 16, 1, h, t, s, b);
            ChunkSurfaceSample built = new ChunkSurfaceSample(h, t, s, b);
            ChunkSurfaceSample existing = providerChunkCache.putIfAbsent(key, built);
            return existing != null ? existing : built;
        }

        @Nullable
        public ChunkTerrainSession openChunkSession(int chunkX, int chunkZ) {
            if (terrainProvider != null) {
                ChunkSurfaceSample sample = getOrComputeProviderSample(chunkX, chunkZ);
                return new ChunkTerrainSession(
                        sample.heights256(),
                        new SurfaceRuleSession(sample.topIds256(), sample.subIds256(), defaultBlockId)
                );
            }
            return surfaceRuleCompiler != null ? surfaceRuleCompiler.openChunkSession(chunkX, chunkZ) : null;
        }

        @Nullable
        public SurfaceRuleSession createSurfaceRuleSession(int chunkX, int chunkZ, int[] surfaceYs) {
            if (terrainProvider != null) {
                ChunkSurfaceSample sample = getOrComputeProviderSample(chunkX, chunkZ);
                return new SurfaceRuleSession(sample.topIds256(), sample.subIds256(), defaultBlockId);
            }
            return surfaceRuleCompiler != null ? surfaceRuleCompiler.createSession(chunkX, chunkZ, surfaceYs) : null;
        }

        public int[] getOrComputeChunkHeights(int chunkX, int chunkZ) {
            if (terrainProvider != null) {
                return getOrComputeProviderSample(chunkX, chunkZ).heights256();
            }
            if (surfaceRuleCompiler != null) {
                return surfaceRuleCompiler.getOrComputeChunkHeights(chunkX, chunkZ);
            }
            int[] fallback = new int[256];
            int baseWx = chunkX << 4;
            int baseWz = chunkZ << 4;
            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    fallback[(lz << 4) | lx] = sampleFastCoarseSurfaceY(baseWx + lx, baseWz + lz);
                }
            }
            return fallback;
        }

        public int getMinY() { return minY; }
        public int getMaxY() { return maxY; }
        public int getSeaLevel() { return seaLevel; }
        public int getDefaultBlockId() { return defaultBlockId; }
        public int getDefaultFluidId() { return defaultFluidId; }

        /**
         * Exact chunk-interpolated surface Y using cached 1-NoiseChunk-per-chunk heights (50x faster than getBaseHeight).
         */
        public int sampleSurfaceY(int wx, int wz) {
            if (terrainProvider != null) {
                int[] h = getOrComputeProviderSample(wx >> 4, wz >> 4).heights256();
                return h[((wz & 15) << 4) | (wx & 15)];
            }
            if (surfaceRuleCompiler != null) {
                int[] chunkHeights = surfaceRuleCompiler.getOrComputeChunkHeights(wx >> 4, wz >> 4);
                return chunkHeights[((wz & 15) << 4) | (wx & 15)];
            }
            return sampleFastCoarseSurfaceY(wx, wz);
        }

        /**
         * O(1) cache-only lookup for render-thread raymarch/altitude checks; never runs 3D density math.
         */
        public int sampleCachedSurfaceYOrMin(int wx, int wz) {
            if (providerChunkCache != null) {
                ChunkSurfaceSample cached = providerChunkCache.get(ChunkPos.asLong(wx >> 4, wz >> 4));
                if (cached != null) {
                    return cached.heights256()[((wz & 15) << 4) | (wx & 15)];
                }
            }
            if (surfaceRuleCompiler != null) {
                int[] cached = surfaceRuleCompiler.getCachedChunkHeights(wx >> 4, wz >> 4);
                if (cached != null) {
                    return cached[((wz & 15) << 4) | (wx & 15)];
                }
            }
            return Integer.MIN_VALUE;
        }

        /**
         * Fast coarse-to-fine scan directly on finalDensity > 0.0 for distant LOD rings (LOD2+ >= 896m).
         */
        public int sampleFastCoarseSurfaceY(int wx, int wz) {
            if (terrainProvider != null) {
                return sampleSurfaceY(wx, wz);
            }
            int startTop = Math.min(maxY, 320);
            if (maxY > 320 && finalDensity.compute(wx, 320, wz) > 0.0) {
                startTop = maxY;
            }
            int hitY = minY;
            for (int y = startTop; y >= minY; y -= 4) {
                if (finalDensity.compute(wx, y, wz) > 0.0) {
                    hitY = y;
                    break;
                }
            }
            int fineTop = Math.min(maxY, hitY + 3);
            for (int y = fineTop; y > hitY; y--) {
                if (finalDensity.compute(wx, y, wz) > 0.0) {
                    return y;
                }
            }
            return hitY;
        }

        /**
         * Surface Shell voxel query:
         * Below (surfaceY - 16) returns solid defaultBlockId immediately in O(1) without computing deep 3D caves;
         * inside [surfaceY - 16 .. surfaceY + 8] evaluates full finalDensity for true cave entrances.
         */
        public int sampleShellVoxel(int wx, int wy, int wz, int surfaceY) {
            if (terrainProvider != null) {
                if (wy <= surfaceY) {
                    return defaultBlockId;
                }
                return wy < seaLevel ? defaultFluidId : BlockPalette.AIR_ID;
            }
            if (wy < surfaceY - SURFACE_SHELL_DEPTH) {
                return defaultBlockId;
            }
            if (finalDensity.compute(wx, wy, wz) > 0.0) {
                return defaultBlockId;
            }
            return wy < seaLevel ? defaultFluidId : BlockPalette.AIR_ID;
        }

        public int sampleBiomeId(int wx, int wy, int wz) {
            if (providerChunkCache != null) {
                ChunkSurfaceSample cached = providerChunkCache.get(ChunkPos.asLong(wx >> 4, wz >> 4));
                if (cached != null) {
                    return cached.biomeIds256()[((wz & 15) << 4) | (wx & 15)];
                }
            }
            if (biomeSource == null || climateSampler == null) {
                return 0;
            }
            Holder<Biome> holder = biomeSource.getNoiseBiome(
                    QuartPos.fromBlock(wx),
                    QuartPos.fromBlock(wy),
                    QuartPos.fromBlock(wz),
                    climateSampler
            );
            String key = holder.unwrapKey().map(k -> k.location().toString()).orElse("minecraft:plains");
            int id = biomeColorMap.getBiomeId(key);
            return id >= 0 ? id : 0;
        }

        public Holder<Biome> sampleBiomeHolderQuart(int qx, int qy, int qz) {
            return biomeSource.getNoiseBiome(qx, qy, qz, climateSampler);
        }

        public boolean shouldSnowAt(int wx, int wy, int wz) {
            if (biomeSource == null || climateSampler == null) {
                return false;
            }
            Holder<Biome> holder = biomeSource.getNoiseBiome(
                    QuartPos.fromBlock(wx),
                    QuartPos.fromBlock(wy),
                    QuartPos.fromBlock(wz),
                    climateSampler
            );
            BlockPos.MutableBlockPos pos = snowPos.get();
            pos.set(wx, wy, wz);
            return holder.value().coldEnoughToSnow(pos);
        }
    }

    public record ChunkTerrainSession(int[] surfaceYs, SurfaceRuleSession surfaceSession) {
    }

    private static final class SurfaceRuleCompiler {
        private static final int MAX_CACHED_CHUNKS = 16384;

        private final RandomState randomState;
        private final SurfaceSystem surfaceSystem;
        private final NoiseGeneratorSettings settings;
        private final NoiseSettings noiseSettings;
        private final BiomeSource biomeSource;
        private final Climate.Sampler climateSampler;
        private final LevelHeightAccessor heightAccessor;
        private final Registry<Biome> biomeRegistry;
        private final WorldGenerationContext worldGenContext;
        private final StructureManager noOpStructureManager;
        private final Aquifer.FluidPicker fluidPicker;
        private final SurfaceRules.RuleSource ruleSource;
        private final BlockPalette palette;
        private final int seaLevel;
        private final ConcurrentHashMap<Long, int[]> chunkHeightCache = new ConcurrentHashMap<>();

        SurfaceRuleCompiler(
                NoiseBasedChunkGenerator generator,
                RandomState randomState,
                NoiseGeneratorSettings settings,
                BiomeSource biomeSource,
                Climate.Sampler climateSampler,
                LevelHeightAccessor heightAccessor,
                Registry<Biome> biomeRegistry,
                BlockPalette palette
        ) {
            this.randomState = randomState;
            this.surfaceSystem = randomState.surfaceSystem();
            this.settings = settings;
            this.noiseSettings = settings.noiseSettings().clampToHeightAccessor(heightAccessor);
            this.biomeSource = biomeSource;
            this.climateSampler = climateSampler;
            this.heightAccessor = heightAccessor;
            this.biomeRegistry = biomeRegistry;
            this.worldGenContext = new WorldGenerationContext(generator, heightAccessor);
            this.noOpStructureManager = new SeedTerrainGenerator.NoOpStructureManager(0L);
            int lavaThresholdY = Math.min(-54, settings.seaLevel());
            Aquifer.FluidStatus lavaStatus = new Aquifer.FluidStatus(-54, Blocks.LAVA.defaultBlockState());
            Aquifer.FluidStatus seaStatus = new Aquifer.FluidStatus(settings.seaLevel(), settings.defaultFluid());
            this.fluidPicker = (x, y, z) -> y < lavaThresholdY ? lavaStatus : seaStatus;
            this.ruleSource = settings.surfaceRule();
            this.palette = palette;
            this.seaLevel = settings.seaLevel();
        }

        @Nullable
        int[] getCachedChunkHeights(int chunkX, int chunkZ) {
            return chunkHeightCache.get(ChunkPos.asLong(chunkX, chunkZ));
        }

        int[] getOrComputeChunkHeights(int chunkX, int chunkZ) {
            long key = ChunkPos.asLong(chunkX, chunkZ);
            int[] cached = chunkHeightCache.get(key);
            if (cached != null) {
                return cached;
            }
            ChunkPos pos = new ChunkPos(chunkX, chunkZ);
            int[] surfaceYs = new int[256];
            HeightStubChunk chunk = new HeightStubChunk(pos, heightAccessor, biomeRegistry, surfaceYs, seaLevel);
            NoiseChunk noiseChunk = NoiseChunk.forChunk(
                    chunk,
                    randomState,
                    Beardifier.forStructuresInChunk(noOpStructureManager, pos),
                    settings,
                    fluidPicker,
                    Blender.empty()
            );
            extractChunkHeights(noiseChunk, chunkX, chunkZ, surfaceYs);
            cacheHeights(key, surfaceYs);
            return surfaceYs;
        }

        ChunkTerrainSession openChunkSession(int chunkX, int chunkZ) {
            long key = ChunkPos.asLong(chunkX, chunkZ);
            ChunkPos pos = new ChunkPos(chunkX, chunkZ);
            int[] cached = chunkHeightCache.get(key);
            int[] surfaceYs = cached != null ? cached : new int[256];
            HeightStubChunk chunk = new HeightStubChunk(pos, heightAccessor, biomeRegistry, surfaceYs, seaLevel);
            NoiseChunk noiseChunk = NoiseChunk.forChunk(
                    chunk,
                    randomState,
                    Beardifier.forStructuresInChunk(noOpStructureManager, pos),
                    settings,
                    fluidPicker,
                    Blender.empty()
            );
            if (cached == null) {
                extractChunkHeights(noiseChunk, chunkX, chunkZ, surfaceYs);
                cacheHeights(key, surfaceYs);
            }
            Function<BlockPos, Holder<Biome>> biomeGetter = p -> biomeSource.getNoiseBiome(
                    QuartPos.fromBlock(p.getX()),
                    QuartPos.fromBlock(p.getY()),
                    QuartPos.fromBlock(p.getZ()),
                    climateSampler
            );
            SurfaceRules.Context ctx = new SurfaceRules.Context(
                    surfaceSystem,
                    randomState,
                    chunk,
                    noiseChunk,
                    biomeGetter,
                    biomeRegistry,
                    worldGenContext
            );
            SurfaceRules.SurfaceRule rule = ruleSource.apply(ctx);
            return new ChunkTerrainSession(surfaceYs, new SurfaceRuleSession(ctx, rule, chunk, palette));
        }

        private void cacheHeights(long key, int[] surfaceYs) {
            if (chunkHeightCache.size() > MAX_CACHED_CHUNKS) {
                chunkHeightCache.clear();
            }
            chunkHeightCache.putIfAbsent(key, surfaceYs);
        }

        private void extractChunkHeights(NoiseChunk noiseChunk, int chunkX, int chunkZ, int[] outHeights) {
            int minY = noiseSettings.minY();
            int maxY = minY + noiseSettings.height() - 1;
            Arrays.fill(outHeights, minY);

            int cellWidth = noiseChunk.cellWidth();
            int cellHeight = noiseChunk.cellHeight();
            int cellCountXZ = 16 / cellWidth;
            int cellCountY = noiseSettings.height() / cellHeight;
            if (cellCountY <= 0) {
                return;
            }
            int minCellY = Mth.floorDiv(minY, cellHeight);
            int chunkMinX = chunkX << 4;
            int chunkMinZ = chunkZ << 4;

            int maxPrelim = minY;
            for (int cz = 0; cz < cellCountXZ; cz++) {
                int wz = chunkMinZ + cz * cellWidth;
                for (int cx = 0; cx < cellCountXZ; cx++) {
                    int wx = chunkMinX + cx * cellWidth;
                    int p = noiseChunk.preliminarySurfaceLevel(wx, wz);
                    if (p > maxPrelim) {
                        maxPrelim = p;
                    }
                }
            }
            int scanTopY = Math.min(maxY, Math.max(seaLevel + 48, maxPrelim + 160));
            int startCellY = Math.min(cellCountY - 1, Math.max(0, Mth.floorDiv(scanTopY - minY, cellHeight)));

            boolean[] found = new boolean[256];
            BlockState defaultBlock = settings.defaultBlock();
            var isSolidGround = Heightmap.Types.OCEAN_FLOOR_WG.isOpaque();

            noiseChunk.initializeForFirstCellX();
            try {
                for (int cellX = 0; cellX < cellCountXZ; cellX++) {
                    noiseChunk.advanceCellX(cellX);
                    for (int cellZ = 0; cellZ < cellCountXZ; cellZ++) {
                        int remaining = cellWidth * cellWidth;
                        for (int cellY = startCellY; cellY >= 0 && remaining > 0; cellY--) {
                            noiseChunk.selectCellYZ(cellY, cellZ);
                            for (int dy = cellHeight - 1; dy >= 0 && remaining > 0; dy--) {
                                int wy = (minCellY + cellY) * cellHeight + dy;
                                noiseChunk.updateForY(wy, (double) dy / (double) cellHeight);
                                for (int dx = 0; dx < cellWidth; dx++) {
                                    int lx = cellX * cellWidth + dx;
                                    int wx = chunkMinX + lx;
                                    noiseChunk.updateForX(wx, (double) dx / (double) cellWidth);
                                    for (int dz = 0; dz < cellWidth; dz++) {
                                        int lz = cellZ * cellWidth + dz;
                                        int colIdx = (lz << 4) | lx;
                                        if (found[colIdx]) {
                                            continue;
                                        }
                                        int wz = chunkMinZ + lz;
                                        noiseChunk.updateForZ(wz, (double) dz / (double) cellWidth);
                                        BlockState state = noiseChunk.getInterpolatedState();
                                        if (state == null) {
                                            // NoiseChunk returns null as a sentinel for settings.defaultBlock() (solid stone)
                                            state = defaultBlock;
                                        }
                                        if (isSolidGround.test(state)) {
                                            outHeights[colIdx] = wy;
                                            found[colIdx] = true;
                                            remaining--;
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } finally {
                noiseChunk.stopInterpolation();
            }
        }

        SurfaceRuleSession createSession(int chunkX, int chunkZ, int[] surfaceYs) {
            ChunkPos pos = new ChunkPos(chunkX, chunkZ);
            HeightStubChunk chunk = new HeightStubChunk(pos, heightAccessor, biomeRegistry, surfaceYs, seaLevel);
            NoiseChunk noiseChunk = NoiseChunk.forChunk(
                    chunk,
                    randomState,
                    Beardifier.forStructuresInChunk(noOpStructureManager, pos),
                    settings,
                    fluidPicker,
                    Blender.empty()
            );
            Function<BlockPos, Holder<Biome>> biomeGetter = p -> biomeSource.getNoiseBiome(
                    QuartPos.fromBlock(p.getX()),
                    QuartPos.fromBlock(p.getY()),
                    QuartPos.fromBlock(p.getZ()),
                    climateSampler
            );
            SurfaceRules.Context ctx = new SurfaceRules.Context(
                    surfaceSystem,
                    randomState,
                    chunk,
                    noiseChunk,
                    biomeGetter,
                    biomeRegistry,
                    worldGenContext
            );
            SurfaceRules.SurfaceRule rule = ruleSource.apply(ctx);
            return new SurfaceRuleSession(ctx, rule, chunk, palette);
        }
    }

    /**
     * Per-chunk stateful SurfaceRules evaluator supporting datapack & modded terrain strata (granite, terracotta, etc.).
     */
    public static final class SurfaceRuleSession {
        @Nullable
        private final SurfaceRules.Context context;
        @Nullable
        private final SurfaceRules.SurfaceRule rule;
        @Nullable
        private final HeightStubChunk chunk;
        @Nullable
        private final BlockPalette palette;
        @Nullable
        private final int[] cachedTopIds256;
        @Nullable
        private final int[] cachedSubIds256;
        private final int defaultFallbackId;
        private int activeColIdx = 0;

        SurfaceRuleSession(
                SurfaceRules.Context context,
                SurfaceRules.SurfaceRule rule,
                HeightStubChunk chunk,
                BlockPalette palette
        ) {
            this.context = context;
            this.rule = rule;
            this.chunk = chunk;
            this.palette = palette;
            this.cachedTopIds256 = null;
            this.cachedSubIds256 = null;
            this.defaultFallbackId = -1;
        }

        SurfaceRuleSession(int[] cachedTopIds256, int[] cachedSubIds256, int defaultFallbackId) {
            this.context = null;
            this.rule = null;
            this.chunk = null;
            this.palette = null;
            this.cachedTopIds256 = cachedTopIds256;
            this.cachedSubIds256 = cachedSubIds256;
            this.defaultFallbackId = defaultFallbackId;
        }

        public void setCoarseColumnSample(int wx, int wz, int centerY, int leftY, int rightY, int upY, int downY) {
            if (chunk == null) {
                return;
            }
            int lx = wx & 15;
            int lz = wz & 15;
            int[] heights = chunk.surfaceYs;
            heights[(lz << 4) | lx] = centerY;
            if (lx > 0) heights[(lz << 4) | (lx - 1)] = leftY;
            if (lx < 15) heights[(lz << 4) | (lx + 1)] = rightY;
            if (lz > 0) heights[((lz - 1) << 4) | lx] = upY;
            if (lz < 15) heights[((lz + 1) << 4) | lx] = downY;
        }

        public void beginColumn(int wx, int wz) {
            this.activeColIdx = ((wz & 15) << 4) | (wx & 15);
            if (context != null) {
                context.updateXZ(wx, wz);
            }
        }

        /**
         * Evaluates the SurfaceRules stack at (wx, wy, wz); returns palette ID or -1 if fallback stone applies.
         */
        public int sampleBlockId(int wx, int wy, int wz, int stoneDepthAbove, int stoneDepthBelow, int waterHeight) {
            if (cachedTopIds256 != null) {
                int idx = ((wz & 15) << 4) | (wx & 15);
                if (stoneDepthAbove <= 1) {
                    return cachedTopIds256[idx];
                }
                if (stoneDepthAbove <= 4) {
                    return cachedSubIds256[idx];
                }
                return defaultFallbackId;
            }
            context.updateY(stoneDepthAbove, stoneDepthBelow, waterHeight, wx, wy, wz);
            BlockState state = rule.tryApply(wx, wy, wz);
            if (state == null || state.isAir()) {
                return -1;
            }
            return palette.toInternalId(state);
        }
    }

    /**
     * Tier 2 universal provider: samples custom ChunkGenerator.getBaseHeight + getBaseColumn (Terra, Terrano, Alpina).
     */
    private static final class BaseColumnTerrainProvider implements LodTerrainProvider {
        private final ChunkGenerator generator;
        private final RandomState randomState;
        private final LevelHeightAccessor heightAccessor;
        private final BlockPalette palette;
        private final BiomeColorMap biomeColorMap;
        private final int seaLevel;

        BaseColumnTerrainProvider(
                ChunkGenerator generator,
                RandomState randomState,
                LevelHeightAccessor heightAccessor,
                BlockPalette palette,
                BiomeColorMap biomeColorMap,
                int seaLevel
        ) {
            this.generator = generator;
            this.randomState = randomState;
            this.heightAccessor = heightAccessor;
            this.palette = palette;
            this.biomeColorMap = biomeColorMap;
            this.seaLevel = seaLevel;
        }

        @Override public String id() { return "seedgenlod:base_column"; }
        @Override public Tier tier() { return Tier.BASE_COLUMN; }
        @Override public boolean supports(ChunkGenerator g) { return g == generator; }

        @Override
        public void sampleGrid(
                int startWx, int startWz, int size, int step,
                int[] outHeights, int[] outTopBlockIds, int[] outSubBlockIds, int[] outBiomeIds
        ) {
            BiomeSource bs = generator.getBiomeSource();
            Climate.Sampler cs = randomState.sampler();
            int minY = heightAccessor.getMinBuildHeight();
            int waterId = palette.toInternalId(Blocks.WATER.defaultBlockState());
            for (int gz = 0; gz < size; gz++) {
                int wz = startWz + gz * step;
                for (int gx = 0; gx < size; gx++) {
                    int wx = startWx + gx * step;
                    int idx = gz * size + gx;
                    int h = generator.getBaseHeight(wx, wz, Heightmap.Types.WORLD_SURFACE_WG, heightAccessor, randomState);
                    int surfaceY = Math.max(minY, h - 1);
                    outHeights[idx] = surfaceY;

                    NoiseColumn col = generator.getBaseColumn(wx, wz, heightAccessor, randomState);
                    int topId = BlockPalette.AIR_ID;
                    int subId = BlockPalette.AIR_ID;
                    for (int y = surfaceY; y >= Math.max(minY, surfaceY - 4); y--) {
                        BlockState st = col.getBlock(y);
                        if (!st.isAir() && st.getFluidState().isEmpty()) {
                            int id = palette.toInternalId(st);
                            if (topId == BlockPalette.AIR_ID) {
                                topId = id;
                            } else if (subId == BlockPalette.AIR_ID) {
                                subId = id;
                                break;
                            }
                        }
                    }
                    if (topId == BlockPalette.AIR_ID) {
                        topId = surfaceY < seaLevel ? waterId : palette.toInternalId(Blocks.GRASS_BLOCK.defaultBlockState());
                    }
                    if (subId == BlockPalette.AIR_ID) {
                        subId = palette.toInternalId(Blocks.DIRT.defaultBlockState());
                    }
                    outTopBlockIds[idx] = topId;
                    outSubBlockIds[idx] = subId;

                    Holder<Biome> holder = bs.getNoiseBiome(QuartPos.fromBlock(wx), QuartPos.fromBlock(surfaceY), QuartPos.fromBlock(wz), cs);
                    String key = holder.unwrapKey().map(k -> k.location().toString()).orElse("minecraft:plains");
                    int bId = biomeColorMap.getBiomeId(key);
                    outBiomeIds[idx] = Math.max(0, bId);
                }
            }
        }
    }

    /**
     * Tier 3 universal fallback: runs generator BIOMES -> NOISE -> SURFACE on transient ProtoChunks.
     */
    private static final class ProtoSurfaceTerrainProvider implements LodTerrainProvider {
        private final ChunkGenerator generator;
        private final RandomState randomState;
        private final LevelHeightAccessor heightAccessor;
        private final Registry<Biome> biomeRegistry;
        @Nullable
        private final ServerLevel serverLevel;
        private final BlockPalette palette;
        private final BiomeColorMap biomeColorMap;
        private final WorldGenerationContext worldGenContext;
        private final StructureManager noOpStructureManager;
        private final long obfuscatedSeed;

        ProtoSurfaceTerrainProvider(
                ChunkGenerator generator,
                RandomState randomState,
                LevelHeightAccessor heightAccessor,
                Registry<Biome> biomeRegistry,
                @Nullable ServerLevel serverLevel,
                BlockPalette palette,
                BiomeColorMap biomeColorMap,
                long seed
        ) {
            this.generator = generator;
            this.randomState = randomState;
            this.heightAccessor = heightAccessor;
            this.biomeRegistry = biomeRegistry;
            this.serverLevel = serverLevel;
            this.palette = palette;
            this.biomeColorMap = biomeColorMap;
            this.worldGenContext = new WorldGenerationContext(generator, heightAccessor);
            this.noOpStructureManager = new SeedTerrainGenerator.NoOpStructureManager(seed);
            this.obfuscatedSeed = BiomeManager.obfuscateSeed(seed);
        }

        @Override public String id() { return "seedgenlod:proto_surface"; }
        @Override public Tier tier() { return Tier.PROTO_SURFACE; }
        @Override public boolean supports(ChunkGenerator g) { return g == generator; }

        @Override
        public void sampleGrid(
                int startWx, int startWz, int size, int step,
                int[] outHeights, int[] outTopBlockIds, int[] outSubBlockIds, int[] outBiomeIds
        ) {
            it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<ProtoChunk> builtChunks =
                    new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>(4);
            int minY = heightAccessor.getMinBuildHeight();
            BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
            for (int gz = 0; gz < size; gz++) {
                int wz = startWz + gz * step;
                int cz = wz >> 4;
                int lz = wz & 15;
                for (int gx = 0; gx < size; gx++) {
                    int wx = startWx + gx * step;
                    int cx = wx >> 4;
                    int lx = wx & 15;
                    long ck = ChunkPos.asLong(cx, cz);
                    ProtoChunk chunk = builtChunks.get(ck);
                    if (chunk == null) {
                        chunk = buildSurfaceProtoChunk(cx, cz);
                        builtChunks.put(ck, chunk);
                    }
                    int idx = gz * size + gx;
                    int surfaceY = Math.max(minY, chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, lx, lz) - 1);
                    outHeights[idx] = surfaceY;

                    mpos.set(lx, surfaceY, lz);
                    BlockState topSt = chunk.getBlockState(mpos);
                    outTopBlockIds[idx] = topSt.isAir() ? palette.toInternalId(Blocks.STONE.defaultBlockState()) : palette.toInternalId(topSt);
                    mpos.set(lx, Math.max(minY, surfaceY - 1), lz);
                    BlockState subSt = chunk.getBlockState(mpos);
                    outSubBlockIds[idx] = subSt.isAir() ? outTopBlockIds[idx] : palette.toInternalId(subSt);

                    Holder<Biome> holder = chunk.getNoiseBiome(QuartPos.fromBlock(wx), QuartPos.fromBlock(surfaceY), QuartPos.fromBlock(wz));
                    String key = holder.unwrapKey().map(k -> k.location().toString()).orElse("minecraft:plains");
                    outBiomeIds[idx] = Math.max(0, biomeColorMap.getBiomeId(key));
                }
            }
        }

        private ProtoChunk buildSurfaceProtoChunk(int cx, int cz) {
            ProtoChunk chunk = new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.EMPTY, heightAccessor, biomeRegistry, null);
            generator.createBiomes(randomState, Blender.empty(), noOpStructureManager, chunk).join();
            chunk.setPersistedStatus(ChunkStatus.BIOMES);
            generator.fillFromNoise(Blender.empty(), randomState, noOpStructureManager, chunk).join();
            chunk.setPersistedStatus(ChunkStatus.NOISE);
            BiomeManager bm = new BiomeManager(chunk, obfuscatedSeed);
            if (generator instanceof NoiseBasedChunkGenerator nb) {
                nb.buildSurface(chunk, worldGenContext, randomState, noOpStructureManager, bm, biomeRegistry, Blender.empty());
            } else if (serverLevel != null) {
                try {
                    ChunkStep surfaceStep = ChunkPyramid.GENERATION_PYRAMID.getStepTo(ChunkStatus.SURFACE);
                    ProtoChunk centerRef = chunk;
                    StaticCache2D<GenerationChunkHolder> holders = StaticCache2D.create(
                            cx, cz, 0,
                            (hx, hz) -> new TransientChunkHolder(new ChunkPos(hx, hz), centerRef)
                    );
                    WorldGenRegion region = new WorldGenRegion(serverLevel, holders, surfaceStep, chunk);
                    generator.buildSurface(region, noOpStructureManager, randomState, chunk);
                } catch (Throwable ignored) {
                }
            }
            chunk.setPersistedStatus(ChunkStatus.SURFACE);
            Heightmap.primeHeightmaps(chunk, java.util.EnumSet.of(Heightmap.Types.OCEAN_FLOOR_WG));
            return chunk;
        }

        private static final class TransientChunkHolder extends GenerationChunkHolder {
            private final ProtoChunk chunk;

            TransientChunkHolder(ChunkPos pos, ProtoChunk chunk) {
                super(pos);
                this.chunk = chunk;
            }

            @Override public int getTicketLevel() { return 0; }
            @Override public int getQueueLevel() { return 0; }
            @Override public ChunkAccess getLatestChunk() { return chunk; }
            @Override public ChunkAccess getChunkIfPresentUnchecked(ChunkStatus status) { return chunk; }
            @Override public ChunkAccess getChunkIfPresent(ChunkStatus status) { return chunk; }
        }
    }

    private static final class HeightStubChunk extends ProtoChunk {
        final int[] surfaceYs;
        private final int seaLevel;

        HeightStubChunk(
                ChunkPos pos,
                LevelHeightAccessor heightAccessor,
                Registry<Biome> biomeRegistry,
                int[] surfaceYs,
                int seaLevel
        ) {
            super(pos, UpgradeData.EMPTY, heightAccessor, biomeRegistry, null);
            this.surfaceYs = surfaceYs;
            this.seaLevel = seaLevel;
        }

        @Override
        public int getHeight(Heightmap.Types type, int x, int z) {
            int idx = ((z & 15) << 4) | (x & 15);
            int sy = surfaceYs[idx];
            if (type == Heightmap.Types.WORLD_SURFACE_WG || type == Heightmap.Types.WORLD_SURFACE) {
                return Math.max(sy, seaLevel - 1);
            }
            return sy;
        }
    }

    /**
     * Reusable mutable DensityFunction context eliminating heap allocations during terrain sampling.
     */
    public static final class MutablePointContext implements DensityFunction.FunctionContext {
        private int x;
        private int y;
        private int z;

        public void set(int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }

        @Override public int blockX() { return x; }
        @Override public int blockY() { return y; }
        @Override public int blockZ() { return z; }
    }

    /**
     * Reflection bridge to custom KarstCaves generators (e.g. Terra-Alpina) allowing zero-Chunk
     * 3D cavern sampling across LOD0..LOD3 without compile-time mod dependencies.
     */
    private static final class KarstCavesSampler {
        private static final Object EMPTY_PLAN_SENTINEL = new Object();

        private final Object karstCaves;
        private final MethodHandle planHandle;
        private final MethodHandle edgeColumnHandle;
        private final MethodHandle planIsEmptyHandle;
        @Nullable private final Object karstFormations;
        @Nullable private final MethodHandle formationsForChunkHandle;
        @Nullable private final MethodHandle formationXHandle;
        @Nullable private final MethodHandle formationZHandle;
        @Nullable private final MethodHandle formationLowHandle;
        @Nullable private final MethodHandle formationHighHandle;
        @Nullable private final MethodHandle formationRadiusHandle;
        @Nullable private final MethodHandle formationPartAtHandle;
        @Nullable private final Object climateEngine;
        @Nullable private final MethodHandle forestCoverHandle;

        private KarstCavesSampler(
                Object karstCaves,
                MethodHandle planHandle,
                MethodHandle edgeColumnHandle,
                MethodHandle planIsEmptyHandle,
                @Nullable Object karstFormations,
                @Nullable MethodHandle formationsForChunkHandle,
                @Nullable MethodHandle formationXHandle,
                @Nullable MethodHandle formationZHandle,
                @Nullable MethodHandle formationLowHandle,
                @Nullable MethodHandle formationHighHandle,
                @Nullable MethodHandle formationRadiusHandle,
                @Nullable MethodHandle formationPartAtHandle,
                @Nullable Object climateEngine,
                @Nullable MethodHandle forestCoverHandle
        ) {
            this.karstCaves = karstCaves;
            this.planHandle = planHandle;
            this.edgeColumnHandle = edgeColumnHandle;
            this.planIsEmptyHandle = planIsEmptyHandle;
            this.karstFormations = karstFormations;
            this.formationsForChunkHandle = formationsForChunkHandle;
            this.formationXHandle = formationXHandle;
            this.formationZHandle = formationZHandle;
            this.formationLowHandle = formationLowHandle;
            this.formationHighHandle = formationHighHandle;
            this.formationRadiusHandle = formationRadiusHandle;
            this.formationPartAtHandle = formationPartAtHandle;
            this.climateEngine = climateEngine;
            this.forestCoverHandle = forestCoverHandle;
        }

        @Nullable
        static KarstCavesSampler tryCreate(ChunkGenerator generator, long seed) {
            if (generator == null || !generator.getClass().getName().contains("AlpinaChunkGenerator")) {
                return null;
            }
            try {
                Field biomesField = generator.getClass().getDeclaredField("biomes");
                biomesField.setAccessible(true);
                Object biomes = biomesField.get(generator);
                if (biomes == null) {
                    return null;
                }
                Method worldM = biomes.getClass().getDeclaredMethod("world");
                worldM.setAccessible(true);
                Object world = worldM.invoke(biomes);
                if (world == null) {
                    Method bindM = biomes.getClass().getDeclaredMethod("bind", long.class);
                    bindM.setAccessible(true);
                    bindM.invoke(biomes, seed);
                    world = worldM.invoke(biomes);
                }
                if (world == null) {
                    SeedgenLodMod.LOGGER.warn("KarstCavesSampler: AlpinaBiomeSource.world() remained null after bind");
                    return null;
                }
                Method cavesM = world.getClass().getDeclaredMethod("caves");
                cavesM.setAccessible(true);
                Object caves = cavesM.invoke(world);
                if (caves == null) {
                    SeedgenLodMod.LOGGER.info("KarstCavesSampler: world.caves() is null (karst caves disabled)");
                    return null;
                }
                Class<?> cavesCls = caves.getClass();
                Method planM = cavesCls.getDeclaredMethod("plan", int.class, int.class);
                planM.setAccessible(true);
                Class<?> planCls = planM.getReturnType();
                Method edgeM = cavesCls.getDeclaredMethod("edgeColumn", planCls, int.class, int.class, int.class, int.class, byte[].class);
                edgeM.setAccessible(true);
                Method emptyM = planCls.getDeclaredMethod("isEmpty");
                emptyM.setAccessible(true);
                MethodHandles.Lookup lookup = MethodHandles.lookup();

                Object formations = null;
                MethodHandle forChunkH = null, fxH = null, fzH = null, flowH = null, fhighH = null, fradH = null, fpartH = null;
                try {
                    Method formM = world.getClass().getDeclaredMethod("formations");
                    formM.setAccessible(true);
                    formations = formM.invoke(world);
                    if (formations != null) {
                        Method fcM = formations.getClass().getDeclaredMethod("forChunk", int.class, int.class);
                        fcM.setAccessible(true);
                        forChunkH = lookup.unreflect(fcM);
                        Class<?> formCls = Class.forName("dev.terraalpina.terrain.KarstFormations$Formation", false, cavesCls.getClassLoader());
                        Method mx = formCls.getDeclaredMethod("x"); mx.setAccessible(true); fxH = lookup.unreflect(mx);
                        Method mz = formCls.getDeclaredMethod("z"); mz.setAccessible(true); fzH = lookup.unreflect(mz);
                        Method ml = formCls.getDeclaredMethod("low"); ml.setAccessible(true); flowH = lookup.unreflect(ml);
                        Method mh = formCls.getDeclaredMethod("high"); mh.setAccessible(true); fhighH = lookup.unreflect(mh);
                        Method mr = formCls.getDeclaredMethod("radius"); mr.setAccessible(true); fradH = lookup.unreflect(mr);
                        Method mp = formCls.getDeclaredMethod("partAt", int.class, int.class, int.class); mp.setAccessible(true); fpartH = lookup.unreflect(mp);
                    }
                } catch (Throwable ft) {
                    formations = null;
                    SeedgenLodMod.LOGGER.warn("KarstFormations binding failed (caves still active)", ft);
                }

                Object climateObj = null;
                MethodHandle forestCovH = null;
                try {
                    Method climateM = world.getClass().getDeclaredMethod("climate");
                    climateM.setAccessible(true);
                    climateObj = climateM.invoke(world);
                    if (climateObj != null) {
                        Method fcM = climateObj.getClass().getDeclaredMethod("forestCover", int.class, int.class, int.class);
                        fcM.setAccessible(true);
                        forestCovH = lookup.unreflect(fcM);
                    }
                } catch (Throwable ignored) {
                    climateObj = null;
                    forestCovH = null;
                }

                SeedgenLodMod.LOGGER.info("KarstCavesSampler bound for {} -> coarse LOD1..3 caves (formations={}, forestCover={}) enabled",
                        generator.getClass().getSimpleName(), formations != null, forestCovH != null);
                return new KarstCavesSampler(
                        caves,
                        lookup.unreflect(planM),
                        lookup.unreflect(edgeM),
                        lookup.unreflect(emptyM),
                        formations, forChunkH, fxH, fzH, flowH, fhighH, fradH, fpartH,
                        climateObj, forestCovH
                );
            } catch (Throwable t) {
                SeedgenLodMod.LOGGER.warn("KarstCavesSampler init failed for {}", generator.getClass().getName(), t);
                return null;
            }
        }

        boolean hasFormations() {
            return karstFormations != null && formationsForChunkHandle != null && formationPartAtHandle != null;
        }

        boolean hasForestCover() {
            return climateEngine != null && forestCoverHandle != null;
        }

        double sampleForestCover(int wx, int wy, int wz) {
            if (climateEngine == null || forestCoverHandle == null) {
                return -1.0;
            }
            try {
                return (double) forestCoverHandle.invoke(climateEngine, wx, wz, wy);
            } catch (Throwable ignored) {
                return -1.0;
            }
        }

        void overlayFormations(
                int originWx,
                int originWz,
                int scaleXZ,
                int scaleY,
                int sampleOffset,
                int floorVY,
                int maxCaveVY,
                int[] colSealVY,
                byte[] cells,
                byte[] outFormationParts
        ) {
            if (!hasFormations()) {
                return;
            }
            int heightVY = maxCaveVY - floorVY + 1;
            int minCx = Math.floorDiv(originWx, 16);
            int minCz = Math.floorDiv(originWz, 16);
            int maxCx = Math.floorDiv(originWx + 16 * scaleXZ - 1, 16);
            int maxCz = Math.floorDiv(originWz + 16 * scaleXZ - 1, 16);
            Set<Object> unique = null;
            try {
                for (int cz = minCz; cz <= maxCz; cz++) {
                    for (int cx = minCx; cx <= maxCx; cx++) {
                        @SuppressWarnings("unchecked")
                        List<Object> list = (List<Object>) formationsForChunkHandle.invoke(karstFormations, cx, cz);
                        if (list != null && !list.isEmpty()) {
                            if (unique == null) {
                                unique = Collections.newSetFromMap(new IdentityHashMap<>(8));
                            }
                            unique.addAll(list);
                        }
                    }
                }
                if (unique == null || unique.isEmpty()) {
                    return;
                }
                int maxWx = originWx + 16 * scaleXZ;
                int maxWz = originWz + 16 * scaleXZ;
                for (Object f : unique) {
                    int fx = (int) formationXHandle.invoke(f);
                    int fz = (int) formationZHandle.invoke(f);
                    int radius = (int) formationRadiusHandle.invoke(f) + scaleXZ;
                    if (fx + radius < originWx || fx - radius >= maxWx || fz + radius < originWz || fz - radius >= maxWz) {
                        continue;
                    }
                    int lowY = (int) formationLowHandle.invoke(f);
                    int highY = (int) formationHighHandle.invoke(f);
                    int vy0 = Math.max(floorVY + 1, Math.floorDiv(lowY, scaleY));
                    int vy1 = Math.min(maxCaveVY, Math.floorDiv(highY, scaleY));
                    if (vy0 > vy1) {
                        continue;
                    }
                    int lx0 = Math.max(0, Math.floorDiv(fx - radius - originWx, scaleXZ));
                    int lx1 = Math.min(15, Math.floorDiv(fx + radius - originWx, scaleXZ));
                    int lz0 = Math.max(0, Math.floorDiv(fz - radius - originWz, scaleXZ));
                    int lz1 = Math.min(15, Math.floorDiv(fz + radius - originWz, scaleXZ));
                    for (int lz = lz0; lz <= lz1; lz++) {
                        int wz = originWz + lz * scaleXZ + sampleOffset;
                        for (int lx = lx0; lx <= lx1; lx++) {
                            int wx = originWx + lx * scaleXZ + sampleOffset;
                            int gridIdx = (lz + 1) * 18 + (lx + 1);
                            int colMaxVY = Math.min(vy1, colSealVY[gridIdx] - 1);
                            int cellBase = gridIdx * heightVY;
                            for (int vy = vy0; vy <= colMaxVY; vy++) {
                                byte caveCell = cells[cellBase + (vy - floorVY)];
                                if (caveCell != 1 && caveCell != 2 && caveCell != 3 && caveCell != 4) {
                                    continue;
                                }
                                int wy = vy * scaleY + (scaleY >> 1);
                                Object part = formationPartAtHandle.invoke(f, wx, wy, wz);
                                if (part != null) {
                                    outFormationParts[cellBase + (vy - floorVY)] = encodeFormationPart(((Enum<?>) part).name());
                                }
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        private static byte encodeFormationPart(String name) {
            if (name.endsWith("_LIGHT") || "CAP_SPOT".equals(name) || "GLOW_VINE_TIP".equals(name) || "VOLCANIC_MAGMA".equals(name)) {
                return 12;
            }
            if (name.startsWith("STEM") || "BROWN_STEM_RIDGE".equals(name) || "CALCITE".equals(name) || "DRIPSTONE_CALCITE".equals(name)) {
                return 1;
            }
            if ("RED_CAP".equals(name) || "DARK_CAP".equals(name) || "RED_GILL".equals(name)) {
                return 2;
            }
            if ((name.startsWith("BROWN_CAP") && !"BROWN_CAP_MOSS".equals(name)) || "BROWN_GILL".equals(name)) {
                return 3;
            }
            if (name.startsWith("PURPLE_CAP") || name.startsWith("FUNGUS_")) {
                return 4;
            }
            if ("BROWN_CAP_MOSS".equals(name) || "ROOT_MOSS".equals(name) || "GLOW_VINE".equals(name) || "ROOT_HANG".equals(name)) {
                return 5;
            }
            if (name.contains("BARK") || name.contains("ROOT")) {
                return 6;
            }
            if ("CRYSTAL".equals(name) || "BUDDING_CRYSTAL".equals(name) || "CRYSTAL_BASE".equals(name)
                    || "CRYSTAL_SHADE".equals(name) || "CRYSTAL_GLASS".equals(name)) {
                return 7;
            }
            if (name.startsWith("CRYSTAL_")) {
                return 8;
            }
            if (name.startsWith("DRIPSTONE_")) {
                return 9;
            }
            if (name.startsWith("BASALT_") || name.startsWith("VOLCANIC_")) {
                return 10;
            }
            if (name.startsWith("DESERT_")) {
                return 11;
            }
            return 1;
        }

        @Nullable
        private Object getOrLoadPlan(int chunkMinX, int chunkMinZ, Map<Long, Object> planCache) {
            long key = ChunkPos.asLong(chunkMinX >> 4, chunkMinZ >> 4);
            Object cached = planCache.get(key);
            if (cached != null) {
                return cached == EMPTY_PLAN_SENTINEL ? null : cached;
            }
            try {
                Object plan = planHandle.invoke(karstCaves, chunkMinX, chunkMinZ);
                if (plan == null || (boolean) planIsEmptyHandle.invoke(plan)) {
                    planCache.put(key, EMPTY_PLAN_SENTINEL);
                    return null;
                }
                planCache.put(key, plan);
                return plan;
            } catch (Throwable ignored) {
                planCache.put(key, EMPTY_PLAN_SENTINEL);
                return null;
            }
        }

        boolean hasAnyCaveNear(int minWx, int minWz, int spanBlocks, Map<Long, Object> planCache) {
            int cx0 = Math.floorDiv(minWx, 16);
            int cz0 = Math.floorDiv(minWz, 16);
            int cx1 = Math.floorDiv(minWx + spanBlocks - 1, 16);
            int cz1 = Math.floorDiv(minWz + spanBlocks - 1, 16);
            for (int cz = cz0; cz <= cz1; cz++) {
                int wz = cz << 4;
                for (int cx = cx0; cx <= cx1; cx++) {
                    if (getOrLoadPlan(cx << 4, wz, planCache) != null) {
                        return true;
                    }
                }
            }
            return false;
        }

        void sampleColumn(int wx, int wz, int yMin, int yMax, byte[] outTypes, Map<Long, Object> planCache) {
            Object plan = getOrLoadPlan(wx & ~15, wz & ~15, planCache);
            if (plan == null) {
                return;
            }
            try {
                edgeColumnHandle.invoke(karstCaves, plan, wx, wz, yMin, yMax, outTypes);
            } catch (Throwable ignored) {
            }
        }
    }
}
