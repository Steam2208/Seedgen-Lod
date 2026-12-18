package dev.seedgenlod.worldgen.context;

import dev.seedgenlod.visual.BiomeColorMap;
import dev.seedgenlod.visual.BlockPalette;
import dev.seedgenlod.bake.NoiseGraphCompiler;
import dev.seedgenlod.lod.LodSection;
import dev.seedgenlod.worldgen.context.RegionWorldGenLevel;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;

import javax.annotation.Nullable;
import java.util.Locale;

/**
 * Shared voxel-backed WorldGenLevel session for a single LOD0 detail chunk.
 * Unifies river carving, 1:1 structures, trees, and top-layer features onto
 * the same chunk section map and synchronized column heightmaps.
 */
public final class VoxelRegionContext {
    private static final int SECTION_SY_MIN = -4;

    private final RegionWorldGenLevel genLevel;
    private final WorldgenRandom random;
    private final long decorationSeed;
    private final int[] centerSurfaceYs;
    private final int[] topOceanFloor;
    private final int[] topMotionBlocking;
    private final int[] topNoLeaves;
    @Nullable
    private int[] colFillFloorY;

    /**
     * Isolated per-context column surface/heightmap state backed by a defensive clone of the caller's height array
     * so tree trunks or features placed inside a chunk never mutate shared terrain cache entries.
     */
    public static final class CenterSurfaceTracker {
        final int[] surfaceYs;
        final int[] topOceanFloor = new int[256];
        final int[] topMotionBlocking = new int[256];
        final int[] topNoLeaves = new int[256];
        final int[] colWaterTopYs = new int[256];

        public CenterSurfaceTracker(int[] sourceSurfaceYs, int cx, int cz, NoiseGraphCompiler.CompiledTerrainEvaluator terrain) {
            this.surfaceYs = sourceSurfaceYs.clone();
            for (int i = 0; i < 256; i++) {
                int sy = this.surfaceYs[i];
                int wx = (cx << 4) + (i & 15);
                int wz = (cz << 4) + (i >> 4);
                int waterTopY = terrain.resolveEffectiveWaterTopY(wx, sy, wz);
                this.colWaterTopYs[i] = waterTopY;
                this.topOceanFloor[i] = sy;
                this.topNoLeaves[i] = sy;
                this.topMotionBlocking[i] = Math.max(sy, waterTopY);
            }
        }

        public int[] surfaceYs() {
            return surfaceYs;
        }

        public void recordBlockUpdate(
                int colIdx,
                int wy,
                boolean blocksMotion,
                boolean hasFluid,
                boolean isLeaves,
                java.util.function.IntSupplier findHighestMotion,
                java.util.function.IntSupplier findHighestMotionNoLeaves,
                java.util.function.IntSupplier findHighestSolidFloor
        ) {
            boolean isMotion = blocksMotion || hasFluid;
            if (isMotion) {
                if (wy > topMotionBlocking[colIdx]) {
                    topMotionBlocking[colIdx] = wy;
                }
                if (!isLeaves && wy > topNoLeaves[colIdx]) {
                    topNoLeaves[colIdx] = wy;
                }
            } else {
                if (wy == topMotionBlocking[colIdx]) {
                    topMotionBlocking[colIdx] = findHighestMotion.getAsInt();
                }
                if (wy == topNoLeaves[colIdx]) {
                    topNoLeaves[colIdx] = findHighestMotionNoLeaves.getAsInt();
                }
            }

            if (blocksMotion && !hasFluid && !isLeaves) {
                if (wy > topOceanFloor[colIdx]) {
                    topOceanFloor[colIdx] = wy;
                    surfaceYs[colIdx] = wy;
                }
            } else if (wy == topOceanFloor[colIdx]) {
                int updatedFloor = findHighestSolidFloor.getAsInt();
                topOceanFloor[colIdx] = updatedFloor;
                surfaceYs[colIdx] = updatedFloor;
            }
        }

        public int getHeight(Heightmap.Types type, int colIdx) {
            return switch (type) {
                case OCEAN_FLOOR, OCEAN_FLOOR_WG -> topOceanFloor[colIdx] + 1;
                case MOTION_BLOCKING_NO_LEAVES -> Math.max(topNoLeaves[colIdx], colWaterTopYs[colIdx]) + 1;
                default -> topMotionBlocking[colIdx] + 1;
            };
        }
    }

