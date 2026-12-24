package dev.seedgenlod.bake;

import dev.seedgenlod.visual.BiomeColorMap;
import dev.seedgenlod.visual.BlockPalette;

import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.worldgen.terrain.LodTerrainProvider;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.Registry;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.util.Mth;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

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

    /**
     * Tracks insertion order and trims the oldest 25% of entries once {@code maxSize} is exceeded,
     * preventing sudden cache-wide cold stalls caused by full {@code clear()} calls.
     */
    public static <V> void recordAndTrimMap(Map<Long, V> map, Queue<Long> fifoOrder, long key, int maxSize) {
        fifoOrder.offer(key);
        int curSize = map.size();
        if (curSize <= maxSize) {
            return;
        }
        int toRemove = Math.max(1, maxSize >>> 2);
        for (int i = 0; i < toRemove && map.size() > maxSize - toRemove; i++) {
            Long oldest = fifoOrder.poll();
            if (oldest == null) {
                break;
            }
            map.remove(oldest);
        }
    }

    public static void recordAndTrimSet(Set<Long> set, Queue<Long> fifoOrder, long key, int maxSize) {
        if (set.add(key)) {
            fifoOrder.offer(key);
        }
        if (set.size() <= maxSize) {
            return;
        }
        int toRemove = Math.max(1, maxSize >>> 2);
        for (int i = 0; i < toRemove && set.size() > maxSize - toRemove; i++) {
            Long oldest = fifoOrder.poll();
            if (oldest == null) {
                break;
            }
            set.remove(oldest);
        }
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
        NoiseSettings noiseSettings = heightAccessor != null
                ? settings.noiseSettings().clampToHeightAccessor(heightAccessor)
                : settings.noiseSettings();

        int minY = noiseSettings.minY();
        int maxY = minY + noiseSettings.height() - 1;
        int cellWidth = Math.max(1, noiseSettings.getCellWidth());
        int cellHeight = Math.max(1, noiseSettings.getCellHeight());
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

        CompiledDensityField compiledDensityField = null;
        if (finalFn != null) {
            try {
                compiledDensityField = CompiledDensityField.compile(finalFn);
                SeedgenLodMod.LOGGER.debug(
                        "CompiledDensityField ready: total={}, flat={}, remembered={}",
                        compiledDensityField.getTotalNodeCount(),
                        compiledDensityField.getFlatNodeCount(),
                        compiledDensityField.getRememberedNodeCount()
                );
            } catch (Throwable t) {
                SeedgenLodMod.LOGGER.warn(
                        "CompiledDensityField compile failed; falling back to direct DensityFunction.compute",
                        t
                );
                compiledDensityField = null;
            }
        }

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
                null,
                compiledDensityField,
                cellWidth,
                cellHeight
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
            activeProvider = FallbackTerrainProviders.createBaseColumn(
                    generator, randomState, heightAccessor, palette, biomeColorMap, seaLevel);
        } else {
            activeProvider = FallbackTerrainProviders.createProtoSurface(
                    generator, randomState, heightAccessor, biomeRegistry, serverLevel, palette, biomeColorMap, seed);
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
                tryBindKarstSampler(generator, seed)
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
                karstSampler,
                null,
                1,
                1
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
        private final int cellWidth;
        private final int cellHeight;
        @Nullable
        private final SurfaceRuleCompiler surfaceRuleCompiler;
        @Nullable
        private final LodTerrainProvider terrainProvider;
        @Nullable
        private final KarstCavesSampler karstSampler;
        @Nullable
        private final CompiledDensityField compiledDensityField;
        @Nullable
        private final ConcurrentHashMap<Long, ChunkSurfaceSample> providerChunkCache;
        @Nullable
        private final Queue<Long> providerChunkOrder;
        private final ThreadLocal<BlockPos.MutableBlockPos> snowPos = ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);
        private final ThreadLocal<QuartBiomeCache> quartBiomeCache = ThreadLocal.withInitial(QuartBiomeCache::new);

        private static final class QuartBiomeCache {
            private static final int SIZE = 4096;
            private static final int MASK = SIZE - 1;
            private final long[] keys = new long[SIZE];
            private final boolean[] valid = new boolean[SIZE];
            private final Object[] values = new Object[SIZE];

            @SuppressWarnings("unchecked")
            @Nullable
            Holder<Biome> get(long packed) {
                int slot = slotOf(packed);
                if (valid[slot] && keys[slot] == packed) {
                    return (Holder<Biome>) values[slot];
                }
                return null;
            }

            void put(long packed, Holder<Biome> value) {
                int slot = slotOf(packed);
                keys[slot] = packed;
                values[slot] = value;
                valid[slot] = true;
            }

            private static int slotOf(long k) {
                k ^= (k >>> 33);
                k *= 0xff51afd7ed558ccdL;
                k ^= (k >>> 33);
                return (int) (k & MASK);
            }
        }

        private record ChunkSurfaceSample(
                int[] heights256,
                int[] waterTops256,
                int[] topIds256,
                int[] subIds256,
                int[] biomeIds256
        ) {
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
                    minY, maxY, seaLevel, defaultBlockId, defaultFluidId, null, null, null, null, 1, 1);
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
                int defaultFluidId,
                int cellWidth,
                int cellHeight
        ) {
            this(preliminaryDensity, finalDensity, biomeSource, climateSampler, biomeColorMap,
                    minY, maxY, seaLevel, defaultBlockId, defaultFluidId, null, null, null, null, cellWidth, cellHeight);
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
                @Nullable KarstCavesSampler karstSampler,
                @Nullable CompiledDensityField compiledDensityField,
                int cellWidth,
                int cellHeight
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
            this.cellWidth = Math.max(1, cellWidth);
            this.cellHeight = Math.max(1, cellHeight);
            this.surfaceRuleCompiler = surfaceRuleCompiler;
            this.terrainProvider = terrainProvider;
            this.karstSampler = karstSampler;
            this.compiledDensityField = compiledDensityField;
            this.providerChunkCache = terrainProvider != null ? new ConcurrentHashMap<>(512) : null;
            this.providerChunkOrder = terrainProvider != null ? new ConcurrentLinkedQueue<>() : null;
        }

        @Nullable
        public CompiledDensityField getCompiledDensityField() {
            return compiledDensityField;
        }

        public int getCellWidth() {
            return cellWidth;
        }

        public int getCellHeight() {
            return cellHeight;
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

        public double sampleGeneratorSnowLine(int wx, int wz) {
            return karstSampler != null ? karstSampler.sampleSnowLine(wx, wz) : Double.NaN;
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
                int lavaThresholdY = getLavaLevel();
                for (int wy = yMin; wy <= yMax; wy += yStep) {
                    byte b = finalDensity.compute(wx, wy, wz) > 0.0
                            ? (byte) 0
                            : (wy < lavaThresholdY ? (byte) 20 : (byte) 1);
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
            return compiledDensityField != null
                    ? compiledDensityField.compute(wx, wy, wz)
                    : finalDensity.compute(wx, wy, wz);
        }

        private ChunkSurfaceSample getOrComputeProviderSample(int chunkX, int chunkZ) {
            long key = ChunkPos.asLong(chunkX, chunkZ);
            ChunkSurfaceSample cached = providerChunkCache.get(key);
            if (cached != null) {
                return cached;
            }
            int[] h = new int[256];
            int[] w = new int[256];
            int[] t = new int[256];
            int[] s = new int[256];
            int[] b = new int[256];
            terrainProvider.sampleGridWithWater(chunkX << 4, chunkZ << 4, 16, 1, h, w, t, s, b);
            ChunkSurfaceSample built = new ChunkSurfaceSample(h, w, t, s, b);
            ChunkSurfaceSample existing = providerChunkCache.putIfAbsent(key, built);
            if (existing == null && providerChunkOrder != null) {
                recordAndTrimMap(providerChunkCache, providerChunkOrder, key, 16384);
            }
            return existing != null ? existing : built;
        }

        /**
         * Returns the top surface water/ice Y at {@code (wx, wz)} ({@code Integer.MIN_VALUE} when dry).
         */
        public int resolveEffectiveWaterTopY(int wx, int sy, int wz) {
            if (terrainProvider != null) {
                return getOrComputeProviderSample(wx >> 4, wz >> 4).waterTops256()[((wz & 15) << 4) | (wx & 15)];
            }
            return sy < seaLevel ? seaLevel - 1 : Integer.MIN_VALUE;
        }

        public int sampleProviderTopBlockId(int wx, int wz) {
            if (terrainProvider == null) {
                return -1;
            }
            return getOrComputeProviderSample(wx >> 4, wz >> 4).topIds256()[((wz & 15) << 4) | (wx & 15)];
        }

        public int sampleProviderSubBlockId(int wx, int wz) {
            if (terrainProvider == null) {
                return -1;
            }
            return getOrComputeProviderSample(wx >> 4, wz >> 4).subIds256()[((wz & 15) << 4) | (wx & 15)];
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
        public int getLavaLevel() { return Math.min(minY + 10, seaLevel); }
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
            int hitY = minY;
            for (int y = maxY; y >= minY; y -= 4) {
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
            Holder<Biome> holder = sampleBiomeHolderQuart(
                    QuartPos.fromBlock(wx),
                    QuartPos.fromBlock(wy),
                    QuartPos.fromBlock(wz)
            );
            String key = holder.unwrapKey().map(k -> k.location().toString()).orElse("minecraft:plains");
            int id = biomeColorMap.getBiomeId(key);
            return id >= 0 ? id : 0;
        }

        public Holder<Biome> sampleBiomeHolderQuart(int qx, int qy, int qz) {
            if (qy >= -2048 && qy <= 2047
                    && qx >= -33554432 && qx <= 33554431
                    && qz >= -33554432 && qz <= 33554431) {
                long packed = BlockPos.asLong(qx, qy, qz);
                QuartBiomeCache cache = quartBiomeCache.get();
                Holder<Biome> cached = cache.get(packed);
                if (cached != null) {
                    return cached;
                }
                Holder<Biome> computed = biomeSource.getNoiseBiome(qx, qy, qz, climateSampler);
                if (computed != null) {
                    cache.put(packed, computed);
                }
                return computed;
            }
            return biomeSource.getNoiseBiome(qx, qy, qz, climateSampler);
        }

        public boolean shouldSnowAt(int wx, int wy, int wz) {
            if (biomeSource == null || climateSampler == null) {
                return false;
            }
            Holder<Biome> holder = sampleBiomeHolderQuart(
                    QuartPos.fromBlock(wx),
                    QuartPos.fromBlock(wy),
                    QuartPos.fromBlock(wz)
            );
            BlockPos.MutableBlockPos pos = snowPos.get();
            pos.set(wx, wy, wz);
            return holder.value().coldEnoughToSnow(pos);
        }
    }

    public record ChunkTerrainSession(int[] surfaceYs, SurfaceRuleSession surfaceSession) {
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

    @Nullable
    private static KarstCavesSampler tryBindKarstSampler(ChunkGenerator generator, long seed) {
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
            MethodHandle snowLineH = null;
            try {
                Method climateM = world.getClass().getDeclaredMethod("climate");
                climateM.setAccessible(true);
                climateObj = climateM.invoke(world);
                if (climateObj != null) {
                    Method fcM = climateObj.getClass().getDeclaredMethod("forestCover", int.class, int.class, int.class);
                    fcM.setAccessible(true);
                    forestCovH = lookup.unreflect(fcM);
                    try {
                        Method slM = climateObj.getClass().getDeclaredMethod("snowLine", int.class, int.class);
                        slM.setAccessible(true);
                        snowLineH = lookup.unreflect(slM);
                    } catch (Throwable ignoredSnowLine) {
                        snowLineH = null;
                    }
                }
            } catch (Throwable ignored) {
                climateObj = null;
                forestCovH = null;
                snowLineH = null;
            }

            SeedgenLodMod.LOGGER.info("KarstCavesSampler bound for {} -> coarse LOD1..3 caves (formations={}, forestCover={}) enabled",
                    generator.getClass().getSimpleName(), formations != null, forestCovH != null);
            return new KarstCavesSampler(
                    caves,
                    lookup.unreflect(planM),
                    lookup.unreflect(edgeM),
                    lookup.unreflect(emptyM),
                    formations, forChunkH, fxH, fzH, flowH, fhighH, fradH, fpartH,
                    climateObj, forestCovH, snowLineH
            );
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.warn("KarstCavesSampler init failed for {}", generator.getClass().getName(), t);
            return null;
        }
    }
}
