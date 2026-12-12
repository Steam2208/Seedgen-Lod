package dev.seedgenlod.worldgen;

import dev.seedgenlod.worldgen.context.VoxelRegionContext;
import dev.seedgenlod.worldgen.context.ZeroLockPrng;
import dev.seedgenlod.worldgen.structures.ExactSeedStructurePlacer;
import dev.seedgenlod.worldgen.trees.ExactSeedTreePlacer;

import dev.seedgenlod.Config;
import dev.seedgenlod.bake.BakedCacheStorage;
import dev.seedgenlod.bake.BakedTemplate;
import dev.seedgenlod.visual.BiomeColorMap;
import dev.seedgenlod.visual.BlockPalette;
import dev.seedgenlod.bake.NoiseGraphCompiler;
import dev.seedgenlod.compat.streamsreflowing.StreamsReflowingRunner;
import dev.seedgenlod.lod.LodSection;
import dev.seedgenlod.lod.LodWorldPyramid;
import dev.seedgenlod.worldgen.context.RegionWorldGenLevel;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.TerrainAdjustment;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Stage 2 Autonomous Primitive WorldGen Engine:
 * Runs purely on compiled DensitySampler, primitive arrays, BlockPalette IDs, and BakedTemplates
 * with zero Level / BlockPos / BlockState / ProtoChunk allocations and zero cross-chunk locks.
 */
public final class AutonomousWorldGenEngine {
    private static final int SECTION_SY_MIN = -4; // Cover full Overworld depth down to bedrock (-64)

    private final long worldSeed;
    private final BlockPalette palette;
    private final NoiseGraphCompiler.CompiledTerrainEvaluator terrain;
    private final BiomeColorMap biomeColorMap;
    private final VoxelVisualMapper visualMapper;

    @Nullable
    private volatile BakedCacheStorage.BakedWorldData bakedWorldData;

    private final int stoneId;
    private final int deepslateId;
    private final int dirtId;
    private final int grassBlockId;
    private final int sandId;
    private final int sandstoneId;
    private final int gravelId;
    private final int waterId;
    private final int snowLayerId;
    private final int snowBlockId;
    private final int iceId;
    private final int terracottaId;
    private final int redSandId;
    private final int myceliumId;
    private final int podzolId;
    private final int coarseDirtId;
    private final int mudId;
    private final int packedIceId;
    private final int dirtPathId;
    private final int orangeTerracottaId;
    private final int yellowTerracottaId;
    private final int brownTerracottaId;
    private final int redTerracottaId;
    private final int whiteTerracottaId;
    private final int lightGrayTerracottaId;
    private final int cobblestoneId;
    private final int oakPlanksId;
    private final int sprucePlanksId;
    private final int darkOakPlanksId;
    private final int bricksId;
    private final int prismarineId;
    private final int darkPrismarineId;
    private final int shortGrassId;
    private final int fernId;
    private final int dandelionId;
    private final int poppyId;
    private final int mossBlockId;
    private final int dripstoneBlockId;
    private final int sculkId;
    private final int clayId;
    private final int lavaId;
    private final int amethystBlockId;
    private final int oakLogId;
    private final int oakLeavesId;
    private final int birchLogId;
    private final int birchLeavesId;
    private final int spruceLogId;
    private final int spruceLeavesId;
    private final int darkOakLogId;
    private final int darkOakLeavesId;
    private final int jungleLogId;
    private final int jungleLeavesId;
    private final int acaciaLogId;
    private final int acaciaLeavesId;
    private final int cherryLogId;
    private final int cherryLeavesId;
    private final int skyStoneId;

    private final BakedTemplate fallbackOakTemplate;
    private final BakedTemplate fallbackSpruceTemplate;
    @Nullable
    private volatile ExactSeedTreePlacer exactTreePlacer;
    @Nullable
    private volatile ExactSeedStructurePlacer exactStructurePlacer;
    @Nullable
    private volatile StreamsReflowingRunner streamsReflowingRunner;

    public interface VoxelVisualMapper {
        int resolveColor(int paletteId, int biomeId, int wx, int wz);
        long resolveAtlasUv(int paletteId);
        default int resolveSubBox(int paletteId) {
            return 0;
        }
        default boolean needsModelId(int paletteId) {
            return false;
        }
    }

    public record GeneratedSectionData(
            int sy,
            int[] colors,
            long[] uvs,
            @Nullable int[] subBoxes,
            @Nullable int[] blockIds
    ) {
        public GeneratedSectionData(int sy, int[] colors, long[] uvs) {
            this(sy, colors, uvs, null, null);
        }

        public GeneratedSectionData(int sy, int[] colors, long[] uvs, @Nullable int[] subBoxes) {
            this(sy, colors, uvs, subBoxes, null);
        }
    }

    public record GeneratedLodColumn(
            int lodLevel,
            int sx,
            int sz,
            List<GeneratedSectionData> sections,
            Map<Long, List<RegionWorldGenLevel.OverhangBlock>> neighborOverhangs
    ) {
        public GeneratedLodColumn(int lodLevel, int sx, int sz, List<GeneratedSectionData> sections) {
            this(lodLevel, sx, sz, sections, Collections.emptyMap());
        }
    }

    public AutonomousWorldGenEngine(
            long worldSeed,
            BlockPalette palette,
            NoiseGraphCompiler.CompiledTerrainEvaluator terrain,
            BiomeColorMap biomeColorMap,
            @Nullable BakedCacheStorage.BakedWorldData bakedWorldData,
            VoxelVisualMapper visualMapper
    ) {
        this.worldSeed = worldSeed;
        this.palette = palette;
        this.terrain = terrain;
        this.biomeColorMap = biomeColorMap;
        this.bakedWorldData = bakedWorldData;
        this.visualMapper = visualMapper;

        this.stoneId = palette.toInternalId(Blocks.STONE.defaultBlockState());
        this.deepslateId = palette.toInternalId(Blocks.DEEPSLATE.defaultBlockState());
        this.dirtId = palette.toInternalId(Blocks.DIRT.defaultBlockState());
        this.grassBlockId = palette.toInternalId(Blocks.GRASS_BLOCK.defaultBlockState());
        this.sandId = palette.toInternalId(Blocks.SAND.defaultBlockState());
        this.sandstoneId = palette.toInternalId(Blocks.SANDSTONE.defaultBlockState());
        this.gravelId = palette.toInternalId(Blocks.GRAVEL.defaultBlockState());
        this.waterId = palette.toInternalId(Blocks.WATER.defaultBlockState());
        this.snowLayerId = palette.toInternalId(Blocks.SNOW.defaultBlockState());
        this.snowBlockId = palette.toInternalId(Blocks.SNOW_BLOCK.defaultBlockState());
        this.iceId = palette.toInternalId(Blocks.ICE.defaultBlockState());
        this.terracottaId = palette.toInternalId(Blocks.TERRACOTTA.defaultBlockState());
        this.redSandId = palette.toInternalId(Blocks.RED_SAND.defaultBlockState());
        this.myceliumId = palette.toInternalId(Blocks.MYCELIUM.defaultBlockState());
        this.podzolId = palette.toInternalId(Blocks.PODZOL.defaultBlockState());
        this.coarseDirtId = palette.toInternalId(Blocks.COARSE_DIRT.defaultBlockState());
        this.mudId = palette.toInternalId(Blocks.MUD.defaultBlockState());
        this.packedIceId = palette.toInternalId(Blocks.PACKED_ICE.defaultBlockState());
        this.dirtPathId = palette.toInternalId(Blocks.DIRT_PATH.defaultBlockState());
        this.orangeTerracottaId = palette.toInternalId(Blocks.ORANGE_TERRACOTTA.defaultBlockState());
        this.yellowTerracottaId = palette.toInternalId(Blocks.YELLOW_TERRACOTTA.defaultBlockState());
        this.brownTerracottaId = palette.toInternalId(Blocks.BROWN_TERRACOTTA.defaultBlockState());
        this.redTerracottaId = palette.toInternalId(Blocks.RED_TERRACOTTA.defaultBlockState());
        this.whiteTerracottaId = palette.toInternalId(Blocks.WHITE_TERRACOTTA.defaultBlockState());
        this.lightGrayTerracottaId = palette.toInternalId(Blocks.LIGHT_GRAY_TERRACOTTA.defaultBlockState());
        this.cobblestoneId = palette.toInternalId(Blocks.COBBLESTONE.defaultBlockState());
        this.oakPlanksId = palette.toInternalId(Blocks.OAK_PLANKS.defaultBlockState());
        this.sprucePlanksId = palette.toInternalId(Blocks.SPRUCE_PLANKS.defaultBlockState());
        this.darkOakPlanksId = palette.toInternalId(Blocks.DARK_OAK_PLANKS.defaultBlockState());
        this.bricksId = palette.toInternalId(Blocks.BRICKS.defaultBlockState());
        this.prismarineId = palette.toInternalId(Blocks.PRISMARINE.defaultBlockState());
        this.darkPrismarineId = palette.toInternalId(Blocks.DARK_PRISMARINE.defaultBlockState());
        this.shortGrassId = palette.toInternalId(Blocks.SHORT_GRASS.defaultBlockState());
        this.fernId = palette.toInternalId(Blocks.FERN.defaultBlockState());
        this.dandelionId = palette.toInternalId(Blocks.DANDELION.defaultBlockState());
        this.poppyId = palette.toInternalId(Blocks.POPPY.defaultBlockState());
        this.mossBlockId = palette.toInternalId(Blocks.MOSS_BLOCK.defaultBlockState());
        this.dripstoneBlockId = palette.toInternalId(Blocks.DRIPSTONE_BLOCK.defaultBlockState());
        this.sculkId = palette.toInternalId(Blocks.SCULK.defaultBlockState());
        this.clayId = palette.toInternalId(Blocks.CLAY.defaultBlockState());
        this.lavaId = palette.toInternalId(Blocks.LAVA.defaultBlockState());
        this.amethystBlockId = palette.toInternalId(Blocks.AMETHYST_BLOCK.defaultBlockState());
        this.oakLogId = palette.toInternalId(Blocks.OAK_LOG.defaultBlockState());
        this.oakLeavesId = palette.toInternalId(Blocks.OAK_LEAVES.defaultBlockState());
        this.birchLogId = palette.toInternalId(Blocks.BIRCH_LOG.defaultBlockState());
        this.birchLeavesId = palette.toInternalId(Blocks.BIRCH_LEAVES.defaultBlockState());
        this.spruceLogId = palette.toInternalId(Blocks.SPRUCE_LOG.defaultBlockState());
        this.spruceLeavesId = palette.toInternalId(Blocks.SPRUCE_LEAVES.defaultBlockState());
        this.darkOakLogId = palette.toInternalId(Blocks.DARK_OAK_LOG.defaultBlockState());
        this.darkOakLeavesId = palette.toInternalId(Blocks.DARK_OAK_LEAVES.defaultBlockState());
        this.jungleLogId = palette.toInternalId(Blocks.JUNGLE_LOG.defaultBlockState());
        this.jungleLeavesId = palette.toInternalId(Blocks.JUNGLE_LEAVES.defaultBlockState());
        this.acaciaLogId = palette.toInternalId(Blocks.ACACIA_LOG.defaultBlockState());
        this.acaciaLeavesId = palette.toInternalId(Blocks.ACACIA_LEAVES.defaultBlockState());
        this.cherryLogId = palette.toInternalId(Blocks.CHERRY_LOG.defaultBlockState());
        this.cherryLeavesId = palette.toInternalId(Blocks.CHERRY_LEAVES.defaultBlockState());
        var skyStoneOpt = BuiltInRegistries.BLOCK.getOptional(ResourceLocation.fromNamespaceAndPath("ae2", "sky_stone_block"));
        this.skyStoneId = skyStoneOpt.isPresent()
                ? palette.toInternalId(skyStoneOpt.get().defaultBlockState())
                : this.deepslateId;

        this.fallbackOakTemplate = buildFallbackTreeTemplate(oakLogId, oakLeavesId, 5, 2);
        this.fallbackSpruceTemplate = buildFallbackTreeTemplate(spruceLogId, spruceLeavesId, 7, 2);
    }

    private AutonomousWorldGenEngine(
            long worldSeed,
            NoiseGraphCompiler.CompiledTerrainEvaluator terrain,
            BiomeColorMap biomeColorMap,
            VoxelVisualMapper visualMapper
    ) {
        this.worldSeed = worldSeed;
        this.palette = null;
        this.terrain = terrain;
        this.biomeColorMap = biomeColorMap;
        this.bakedWorldData = null;
        this.visualMapper = visualMapper;

        this.stoneId = 1;
        this.deepslateId = 2;
        this.dirtId = 3;
        this.grassBlockId = 4;
        this.sandId = 5;
        this.sandstoneId = 6;
        this.gravelId = 7;
        this.waterId = 8;
        this.snowLayerId = 9;
        this.snowBlockId = 10;
        this.iceId = 11;
        this.terracottaId = 12;
        this.redSandId = 13;
        this.myceliumId = 14;
        this.podzolId = 15;
        this.coarseDirtId = 16;
        this.mudId = 17;
        this.packedIceId = 18;
        this.dirtPathId = 19;
        this.orangeTerracottaId = 20;
        this.yellowTerracottaId = 21;
        this.brownTerracottaId = 22;
        this.redTerracottaId = 23;
        this.whiteTerracottaId = 24;
        this.lightGrayTerracottaId = 25;
        this.cobblestoneId = 26;
        this.oakPlanksId = 27;
        this.sprucePlanksId = 28;
        this.darkOakPlanksId = 29;
        this.bricksId = 30;
        this.prismarineId = 31;
        this.darkPrismarineId = 32;
        this.shortGrassId = 33;
        this.fernId = 34;
        this.dandelionId = 35;
        this.poppyId = 36;
        this.mossBlockId = 37;
        this.dripstoneBlockId = 38;
        this.sculkId = 39;
        this.clayId = 40;
        this.lavaId = 41;
        this.amethystBlockId = 42;
        this.oakLogId = 43;
        this.oakLeavesId = 44;
        this.birchLogId = 45;
        this.birchLeavesId = 46;
        this.spruceLogId = 47;
        this.spruceLeavesId = 48;
        this.darkOakLogId = 49;
        this.darkOakLeavesId = 50;
        this.jungleLogId = 51;
        this.jungleLeavesId = 52;
        this.acaciaLogId = 53;
        this.acaciaLeavesId = 54;
        this.cherryLogId = 55;
        this.cherryLeavesId = 56;
        this.skyStoneId = this.deepslateId;

        this.fallbackOakTemplate = buildFallbackTreeTemplate(oakLogId, oakLeavesId, 5, 2);
        this.fallbackSpruceTemplate = buildFallbackTreeTemplate(spruceLogId, spruceLeavesId, 7, 2);
    }

    public static AutonomousWorldGenEngine createHeadlessForTests(
            long worldSeed,
            NoiseGraphCompiler.CompiledTerrainEvaluator terrain,
            BiomeColorMap biomeColorMap,
            VoxelVisualMapper visualMapper
    ) {
        return new AutonomousWorldGenEngine(worldSeed, terrain, biomeColorMap, visualMapper);
    }

    public void setBakedWorldData(@Nullable BakedCacheStorage.BakedWorldData data) {
        this.bakedWorldData = data;
    }

    public BlockPalette getPalette() {
        return palette;
    }

    public NoiseGraphCompiler.CompiledTerrainEvaluator getTerrain() {
        return terrain;
    }

    public BiomeColorMap getBiomeColorMap() {
        return biomeColorMap;
    }

    public VoxelVisualMapper getVisualMapper() {
        return visualMapper;
    }

    @Nullable
    public ExactSeedTreePlacer getExactTreePlacer() {
        return exactTreePlacer;
    }

    @Nullable
    public ExactSeedStructurePlacer getExactStructurePlacer() {
        return exactStructurePlacer;
    }

    @Nullable
    public StreamsReflowingRunner getStreamsReflowingRunner() {
        return streamsReflowingRunner;
    }

    public void setExactTreePlacer(@Nullable ExactSeedTreePlacer exactTreePlacer) {
        this.exactTreePlacer = exactTreePlacer;
    }

    public void setExactStructurePlacer(@Nullable ExactSeedStructurePlacer exactStructurePlacer) {
        this.exactStructurePlacer = exactStructurePlacer;
    }

    public void setStreamsReflowingRunner(@Nullable StreamsReflowingRunner streamsReflowingRunner) {
        this.streamsReflowingRunner = streamsReflowingRunner;
    }

