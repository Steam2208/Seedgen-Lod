package dev.seedgenlod.bake;

import dev.seedgenlod.visual.BiomeColorMap;
import dev.seedgenlod.visual.BlockPalette;
import dev.seedgenlod.worldgen.terrain.LodTerrainProvider;
import dev.seedgenlod.worldgen.terrain.SeedTerrainGenerator;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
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
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.jetbrains.annotations.Nullable;

import java.util.EnumSet;

/**
 * Tier 2 ({@code BASE_COLUMN}) and Tier 3 ({@code PROTO_SURFACE}) universal fallback
 * {@link LodTerrainProvider}s for custom {@link ChunkGenerator} mods without dedicated noise hooks.
 */
final class FallbackTerrainProviders {
    private FallbackTerrainProviders() {
    }

    static LodTerrainProvider createBaseColumn(
            ChunkGenerator generator,
            RandomState randomState,
            LevelHeightAccessor heightAccessor,
            BlockPalette palette,
            BiomeColorMap biomeColorMap,
            int seaLevel
    ) {
        return new BaseColumnTerrainProvider(generator, randomState, heightAccessor, palette, biomeColorMap, seaLevel);
    }

    static LodTerrainProvider createProtoSurface(
            ChunkGenerator generator,
            RandomState randomState,
            LevelHeightAccessor heightAccessor,
            Registry<Biome> biomeRegistry,
            @Nullable ServerLevel serverLevel,
            BlockPalette palette,
            BiomeColorMap biomeColorMap,
            long seed
    ) {
        return new ProtoSurfaceTerrainProvider(
                generator, randomState, heightAccessor, biomeRegistry, serverLevel, palette, biomeColorMap, seed);
    }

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
            sampleGridWithWater(startWx, startWz, size, step, outHeights, null, outTopBlockIds, outSubBlockIds, outBiomeIds);
        }

        @Override
        public void sampleGridWithWater(
                int startWx, int startWz, int size, int step,
                int[] outHeights, @Nullable int[] outWaterTopYs,
                int[] outTopBlockIds, int[] outSubBlockIds, int[] outBiomeIds
        ) {
            BiomeSource bs = generator.getBiomeSource();
            Climate.Sampler cs = randomState.sampler();
            int minY = heightAccessor.getMinBuildHeight();
            int maxY = minY + heightAccessor.getHeight() - 1;
            int grassId = palette.toInternalId(Blocks.GRASS_BLOCK.defaultBlockState());
            int sandId = palette.toInternalId(Blocks.SAND.defaultBlockState());
            int dirtId = palette.toInternalId(Blocks.DIRT.defaultBlockState());
            for (int gz = 0; gz < size; gz++) {
                int wz = startWz + gz * step;
                for (int gx = 0; gx < size; gx++) {
                    int wx = startWx + gx * step;
                    int idx = gz * size + gx;
                    int rockH = generator.getBaseHeight(wx, wz, Heightmap.Types.OCEAN_FLOOR_WG, heightAccessor, randomState);
                    int floorY = Math.max(minY, Math.min(maxY, rockH - 1));
                    int surfH = generator.getBaseHeight(wx, wz, Heightmap.Types.WORLD_SURFACE_WG, heightAccessor, randomState);
                    int surfY = Math.max(minY, Math.min(maxY, surfH - 1));

                    NoiseColumn col = generator.getBaseColumn(wx, wz, heightAccessor, randomState);
                    int waterTopY = Integer.MIN_VALUE;
                    if (surfY > floorY) {
                        for (int y = surfY; y > floorY; y--) {
                            BlockState st = col.getBlock(y);
                            if (isSurfaceFluidOrIce(st)) {
                                waterTopY = y;
                                break;
                            }
                        }
                    }
                    // Defensive check if OCEAN_FLOOR_WG included fluid in a non-vanilla generator
                    if (floorY > minY && isSurfaceFluidOrIce(col.getBlock(floorY))) {
                        if (waterTopY == Integer.MIN_VALUE) {
                            waterTopY = floorY;
                        }
                        int probeFloor = Math.max(minY, floorY - 64);
                        for (int y = floorY - 1; y >= probeFloor; y--) {
                            BlockState st = col.getBlock(y);
                            if (!st.isAir() && !isSurfaceFluidOrIce(st)) {
                                floorY = y;
                                break;
                            }
                        }
                    } else if (waterTopY == Integer.MIN_VALUE && floorY < seaLevel && seaLevel - 1 <= maxY) {
                        BlockState seaSt = col.getBlock(seaLevel - 1);
                        if (isSurfaceFluidOrIce(seaSt)) {
                            waterTopY = seaLevel - 1;
                        }
                    }

                    outHeights[idx] = floorY;
                    if (outWaterTopYs != null) {
                        outWaterTopYs[idx] = waterTopY;
                    }

                    int topId = BlockPalette.AIR_ID;
                    int subId = BlockPalette.AIR_ID;
                    for (int y = floorY; y >= Math.max(minY, floorY - 4); y--) {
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
                    boolean hasWater = waterTopY > floorY;
                    if (topId == BlockPalette.AIR_ID) {
                        topId = hasWater ? sandId : grassId;
                    }
                    if (subId == BlockPalette.AIR_ID) {
                        subId = dirtId;
                    }
                    outTopBlockIds[idx] = topId;
                    outSubBlockIds[idx] = subId;

                    Holder<Biome> holder = bs.getNoiseBiome(QuartPos.fromBlock(wx), QuartPos.fromBlock(floorY), QuartPos.fromBlock(wz), cs);
                    String key = holder.unwrapKey().map(k -> k.location().toString()).orElse("minecraft:plains");
                    int bId = biomeColorMap.getBiomeId(key);
                    outBiomeIds[idx] = Math.max(0, bId);
                }
            }
        }

        private static boolean isSurfaceFluidOrIce(BlockState st) {
            return !st.getFluidState().isEmpty()
                    || st.is(Blocks.ICE) || st.is(Blocks.PACKED_ICE) || st.is(Blocks.BLUE_ICE);
        }
    }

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
            sampleGridWithWater(startWx, startWz, size, step, outHeights, null, outTopBlockIds, outSubBlockIds, outBiomeIds);
        }

        @Override
        public void sampleGridWithWater(
                int startWx, int startWz, int size, int step,
                int[] outHeights, @Nullable int[] outWaterTopYs,
                int[] outTopBlockIds, int[] outSubBlockIds, int[] outBiomeIds
        ) {
            Long2ObjectOpenHashMap<ProtoChunk> builtChunks = new Long2ObjectOpenHashMap<>(4);
            int minY = heightAccessor.getMinBuildHeight();
            int maxY = minY + heightAccessor.getHeight() - 1;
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
                    int surfaceY = Math.max(minY, Math.min(maxY, chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, lx, lz) - 1));
                    outHeights[idx] = surfaceY;
                    if (outWaterTopYs != null) {
                        int worldTopY = Math.max(minY, Math.min(maxY, chunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, lx, lz) - 1));
                        int waterTopY = Integer.MIN_VALUE;
                        if (worldTopY > surfaceY) {
                            for (int y = worldTopY; y > surfaceY; y--) {
                                mpos.set(lx, y, lz);
                                BlockState st = chunk.getBlockState(mpos);
                                if (!st.getFluidState().isEmpty() || st.is(Blocks.ICE) || st.is(Blocks.PACKED_ICE) || st.is(Blocks.BLUE_ICE)) {
                                    waterTopY = y;
                                    break;
                                }
                            }
                        }
                        outWaterTopYs[idx] = waterTopY;
                    }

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
            Heightmap.primeHeightmaps(chunk, EnumSet.of(Heightmap.Types.OCEAN_FLOOR_WG, Heightmap.Types.WORLD_SURFACE_WG));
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
}

