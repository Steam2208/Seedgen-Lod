package dev.seedgenlod.bake;

import dev.seedgenlod.visual.BlockPalette;
import dev.seedgenlod.worldgen.terrain.SeedTerrainGenerator;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.Registry;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.SurfaceSystem;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Function;

/**
 * Evaluates and caches vanilla {@link NoiseChunk} surface heights and opens stateful
 * {@link NoiseGraphCompiler.SurfaceRuleSession}s for chunk columns without building {@code ProtoChunk} blocks.
 */
final class SurfaceRuleCompiler {
    private static final ThreadLocal<ExtractScratch> EXTRACT_SCRATCH = ThreadLocal.withInitial(ExtractScratch::new);

    private static final class ExtractScratch {
        final boolean[] found = new boolean[256];
        final NoiseGraphCompiler.MutablePointContext densityCtx = new NoiseGraphCompiler.MutablePointContext();
    }

    static int computeMaxCachedChunks(long maxHeapBytes) {
        long safeHeap = Math.max(256L * 1024L * 1024L, maxHeapBytes);
        return (int) Math.max(1024L, Math.min(16384L, safeHeap / (1024L * 1024L)));
    }

    private final RandomState randomState;
    private final SurfaceSystem surfaceSystem;
    private final NoiseGeneratorSettings settings;
    private final NoiseSettings noiseSettings;
    private final BiomeSource biomeSource;
    private final Climate.Sampler climateSampler;
    private final LevelHeightAccessor heightAccessor;
    private final Registry<Biome> biomeRegistry;
    private final WorldGenerationContext worldGenContext;
    private final DensityFunctions.BeardifierOrMarker emptyBeardifier;
    private final Function<BlockPos, Holder<Biome>> biomeGetter;
    private final Aquifer.FluidPicker fluidPicker;
    private final SurfaceRules.RuleSource ruleSource;
    private final DensityFunction finalDensity;
    private final BlockPalette palette;
    private final int seaLevel;
    private final int maxCachedChunks;
    private final ConcurrentHashMap<Long, int[]> chunkHeightCache = new ConcurrentHashMap<>();
    private final Queue<Long> chunkHeightOrder = new ConcurrentLinkedQueue<>();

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
        StructureManager noOpStructureManager = new SeedTerrainGenerator.NoOpStructureManager(0L);
        this.emptyBeardifier = Beardifier.forStructuresInChunk(noOpStructureManager, ChunkPos.ZERO);
        this.biomeGetter = p -> this.biomeSource.getNoiseBiome(
                QuartPos.fromBlock(p.getX()),
                QuartPos.fromBlock(p.getY()),
                QuartPos.fromBlock(p.getZ()),
                this.climateSampler
        );
        int lavaLevel = Math.min(this.noiseSettings.minY() + 10, settings.seaLevel());
        Aquifer.FluidStatus lavaStatus = new Aquifer.FluidStatus(lavaLevel, Blocks.LAVA.defaultBlockState());
        Aquifer.FluidStatus seaStatus = new Aquifer.FluidStatus(settings.seaLevel(), settings.defaultFluid());
        this.fluidPicker = (x, y, z) -> y < lavaLevel ? lavaStatus : seaStatus;
        this.ruleSource = settings.surfaceRule();
        this.finalDensity = randomState.router().finalDensity();
        this.palette = palette;
        this.seaLevel = settings.seaLevel();
        this.maxCachedChunks = computeMaxCachedChunks(Runtime.getRuntime().maxMemory());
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
        NoiseChunk noiseChunk = createNoiseChunk(chunk);
        extractChunkHeights(noiseChunk, chunkX, chunkZ, surfaceYs);
        cacheHeights(key, surfaceYs);
        return surfaceYs;
    }

    NoiseGraphCompiler.ChunkTerrainSession openChunkSession(int chunkX, int chunkZ) {
        long key = ChunkPos.asLong(chunkX, chunkZ);
        ChunkPos pos = new ChunkPos(chunkX, chunkZ);
        int[] cached = chunkHeightCache.get(key);
        int[] surfaceYs = cached != null ? cached : new int[256];
        HeightStubChunk chunk = new HeightStubChunk(pos, heightAccessor, biomeRegistry, surfaceYs, seaLevel);
        NoiseChunk noiseChunk = createNoiseChunk(chunk);
        if (cached == null) {
            extractChunkHeights(noiseChunk, chunkX, chunkZ, surfaceYs);
            cacheHeights(key, surfaceYs);
        }
        return new NoiseGraphCompiler.ChunkTerrainSession(
                surfaceYs,
                buildSurfaceRuleSession(chunk, noiseChunk)
        );
    }

    private void cacheHeights(long key, int[] surfaceYs) {
        if (chunkHeightCache.putIfAbsent(key, surfaceYs) == null) {
            NoiseGraphCompiler.recordAndTrimMap(chunkHeightCache, chunkHeightOrder, key, maxCachedChunks);
        }
    }

    private NoiseChunk createNoiseChunk(HeightStubChunk chunk) {
        return NoiseChunk.forChunk(
                chunk,
                randomState,
                emptyBeardifier,
                settings,
                fluidPicker,
                Blender.empty()
        );
    }

    private NoiseGraphCompiler.SurfaceRuleSession buildSurfaceRuleSession(HeightStubChunk chunk, NoiseChunk noiseChunk) {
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
        return new NoiseGraphCompiler.SurfaceRuleSession(ctx, rule, chunk, palette);
    }

    static boolean isBaseTerrainSurfaceHit(boolean stateIsNull, boolean defaultBlockIsSolid, boolean stateIsSolidGround, double finalDensityValue) {
        if (stateIsNull) {
            return defaultBlockIsSolid;
        }
        return stateIsSolidGround && finalDensityValue > 0.0;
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
        int startCellY = Math.min(cellCountY - 1, Math.max(0, Mth.floorDiv(maxY - minY, cellHeight)));

        ExtractScratch scratch = EXTRACT_SCRATCH.get();
        boolean[] found = scratch.found;
        Arrays.fill(found, false);
        BlockState defaultBlock = settings.defaultBlock();
        var isSolidGround = Heightmap.Types.OCEAN_FLOOR_WG.isOpaque();
        boolean defaultBlockIsSolid = isSolidGround.test(defaultBlock);
        NoiseGraphCompiler.MutablePointContext densityCtx = scratch.densityCtx;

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
                                    boolean hitSolid;
                                    if (state == null) {
                                        // NoiseChunk returns null as a sentinel for settings.defaultBlock() (solid density > 0)
                                        hitSolid = defaultBlockIsSolid;
                                    } else if (isSolidGround.test(state)) {
                                        // Non-null solid states come either from OreVeinifier (density > 0) or
                                        // custom Aquifers such as Origeon floating islands/arches (density <= 0).
                                        // Skip density <= 0 spans so the heightmap tracks the true ground below.
                                        double density = 1.0;
                                        if (finalDensity != null) {
                                            densityCtx.set(wx, wy, wz);
                                            density = finalDensity.compute(densityCtx);
                                        }
                                        hitSolid = isBaseTerrainSurfaceHit(false, defaultBlockIsSolid, true, density);
                                    } else {
                                        hitSolid = false;
                                    }
                                    if (hitSolid) {
                                        outHeights[colIdx] = wy;
                                        found[colIdx] = true;
                                        remaining--;
                                    }
                                }
                            }
                        }
                    }
                }
                noiseChunk.swapSlices();
            }
        } finally {
            noiseChunk.stopInterpolation();
        }
    }

    NoiseGraphCompiler.SurfaceRuleSession createSession(int chunkX, int chunkZ, int[] surfaceYs) {
        ChunkPos pos = new ChunkPos(chunkX, chunkZ);
        HeightStubChunk chunk = new HeightStubChunk(pos, heightAccessor, biomeRegistry, surfaceYs, seaLevel);
        NoiseChunk noiseChunk = createNoiseChunk(chunk);
        return buildSurfaceRuleSession(chunk, noiseChunk);
    }
}