    public String diagnoseSample(int wx, int wz) {
        int sy = terrain.sampleSurfaceY(wx, wz);
        int bId = terrain.sampleBiomeId(wx, sy, wz);
        String bKey = biomeColorMap.getBiomeKey(bId);
        int cStone = visualMapper.resolveColor(stoneId, bId, wx, wz);
        int cGrass = visualMapper.resolveColor(grassBlockId, bId, wx, wz);
        int cWater = visualMapper.resolveColor(waterId, bId, wx, wz);
        return String.format(
                "sample(%d,%d): surfY=%d, sea=%d, biome=%s(%d), ids[stone=%d,grass=%d,water=%d], colors[0x%08X,0x%08X,0x%08X]",
                wx, wz, sy, terrain.getSeaLevel(), bKey, bId, stoneId, grassBlockId, waterId, cStone, cGrass, cWater
        );
    }

    /** Quantizes column surface height to voxel Y while keeping underwater seabeds below the sea voxel. */
    private static int quantizeSurfaceVoxelY(int syBlock, int scaleY, int seaLevel, int seaVoxelY, boolean isRiverCell) {
        int topVY = (scaleY == 1) ? syBlock : Math.floorDiv(syBlock, scaleY);
        if (scaleY > 1 && syBlock < seaLevel && !isRiverCell) {
            return Math.min(topVY, seaVoxelY - 1);
        }
        return topVY;
    }