    public VoxelRegionContext(
            int cx,
            int cz,
            long seed,
            int seaLevel,
            int[] sourceSurfaceYs,
            int[] centerBiomeIds,
            Int2ObjectOpenHashMap<int[]> blockSections,
            Int2ObjectOpenHashMap<int[]> biomeSections,
            ChunkGenerator generator,
            RegistryAccess registries,
            @Nullable ServerLevel serverLevel,
            DimensionType overworldDimType,
            Registry<Biome> biomeRegistry,
            LevelHeightAccessor heightAccessor,
            BlockPalette palette,
            NoiseGraphCompiler.CompiledTerrainEvaluator terrain,
            BiomeColorMap biomeColorMap
    ) {
        final CenterSurfaceTracker tracker = new CenterSurfaceTracker(sourceSurfaceYs, cx, cz, terrain);
        this.centerSurfaceYs = tracker.surfaceYs;
        this.topOceanFloor = tracker.topOceanFloor;
        this.topMotionBlocking = tracker.topMotionBlocking;
        this.topNoLeaves = tracker.topNoLeaves;

        int minBuildY = heightAccessor.getMinBuildHeight();
        int maxBuildY = minBuildY + heightAccessor.getHeight() - 1;

        RegionWorldGenLevel.VoxelBackend backend = new RegionWorldGenLevel.VoxelBackend() {
            @Override
            public BlockState getCenterBlock(int lx, int wy, int lz) {
                int secY = wy >> 4;
                int[] sec = blockSections.get(secY);
                if (sec != null) {
                    int id = sec[LodSection.index(lx, wy & 15, lz)];
                    if (id != BlockPalette.AIR_ID) {
                        return palette.toBlockState(id);
                    }
                }
                int colIdx = (lz << 4) | lx;
                int sy = tracker.surfaceYs[colIdx];
                int floorY = colFillFloorY != null ? colFillFloorY[colIdx] : (sy - 16);
                if (wy < floorY) {
                    return wy < 0 ? Blocks.DEEPSLATE.defaultBlockState() : Blocks.STONE.defaultBlockState();
                }
                return Blocks.AIR.defaultBlockState();
            }

            @Override
            public void setCenterBlock(int lx, int wy, int lz, BlockState state) {
                int secY = wy >> 4;
                if (secY < SECTION_SY_MIN) {
                    return;
                }
                int id = state.isAir() ? BlockPalette.AIR_ID : palette.toInternalId(state);
                int[] blocks = blockSections.get(secY);
                int[] biomes = biomeSections.get(secY);
                if (blocks == null) {
                    if (id == BlockPalette.AIR_ID) {
                        return;
                    }
                    blocks = new int[LodSection.VOLUME];
                    biomes = new int[LodSection.VOLUME];
                    blockSections.put(secY, blocks);
                    biomeSections.put(secY, biomes);
                }
                int colIdx = (lz << 4) | lx;
                int vIdx = LodSection.index(lx, wy & 15, lz);
                blocks[vIdx] = id;
                biomes[vIdx] = centerBiomeIds[colIdx];

                tracker.recordBlockUpdate(
                        colIdx,
                        wy,
                        !state.isAir() && state.blocksMotion(),
                        !state.getFluidState().isEmpty(),
                        state.is(BlockTags.LEAVES),
                        () -> findHighestMatching(lx, wy - 1, lz, true, false),
                        () -> findHighestMatching(lx, wy - 1, lz, true, true),
                        () -> findHighestSolidFloor(lx, wy - 1, lz)
                );
            }

            private int findHighestMatching(int lx, int startY, int lz, boolean includeFluids, boolean excludeLeaves) {
                int floorMin = Math.max(minBuildY, Math.min(startY - 32, SECTION_SY_MIN << 4));
                for (int y = Math.min(startY, maxBuildY); y >= floorMin; y--) {
                    BlockState s = getCenterBlock(lx, y, lz);
                    if (s.isAir()) {
                        continue;
                    }
                    if (excludeLeaves && s.is(BlockTags.LEAVES)) {
                        continue;
                    }
                    if (s.blocksMotion() || (includeFluids && !s.getFluidState().isEmpty())) {
                        return y;
                    }
                }
                return minBuildY;
            }

            private int findHighestSolidFloor(int lx, int startY, int lz) {
                int floorMin = Math.max(minBuildY, startY - 32);
                for (int y = Math.min(startY, maxBuildY); y >= floorMin; y--) {
                    BlockState s = getCenterBlock(lx, y, lz);
                    if (!s.isAir() && !s.is(BlockTags.LEAVES) && s.blocksMotion() && s.getFluidState().isEmpty()) {
                        return y;
                    }
                }
                return minBuildY;
            }

            @Override
            public int getCenterHeight(Heightmap.Types type, int lx, int lz) {
                return tracker.getHeight(type, (lz << 4) | lx);
            }

            @Override
            public BlockState getVirtualNeighborBlock(int wx, int wy, int wz) {
                int sy = terrain.sampleSurfaceY(wx, wz);
                int waterY = terrain.resolveEffectiveWaterTopY(wx, sy, wz);
                if (wy > sy) {
                    return wy <= waterY ? Blocks.WATER.defaultBlockState() : Blocks.AIR.defaultBlockState();
                }
                if (wy == sy) {
                    int topId = terrain.sampleProviderTopBlockId(wx, wz);
                    if (topId > 0) {
                        return palette.toBlockState(topId);
                    }
                    if (waterY > sy) {
                        return Blocks.SAND.defaultBlockState();
                    }
                    int bId = terrain.sampleBiomeId(wx, sy, wz);
                    String bKey = biomeColorMap.getBiomeKey(bId).toLowerCase(Locale.ROOT);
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
                    int subId = terrain.sampleProviderSubBlockId(wx, wz);
                    if (subId > 0) {
                        return palette.toBlockState(subId);
                    }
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
                int waterY = terrain.resolveEffectiveWaterTopY(wx, sy, wz);
                return Math.max(sy, waterY) + 1;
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

        ChunkPos chunkPos = new ChunkPos(cx, cz);
        ProtoChunk fallbackStub = new ProtoChunk(chunkPos, UpgradeData.EMPTY, heightAccessor, biomeRegistry, null) {
            @Override
            public BlockState getBlockState(BlockPos pos) {
                int pcx = pos.getX() >> 4;
                int pcz = pos.getZ() >> 4;
                if (pcx == cx && pcz == cz) {
                    return backend.getCenterBlock(pos.getX() & 15, pos.getY(), pos.getZ() & 15);
                }
                return backend.getVirtualNeighborBlock(pos.getX(), pos.getY(), pos.getZ());
            }

            @Override
            public int getHeight(Heightmap.Types type, int x, int z) {
                return backend.getCenterHeight(type, x & 15, z & 15) - 1;
            }

            @Override
            public Holder<Biome> getNoiseBiome(int qx, int qy, int qz) {
                return backend.getNoiseBiomeQuart(qx, qy, qz);
            }
        };

        fallbackStub.fillBiomesFromNoise(
                (qx, qy, qz, sampler) -> backend.getNoiseBiomeQuart(qx, qy, qz),
                terrain.getClimateSampler()
        );

        this.random = new WorldgenRandom(new XoroshiroRandomSource(0L));
        this.decorationSeed = this.random.setDecorationSeed(seed, chunkPos.getMinBlockX(), chunkPos.getMinBlockZ());
        long obfuscatedSeed = BiomeManager.obfuscateSeed(seed);
        this.genLevel = new RegionWorldGenLevel(
                backend,
                fallbackStub,
                cx,
                cz,
                registries,
                serverLevel,
                overworldDimType,
                obfuscatedSeed,
                this.random,
                seed,
                seaLevel
        );
    }

    public RegionWorldGenLevel getGenLevel() {
        return genLevel;
    }

    public WorldgenRandom getRandom() {
        return random;
    }

    public long getDecorationSeed() {
        return decorationSeed;
    }

    public int[] getCenterSurfaceYs() {
        return centerSurfaceYs;
    }

    public void setColFillFloorY(@Nullable int[] colFillFloorY) {
        this.colFillFloorY = colFillFloorY;
    }
}