    /**
     * Generates a coarse LOD column (N = 2..128) directly using compiled heightmap + biome sampling.
     * Evaluates chunk-accurate SurfaceRules on LOD1..LOD2 without 16x16 chunk-wrap aliasing.
     */
    public GeneratedLodColumn generateCoarseColumn(int lodLevel, int sx, int sz) {
        int scaleXZ = LodWorldPyramid.scaleXZ(lodLevel);
        int scaleY = LodWorldPyramid.scaleY(lodLevel);
        int seaLevel = terrain.getSeaLevel();
        int waterTopBlockY = seaLevel - 1;
        int seaVoxelY = scaleY == 1 ? waterTopBlockY : Math.floorDiv(waterTopBlockY, scaleY);
        int minFloorVY = Math.floorDiv(-48, scaleY);

        int[] surfaceYs = new int[256];
        int[] biomeIds = new int[256];
        int[] topBlockIds = new int[256];
        int[] subBlockIds = new int[256];
        int[] cliffBlockIds = new int[256];
        int[] colBottomVY = new int[256];
        int[] colWaterTopBlockY = new int[256];
        int[] colWaterTopVY = new int[256];
        boolean[] uplandRiver = new boolean[256];
        Arrays.fill(colWaterTopBlockY, waterTopBlockY);
        Arrays.fill(colWaterTopVY, seaVoxelY);

        int minVoxelY = Integer.MAX_VALUE;
        int maxVoxelY = Integer.MIN_VALUE;
        int maxWaterVY = seaVoxelY;

        int originWx = sx * 16 * scaleXZ;
        int originWz = sz * 16 * scaleXZ;
        int sampleOffset = scaleXZ >> 1;

        boolean useExactChunkCache = (lodLevel <= 2);
        boolean[] snowColumn = new boolean[256];

        for (int lz = 0; lz < 16; lz++) {
            int wz = originWz + lz * scaleXZ + sampleOffset;
            for (int lx = 0; lx < 16; lx++) {
                int wx = originWx + lx * scaleXZ + sampleOffset;
                int idx = (lz << 4) | lx;
                int sy = useExactChunkCache
                        ? terrain.sampleSurfaceY(wx, wz)
                        : terrain.sampleFastCoarseSurfaceY(wx, wz);
                int bId = terrain.sampleBiomeId(wx, sy, wz);
                surfaceYs[idx] = sy;
                biomeIds[idx] = bId;

                int topY = quantizeSurfaceVoxelY(sy, scaleY, seaLevel, seaVoxelY, false);
                if (topY < minVoxelY) minVoxelY = topY;
                if (topY > maxVoxelY) maxVoxelY = topY;
            }
        }

        boolean evalSurfaceRules = (lodLevel <= 2 && terrain.hasSurfaceRules());
        Long2ObjectOpenHashMap<NoiseGraphCompiler.SurfaceRuleSession> chunkSurfaceSessions =
                evalSurfaceRules ? new Long2ObjectOpenHashMap<>(16) : null;

        // Sample 1-cell border outside this section so cliff walls connect seamlessly with neighboring coarse sections
        int minColBottomVY = Integer.MAX_VALUE;
        for (int lz = 0; lz < 16; lz++) {
            int wz = originWz + lz * scaleXZ + sampleOffset;
            for (int lx = 0; lx < 16; lx++) {
                int wx = originWx + lx * scaleXZ + sampleOffset;
                int idx = (lz << 4) | lx;
                int h = surfaceYs[idx];
                int hL = lx > 0 ? surfaceYs[idx - 1]
                        : (useExactChunkCache ? terrain.sampleSurfaceY(wx - scaleXZ, wz) : terrain.sampleFastCoarseSurfaceY(wx - scaleXZ, wz));
                int hR = lx < 15 ? surfaceYs[idx + 1]
                        : (useExactChunkCache ? terrain.sampleSurfaceY(wx + scaleXZ, wz) : terrain.sampleFastCoarseSurfaceY(wx + scaleXZ, wz));
                int hU = lz > 0 ? surfaceYs[idx - 16]
                        : (useExactChunkCache ? terrain.sampleSurfaceY(wx, wz - scaleXZ) : terrain.sampleFastCoarseSurfaceY(wx, wz - scaleXZ));
                int hD = lz < 15 ? surfaceYs[idx + 16]
                        : (useExactChunkCache ? terrain.sampleSurfaceY(wx, wz + scaleXZ) : terrain.sampleFastCoarseSurfaceY(wx, wz + scaleXZ));
                int hLU = (lx > 0 && lz > 0) ? surfaceYs[idx - 17]
                        : (useExactChunkCache ? terrain.sampleSurfaceY(wx - scaleXZ, wz - scaleXZ) : terrain.sampleFastCoarseSurfaceY(wx - scaleXZ, wz - scaleXZ));
                int hRU = (lx < 15 && lz > 0) ? surfaceYs[idx - 15]
                        : (useExactChunkCache ? terrain.sampleSurfaceY(wx + scaleXZ, wz - scaleXZ) : terrain.sampleFastCoarseSurfaceY(wx + scaleXZ, wz - scaleXZ));
                int hLD = (lx > 0 && lz < 15) ? surfaceYs[idx + 15]
                        : (useExactChunkCache ? terrain.sampleSurfaceY(wx - scaleXZ, wz + scaleXZ) : terrain.sampleFastCoarseSurfaceY(wx - scaleXZ, wz + scaleXZ));
                int hRD = (lx < 15 && lz < 15) ? surfaceYs[idx + 17]
                        : (useExactChunkCache ? terrain.sampleSurfaceY(wx + scaleXZ, wz + scaleXZ) : terrain.sampleFastCoarseSurfaceY(wx + scaleXZ, wz + scaleXZ));
                int rawSlope = Math.max(Math.max(Math.abs(h - hL), Math.abs(h - hR)),
                        Math.max(Math.abs(h - hU), Math.abs(h - hD)));
                float slopePerBlock = rawSlope / (float) scaleXZ;
                int bId = biomeIds[idx];
                int fallbackTop = (lodLevel >= 2)
                        ? chooseMacroSurfaceBlockId(bId, wx, h, wz, seaLevel, slopePerBlock)
                        : chooseTopBlockId(bId, h, seaLevel, slopePerBlock);
                int fallbackSub = chooseSubsurfaceBlockId(bId, h, seaLevel, slopePerBlock);
                int coarseCliff = chooseMacroCliffBlockId(bId, wx, h, wz);
                int minNeighborH = Math.min(h, Math.min(
                        Math.min(Math.min(hL, hR), Math.min(hU, hD)),
                        Math.min(Math.min(hLU, hRU), Math.min(hLD, hRD))
                ));
                int maxNeighborH = Math.max(h, Math.max(Math.max(hL, hR), Math.max(hU, hD)));
                String lowerBiomeKey = biomeColorMap.getBiomeKey(bId).toLowerCase();

                if (lodLevel >= 2 && lodLevel <= 5) {
                    StreamsReflowingRunner streams = this.streamsReflowingRunner;
                    int riverTopY = (streams != null)
                            ? streams.sampleMacroRiverWaterTopY(h, lowerBiomeKey, seaLevel, minNeighborH, maxNeighborH)
                            : StreamsReflowingRunner.estimateMacroRiverWaterTopY(false, h, lowerBiomeKey, seaLevel, minNeighborH, maxNeighborH);
                    if (riverTopY != Integer.MIN_VALUE && riverTopY >= h) {
                        int effWaterBlockY = Math.max(waterTopBlockY, riverTopY);
                        int effWaterVY = (scaleY == 1) ? effWaterBlockY : Math.floorDiv(effWaterBlockY, scaleY);
                        colWaterTopBlockY[idx] = effWaterBlockY;
                        colWaterTopVY[idx] = effWaterVY;
                        uplandRiver[idx] = true;
                        if (effWaterVY > maxWaterVY) {
                            maxWaterVY = effWaterVY;
                        }
                    }
                }

                if (chunkSurfaceSessions != null) {
                    int cx = wx >> 4;
                    int cz = wz >> 4;
                    long ck = ChunkPos.asLong(cx, cz);
                    NoiseGraphCompiler.SurfaceRuleSession session = chunkSurfaceSessions.get(ck);
                    if (session == null) {
                        session = terrain.createSurfaceRuleSession(cx, cz, terrain.getOrComputeChunkHeights(cx, cz));
                        chunkSurfaceSessions.put(ck, session);
                    }
                    if (session != null) {
                        session.beginColumn(wx, wz);
                        int waterH = h < seaLevel ? seaLevel : Integer.MIN_VALUE;
                        int ruleTop = session.sampleBlockId(wx, h, wz, 1, 64, waterH);
                        int ruleSub = session.sampleBlockId(wx, h - 1, wz, 2, 64, waterH);
                        int cliffY = Math.max(SECTION_SY_MIN * 16, Math.min(h - 4, (h + minNeighborH) >> 1));
                        int cliffDepthAbove = Math.max(5, h - cliffY + 1);
                        int ruleCliff = session.sampleBlockId(wx, cliffY, wz, cliffDepthAbove, 64, waterH);
                        int chosenCliff = ruleCliff >= 0 ? ruleCliff : (cliffY < 0 ? deepslateId : coarseCliff);
                        if (slopePerBlock >= 1.25f && h >= seaLevel && !terrain.shouldSnowAt(wx, h + 1, wz)) {
                            topBlockIds[idx] = chosenCliff;
                            subBlockIds[idx] = chosenCliff;
                        } else {
                            topBlockIds[idx] = ruleTop >= 0 ? ruleTop : fallbackTop;
                            subBlockIds[idx] = ruleSub >= 0 ? ruleSub : fallbackSub;
                        }
                        cliffBlockIds[idx] = chosenCliff;
                    } else {
                        topBlockIds[idx] = fallbackTop;
                        subBlockIds[idx] = fallbackSub;
                        cliffBlockIds[idx] = coarseCliff;
                    }
                } else {
                    topBlockIds[idx] = fallbackTop;
                    subBlockIds[idx] = fallbackSub;
                    cliffBlockIds[idx] = coarseCliff;
                }

                if (h >= seaLevel && terrain.shouldSnowAt(wx, h + 1, wz)) {
                    if (scaleY == 1) {
                        int tid = topBlockIds[idx];
                        if (tid != waterId && tid != iceId && tid != snowLayerId && tid != snowBlockId) {
                            snowColumn[idx] = true;
                        }
                    } else if (slopePerBlock < 2.2f) {
                        topBlockIds[idx] = snowBlockId;
                    }
                }

                int topVY = quantizeSurfaceVoxelY(h, scaleY, seaLevel, seaVoxelY, uplandRiver[idx]);
                int neighborVY = scaleY == 1 ? minNeighborH : Math.floorDiv(minNeighborH, scaleY);
                int bottomVY = Math.max(minFloorVY, Math.min(topVY - Math.max(1, 4 / scaleY), neighborVY - 1));
                colBottomVY[idx] = bottomVY;
                if (bottomVY < minColBottomVY) {
                    minColBottomVY = bottomVY;
                }
            }
        }

        boolean[] structureOccupied = null;
        int[] structBaseVY = null;
        int[] structWallTopVY = null;
        int[] structRoofTopVY = null;
        int[] structWallBlock = null;
        int[] structRoofBlock = null;
        int maxStructureVY = Integer.MIN_VALUE;

        ExactSeedStructurePlacer structurePlacer = this.exactStructurePlacer;
        if (lodLevel >= 2 && lodLevel <= 3 && structurePlacer != null) {
            int maxWx = originWx + 16 * scaleXZ - 1;
            int maxWz = originWz + 16 * scaleXZ - 1;
            List<ExactSeedStructurePlacer.MacroStructureBox> macroBoxes =
                    structurePlacer.collectMacroFootprints(originWx, originWz, maxWx, maxWz);
            if (!macroBoxes.isEmpty()) {
                structureOccupied = new boolean[256];
                structBaseVY = new int[256];
                structWallTopVY = new int[256];
                structRoofTopVY = new int[256];
                structWallBlock = new int[256];
                structRoofBlock = new int[256];
                Arrays.fill(structRoofTopVY, Integer.MIN_VALUE);

                for (int lz = 0; lz < 16; lz++) {
                    int cellZ0 = originWz + lz * scaleXZ;
                    int cellZ1 = cellZ0 + scaleXZ - 1;
                    for (int lx = 0; lx < 16; lx++) {
                        int cellX0 = originWx + lx * scaleXZ;
                        int cellX1 = cellX0 + scaleXZ - 1;
                        int idx = (lz << 4) | lx;
                        String bKey = biomeColorMap.getBiomeKey(biomeIds[idx]).toLowerCase();
                        int surfY = surfaceYs[idx];
                        int topVY = quantizeSurfaceVoxelY(surfY, scaleY, seaLevel, seaVoxelY, uplandRiver[idx]);

                        for (int bIdx = 0; bIdx < macroBoxes.size(); bIdx++) {
                            ExactSeedStructurePlacer.MacroStructureBox box = macroBoxes.get(bIdx);
                            if (!box.intersectsXZ(cellX0, cellZ0, cellX1, cellZ1)) {
                                continue;
                            }
                            structureOccupied[idx] = true;
                            if (box.kind() == ExactSeedStructurePlacer.MacroKind.ROAD_OR_PLATFORM) {
                                if (!uplandRiver[idx] && surfY >= seaLevel - 1) {
                                    topBlockIds[idx] = (bKey.contains("desert") || bKey.contains("badlands"))
                                            ? sandstoneId
                                            : dirtPathId;
                                    snowColumn[idx] = false;
                                }
                                continue;
                            }

                            long packedPalette = pickMacroStructureBlocks(box.kind(), bKey);
                            int wallBlock = (int) (packedPalette >>> 32);
                            int roofBlock = (int) packedPalette;
                            int maxKindHeight = (box.kind() == ExactSeedStructurePlacer.MacroKind.BUILDING) ? 8 : 16;
                            int boxHeight = Math.max(4, Math.min(maxKindHeight, box.maxY() - box.minY() + 1));

                            int baseBlockY;
                            int roofBlockY;
                            if (box.kind() == ExactSeedStructurePlacer.MacroKind.METEORITE) {
                                baseBlockY = surfY;
                                roofBlockY = surfY + Math.max(2, scaleY);
                            } else if (box.kind() == ExactSeedStructurePlacer.MacroKind.MONUMENT) {
                                baseBlockY = Math.min(surfY, box.minY());
                                roofBlockY = Math.min(seaLevel - 2, surfY + boxHeight);
                            } else if (box.kind() == ExactSeedStructurePlacer.MacroKind.BRIDGE) {
                                baseBlockY = Math.min(surfY, Math.max(seaLevel - 1, box.minY()));
                                roofBlockY = Math.max(seaLevel + 2, Math.max(surfY + 2, box.maxY()));
                            } else {
                                // Snap surface buildings cleanly onto LOD terrain so slopes never float or bury roofs
                                baseBlockY = Math.min(surfY, Math.max(surfY - 2, box.minY()));
                                roofBlockY = surfY + boxHeight;
                            }

                            int bVY = (scaleY == 1) ? baseBlockY : Math.floorDiv(baseBlockY, scaleY);
                            int rVY = (box.kind() == ExactSeedStructurePlacer.MacroKind.METEORITE)
                                    ? (topVY + 1)
                                    : Math.max(scaleY == 1 ? roofBlockY : Math.floorDiv(roofBlockY, scaleY), topVY + (scaleY == 1 ? 3 : 1));
                            int wVY = Math.max(bVY, rVY - 1);
                            if (rVY > structRoofTopVY[idx]) {
                                structBaseVY[idx] = bVY;
                                structWallTopVY[idx] = wVY;
                                structRoofTopVY[idx] = rVY;
                                structWallBlock[idx] = wallBlock;
                                structRoofBlock[idx] = roofBlock;
                                if (rVY > maxStructureVY) {
                                    maxStructureVY = rVY;
                                }
                            }
                        }
                    }
                }
            }
        }

        boolean includeCoarseCaves = lodLevel >= 1 && lodLevel <= 3
                && terrain.supportsCoarseCaves()
                && (!Config.SPEC.isLoaded() || Config.ENABLE_LOD_CAVES.get());
        CoarseCaveGrid caveGrid = includeCoarseCaves
                ? buildCoarseCaveGrid(originWx, originWz, scaleXZ, scaleY, sampleOffset, useExactChunkCache, surfaceYs)
                : null;

        int maxCanopyReach = (lodLevel >= 1 && lodLevel <= 4) ? Math.max(2, 8 / scaleY) : 2;
        int topReachY = Math.max(maxVoxelY + maxCanopyReach, Math.max(maxWaterVY, maxStructureVY));
        int bottomReachY = Math.max(minFloorVY, Math.min(minVoxelY - 3, minColBottomVY));
        if (caveGrid != null) {
            bottomReachY = Math.min(bottomReachY, caveGrid.floorVY);
        }
        int minSecY = Math.floorDiv(bottomReachY, 16);
        int maxSecY = Math.floorDiv(topReachY, 16);

        List<GeneratedSectionData> sections = new ArrayList<>();
        for (int secY = minSecY; secY <= maxSecY; secY++) {
            int[] colors = new int[LodSection.VOLUME];
            long[] uvs = new long[LodSection.VOLUME];
            boolean any = false;
            int secBaseVY = secY * 16;

            for (int lz = 0; lz < 16; lz++) {
                int wz = originWz + lz * scaleXZ + sampleOffset;
                for (int lx = 0; lx < 16; lx++) {
                    int wx = originWx + lx * scaleXZ + sampleOffset;
                    int colIdx = (lz << 4) | lx;
                    int syBlock = surfaceYs[colIdx];
                    boolean isRiverCell = uplandRiver[colIdx];
                    int topVY = quantizeSurfaceVoxelY(syBlock, scaleY, seaLevel, seaVoxelY, isRiverCell);
                    int bId = biomeIds[colIdx];
                    int topId = topBlockIds[colIdx];
                    int subId = subBlockIds[colIdx];
                    int cliffId = cliffBlockIds[colIdx];

                    int effWaterVY = colWaterTopVY[colIdx];
                    int effWaterBlockY = colWaterTopBlockY[colIdx];
                    int localMin = Math.max(secBaseVY, colBottomVY[colIdx]);
                    int localMax = Math.min(secBaseVY + 15, Math.max(topVY, effWaterVY));
                    boolean freezeWater = ((effWaterVY >= localMin && effWaterVY <= localMax && effWaterVY > topVY)
                            || (isRiverCell && effWaterVY == topVY))
                            && terrain.shouldSnowAt(wx, effWaterBlockY, wz);
                    for (int vy = localMin; vy <= localMax; vy++) {
                        int ly = vy - secBaseVY;
                        int vIdx = LodSection.index(lx, ly, lz);
                        if (caveGrid != null && vy <= topVY - 2 && vy >= caveGrid.floorVY && vy <= caveGrid.maxCaveVY) {
                            byte cell = caveGrid.cellAt(lx, vy, lz);
                            if (cell != 0) {
                                byte fPart = caveGrid.formationPartAt(lx, vy, lz);
                                if (fPart != 0) {
                                    emitCoarseFormationVoxel(fPart, bId, wx, wz, vIdx, colors, uvs);
                                    any = true;
                                } else if (emitCoarseCaveFluidVoxel(cell, bId, wx, wz, vIdx, colors, uvs)) {
                                    any = true;
                                }
                                continue;
                            }
                            int exposedTheme = caveGrid.adjacentNonSolidTheme(lx, vy, lz);
                            if (exposedTheme != 0) {
                                emitCoarseCaveWallVoxel(exposedTheme, bId, lx, vy * scaleY, lz, wx, wz, vIdx, colors, uvs);
                                any = true;
                                continue;
                            }
                        }
                        int blockId;
                        int subDepth = Math.max(1, 2 / scaleY);
                        if (vy > topVY || (isRiverCell && vy == topVY && effWaterVY >= topVY)) {
                            blockId = (vy == effWaterVY && freezeWater) ? iceId : waterId;
                        } else {
                            blockId = (vy == topVY ? topId : (vy >= topVY - subDepth ? subId : cliffId));
                        }
                        int color = visualMapper.resolveColor(blockId, bId, wx, wz);
                        if (color != 0) {
                            if (caveGrid != null
                                    && vy <= topVY - 3
                                    && vy <= topVY - subDepth - 1
                                    && ((color >>> 24) & 0xFF) == LodSection.TAG_OPAQUE
                                    && caveGrid.hasCaveBelowWithin(lx, vy, lz, Math.max(4, 16 / scaleY))) {
                                color = (LodSection.TAG_CAVE_OPAQUE << 24) | (color & 0x00FFFFFF);
                            }
                            colors[vIdx] = color;
                            uvs[vIdx] = visualMapper.resolveAtlasUv(blockId);
                            any = true;
                        }
                    }

                    if (caveGrid != null) {
                        int caveStartVY = Math.max(secBaseVY, caveGrid.floorVY);
                        int caveEndVY = Math.min(secBaseVY + 15, Math.min(caveGrid.maxCaveVY, colBottomVY[colIdx] - 1));
                        if (caveStartVY <= caveEndVY && emitCoarseCaveColumnVoxels(
                                caveGrid, lx, lz, wx, wz, scaleY, secBaseVY, caveStartVY, caveEndVY, bId, colors, uvs)) {
                            any = true;
                        }
                    }

                    boolean cellHasStruct = (structureOccupied != null && structureOccupied[colIdx]);
                    if (cellHasStruct && structRoofTopVY[colIdx] != Integer.MIN_VALUE) {
                        int sMin = Math.max(secBaseVY, structBaseVY[colIdx]);
                        int sMax = Math.min(secBaseVY + 15, structRoofTopVY[colIdx]);
                        int wTop = structWallTopVY[colIdx];
                        int wallColor = visualMapper.resolveColor(structWallBlock[colIdx], bId, wx, wz);
                        long wallUv = visualMapper.resolveAtlasUv(structWallBlock[colIdx]);
                        int roofColor = visualMapper.resolveColor(structRoofBlock[colIdx], bId, wx, wz);
                        long roofUv = visualMapper.resolveAtlasUv(structRoofBlock[colIdx]);
                        for (int vy = sMin; vy <= sMax; vy++) {
                            boolean isRoof = vy > wTop;
                            int c = isRoof ? roofColor : wallColor;
                            if (c != 0) {
                                int vIdx = LodSection.index(lx, vy - secBaseVY, lz);
                                colors[vIdx] = c;
                                uvs[vIdx] = isRoof ? roofUv : wallUv;
                                any = true;
                            }
                        }
                    }

                    // Thin snow layer on cold LOD1/LOD2 mountains & cliffs
                    if (snowColumn[colIdx] && !cellHasStruct && !isRiverCell) {
                        int snowVY = topVY + 1;
                        if (snowVY >= secBaseVY && snowVY <= secBaseVY + 15) {
                            int snowColor = visualMapper.resolveColor(snowLayerId, bId, wx, wz);
                            if (snowColor != 0) {
                                int vIdx = LodSection.index(lx, snowVY - secBaseVY, lz);
                                colors[vIdx] = snowColor;
                                uvs[vIdx] = visualMapper.resolveAtlasUv(snowLayerId);
                                any = true;
                            }
                        }
                    }

                    // Smooth, clustered multi-ring forest transition across LOD1..LOD7:
                    // LOD1: 4..7m trees, LOD2: 2..6m, LOD3: 2..6m stepped dome + trunk,
                    // LOD4: 2..4m tapered crown, LOD5..7: physical linear ground/canopy carpet blend (+1 peak relief on LOD5).
                    if (lodLevel >= 1 && !cellHasStruct && !isRiverCell
                            && syBlock >= seaLevel && syBlock >= effWaterBlockY
                            && canSupportCoarseTrees(bId, topId)) {
                        float excess = sampleCoarseTreeExcess(bId, wx, syBlock, wz, scaleXZ, lodLevel);
                        if (excess > 0.0f) {
                            long speciesPacked = pickCoarseTreeBlocks(bId, wx, wz);
                            int logBlock = (int) (speciesPacked >>> 32);
                            int canopyBlock = (int) speciesPacked;
                            int leafColor = visualMapper.resolveColor(canopyBlock, bId, wx, wz);
                            long leafUv = visualMapper.resolveAtlasUv(canopyBlock);
                            if (leafColor != 0) {
                                if (lodLevel <= 2) {
                                    int trunkH;
                                    int crownH;
                                    if (scaleY == 1) {
                                        trunkH = (lodLevel == 1)
                                                ? (excess > 0.62f ? 3 : (excess > 0.28f ? 2 : 1))
                                                : (excess > 0.58f ? 2 : (excess > 0.18f ? 1 : 0));
                                        crownH = (lodLevel == 1)
                                                ? (excess > 0.45f ? 4 : 3)
                                                : (excess > 0.58f ? 4 : (excess > 0.18f ? 3 : 2));
                                    } else if (scaleY == 2) {
                                        // Cubic LOD1 (2x2x2m): 2..4m trunk + 2..4m crown = exact 4..8m tree height
                                        trunkH = (excess > 0.55f ? 2 : 1);
                                        crownH = (excess > 0.42f ? 2 : 1);
                                    } else {
                                        // Cubic LOD2 (4x4x4m): 1..2 voxels = 4..8m tree canopy
                                        trunkH = (excess > 0.62f ? 1 : 0);
                                        crownH = (trunkH == 0 && excess > 0.68f) ? 2 : 1;
                                    }
                                    int totalH = trunkH + crownH;
                                    int logColor = trunkH > 0 ? visualMapper.resolveColor(logBlock, bId, wx, wz) : 0;
                                    long logUv = trunkH > 0 ? visualMapper.resolveAtlasUv(logBlock) : 0L;
                                    for (int dy = 1; dy <= totalH; dy++) {
                                        int vy = topVY + dy;
                                        if (vy < secBaseVY || vy > secBaseVY + 15) {
                                            continue;
                                        }
                                        int vIdx = LodSection.index(lx, vy - secBaseVY, lz);
                                        if (dy <= trunkH && logColor != 0) {
                                            colors[vIdx] = logColor;
                                            uvs[vIdx] = logUv;
                                        } else {
                                            colors[vIdx] = leafColor;
                                            uvs[vIdx] = leafUv;
                                        }
                                        any = true;
                                    }
                                    int canopyTop = topVY + totalH;
                                    if (snowColumn[colIdx] && canopyTop + 1 >= secBaseVY && canopyTop + 1 <= secBaseVY + 15) {
                                        int snowColor = visualMapper.resolveColor(snowLayerId, bId, wx, wz);
                                        if (snowColor != 0) {
                                            int sIdx = LodSection.index(lx, canopyTop + 1 - secBaseVY, lz);
                                            colors[sIdx] = snowColor;
                                            uvs[sIdx] = visualMapper.resolveAtlasUv(snowLayerId);
                                        }
                                    }
                                } else if (lodLevel == 3) {
                                    // LOD3 (scaleXZ=8, scaleY=2): 3D domed crowns (2..6m) with shaded trunk base
                                    float crownHash = ZeroLockPrng.nextFloat(ZeroLockPrng.hashCoords(
                                            worldSeed, Math.floorDiv(wx, 8), Math.floorDiv(wz, 8),
                                            ZeroLockPrng.TREE_SALT ^ 0xD6E8FEB86659FD93L));
                                    int rawLayers = computeLod3CanopyVoxelHeight(excess, crownHash);
                                    int layers = (scaleY <= 2) ? rawLayers : ((scaleY == 4) ? Math.max(1, (rawLayers + 1) >> 1) : 1);
                                    boolean hasTrunkBase = (scaleY <= 4 && layers >= 2 && (excess > 0.45f || crownHash > 0.72f));
                                    int trunkBaseBlock = (logBlock == birchLogId) ? oakLogId : logBlock;
                                    int logColor = hasTrunkBase ? visualMapper.resolveColor(trunkBaseBlock, bId, wx, wz) : 0;
                                    long logUv = hasTrunkBase ? visualMapper.resolveAtlasUv(trunkBaseBlock) : 0L;
                                    int canopyTop = topVY + layers;
                                    for (int vy = Math.max(secBaseVY, topVY + 1); vy <= Math.min(secBaseVY + 15, canopyTop); vy++) {
                                        int vIdx = LodSection.index(lx, vy - secBaseVY, lz);
                                        if (vy == topVY + 1 && logColor != 0) {
                                            colors[vIdx] = logColor;
                                            uvs[vIdx] = logUv;
                                        } else {
                                            colors[vIdx] = leafColor;
                                            uvs[vIdx] = leafUv;
                                        }
                                        any = true;
                                    }
                                    if (snowColumn[colIdx] && canopyTop + 1 >= secBaseVY && canopyTop + 1 <= secBaseVY + 15) {
                                        int snowColor = visualMapper.resolveColor(snowLayerId, bId, wx, wz);
                                        if (snowColor != 0) {
                                            int sIdx = LodSection.index(lx, canopyTop + 1 - secBaseVY, lz);
                                            colors[sIdx] = snowColor;
                                            uvs[sIdx] = visualMapper.resolveAtlasUv(snowLayerId);
                                        }
                                    }
                                } else if (lodLevel == 4) {
                                    // LOD4 (scaleXZ=16, scaleY=2): 2..4m tapered crown dome
                                    float crownHash = ZeroLockPrng.nextFloat(ZeroLockPrng.hashCoords(
                                            worldSeed, Math.floorDiv(wx, 16), Math.floorDiv(wz, 16),
                                            ZeroLockPrng.TREE_SALT ^ 0xD6E8FEB86659FD93L));
                                    int rawLayers = computeLod4CanopyVoxelHeight(excess, crownHash);
                                    int layers = (scaleY <= 2) ? rawLayers : ((scaleY == 4) ? Math.max(1, (rawLayers + 1) >> 1) : 1);
                                    int canopyTop = topVY + layers;
                                    for (int vy = Math.max(secBaseVY, topVY + 1); vy <= Math.min(secBaseVY + 15, canopyTop); vy++) {
                                        int vIdx = LodSection.index(lx, vy - secBaseVY, lz);
                                        colors[vIdx] = leafColor;
                                        uvs[vIdx] = leafUv;
                                        any = true;
                                    }
                                    if (snowColumn[colIdx] && canopyTop + 1 >= secBaseVY && canopyTop + 1 <= secBaseVY + 15) {
                                        int snowColor = visualMapper.resolveColor(snowLayerId, bId, wx, wz);
                                        if (snowColor != 0) {
                                            int sIdx = LodSection.index(lx, canopyTop + 1 - secBaseVY, lz);
                                            colors[sIdx] = snowColor;
                                            uvs[sIdx] = visualMapper.resolveAtlasUv(snowLayerId);
                                        }
                                    }
                                } else {
                                    // LOD5..LOD7: physical linear blend between ground and leaf canopy + optional +1 peak relief on LOD5
                                    int groundColor = visualMapper.resolveColor(topId, bId, wx, wz);
                                    int blendedColor = (groundColor != 0)
                                            ? blendForestCarpetSrgb(groundColor, leafColor, excess)
                                            : leafColor;
                                    if (topVY >= secBaseVY && topVY <= secBaseVY + 15) {
                                        int vIdx = LodSection.index(lx, topVY - secBaseVY, lz);
                                        colors[vIdx] = blendedColor;
                                        uvs[vIdx] = leafUv;
                                        any = true;
                                    }
                                    if (lodLevel == 5 && scaleY <= 16 && excess > 0.60f) {
                                        float peakHash = ZeroLockPrng.nextFloat(ZeroLockPrng.hashCoords(
                                                worldSeed, Math.floorDiv(wx, 32), Math.floorDiv(wz, 32),
                                                ZeroLockPrng.TREE_SALT ^ 0x94D049BB133111EBL));
                                        int canopyTop = topVY + 1;
                                        if (peakHash > 0.44f && canopyTop >= secBaseVY && canopyTop <= secBaseVY + 15) {
                                            int pIdx = LodSection.index(lx, canopyTop - secBaseVY, lz);
                                            colors[pIdx] = blendedColor;
                                            uvs[pIdx] = leafUv;
                                            any = true;
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (any) {
                sections.add(new GeneratedSectionData(secY, colors, uvs));
            }
        }
        return new GeneratedLodColumn(lodLevel, sx, sz, sections);
    }

    private static final class CoarseCaveGrid {
        final int floorVY;
        final int maxCaveVY;
        final int heightVY;
        final byte[] cells;
        @Nullable
        final byte[] formationParts;

        CoarseCaveGrid(int floorVY, int maxCaveVY, int heightVY, byte[] cells, @Nullable byte[] formationParts) {
            this.floorVY = floorVY;
            this.maxCaveVY = maxCaveVY;
            this.heightVY = heightVY;
            this.cells = cells;
            this.formationParts = formationParts;
        }

        byte cellAt(int lx, int vy, int lz) {
            int gx = lx + 1;
            int gz = lz + 1;
            int gridIdx = gz * 18 + gx;
            return cells[gridIdx * heightVY + (vy - floorVY)];
        }

        byte formationPartAt(int lx, int vy, int lz) {
            if (formationParts == null) {
                return 0;
            }
            int gx = lx + 1;
            int gz = lz + 1;
            int gridIdx = gz * 18 + gx;
            return formationParts[gridIdx * heightVY + (vy - floorVY)];
        }

        int adjacentNonSolidTheme(int lx, int vy, int lz) {
            int gx = lx + 1;
            int gz = lz + 1;
            int yIdx = vy - floorVY;
            int base = (gz * 18 + gx) * heightVY + yIdx;
            int strideZ = 18 * heightVY;

            int theme = 0;
            theme = pickExposedTheme(theme, cells[base - heightVY]);
            theme = pickExposedTheme(theme, cells[base + heightVY]);
            theme = pickExposedTheme(theme, cells[base - strideZ]);
            theme = pickExposedTheme(theme, cells[base + strideZ]);
            if (yIdx > 0) {
                theme = pickExposedTheme(theme, cells[base - 1]);
            }
            if (yIdx + 1 < heightVY) {
                theme = pickExposedTheme(theme, cells[base + 1]);
            }
            return theme;
        }

        private static int pickExposedTheme(int current, byte neighborCell) {
            if (neighborCell == 0) {
                return current;
            }
            if (neighborCell == 2 || neighborCell == 3) {
                return neighborCell;
            }
            if (neighborCell == 1) {
                return (current == 2 || current == 3) ? current : 1;
            }
            return current != 0 ? current : 4;
        }

        boolean hasCaveBelowWithin(int lx, int vy, int lz, int maxBelowVoxels) {
            int gx = lx + 1;
            int gz = lz + 1;
            int yIdx = vy - floorVY;
            if (yIdx <= 0) {
                return false;
            }
            int minYIdx = Math.max(0, yIdx - maxBelowVoxels);
            int topYIdx = Math.min(heightVY - 1, yIdx - 1);
            int maxGx = Math.min(17, gx + 1);
            int maxGz = Math.min(17, gz + 1);
            for (int nz = Math.max(0, gz - 1); nz <= maxGz; nz++) {
                for (int nx = Math.max(0, gx - 1); nx <= maxGx; nx++) {
                    if (Math.abs(nx - gx) + Math.abs(nz - gz) > 1) {
                        continue;
                    }
                    int colBase = (nz * 18 + nx) * heightVY;
                    for (int yi = topYIdx; yi >= minYIdx; yi--) {
                        if (cells[colBase + yi] != 0) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }
    }

    @Nullable
    private CoarseCaveGrid buildCoarseCaveGrid(
            int originWx,
            int originWz,
            int scaleXZ,
            int scaleY,
            int sampleOffset,
            boolean useExactChunkCache,
            int[] surfaceYs
    ) {
        Map<Long, Object> planCache = new HashMap<>(16);
        if (!terrain.hasAnyCoarseCave(originWx - scaleXZ, originWz - scaleXZ, 18 * scaleXZ, planCache)) {
            return null;
        }

        int floorVY = Math.floorDiv(-60, scaleY);
        int minFloorBlockY = floorVY * scaleY;
        int ceilProtectVoxels = Math.max(1, 2 / scaleY);
        int[] colSealVY = new int[18 * 18];
        int[] colMaxBlockY = new int[18 * 18];
        int maxCaveVY = floorVY;

        for (int gz = -1; gz <= 16; gz++) {
            int wz = originWz + gz * scaleXZ + sampleOffset;
            for (int gx = -1; gx <= 16; gx++) {
                int wx = originWx + gx * scaleXZ + sampleOffset;
                int surfY = (gx >= 0 && gx < 16 && gz >= 0 && gz < 16)
                        ? surfaceYs[(gz << 4) | gx]
                        : (useExactChunkCache ? terrain.sampleSurfaceY(wx, wz) : terrain.sampleFastCoarseSurfaceY(wx, wz));
                int topVY = (scaleY == 1) ? surfY : Math.floorDiv(surfY, scaleY);
                int sealVY = topVY - ceilProtectVoxels;
                int gridIdx = (gz + 1) * 18 + (gx + 1);
                colSealVY[gridIdx] = sealVY;
                int caveTopVY = sealVY - 1;
                colMaxBlockY[gridIdx] = Math.min(surfY - 3, caveTopVY * scaleY + (scaleY - 1));
                if (sealVY > maxCaveVY) {
                    maxCaveVY = sealVY;
                }
            }
        }

        if (maxCaveVY <= floorVY + 1) {
            return null;
        }

        int heightVY = maxCaveVY - floorVY + 1;
        byte[] cells = new byte[18 * 18 * heightVY];
        byte[] colBuf = new byte[(maxCaveVY + 1) * scaleY - minFloorBlockY];
        boolean anyNonSolid = false;

        for (int gz = -1; gz <= 16; gz++) {
            int wz = originWz + gz * scaleXZ + sampleOffset;
            for (int gx = -1; gx <= 16; gx++) {
                int gridIdx = (gz + 1) * 18 + (gx + 1);
                int maxBlockY = colMaxBlockY[gridIdx];
                if (maxBlockY <= minFloorBlockY) {
                    continue;
                }
                int wx = originWx + gx * scaleXZ + sampleOffset;
                terrain.sampleCoarseCaveColumn(wx, wz, minFloorBlockY, maxBlockY, scaleY, colBuf, planCache);

                int limitVY = Math.min(maxCaveVY, colSealVY[gridIdx] - 1);
                int cellBase = gridIdx * heightVY;
                for (int vy = floorVY + 1; vy <= limitVY; vy++) {
                    int b0 = vy * scaleY - minFloorBlockY;
                    int b1 = Math.min(maxBlockY - minFloorBlockY, b0 + scaleY - 1);
                    if (b1 < b0) {
                        break;
                    }
                    int airCount = 0;
                    int waterCount = 0;
                    int lavaCount = 0;
                    byte airTheme = 1;
                    for (int bi = b0; bi <= b1; bi++) {
                        byte t = colBuf[bi];
                        if (t == 4) {
                            waterCount++;
                        } else if (t == 20) {
                            lavaCount++;
                        } else if (t == 1 || t == 2 || t == 3) {
                            airCount++;
                            airTheme = t;
                        }
                    }
                    int span = b1 - b0 + 1;
                    byte out = 0;
                    if (waterCount * 2 >= span && waterCount >= lavaCount) {
                        out = 4;
                    } else if (lavaCount * 2 >= span) {
                        out = 20;
                    } else if ((airCount + waterCount + lavaCount) * 2 >= span) {
                        out = (waterCount >= airCount && waterCount >= lavaCount)
                                ? (byte) 4
                                : (lavaCount > airCount ? (byte) 20 : airTheme);
                    }
                    if (out != 0) {
                        cells[cellBase + (vy - floorVY)] = out;
                        anyNonSolid = true;
                    }
                }
            }
        }

        if (!anyNonSolid) {
            return null;
        }
        byte[] formationParts = null;
        if (terrain.hasAnyFormations()) {
            formationParts = new byte[cells.length];
            terrain.overlayCoarseCaveFormations(
                    originWx, originWz, scaleXZ, scaleY, sampleOffset,
                    floorVY, maxCaveVY, colSealVY, cells, formationParts
            );
        }
        return new CoarseCaveGrid(floorVY, maxCaveVY, heightVY, cells, formationParts);
    }

    private boolean emitCoarseCaveColumnVoxels(
            CoarseCaveGrid caveGrid,
            int lx,
            int lz,
            int wx,
            int wz,
            int scaleY,
            int secBaseVY,
            int caveStartVY,
            int caveEndVY,
            int biomeId,
            int[] colors,
            long[] uvs
    ) {
        boolean any = false;
        for (int vy = caveStartVY; vy <= caveEndVY; vy++) {
            byte cell = caveGrid.cellAt(lx, vy, lz);
            int vIdx = LodSection.index(lx, vy - secBaseVY, lz);
            if (cell != 0) {
                byte fPart = caveGrid.formationPartAt(lx, vy, lz);
                if (fPart != 0) {
                    emitCoarseFormationVoxel(fPart, biomeId, wx, wz, vIdx, colors, uvs);
                    any = true;
                } else if (emitCoarseCaveFluidVoxel(cell, biomeId, wx, wz, vIdx, colors, uvs)) {
                    any = true;
                }
                continue;
            }
            int exposedTheme = caveGrid.adjacentNonSolidTheme(lx, vy, lz);
            if (exposedTheme != 0) {
                emitCoarseCaveWallVoxel(exposedTheme, biomeId, lx, vy * scaleY, lz, wx, wz, vIdx, colors, uvs);
                any = true;
            }
        }
        return any;
    }

    private void emitCoarseFormationVoxel(
            byte fCode,
            int biomeId,
            int wx,
            int wz,
            int vIdx,
            int[] colors,
            long[] uvs
    ) {
        int blockId;
        int fallbackRgb;
        int tag = LodSection.TAG_CAVE_OPAQUE;
        switch (fCode) {
            case 2 -> { blockId = terracottaId; fallbackRgb = 0xB62E2C; }
            case 3 -> { blockId = brownTerracottaId; fallbackRgb = 0x8B6745; }
            case 4 -> { blockId = amethystBlockId; fallbackRgb = 0x5C4A94; }
            case 5 -> { blockId = mossBlockId; fallbackRgb = 0x5B7A32; }
            case 6 -> { blockId = darkOakLogId; fallbackRgb = 0x684F37; }
            case 7 -> { blockId = amethystBlockId; fallbackRgb = 0x8D5ED6; }
            case 8 -> { blockId = packedIceId; fallbackRgb = 0x4FA8D8; }
            case 9 -> { blockId = dripstoneBlockId; fallbackRgb = 0x866B5C; }
            case 10 -> { blockId = deepslateId; fallbackRgb = 0x45454C; }
            case 11 -> { blockId = sandstoneId; fallbackRgb = 0xD6BE88; }
            case 12 -> { blockId = lavaId; fallbackRgb = 0xF2BF4A; tag = LodSection.TAG_EMISSIVE_OPAQUE; }
            default -> { blockId = clayId; fallbackRgb = 0xD2CAC0; }
        }
        int color = visualMapper.resolveColor(blockId, biomeId, wx, wz);
        if (color == 0) {
            color = fallbackRgb;
        }
        colors[vIdx] = (tag << 24) | (color & 0x00FFFFFF);
        uvs[vIdx] = visualMapper.resolveAtlasUv(blockId);
    }

    private boolean emitCoarseCaveFluidVoxel(
            byte cell,
            int biomeId,
            int wx,
            int wz,
            int vIdx,
            int[] colors,
            long[] uvs
    ) {
        if (cell == 4) {
            int waterColor = visualMapper.resolveColor(waterId, biomeId, wx, wz);
            if (waterColor == 0) {
                waterColor = 0xFF2858B8;
            }
            colors[vIdx] = (LodSection.TAG_WATER << 24) | (waterColor & 0x00FFFFFF);
            uvs[vIdx] = visualMapper.resolveAtlasUv(waterId);
            return true;
        }
        if (cell == 20) {
            int lavaColor = visualMapper.resolveColor(lavaId, biomeId, wx, wz);
            if (lavaColor == 0) {
                lavaColor = 0xFFE65C14;
            }
            colors[vIdx] = (LodSection.TAG_LAVA << 24) | (lavaColor & 0x00FFFFFF);
            uvs[vIdx] = visualMapper.resolveAtlasUv(lavaId);
            return true;
        }
        return false;
    }

    private void emitCoarseCaveWallVoxel(
            int exposedTheme,
            int biomeId,
            int lx,
            int wy,
            int lz,
            int wx,
            int wz,
            int vIdx,
            int[] colors,
            long[] uvs
    ) {
        int blockId = pickCoarseCaveWallBlockId(biomeId, exposedTheme, lx, wy, lz);
        int color = visualMapper.resolveColor(blockId, biomeId, wx, wz);
        if (color == 0) {
            blockId = wy < 0 ? deepslateId : stoneId;
            color = visualMapper.resolveColor(blockId, biomeId, wx, wz);
            if (color == 0) {
                color = wy < 0 ? 0xFF4A4A52 : 0xFF7D7D7D;
            }
        }
        colors[vIdx] = (LodSection.TAG_CAVE_OPAQUE << 24) | (color & 0x00FFFFFF);
        uvs[vIdx] = visualMapper.resolveAtlasUv(blockId);
    }

    private int pickCoarseCaveWallBlockId(int biomeId, int exposedTheme, int lx, int wy, int lz) {
        if (exposedTheme == 2) {
            int hash = Math.abs((lx * 73856093) ^ (wy * 19349663) ^ (lz * 83492791));
            int mod = hash & 7;
            if (mod <= 2 && mossBlockId != BlockPalette.AIR_ID) return mossBlockId;
            if (mod == 3 && clayId != BlockPalette.AIR_ID) return clayId;
        } else if (exposedTheme == 3) {
            int hash = Math.abs((lx * 73856093) ^ (wy * 19349663) ^ (lz * 83492791));
            if ((hash & 7) == 0 && amethystBlockId != BlockPalette.AIR_ID) return amethystBlockId;
            if ((hash & 3) == 1 && dripstoneBlockId != BlockPalette.AIR_ID) return dripstoneBlockId;
        }
        return pickCaveWallBlockId(biomeId, lx, wy, lz);
    }

    /**
     * Generates a high-detail N=1 (lodLevel=0) chunk using a single NoiseChunk for 256 heights + SurfaceRules,
     * Surface Shell cave slicing, seed-exact PlacedFeature trees, and FreezeTopLayer snow plates.
     */
    public GeneratedLodColumn generateDetailChunk(int cx, int cz) {
        return generateDetailChunk(cx, cz, false);
    }

    /**
     * Fast autonomous LOD0 generator using compiled heights + SurfaceRules + optional shell slicing + trees.
     * When {@code fastSurfaceOnly} is true (distant / spyglass viewport LOD0), skips 4096-call 3D shell cave
     * density queries and heavy structure room loops, cutting generation time ~10-50x while keeping exact trees.
     */
    public GeneratedLodColumn generateDetailChunk(int cx, int cz, boolean fastSurfaceOnly) {
        int seaLevel = terrain.getSeaLevel();
        int baseWx = cx * 16;
        int baseWz = cz * 16;

        NoiseGraphCompiler.ChunkTerrainSession chunkSession = terrain.openChunkSession(cx, cz);
        int[] surfaceYs = chunkSession != null ? chunkSession.surfaceYs() : terrain.getOrComputeChunkHeights(cx, cz);
        NoiseGraphCompiler.SurfaceRuleSession surfaceSession = chunkSession != null ? chunkSession.surfaceSession() : null;

        ExactSeedStructurePlacer structurePlacer = this.exactStructurePlacer;
        List<StructureStart> overlappingStarts = (structurePlacer != null)
                ? structurePlacer.collectOverlappingStarts(cx, cz)
                : Collections.emptyList();
        int chunkStructFloorY = Integer.MAX_VALUE;
        boolean[] gradedColumns = null;
        if (!overlappingStarts.isEmpty()) {
            surfaceYs = surfaceYs.clone();
            gradedColumns = new boolean[256];
            chunkStructFloorY = applyStructureTerrainGradingAndComputeFloorY(
                    overlappingStarts, baseWx, baseWz, surfaceYs, gradedColumns
            );
        }

        int[] biomeIds = new int[256];
        for (int lz = 0; lz < 16; lz++) {
            int wz = baseWz + lz;
            for (int lx = 0; lx < 16; lx++) {
                int wx = baseWx + lx;
                int idx = (lz << 4) | lx;
                biomeIds[idx] = terrain.sampleBiomeId(wx, surfaceYs[idx], wz);
            }
        }

        int waterTopBlockY = seaLevel - 1;
        int[] resolvedTopBlocks = new int[256];

        // Allocate sparse section map of internal BlockPalette IDs for Surface Shell + tree headroom
        Int2ObjectOpenHashMap<int[]> blockSections = new Int2ObjectOpenHashMap<>();
        Int2ObjectOpenHashMap<int[]> biomeSections = new Int2ObjectOpenHashMap<>();

        // Cached 1-NoiseChunk-per-chunk neighbor heights prevent vertical cliff sky slits along chunk edges
        int[] leftChunkYs = terrain.getOrComputeChunkHeights(cx - 1, cz);
        int[] rightChunkYs = terrain.getOrComputeChunkHeights(cx + 1, cz);
        int[] upChunkYs = terrain.getOrComputeChunkHeights(cx, cz - 1);
        int[] downChunkYs = terrain.getOrComputeChunkHeights(cx, cz + 1);
        int[] colFillFloorY = new int[256];
        int maxFillFloorY = SECTION_SY_MIN * 16;
        Int2ObjectOpenHashMap<long[]> caveShellMask = null;

        for (int lz = 0; lz < 16; lz++) {
            int wz = baseWz + lz;
            for (int lx = 0; lx < 16; lx++) {
                int wx = baseWx + lx;
                int colIdx = (lz << 4) | lx;
                int sy = surfaceYs[colIdx];
                int hLeft = lx > 0 ? surfaceYs[colIdx - 1] : leftChunkYs[(lz << 4) | 15];
                int hRight = lx < 15 ? surfaceYs[colIdx + 1] : rightChunkYs[lz << 4];
                int hUp = lz > 0 ? surfaceYs[colIdx - 16] : upChunkYs[(15 << 4) | lx];
                int hDown = lz < 15 ? surfaceYs[colIdx + 16] : downChunkYs[lx];
                int hLU = (lx > 0 && lz > 0) ? surfaceYs[colIdx - 17] : terrain.sampleSurfaceY(wx - 1, wz - 1);
                int hRU = (lx < 15 && lz > 0) ? surfaceYs[colIdx - 15] : terrain.sampleSurfaceY(wx + 1, wz - 1);
                int hLD = (lx > 0 && lz < 15) ? surfaceYs[colIdx + 15] : terrain.sampleSurfaceY(wx - 1, wz + 1);
                int hRD = (lx < 15 && lz < 15) ? surfaceYs[colIdx + 17] : terrain.sampleSurfaceY(wx + 1, wz + 1);

                int minNeighbor = Math.min(sy, Math.min(
                        Math.min(Math.min(hLeft, hRight), Math.min(hUp, hDown)),
                        Math.min(Math.min(hLU, hRU), Math.min(hLD, hRD))
                ));
                float slope = Math.max(Math.max(Math.abs(sy - hLeft), Math.abs(sy - hRight)),
                        Math.max(Math.abs(sy - hUp), Math.abs(sy - hDown)));

                int bId = biomeIds[colIdx];
                int fallbackTop = chooseTopBlockId(bId, sy, seaLevel, slope);
                int fallbackSub = chooseSubsurfaceBlockId(bId, sy, seaLevel, slope);
                int shellMinY = computeDetailShellMinY(sy, minNeighbor, fastSurfaceOnly);
                int fillFloorY = fastSurfaceOnly
                        ? shellMinY
                        : Math.max(SECTION_SY_MIN * 16, shellMinY - 2);
                if (chunkStructFloorY != Integer.MAX_VALUE) {
                    int structColFloorY = Math.max(SECTION_SY_MIN * 16, Math.min(sy - 20, chunkStructFloorY));
                    if (structColFloorY < fillFloorY) {
                        fillFloorY = structColFloorY;
                    }
                }
                colFillFloorY[colIdx] = fillFloorY;
                if (fillFloorY > maxFillFloorY) {
                    maxFillFloorY = fillFloorY;
                }
                int columnMaxY = Math.max(sy, waterTopBlockY);

                if (surfaceSession != null) {
                    surfaceSession.beginColumn(wx, wz);
                }
                int waterHeight = sy < seaLevel ? seaLevel : Integer.MIN_VALUE;
                int stoneDepthAbove = 0;
                int resolvedTopBlock = fallbackTop;
                boolean seenAirBelowSurface = false;
                boolean isGradedColumn = gradedColumns != null && gradedColumns[colIdx];
                for (int y = columnMaxY; y >= fillFloorY; y--) {
                    int blockId;
                    if (y > sy) {
                        stoneDepthAbove = 0;
                        boolean freezeWater = (y == waterTopBlockY)
                                && (terrain.shouldSnowAt(wx, seaLevel, wz) || isColdBiome(bId, sy));
                        blockId = freezeWater ? iceId : waterId;
                    } else if (fastSurfaceOnly || isGradedColumn || y < shellMinY) {
                        stoneDepthAbove++;
                        if (surfaceSession != null) {
                            int ruleId = surfaceSession.sampleBlockId(wx, y, wz, stoneDepthAbove, 64, waterHeight);
                            blockId = ruleId >= 0 ? ruleId : (y == sy ? fallbackTop : (y >= sy - 3 ? fallbackSub : (y < 0 ? deepslateId : stoneId)));
                        } else {
                            blockId = (y == sy) ? fallbackTop : (y >= sy - 3 ? fallbackSub : (y < 0 ? deepslateId : stoneId));
                        }
                        if (y == sy && blockId != BlockPalette.AIR_ID) {
                            resolvedTopBlock = blockId;
                        }
                    } else {
                        int densityBlock = terrain.sampleShellVoxel(wx, y, wz, sy);
                        if (densityBlock == BlockPalette.AIR_ID || densityBlock == waterId) {
                            seenAirBelowSurface = true;
                            stoneDepthAbove = 0;
                            blockId = densityBlock;
                        } else {
                            stoneDepthAbove++;
                            if (surfaceSession != null && y >= sy - 16) {
                                int ruleId = surfaceSession.sampleBlockId(wx, y, wz, stoneDepthAbove, 64, waterHeight);
                                blockId = ruleId >= 0 ? ruleId : (y < 0 ? deepslateId : stoneId);
                            } else if (!seenAirBelowSurface && y == sy) {
                                blockId = fallbackTop;
                            } else if (!seenAirBelowSurface && y >= sy - 3) {
                                blockId = fallbackSub;
                            } else {
                                blockId = y < 0 ? deepslateId : stoneId;
                            }
                            if (y == sy && blockId != BlockPalette.AIR_ID) {
                                resolvedTopBlock = blockId;
                            }
                        }
                    }

                    if (blockId != BlockPalette.AIR_ID) {
                        setVoxel(blockSections, biomeSections, lx, y, lz, blockId, bId);
                        if (seenAirBelowSurface && blockId != waterId && y < sy - 2) {
                            if (caveShellMask == null) {
                                caveShellMask = new Int2ObjectOpenHashMap<>();
                            }
                            markCaveShellBit(caveShellMask, lx, y, lz);
                        }
                    }
                }
                resolvedTopBlocks[colIdx] = resolvedTopBlock;
            }
        }

        // Stage 8.6: 4x8x4 sparse trilinear cavity-shell extraction for colossal underground caverns (skips bulk rock & open void)
        boolean enableCaves = !fastSurfaceOnly && terrain.has3dDensity()
                && (!dev.seedgenlod.Config.SPEC.isLoaded() || dev.seedgenlod.Config.ENABLE_LOD_CAVES.get());
        if (enableCaves && maxFillFloorY > SECTION_SY_MIN * 16 + 8) {
            if (caveShellMask == null) {
                caveShellMask = new Int2ObjectOpenHashMap<>();
            }
            extractChunkSparseCavityShell(
                    baseWx, baseWz, maxFillFloorY, colFillFloorY, blockSections, biomeSections, caveShellMask
            );
        }

        // Unified chunk decoration pipeline:
        // Step 1-2 (StreamsReflowing LAKES/LOCAL_MODIFICATIONS) -> Step 4 (SURFACE_STRUCTURES)
        // -> Step 9 (VEGETAL_DECORATION trees + stream flora) -> Step 10 (StreamsReflowing post layer)
        Map<Long, List<RegionWorldGenLevel.OverhangBlock>> neighborOverhangs;
        ExactSeedTreePlacer treePlacer = this.exactTreePlacer;
        StreamsReflowingRunner streamsRunner = this.streamsReflowingRunner;
        if (treePlacer != null) {
            VoxelRegionContext ctx = treePlacer.createContext(
                    cx, cz, seaLevel, surfaceYs, biomeIds, blockSections, biomeSections
            );
            ctx.setColFillFloorY(colFillFloorY);
            if (!fastSurfaceOnly && streamsRunner != null) {
                streamsRunner.runPreStructureSteps(
                        ctx.getGenLevel(), cx, cz, surfaceYs, ctx.getRandom(), ctx.getDecorationSeed()
                );
            }
            if (structurePlacer != null && !overlappingStarts.isEmpty()) {
                structurePlacer.placeSurfaceStructures(ctx.getGenLevel(), cx, cz, overlappingStarts);
            }
            treePlacer.placeVisualFeaturesOn(ctx, cx, cz, !fastSurfaceOnly);
            if (!fastSurfaceOnly && streamsRunner != null) {
                streamsRunner.runPostDecorationSteps(
                        ctx.getGenLevel(), cx, cz, surfaceYs, ctx.getRandom(), ctx.getDecorationSeed()
                );
            }
            neighborOverhangs = ctx.getGenLevel().exportNeighborOverhangs();
        } else {
            placeZeroLockTrees(cx, cz, seaLevel, surfaceYs, biomeIds, blockSections, biomeSections);
            neighborOverhangs = Collections.emptyMap();
        }

        // Step 10 (TOP_LAYER_MODIFICATION) + ground flora:
        // Place thin snow layers (Blocks.SNOW) on ALL cold exposed blocks (stone, granite, dirt, grass, tree leaves)
        int maxSecY = Integer.MIN_VALUE;
        for (int secY : blockSections.keySet()) {
            if (secY > maxSecY) {
                maxSecY = secY;
            }
        }
        if (maxSecY != Integer.MIN_VALUE) {
            for (int lz = 0; lz < 16; lz++) {
                int wz = baseWz + lz;
                for (int lx = 0; lx < 16; lx++) {
                    int wx = baseWx + lx;
                    int colIdx = (lz << 4) | lx;
                    int sy = surfaceYs[colIdx];
                    int bId = biomeIds[colIdx];
                    int resolvedTop = resolvedTopBlocks[colIdx];

                    // Scan highest snow-capable surface (ground or tree canopy top)
                    int minScanSec = Math.max(SECTION_SY_MIN, (sy >> 4) - 1);
                    int highestSolidY = Integer.MIN_VALUE;
                    int highestId = BlockPalette.AIR_ID;
                    outerScan:
                    for (int secY = maxSecY; secY >= minScanSec; secY--) {
                        int[] sec = blockSections.get(secY);
                        if (sec == null) {
                            continue;
                        }
                        for (int ly = 15; ly >= 0; ly--) {
                            int id = sec[LodSection.index(lx, ly, lz)];
                            if (id == BlockPalette.AIR_ID || id == snowLayerId) {
                                continue;
                            }
                            if (palette.isOccluding(id) || id == waterId || id == iceId
                                    || palette.toBlockState(id).is(BlockTags.LEAVES)) {
                                highestSolidY = (secY << 4) | ly;
                                highestId = id;
                                break outerScan;
                            }
                        }
                    }

                    if (highestSolidY >= seaLevel - 1
                            && !palette.isWaterTinted(highestId) && highestId != iceId && highestId != snowLayerId
                            && terrain.shouldSnowAt(wx, highestSolidY + 1, wz)) {
                        if (getVoxel(blockSections, lx, highestSolidY + 1, lz) == BlockPalette.AIR_ID) {
                            setVoxel(blockSections, biomeSections, lx, highestSolidY + 1, lz, snowLayerId, bId);
                        }
                    } else if (sy >= seaLevel && resolvedTop == grassBlockId && highestSolidY == sy
                            && getVoxel(blockSections, lx, sy + 1, lz) == BlockPalette.AIR_ID) {
                        int decorId = pickGroundDetail(bId, wx, wz, sy, resolvedTop);
                        if (decorId != BlockPalette.AIR_ID) {
                            setVoxel(blockSections, biomeSections, lx, sy + 1, lz, decorId, bId);
                        }
                    }
                }
            }
        }

        // Convert ID sections into culled colored/UV LodSection payloads
        List<GeneratedSectionData> resultSections = new ArrayList<>(blockSections.size());
        for (Int2ObjectOpenHashMap.Entry<int[]> entry : blockSections.int2ObjectEntrySet()) {
            int secY = entry.getIntKey();
            int[] ids = entry.getValue();
            int[] bIds = biomeSections.get(secY);
            long[] caveBits = caveShellMask != null ? caveShellMask.get(secY) : null;
            int[] colors = new int[LodSection.VOLUME];
            long[] uvs = new long[LodSection.VOLUME];
            int[] subBoxes = null;
            int[] blockIds = null;
            boolean anyVisible = false;

            int secBaseY = secY << 4;
            for (int y = 0; y < 16; y++) {
                int yOff = y << 8;
                for (int z = 0; z < 16; z++) {
                    int zOff = yOff | (z << 4);
                    int wz = baseWz + z;
                    for (int x = 0; x < 16; x++) {
                        int idx = zOff | x;
                        int id = ids[idx];
                        if (id == BlockPalette.AIR_ID) {
                            continue;
                        }
                        if (x > 0 && x < 15 && y > 0 && y < 15 && z > 0 && z < 15
                                && palette.isOccluding(id)
                                && palette.isOccluding(ids[idx + 1]) && palette.isOccluding(ids[idx - 1])
                                && palette.isOccluding(ids[idx + 16]) && palette.isOccluding(ids[idx - 16])
                                && palette.isOccluding(ids[idx + 256]) && palette.isOccluding(ids[idx - 256])) {
                            colors[idx] = LodSection.SOLID_INTERIOR_SENTINEL;
                            continue;
                        }
                        int bId = bIds != null ? bIds[idx] : 0;
                        int c = visualMapper.resolveColor(id, bId, baseWx + x, wz);
                        if (c != 0) {
                            if (caveBits != null && ((caveBits[idx >>> 6] & (1L << (idx & 63))) != 0L)
                                    && ((c >>> 24) & 0xFF) == LodSection.TAG_OPAQUE) {
                                c = (LodSection.TAG_CAVE_OPAQUE << 24) | (c & 0x00FFFFFF);
                            }
                            colors[idx] = c;
                            uvs[idx] = visualMapper.resolveAtlasUv(id);
                            int sb = visualMapper.resolveSubBox(id);
                            if (sb != 0) {
                                if (subBoxes == null) {
                                    subBoxes = new int[LodSection.VOLUME];
                                }
                                subBoxes[idx] = sb;
                            }
                            if (visualMapper.needsModelId(id)) {
                                if (blockIds == null) {
                                    blockIds = new int[LodSection.VOLUME];
                                }
                                blockIds[idx] = id;
                            }
                            anyVisible = true;
                        }
                    }
                }
            }
            // Also strip fully buried sections if all boundary faces touch solid blocks
            if (anyVisible) {
                resultSections.add(new GeneratedSectionData(secY, colors, uvs, subBoxes, blockIds));
            }
        }
        return new GeneratedLodColumn(0, cx, cz, resultSections, neighborOverhangs);
    }

    private void placeZeroLockTrees(
            int cx,
            int cz,
            int seaLevel,
            int[] centerSurfaceYs,
            int[] centerBiomeIds,
            Int2ObjectOpenHashMap<int[]> blockSections,
            Int2ObjectOpenHashMap<int[]> biomeSections
    ) {
        int chunkMinX = cx * 16;
        int chunkMaxX = chunkMinX + 15;
        int chunkMinZ = cz * 16;
        int chunkMaxZ = chunkMinZ + 15;

        BakedCacheStorage.BakedWorldData baked = this.bakedWorldData;

        for (int ncz = cz - 1; ncz <= cz + 1; ncz++) {
            for (int ncx = cx - 1; ncx <= cx + 1; ncx++) {
                long chunkRand = ZeroLockPrng.hashCoords(worldSeed, ncx, ncz, ZeroLockPrng.TREE_SALT);
                int centerProbeX = ncx * 16 + 8;
                int centerProbeZ = ncz * 16 + 8;
                int centerBiomeId = (ncx == cx && ncz == cz)
                        ? centerBiomeIds[8 * 16 + 8]
                        : terrain.sampleBiomeId(centerProbeX, seaLevel + 8, centerProbeZ);

                String biomeKey = biomeColorMap.getBiomeKey(centerBiomeId);
                List<BakedCacheStorage.BiomeFeatureEntry> entries =
                        baked != null ? baked.biomeTreeEntries().get(biomeKey) : null;

                int treeAttempts = resolveTreeAttempts(biomeKey, entries, chunkRand);
                if (treeAttempts <= 0) {
                    continue;
                }

                for (int i = 0; i < treeAttempts; i++) {
                    long stepSeed = ZeroLockPrng.splitMix64(chunkRand + i * 0x9E3779B97F4A7C15L);
                    int lx = ZeroLockPrng.nextInt(stepSeed, 16);
                    int lz = ZeroLockPrng.nextInt(stepSeed >>> 4, 16);
                    int tx = ncx * 16 + lx;
                    int tz = ncz * 16 + lz;

                    BakedTemplate tmpl = pickTreeTemplate(baked, biomeKey, entries, centerBiomeId, stepSeed);
                    if (tmpl == null || tmpl.blockCount() == 0) {
                        continue;
                    }
                    // Bounding-box early rejection for neighbor trees that don't reach this chunk
                    if (tx + tmpl.maxX < chunkMinX || tx + tmpl.minX > chunkMaxX
                            || tz + tmpl.maxZ < chunkMinZ || tz + tmpl.minZ > chunkMaxZ) {
                        continue;
                    }

                    int rootY = (ncx == cx && ncz == cz)
                            ? centerSurfaceYs[(lz << 4) | lx]
                            : terrain.sampleSurfaceY(tx, tz);
                    if (rootY < seaLevel || rootY > terrain.getMaxY() - 24) {
                        continue;
                    }

                    int localBiomeId = (ncx == cx && ncz == cz)
                            ? centerBiomeIds[(lz << 4) | lx]
                            : centerBiomeId;
                    String localBiomeKey = biomeColorMap.getBiomeKey(localBiomeId);
                    if (isWaterOrAridBiome(localBiomeKey)) {
                        continue;
                    }
                    List<BakedCacheStorage.BiomeFeatureEntry> localEntries =
                            baked != null ? baked.biomeTreeEntries().get(localBiomeKey) : entries;
                    if (!localBiomeKey.equals(biomeKey) && (localEntries == null || localEntries.isEmpty())) {
                        continue;
                    }
                    BakedTemplate localTmpl = (!localBiomeKey.equals(biomeKey))
                            ? pickTreeTemplate(baked, localBiomeKey, localEntries, localBiomeId, stepSeed)
                            : tmpl;
                    if (localTmpl == null || localTmpl.blockCount() == 0) {
                        continue;
                    }

                    for (int k = 0; k < localTmpl.blockCount(); k++) {
                        int wx = tx + localTmpl.dx[k];
                        int wz = tz + localTmpl.dz[k];
                        if (wx < chunkMinX || wx > chunkMaxX || wz < chunkMinZ || wz > chunkMaxZ) {
                            continue;
                        }
                        int wy = rootY + 1 + localTmpl.dy[k];
                        if (wy < SECTION_SY_MIN * 16 || wy > terrain.getMaxY()) {
                            continue;
                        }
                        int blockId = localTmpl.blockIds[k];
                        if (blockId == BlockPalette.AIR_ID) {
                            continue;
                        }
                        setTreeVoxel(blockSections, biomeSections, wx & 15, wy, wz & 15, blockId, localBiomeId);
                    }
                }
            }
        }
    }

    private int resolveTreeAttempts(
            String biomeKey,
            @Nullable List<BakedCacheStorage.BiomeFeatureEntry> entries,
            long chunkRand
    ) {
        if (entries != null && !entries.isEmpty()) {
            float sum = 0.0f;
            for (var e : entries) {
                sum += e.approxPerChunk();
            }
            sum = Math.min(5.0f, sum * 0.65f);
            int base = (int) sum;
            float frac = sum - base;
            return base + (ZeroLockPrng.nextFloat(chunkRand) < frac ? 1 : 0);
        }
        // Universal fallback density by biome key/climate so modded biomes without baked trees never look barren
        String lower = biomeKey.toLowerCase();
        if (lower.contains("desert") || lower.contains("ocean") || lower.contains("beach")
                || lower.contains("badlands") || lower.contains("ice") || lower.contains("mushroom")) {
            return 0;
        }
        if (lower.contains("forest") || lower.contains("jungle") || lower.contains("taiga")
                || lower.contains("grove") || lower.contains("woods")) {
            return 3;
        }
        if (lower.contains("plains") || lower.contains("meadow") || lower.contains("savanna")) {
            return ZeroLockPrng.nextFloat(chunkRand) < 0.15f ? 1 : 0;
        }
        return ZeroLockPrng.nextFloat(chunkRand) < 0.2f ? 1 : 0;
    }

    @Nullable
    private BakedTemplate pickTreeTemplate(
            @Nullable BakedCacheStorage.BakedWorldData baked,
            String biomeKey,
            @Nullable List<BakedCacheStorage.BiomeFeatureEntry> entries,
            int biomeId,
            long stepSeed
    ) {
        if (baked != null && entries != null && !entries.isEmpty()) {
            int entryIdx = ZeroLockPrng.nextInt(stepSeed >>> 8, entries.size());
            List<BakedTemplate> variants = baked.featureTemplates().get(entries.get(entryIdx).featureKey());
            if (variants != null && !variants.isEmpty()) {
                return variants.get(ZeroLockPrng.nextInt(stepSeed >>> 16, variants.size()));
            }
        }
        return biomeColorMap.getBaseTemperature(biomeId) < 0.35f ? fallbackSpruceTemplate : fallbackOakTemplate;
    }

    private void setVoxel(
            Int2ObjectOpenHashMap<int[]> blockSections,
            Int2ObjectOpenHashMap<int[]> biomeSections,
            int lx, int wy, int lz,
            int blockId, int biomeId
    ) {
        int sy = wy >> 4;
        if (sy < SECTION_SY_MIN) {
            return;
        }
        int[] blocks = blockSections.get(sy);
        int[] biomes = biomeSections.get(sy);
        if (blocks == null) {
            blocks = new int[LodSection.VOLUME];
            biomes = new int[LodSection.VOLUME];
            blockSections.put(sy, blocks);
            biomeSections.put(sy, biomes);
        }
        int idx = LodSection.index(lx, wy & 15, lz);
        blocks[idx] = blockId;
        biomes[idx] = biomeId;
    }

    private void setTreeVoxel(
            Int2ObjectOpenHashMap<int[]> blockSections,
            Int2ObjectOpenHashMap<int[]> biomeSections,
            int lx, int wy, int lz,
            int blockId, int biomeId
    ) {
        int sy = wy >> 4;
        if (sy < SECTION_SY_MIN) {
            return;
        }
        int[] blocks = blockSections.get(sy);
        int[] biomes = biomeSections.get(sy);
        if (blocks == null) {
            blocks = new int[LodSection.VOLUME];
            biomes = new int[LodSection.VOLUME];
            blockSections.put(sy, blocks);
            biomeSections.put(sy, biomes);
        }
        int idx = LodSection.index(lx, wy & 15, lz);
        int existing = blocks[idx];
        // Preserve solid ground or existing trunks when pasting leaf canopies
        if (existing != BlockPalette.AIR_ID && palette.isOccluding(existing) && !palette.isOccluding(blockId)) {
            return;
        }
        if (existing != BlockPalette.AIR_ID && isLog(existing) && !isLog(blockId)) {
            return;
        }
        blocks[idx] = blockId;
        biomes[idx] = biomeId;
    }

    private boolean isLog(int blockId) {
        BlockState state = palette.toBlockState(blockId);
        return state.is(BlockTags.LOGS);
    }

    private int chooseTopBlockId(int biomeId, int y, int seaLevel, float slopePerBlock) {
        String key = biomeColorMap.getBiomeKey(biomeId).toLowerCase();
        if (y < seaLevel - 1) {
            return slopePerBlock >= 1.8f ? gravelId : sandId;
        }
        if (key.contains("stony_peaks") || key.contains("gravelly") || key.contains("stony_shore")) {
            return key.contains("gravelly") ? gravelId : stoneId;
        }
        if (key.contains("badlands")) {
            return (y > 86 && key.contains("wooded")) ? grassBlockId : (y < seaLevel + 8 ? redSandId : terracottaId);
        }
        if (slopePerBlock >= 1.25f) {
            return stoneId;
        }
        if (key.contains("desert") || key.contains("beach") || key.contains("dunes")) {
            return sandId;
        }
        if (key.contains("mushroom")) {
            return myceliumId;
        }
        if (key.contains("snow") || key.contains("frozen") || key.contains("ice_spikes")
                || key.contains("jagged_peaks") || isColdBiome(biomeId, y)) {
            return slopePerBlock >= 2.0f ? stoneId : snowBlockId;
        }
        return grassBlockId;
    }

    private int chooseSubsurfaceBlockId(int biomeId, int y, int seaLevel, float slopePerBlock) {
        if (slopePerBlock >= 1.15f) {
            return stoneId;
        }
        String key = biomeColorMap.getBiomeKey(biomeId).toLowerCase();
        if (key.contains("stony_peaks") || key.contains("stony_shore")) {
            return stoneId;
        }
        if (key.contains("badlands")) {
            return terracottaId;
        }
        if (key.contains("desert") || key.contains("dunes")) {
            return sandstoneId;
        }
        if (y < seaLevel - 1 || key.contains("beach")) {
            return sandId;
        }
        return dirtId;
    }

    private int pickGroundDetail(int biomeId, int wx, int wz, int y, int topBlock) {
        long h = ZeroLockPrng.hashCoords(worldSeed, wx, wz, ZeroLockPrng.FLORA_SALT);
        if (topBlock == grassBlockId && isColdBiome(biomeId, y)) {
            return snowLayerId;
        }
        if (topBlock != grassBlockId) {
            return BlockPalette.AIR_ID;
        }
        float r = ZeroLockPrng.nextFloat(h);
        if (r < 0.16f) {
            return (ZeroLockPrng.nextInt(h >>> 8, 5) == 0) ? fernId : shortGrassId;
        }
        if (r < 0.185f) {
            return (ZeroLockPrng.nextInt(h >>> 12, 2) == 0) ? dandelionId : poppyId;
        }
        return BlockPalette.AIR_ID;
    }

    private boolean isColdBiome(int biomeId, int y) {
        float temp = biomeColorMap.getBaseTemperature(biomeId) - Math.max(0, y - 80) * 0.00125f;
        return temp < 0.15f;
    }

    public int chooseCoarseTopBlockId(int biomeId, int y, int seaLevel, float slopePerBlock) {
        return chooseMacroSurfaceBlockId(biomeId, 0, y, 0, seaLevel, slopePerBlock);
    }

    public enum MacroSurfaceKind {
        STONE,
        GRASS,
        SAND,
        RED_SAND,
        GRAVEL,
        SNOW_BLOCK,
        PACKED_ICE,
        MYCELIUM,
        PODZOL,
        COARSE_DIRT,
        MUD,
        TERRACOTTA,
        ORANGE_TERRACOTTA,
        YELLOW_TERRACOTTA,
        BROWN_TERRACOTTA,
        RED_TERRACOTTA,
        WHITE_TERRACOTTA,
        LIGHT_GRAY_TERRACOTTA
    }

    /**
     * Stage 7.1 Macro SurfaceRules for LOD2..LOD7: classifies terrain surface & seabed
     * analytically by biome, elevation Y, slope, and deterministic XZ noise patches without NoiseChunk.
     */
    public int chooseMacroSurfaceBlockId(int biomeId, int wx, int y, int wz, int seaLevel, float slopePerBlock) {
        MacroSurfaceKind kind = classifyMacroSurface(
                worldSeed,
                biomeColorMap.getBiomeKey(biomeId).toLowerCase(),
                biomeColorMap.getBaseTemperature(biomeId),
                wx, y, wz, seaLevel, slopePerBlock);
        return switch (kind) {
            case STONE -> stoneId;
            case GRASS -> grassBlockId;
            case SAND -> sandId;
            case RED_SAND -> redSandId;
            case GRAVEL -> gravelId;
            case SNOW_BLOCK -> snowBlockId;
            case PACKED_ICE -> packedIceId;
            case MYCELIUM -> myceliumId;
            case PODZOL -> podzolId;
            case COARSE_DIRT -> coarseDirtId;
            case MUD -> mudId;
            case TERRACOTTA -> terracottaId;
            case ORANGE_TERRACOTTA -> orangeTerracottaId;
            case YELLOW_TERRACOTTA -> yellowTerracottaId;
            case BROWN_TERRACOTTA -> brownTerracottaId;
            case RED_TERRACOTTA -> redTerracottaId;
            case WHITE_TERRACOTTA -> whiteTerracottaId;
            case LIGHT_GRAY_TERRACOTTA -> lightGrayTerracottaId;
        };
    }

    public static MacroSurfaceKind classifyMacroSurface(
            long worldSeed,
            String key,
            float baseTemperature,
            int wx,
            int y,
            int wz,
            int seaLevel,
            float slopePerBlock
    ) {
        if (y < seaLevel - 1) {
            if (key.contains("mangrove") || key.contains("swamp")) {
                return MacroSurfaceKind.MUD;
            }
            if (slopePerBlock >= 1.65f || key.contains("stony")) {
                return MacroSurfaceKind.GRAVEL;
            }
            if (key.contains("cold") || key.contains("frozen") || key.contains("deep")) {
                float patch = sampleValueNoise2D(worldSeed, wx, wz, 24, 0x3A219B5DL);
                return (patch >= 0.42f) ? MacroSurfaceKind.GRAVEL : MacroSurfaceKind.SAND;
            }
            return MacroSurfaceKind.SAND;
        }
        if (key.contains("stony_peaks") || key.contains("gravelly") || key.contains("stony_shore")) {
            if (key.contains("gravelly")) {
                return MacroSurfaceKind.GRAVEL;
            }
            return (key.contains("stony_shore") && slopePerBlock < 0.85f)
                    ? MacroSurfaceKind.GRAVEL : MacroSurfaceKind.STONE;
        }
        if (key.contains("badlands")) {
            if (key.contains("wooded") && y >= 86 && slopePerBlock < 1.40f) {
                float patch = sampleValueNoise2D(worldSeed, wx, wz, 20, 0x71E92A4BL);
                return patch < 0.35f ? MacroSurfaceKind.COARSE_DIRT : MacroSurfaceKind.GRASS;
            }
            if (y < seaLevel + 8 && slopePerBlock < 1.15f) {
                return MacroSurfaceKind.RED_SAND;
            }
            int bandOffset = (int) Math.floor(sampleValueNoise2D(worldSeed, wx, wz, 48, 0x51A7B3C1L) * 4.0f);
            return selectBadlandsTerracottaStratum(y, bandOffset,
                    MacroSurfaceKind.TERRACOTTA, MacroSurfaceKind.ORANGE_TERRACOTTA,
                    MacroSurfaceKind.YELLOW_TERRACOTTA, MacroSurfaceKind.BROWN_TERRACOTTA,
                    MacroSurfaceKind.RED_TERRACOTTA, MacroSurfaceKind.WHITE_TERRACOTTA,
                    MacroSurfaceKind.LIGHT_GRAY_TERRACOTTA);
        }
        if (key.contains("frozen_peaks") && slopePerBlock >= 1.55f) {
            return MacroSurfaceKind.PACKED_ICE;
        }
        float effectiveTemp = baseTemperature - Math.max(0, y - 80) * 0.00125f;
        boolean snowLine = key.contains("jagged_peaks") || key.contains("frozen_peaks")
                || key.contains("snowy") || key.contains("ice_spikes")
                || effectiveTemp < 0.15f
                || (y >= 116 && baseTemperature < 0.75f);
        if (snowLine) {
            float rockCutoff = (key.contains("jagged_peaks") || key.contains("stony")) ? 1.50f : 2.15f;
            return slopePerBlock >= rockCutoff ? MacroSurfaceKind.STONE : MacroSurfaceKind.SNOW_BLOCK;
        }
        float rockThreshold = (key.contains("stony") || key.contains("jagged") || key.contains("peaks")) ? 1.20f : 1.75f;
        if (slopePerBlock >= rockThreshold) {
            return MacroSurfaceKind.STONE;
        }
        if (slopePerBlock >= 1.25f) {
            if (key.contains("windswept")) {
                return MacroSurfaceKind.COARSE_DIRT;
            }
            return classifyMacroSurface(worldSeed, key, baseTemperature, wx, y, wz, seaLevel, 0.8f);
        }
        if (key.contains("desert") || key.contains("beach") || key.contains("dunes")) {
            return MacroSurfaceKind.SAND;
        }
        if (key.contains("mushroom")) {
            return MacroSurfaceKind.MYCELIUM;
        }
        if (key.contains("mangrove")) {
            return MacroSurfaceKind.MUD;
        }
        if (key.contains("old_growth") && (key.contains("taiga") || key.contains("spruce"))) {
            float patch = sampleValueNoise2D(worldSeed, wx, wz, 16, 0x9C4F8D21L);
            if (patch < 0.56f) {
                return MacroSurfaceKind.PODZOL;
            }
            return patch < 0.72f ? MacroSurfaceKind.COARSE_DIRT : MacroSurfaceKind.GRASS;
        }
        if (key.contains("bamboo_jungle")) {
            float patch = sampleValueNoise2D(worldSeed, wx, wz, 16, 0x62D8B19AL);
            return patch < 0.44f ? MacroSurfaceKind.PODZOL : MacroSurfaceKind.GRASS;
        }
        if (key.contains("windswept")) {
            float patch = sampleValueNoise2D(worldSeed, wx, wz, 20, 0x45B0E119L);
            return patch < 0.34f ? MacroSurfaceKind.COARSE_DIRT : MacroSurfaceKind.GRASS;
        }
        return MacroSurfaceKind.GRASS;
    }

    public static <T> T selectBadlandsTerracottaStratum(
            int y,
            T regularTerracotta,
            T orangeTerracotta,
            T yellowTerracotta,
            T brownTerracotta,
            T redTerracotta,
            T whiteTerracotta,
            T lightGrayTerracotta
    ) {
        return selectBadlandsTerracottaStratum(y, 0, regularTerracotta, orangeTerracotta,
                yellowTerracotta, brownTerracotta, redTerracotta, whiteTerracotta, lightGrayTerracotta);
    }

    public static <T> T selectBadlandsTerracottaStratum(
            int y,
            int bandOffset,
            T regularTerracotta,
            T orangeTerracotta,
            T yellowTerracotta,
            T brownTerracotta,
            T redTerracotta,
            T whiteTerracotta,
            T lightGrayTerracotta
    ) {
        return switch (Math.floorMod(y + bandOffset, 16)) {
            case 0, 1, 7, 12 -> orangeTerracotta;
            case 2, 13 -> brownTerracotta;
            case 3 -> lightGrayTerracotta;
            case 6, 15 -> yellowTerracotta;
            case 8 -> whiteTerracotta;
            case 11 -> redTerracotta;
            default -> regularTerracotta;
        };
    }

    private int chooseMacroCliffBlockId(int biomeId, int wx, int y, int wz) {
        String key = biomeColorMap.getBiomeKey(biomeId).toLowerCase();
        if (key.contains("badlands")) {
            int bandOffset = (int) Math.floor(sampleValueNoise2D(worldSeed, wx, wz, 48, 0x51A7B3C1L) * 4.0f);
            return selectBadlandsTerracottaStratum(y, bandOffset, terracottaId, orangeTerracottaId,
                    yellowTerracottaId, brownTerracottaId, redTerracottaId, whiteTerracottaId, lightGrayTerracottaId);
        }
        if ((key.contains("desert") || key.contains("dunes")) && y > 40) {
            return sandstoneId;
        }
        return y < 0 ? deepslateId : stoneId;
    }

    private long pickMacroStructureBlocks(ExactSeedStructurePlacer.MacroKind kind, String lowerBiomeKey) {
        int wall = cobblestoneId;
        int roof = oakPlanksId;
        switch (kind) {
            case MONUMENT -> {
                wall = prismarineId;
                roof = darkPrismarineId;
            }
            case MANSION -> {
                wall = darkOakPlanksId;
                roof = cobblestoneId;
            }
            case OUTPOST -> {
                wall = cobblestoneId;
                roof = sprucePlanksId;
            }
            case BRIDGE -> {
                wall = cobblestoneId;
                roof = oakPlanksId;
            }
            case METEORITE -> {
                wall = skyStoneId;
                roof = skyStoneId;
            }
            default -> {
                if (lowerBiomeKey.contains("desert") || lowerBiomeKey.contains("badlands")) {
                    wall = sandstoneId;
                    roof = orangeTerracottaId;
                } else if (lowerBiomeKey.contains("taiga") || lowerBiomeKey.contains("snowy")) {
                    wall = cobblestoneId;
                    roof = sprucePlanksId;
                } else {
                    wall = oakPlanksId;
                    roof = bricksId;
                }
            }
        }
        return (((long) wall) << 32) | (roof & 0xFFFFFFFFL);
    }

    /**
     * Grades terrain surfaceYs around rigid structure pieces (Beardifier-style foundation pad and
     * hillside clearance) and returns the lowest Y needed for solid underground structure backing.
     */
    private static int applyStructureTerrainGradingAndComputeFloorY(
            List<StructureStart> starts,
            int baseWx,
            int baseWz,
            int[] surfaceYs,
            boolean[] gradedColumns
    ) {
        int minFloorY = Integer.MAX_VALUE;
        int scanMinX = baseWx - 16;
        int scanMaxX = baseWx + 31;
        int scanMinZ = baseWz - 16;
        int scanMaxZ = baseWz + 31;
        int skirtMinX = baseWx - 5;
        int skirtMaxX = baseWx + 20;
        int skirtMinZ = baseWz - 5;
        int skirtMaxZ = baseWz + 20;

        int[] bestDist = null;
        int[] targetYArr = null;

        for (int i = 0, n = starts.size(); i < n; i++) {
            StructureStart start = starts.get(i);
            TerrainAdjustment adj = start.getStructure().terrainAdaptation();
            boolean shouldGrade = (adj != TerrainAdjustment.NONE);
            boolean buryOnly = (adj == TerrainAdjustment.BURY);
            List<StructurePiece> pieces = start.getPieces();

            for (int p = 0, pn = pieces.size(); p < pn; p++) {
                StructurePiece piece = pieces.get(p);
                BoundingBox pbb = piece.getBoundingBox();
                if (pbb.maxX() >= scanMinX && pbb.minX() <= scanMaxX
                        && pbb.maxZ() >= scanMinZ && pbb.minZ() <= scanMaxZ) {
                    minFloorY = Math.min(minFloorY, pbb.minY() - 16);
                }
                if (!shouldGrade) {
                    continue;
                }
                if (piece instanceof PoolElementStructurePiece pep
                        && pep.getElement().getProjection() == StructureTemplatePool.Projection.TERRAIN_MATCHING) {
                    continue;
                }
                if (pbb.maxX() < skirtMinX || pbb.minX() > skirtMaxX
                        || pbb.maxZ() < skirtMinZ || pbb.minZ() > skirtMaxZ) {
                    continue;
                }
                int targetGroundY = (piece instanceof PoolElementStructurePiece pep)
                        ? (pbb.minY() + pep.getGroundLevelDelta() - 1)
                        : (pbb.minY() - 1);

                if (bestDist == null) {
                    bestDist = new int[256];
                    targetYArr = new int[256];
                    Arrays.fill(bestDist, Integer.MAX_VALUE);
                }
                for (int lz = 0; lz < 16; lz++) {
                    int wz = baseWz + lz;
                    int dz = wz < pbb.minZ() ? (pbb.minZ() - wz) : (wz > pbb.maxZ() ? (wz - pbb.maxZ()) : 0);
                    if (dz > 5) {
                        continue;
                    }
                    for (int lx = 0; lx < 16; lx++) {
                        int wx = baseWx + lx;
                        int dx = wx < pbb.minX() ? (pbb.minX() - wx) : (wx > pbb.maxX() ? (wx - pbb.maxX()) : 0);
                        int dist = Math.max(dx, dz);
                        if (dist > 5) {
                            continue;
                        }
                        int colIdx = (lz << 4) | lx;
                        if (buryOnly && surfaceYs[colIdx] <= targetGroundY) {
                            continue;
                        }
                        if (dist < bestDist[colIdx]
                                || (dist == bestDist[colIdx] && targetGroundY > targetYArr[colIdx])) {
                            bestDist[colIdx] = dist;
                            targetYArr[colIdx] = targetGroundY;
                        }
                    }
                }
            }
        }

        if (bestDist != null) {
            for (int colIdx = 0; colIdx < 256; colIdx++) {
                int dist = bestDist[colIdx];
                if (dist <= 5) {
                    int origY = surfaceYs[colIdx];
                    double w = (dist == 0) ? 1.0 : Math.max(0.0, 1.0 - dist / 6.0);
                    int delta = Math.max(-12, Math.min(12, targetYArr[colIdx] - origY));
                    int gradedY = origY + (int) Math.round(delta * w);
                    if (gradedY != origY) {
                        surfaceYs[colIdx] = gradedY;
                        gradedColumns[colIdx] = true;
                    }
                }
            }
        }
        return minFloorY == Integer.MAX_VALUE ? Integer.MAX_VALUE : Math.max(SECTION_SY_MIN * 16, minFloorY);
    }

    private boolean canSupportCoarseTrees(int biomeId, int topId) {
        if (topId == grassBlockId || topId == dirtId || topId == podzolId || topId == coarseDirtId || topId == mudId) {
            return true;
        }
        if (topId == snowBlockId) {
            String key = biomeColorMap.getBiomeKey(biomeId).toLowerCase();
            return !key.contains("ice_spikes") && !key.contains("frozen")
                    && !key.contains("jagged_peaks") && !key.contains("snowy_slopes")
                    && !key.contains("snowy_plains");
        }
        return false;
    }

    public static int computeDetailShellMinY(int sy, int minNeighbor8, boolean fastSurfaceOnly) {
        // Neighbors running full 3D shell evaluation may carve overhang alcoves down to (neighborSy - 16);
        // back the adjacent wall down past (minNeighbor8 - SURFACE_SHELL_DEPTH - 2) so no sky windows open.
        int neighborDepth = fastSurfaceOnly ? 2 : (NoiseGraphCompiler.SURFACE_SHELL_DEPTH + 2);
        int minNeighborFloor = Math.max(SECTION_SY_MIN * 16, minNeighbor8 - neighborDepth);
        int baseDepth = fastSurfaceOnly ? (sy - 3) : (sy - NoiseGraphCompiler.SURFACE_SHELL_DEPTH);
        return Math.max(SECTION_SY_MIN * 16, Math.min(baseDepth, minNeighborFloor));
    }

    @FunctionalInterface
    public interface CavityVoxelSink {
        void emit(int lx, int wy, int lz, int cellGx, int cellGy, int cellGz, boolean isFloorCap);
    }

    private void extractChunkSparseCavityShell(
            int baseWx,
            int baseWz,
            int maxFillFloorY,
            int[] colFillFloorY,
            Int2ObjectOpenHashMap<int[]> blockSections,
            Int2ObjectOpenHashMap<int[]> biomeSections,
            Int2ObjectOpenHashMap<long[]> caveShellMask
    ) {
        int baseY = SECTION_SY_MIN * 16; // -64
        int topY = Math.min(terrain.getMaxY(), ((maxFillFloorY + 7) & ~7));
        if (topY <= baseY + 8) {
            return;
        }
        int ny = ((topY - baseY) >> 3) + 1;
        double[] corners = new double[5 * ny * 5];
        for (int gy = 0; gy < ny; gy++) {
            int wy = baseY + (gy << 3);
            int yOff = gy * 25;
            for (int gz = 0; gz < 5; gz++) {
                int wz = baseWz + (gz << 2);
                int zOff = yOff + gz * 5;
                for (int gx = 0; gx < 5; gx++) {
                    corners[zOff + gx] = terrain.sampleDensity(baseWx + (gx << 2), wy, wz);
                }
            }
        }

        int[] cellBiomeIds = new int[4 * Math.max(1, ny - 1) * 4];
        Arrays.fill(cellBiomeIds, -1);

        extractSparseCavityGrid(corners, ny, baseY, colFillFloorY, (lx, wy, lz, cgx, cgy, cgz, isFloorCap) -> {
            int existing = getVoxel(blockSections, lx, wy, lz);
            if (existing != BlockPalette.AIR_ID) {
                return;
            }
            int cellIdx = (cgy << 4) | (cgz << 2) | cgx;
            int bId = cellBiomeIds[cellIdx];
            if (bId < 0) {
                int wxC = baseWx + (cgx << 2) + 2;
                int wzC = baseWz + (cgz << 2) + 2;
                int wyC = baseY + (cgy << 3) + 4;
                bId = terrain.sampleBiomeId(wxC, wyC, wzC);
                cellBiomeIds[cellIdx] = bId;
            }
            int blockId = isFloorCap ? deepslateId : pickCaveWallBlockId(bId, lx, wy, lz);
            setVoxel(blockSections, biomeSections, lx, wy, lz, blockId, bId);
            markCaveShellBit(caveShellMask, lx, wy, lz);
        });
    }

    private static void markCaveShellBit(Int2ObjectOpenHashMap<long[]> caveShellMask, int lx, int wy, int lz) {
        int secY = Math.floorDiv(wy, 16);
        int ly = wy & 15;
        int vIdx = LodSection.index(lx, ly, lz);
        long[] bits = caveShellMask.get(secY);
        if (bits == null) {
            bits = new long[64];
            caveShellMask.put(secY, bits);
        }
        bits[vIdx >>> 6] |= (1L << (vIdx & 63));
    }

    /**
     * Evaluates a 5xNYx5 (4x8x4 cell) sparse density lattice, skipping all-solid bulk rock and all-air interiors,
     * and emitting only the 1-voxel boundary skin (with diagonal corner sealing) for exposed colossal cave cavities.
     */
    public static int extractSparseCavityGrid(
            double[] corners5xNy5,
            int ny,
            int baseY,
            int[] colFillFloorY,
            CavityVoxelSink sink
    ) {
        if (ny < 2 || corners5xNy5.length < 25 * ny) {
            return 0;
        }
        int emitted = 0;
        for (int gy = 0; gy < ny - 1; gy++) {
            int cellBaseY = baseY + (gy << 3);
            int yOff0 = gy * 25;
            int yOff1 = (gy + 1) * 25;
            for (int gz = 0; gz < 4; gz++) {
                int zOff0 = gz * 5;
                int zOff1 = (gz + 1) * 5;
                for (int gx = 0; gx < 4; gx++) {
                    double d000 = corners5xNy5[yOff0 + zOff0 + gx];
                    double d100 = corners5xNy5[yOff0 + zOff0 + gx + 1];
                    double d001 = corners5xNy5[yOff0 + zOff1 + gx];
                    double d101 = corners5xNy5[yOff0 + zOff1 + gx + 1];
                    double d010 = corners5xNy5[yOff1 + zOff0 + gx];
                    double d110 = corners5xNy5[yOff1 + zOff0 + gx + 1];
                    double d011 = corners5xNy5[yOff1 + zOff1 + gx];
                    double d111 = corners5xNy5[yOff1 + zOff1 + gx + 1];

                    double minD = Math.min(Math.min(Math.min(d000, d100), Math.min(d001, d101)),
                            Math.min(Math.min(d010, d110), Math.min(d011, d111)));
                    double maxD = Math.max(Math.max(Math.max(d000, d100), Math.max(d001, d101)),
                            Math.max(Math.max(d010, d110), Math.max(d011, d111)));

                    // All-solid interior rock: skip 100%
                    if (minD > 0.08) {
                        continue;
                    }
                    // All-air cavern interior: skip (except bottom bedrock safety floor at gy == 0)
                    if (maxD < -0.08) {
                        if (gy == 0) {
                            for (int dz = 0; dz < 4; dz++) {
                                int lz = (gz << 2) + dz;
                                for (int dx = 0; dx < 4; dx++) {
                                    int lx = (gx << 2) + dx;
                                    if (baseY < colFillFloorY[(lz << 4) | lx]) {
                                        sink.emit(lx, baseY, lz, gx, 0, gz, true);
                                        emitted++;
                                    }
                                }
                            }
                        }
                        continue;
                    }

                    // Active crossing cell: check macro gate (skip tiny <6 voxel cracks)
                    int airCount = 0;
                    for (int dy = 0; dy < 8; dy++) {
                        int wy = cellBaseY + dy;
                        for (int dz = 0; dz < 4; dz++) {
                            int lz = (gz << 2) + dz;
                            for (int dx = 0; dx < 4; dx++) {
                                int lx = (gx << 2) + dx;
                                if (evalTrilinearGrid(corners5xNy5, ny, baseY, lx, wy, lz) <= 0.0) {
                                    airCount++;
                                }
                            }
                        }
                    }
                    if (airCount < 6) {
                        continue;
                    }

                    // Emit exposed cavity wall voxels (any solid voxel whose 6-neighbor is cavern air)
                    for (int dy = 0; dy < 8; dy++) {
                        int wy = cellBaseY + dy;
                        for (int dz = 0; dz < 4; dz++) {
                            int lz = (gz << 2) + dz;
                            for (int dx = 0; dx < 4; dx++) {
                                int lx = (gx << 2) + dx;
                                int floorLimit = colFillFloorY[(lz << 4) | lx];
                                if (wy >= floorLimit) {
                                    continue;
                                }
                                double center = evalTrilinearGrid(corners5xNy5, ny, baseY, lx, wy, lz);
                                if (center <= 0.0) {
                                    if (gy == 0 && dy == 0) {
                                        sink.emit(lx, wy, lz, gx, 0, gz, true);
                                        emitted++;
                                    }
                                    continue;
                                }
                                boolean exposed =
                                        (lx > 0 && evalTrilinearGrid(corners5xNy5, ny, baseY, lx - 1, wy, lz) <= 0.0)
                                        || (lx < 15 && evalTrilinearGrid(corners5xNy5, ny, baseY, lx + 1, wy, lz) <= 0.0)
                                        || (wy > baseY && evalTrilinearGrid(corners5xNy5, ny, baseY, lx, wy - 1, lz) <= 0.0)
                                        || (wy + 1 < floorLimit && evalTrilinearGrid(corners5xNy5, ny, baseY, lx, wy + 1, lz) <= 0.0)
                                        || (lz > 0 && evalTrilinearGrid(corners5xNy5, ny, baseY, lx, wy, lz - 1) <= 0.0)
                                        || (lz < 15 && evalTrilinearGrid(corners5xNy5, ny, baseY, lx, wy, lz + 1) <= 0.0);
                                if (exposed) {
                                    sink.emit(lx, wy, lz, gx, gy, gz, false);
                                    emitted++;
                                }
                            }
                        }
                    }
                }
            }
        }
        return emitted;
    }

    private static double evalTrilinearGrid(double[] corners, int ny, int baseY, int lx, int wy, int lz) {
        int gx = Math.min(3, Math.max(0, lx >> 2));
        int gz = Math.min(3, Math.max(0, lz >> 2));
        int relY = Math.max(0, Math.min((ny - 1) * 8 - 1, wy - baseY));
        int gy = Math.min(ny - 2, relY >> 3);

        double tx = Math.max(0.0, Math.min(1.0, (lx - (gx << 2)) * 0.25));
        double ty = Math.max(0.0, Math.min(1.0, (relY - (gy << 3)) * 0.125));
        double tz = Math.max(0.0, Math.min(1.0, (lz - (gz << 2)) * 0.25));

        int yOff0 = gy * 25;
        int yOff1 = (gy + 1) * 25;
        int zOff0 = gz * 5;
        int zOff1 = (gz + 1) * 5;

        double c000 = corners[yOff0 + zOff0 + gx];
        double c100 = corners[yOff0 + zOff0 + gx + 1];
        double c001 = corners[yOff0 + zOff1 + gx];
        double c101 = corners[yOff0 + zOff1 + gx + 1];
        double c010 = corners[yOff1 + zOff0 + gx];
        double c110 = corners[yOff1 + zOff0 + gx + 1];
        double c011 = corners[yOff1 + zOff1 + gx];
        double c111 = corners[yOff1 + zOff1 + gx + 1];

        double x00 = c000 + (c100 - c000) * tx;
        double x10 = c001 + (c101 - c001) * tx;
        double x01 = c010 + (c110 - c010) * tx;
        double x11 = c011 + (c111 - c011) * tx;

        double y0 = x00 + (x10 - x00) * tz;
        double y1 = x01 + (x11 - x01) * tz;
        return y0 + (y1 - y0) * ty;
    }

    private int pickCaveWallBlockId(int biomeId, int lx, int wy, int lz) {
        String key = biomeColorMap.getBiomeKey(biomeId).toLowerCase();
        int hash = Math.abs((lx * 73856093) ^ (wy * 19349663) ^ (lz * 83492791));
        if (key.contains("lush_caves")) {
            int mod = hash & 7;
            if (mod <= 2 && mossBlockId != BlockPalette.AIR_ID) return mossBlockId;
            if (mod == 3 && clayId != BlockPalette.AIR_ID) return clayId;
        } else if (key.contains("dripstone_caves")) {
            if ((hash & 3) == 0 && dripstoneBlockId != BlockPalette.AIR_ID) return dripstoneBlockId;
        } else if (key.contains("deep_dark")) {
            if ((hash & 3) == 0 && sculkId != BlockPalette.AIR_ID) return sculkId;
            return deepslateId;
        }
        return wy < 0 ? deepslateId : stoneId;
    }

    private static int getVoxel(Int2ObjectOpenHashMap<int[]> blockSections, int lx, int y, int lz) {
        int secY = Math.floorDiv(y, 16);
        int[] ids = blockSections.get(secY);
        if (ids == null) {
            return BlockPalette.AIR_ID;
        }
        return ids[LodSection.index(lx, y & 15, lz)];
    }

    public static int computeLod3CanopyVoxelHeight(float excess, float crownHash) {
        if (excess > 0.62f && crownHash > 0.35f) {
            return 3; // 6m tall crown peaks
        }
        if (excess > 0.30f || crownHash > 0.58f) {
            return 2; // 4m mid-canopy dome
        }
        return 1; // 2m crown edge
    }

    public static int computeLod4CanopyVoxelHeight(float excess, float crownHash) {
        if (excess > 0.62f && crownHash > 0.35f) {
            return 2; // 4m tall crown peaks bridging LOD3 -> LOD5
        }
        return 1; // 2m tapered dome
    }

    public static int blendForestCarpetSrgb(int groundColor, int leafColor, float excess) {
        float w = Math.max(0.35f, Math.min(0.88f, 0.38f + excess * 0.50f));
        double gr = LodWorldPyramid.srgbChannelToLinear(groundColor >>> 16);
        double gg = LodWorldPyramid.srgbChannelToLinear(groundColor >>> 8);
        double gb = LodWorldPyramid.srgbChannelToLinear(groundColor);
        double lr = LodWorldPyramid.srgbChannelToLinear(leafColor >>> 16);
        double lg = LodWorldPyramid.srgbChannelToLinear(leafColor >>> 8);
        double lb = LodWorldPyramid.srgbChannelToLinear(leafColor);
        int r = LodWorldPyramid.linearChannelToSrgb(gr + (lr - gr) * w);
        int g = LodWorldPyramid.linearChannelToSrgb(gg + (lg - gg) * w);
        int b = LodWorldPyramid.linearChannelToSrgb(gb + (lb - gb) * w);
        int alpha = groundColor & 0xFF000000;
        if (alpha == 0) {
            alpha = 0xFF000000;
        }
        return alpha | (r << 16) | (g << 8) | b;
    }

    private static boolean isWaterOrAridBiome(String biomeKey) {
        String lower = biomeKey.toLowerCase();
        return lower.contains("ocean") || lower.contains("river") || lower.contains("desert") || lower.contains("beach");
    }

    public static int computeCoarseCanopyLayers(int lodLevel, int scaleY) {
        if (lodLevel <= 0 || lodLevel >= 5) {
            return 0;
        }
        return (scaleY <= 1) ? 2 : 1;
    }

    private float sampleCoarseTreeExcess(int biomeId, int wx, int syBlock, int wz, int scaleXZ, int lodLevel) {
        String key = biomeColorMap.getBiomeKey(biomeId).toLowerCase();
        if (terrain.hasGeneratorForestCover()) {
            if (isWaterOrAridBiome(key) || key.contains("jagged_peaks") || key.contains("frozen")
                    || key.contains("stony_peaks") || key.contains("snowy_slopes")) {
                return 0.0f;
            }
            double fc = terrain.sampleGeneratorForestCover(wx, syBlock, wz);
            if (fc <= -0.18) {
                return 0.0f;
            }
            float targetCov = (float) Math.max(0.08, Math.min(0.78, (fc + 0.14) * 1.10));
            return sampleClusteredForestExcess(worldSeed, wx, wz, scaleXZ, lodLevel, targetCov);
        }
        BakedCacheStorage.BakedWorldData baked = this.bakedWorldData;
        float bakedSum = -1.0f;
        if (baked != null) {
            var entries = baked.biomeTreeEntries().get(biomeColorMap.getBiomeKey(biomeId));
            if (entries != null && !entries.isEmpty()) {
                float sum = 0.0f;
                for (var e : entries) {
                    sum += e.approxPerChunk();
                }
                bakedSum = sum;
            }
        }
        float targetCoverage = resolveCoarseTargetCoverage(key, bakedSum);
        if (targetCoverage <= 0.0f) {
            return 0.0f;
        }
        return sampleClusteredForestExcess(worldSeed, wx, wz, scaleXZ, lodLevel, targetCoverage);
    }

    public static float resolveCoarseTargetCoverage(String lowerBiomeKey, float bakedTreesPerChunk) {
        if (bakedTreesPerChunk >= 0.0f) {
            if (bakedTreesPerChunk >= 1.2f) {
                boolean ultraDense = lowerBiomeKey.contains("dark_forest") || lowerBiomeKey.contains("jungle");
                return ultraDense
                        ? Math.min(0.84f, 0.56f + bakedTreesPerChunk * 0.028f)
                        : Math.min(0.74f, 0.36f + bakedTreesPerChunk * 0.042f);
            }
            if (bakedTreesPerChunk >= 0.15f) {
                // Keep sparse biomes (savanna ~1.0/chunk, windswept, sparse_jungle, meadow) active past LOD2->LOD3
                return Math.min(0.36f, 0.10f + bakedTreesPerChunk * 0.22f);
            }
            // Fall through to biome heuristic when sandbox bake returned near-zero for custom-decorated forests
        }
        if (lowerBiomeKey.contains("dark_forest") || (lowerBiomeKey.contains("jungle") && !lowerBiomeKey.contains("sparse"))) {
            return 0.76f;
        }
        if (lowerBiomeKey.contains("forest") || lowerBiomeKey.contains("taiga") || lowerBiomeKey.contains("grove")
                || lowerBiomeKey.contains("cherry") || lowerBiomeKey.contains("alpine")) {
            return 0.60f;
        }
        if (lowerBiomeKey.contains("swamp") || lowerBiomeKey.contains("mangrove")) {
            return 0.42f;
        }
        if (lowerBiomeKey.contains("savanna") || lowerBiomeKey.contains("sparse_jungle")
                || lowerBiomeKey.contains("wooded") || lowerBiomeKey.contains("highlands")) {
            return 0.26f;
        }
        if (lowerBiomeKey.contains("meadow") || lowerBiomeKey.contains("windswept_hills")) {
            return 0.16f;
        }
        return 0.0f;
    }

    public static float sampleClusteredForestExcess(
            long seed,
            int wx,
            int wz,
            int scaleXZ,
            int lodLevel,
            float targetCoverage
    ) {
        if (targetCoverage <= 0.0f) {
            return 0.0f;
        }
        // World-space multi-scale value noise so groves and clearings line up across LOD1..LOD7 seams
        float grove = sampleValueNoise2D(seed, wx, wz, 28, ZeroLockPrng.TREE_SALT);
        float clump = sampleValueNoise2D(seed, wx, wz, 14, ZeroLockPrng.TREE_SALT ^ 0x9E3779B97F4A7C15L);
        float micro = ZeroLockPrng.nextFloat(ZeroLockPrng.hashCoords(
                seed, Math.floorDiv(wx, scaleXZ), Math.floorDiv(wz, scaleXZ), ZeroLockPrng.TREE_SALT ^ 0x517CC1B727220A95L));
        float field;
        if (targetCoverage < 0.38f) {
            // Sparse savannas/clearings use higher cell breakup so individual trees stay dotted across LOD2..LOD3
            float blended = grove * 0.34f + clump * 0.34f + micro * 0.32f;
            field = Math.max(0.0f, Math.min(1.0f, (blended - 0.18f) / 0.64f));
        } else {
            float blended = grove * 0.56f + clump * 0.44f;
            float stretched = Math.max(0.0f, Math.min(1.0f, (blended - 0.28f) / 0.44f));
            float jitter = (lodLevel >= 5) ? (micro - 0.5f) * 0.22f
                    : ((lodLevel == 3) ? (micro - 0.5f) * 0.19f : (micro - 0.5f) * 0.14f);
            field = Math.max(0.0f, Math.min(1.0f, stretched + jitter));
        }

        float threshold = 1.0f - targetCoverage;
        if (field <= threshold) {
            return 0.0f;
        }
        return (field - threshold) / Math.max(0.05f, targetCoverage);
    }

    private static float sampleValueNoise2D(long seed, int wx, int wz, int periodBlocks, long salt) {
        int gx0 = Math.floorDiv(wx, periodBlocks);
        int gz0 = Math.floorDiv(wz, periodBlocks);
        float tx = Math.floorMod(wx, periodBlocks) / (float) periodBlocks;
        float tz = Math.floorMod(wz, periodBlocks) / (float) periodBlocks;
        float sx = tx * tx * (3.0f - 2.0f * tx);
        float sz = tz * tz * (3.0f - 2.0f * tz);

        float v00 = ZeroLockPrng.nextFloat(ZeroLockPrng.hashCoords(seed, gx0, gz0, salt));
        float v10 = ZeroLockPrng.nextFloat(ZeroLockPrng.hashCoords(seed, gx0 + 1, gz0, salt));
        float v01 = ZeroLockPrng.nextFloat(ZeroLockPrng.hashCoords(seed, gx0, gz0 + 1, salt));
        float v11 = ZeroLockPrng.nextFloat(ZeroLockPrng.hashCoords(seed, gx0 + 1, gz0 + 1, salt));
        float nx0 = v00 + (v10 - v00) * sx;
        float nx1 = v01 + (v11 - v01) * sx;
        return nx0 + (nx1 - nx0) * sz;
    }

    private long pickCoarseTreeBlocks(int biomeId, int wx, int wz) {
        String key = biomeColorMap.getBiomeKey(biomeId).toLowerCase();
        int log = oakLogId;
        int leaves = oakLeavesId;
        if (key.contains("cherry")) {
            log = cherryLogId;
            leaves = cherryLeavesId;
        } else if (key.contains("birch")) {
            log = birchLogId;
            leaves = birchLeavesId;
        } else if (key.contains("dark_forest")) {
            log = darkOakLogId;
            leaves = darkOakLeavesId;
        } else if (key.contains("jungle") || key.contains("bamboo")) {
            log = jungleLogId;
            leaves = jungleLeavesId;
        } else if (key.contains("savanna")) {
            log = acaciaLogId;
            leaves = acaciaLeavesId;
        } else if (key.contains("taiga") || key.contains("grove") || key.contains("snowy")
                || key.contains("alpine") || key.contains("highlands") || key.contains("windswept")
                || biomeColorMap.getBaseTemperature(biomeId) < 0.35f) {
            log = spruceLogId;
            leaves = spruceLeavesId;
        } else if (key.contains("forest") || key.contains("meadow")) {
            float mix = ZeroLockPrng.nextFloat(ZeroLockPrng.hashCoords(
                    worldSeed, Math.floorDiv(wx, 8), Math.floorDiv(wz, 8), ZeroLockPrng.TREE_SALT ^ 0xA24BAED4963EE407L));
            if (mix < 0.28f) {
                log = birchLogId;
                leaves = birchLeavesId;
            }
        }
        return (((long) log) << 32) | (leaves & 0xFFFFFFFFL);
    }

    private static BakedTemplate buildFallbackTreeTemplate(int logId, int leavesId, int trunkHeight, int radius) {
        List<int[]> list = new ArrayList<>();
        for (int y = 0; y < trunkHeight; y++) {
            list.add(new int[]{0, y, 0, logId});
        }
        for (int dy = trunkHeight - 2; dy <= trunkHeight + 1; dy++) {
            int r = dy >= trunkHeight ? radius - 1 : radius;
            for (int dz = -r; dz <= r; dz++) {
                for (int dx = -r; dx <= r; dx++) {
                    if (Math.abs(dx) == r && Math.abs(dz) == r && dy >= trunkHeight) {
                        continue;
                    }
                    if (dx == 0 && dz == 0 && dy < trunkHeight) {
                        continue;
                    }
                    list.add(new int[]{dx, dy, dz, leavesId});
                }
            }
        }
        return BakedTemplate.fromBlocks(list);
    }
}

