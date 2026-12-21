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
import dev.seedgenlod.compat.origeon.OrigeonCompat;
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
    static final int SECTION_SY_MIN = -4; // Cover full Overworld depth down to bedrock (-64)

    final long worldSeed;
    final BlockPalette palette;
    final NoiseGraphCompiler.CompiledTerrainEvaluator terrain;
    final BiomeColorMap biomeColorMap;
    final VoxelVisualMapper visualMapper;

    @Nullable
    private volatile BakedCacheStorage.BakedWorldData bakedWorldData;

    final int stoneId;
    final int deepslateId;
    final int dirtId;
    final int grassBlockId;
    final int sandId;
    final int sandstoneId;
    final int gravelId;
    final int waterId;
    final int snowLayerId;
    final int snowBlockId;
    final int iceId;
    final int terracottaId;
    final int redSandId;
    final int myceliumId;
    final int podzolId;
    final int coarseDirtId;
    final int mudId;
    final int packedIceId;
    final int dirtPathId;
    final int orangeTerracottaId;
    final int yellowTerracottaId;
    final int brownTerracottaId;
    final int redTerracottaId;
    final int whiteTerracottaId;
    final int lightGrayTerracottaId;
    final int cobblestoneId;
    final int oakPlanksId;
    final int sprucePlanksId;
    final int darkOakPlanksId;
    final int bricksId;
    final int prismarineId;
    final int darkPrismarineId;
    final int shortGrassId;
    final int fernId;
    final int dandelionId;
    final int poppyId;
    final int mossBlockId;
    final int dripstoneBlockId;
    final int sculkId;
    final int clayId;
    final int lavaId;
    final int amethystBlockId;
    final int oakLogId;
    final int oakLeavesId;
    final int birchLogId;
    final int birchLeavesId;
    final int spruceLogId;
    final int spruceLeavesId;
    final int darkOakLogId;
    final int darkOakLeavesId;
    final int jungleLogId;
    final int jungleLeavesId;
    final int acaciaLogId;
    final int acaciaLeavesId;
    final int cherryLogId;
    final int cherryLeavesId;
    final int skyStoneId;

    final BakedTemplate fallbackOakTemplate;
    final BakedTemplate fallbackSpruceTemplate;
    private final MacroSurfaceClassifier surfaceClassifier;
    private final CoarseCaveCarver caveCarver;
    private final CoarseCanopyModel canopyModel;
    private final CoarseLodColumnGenerator coarseGenerator;
    private final DetailLodChunkGenerator detailGenerator;
    @Nullable
    private volatile ExactSeedTreePlacer exactTreePlacer;
    @Nullable
    private volatile ExactSeedStructurePlacer exactStructurePlacer;
    @Nullable
    private volatile StreamsReflowingRunner streamsReflowingRunner;
    @Nullable
    private volatile OrigeonCompat origeonCompat;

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
            @Nullable int[] blockIds,
            @Nullable byte[] blockLights,
            @Nullable byte[] skyLights
    ) {
        public GeneratedSectionData(int sy, int[] colors, long[] uvs) {
            this(sy, colors, uvs, null, null, null, null);
        }

        public GeneratedSectionData(int sy, int[] colors, long[] uvs, @Nullable int[] subBoxes) {
            this(sy, colors, uvs, subBoxes, null, null, null);
        }

        public GeneratedSectionData(
                int sy,
                int[] colors,
                long[] uvs,
                @Nullable int[] subBoxes,
                @Nullable int[] blockIds
        ) {
            this(sy, colors, uvs, subBoxes, blockIds, null, null);
        }

        public GeneratedSectionData(
                int sy,
                int[] colors,
                long[] uvs,
                @Nullable int[] subBoxes,
                @Nullable int[] blockIds,
                @Nullable byte[] blockLights
        ) {
            this(sy, colors, uvs, subBoxes, blockIds, blockLights, null);
        }
    }

    public record GeneratedLodColumn(
            int lodLevel,
            int sx,
            int sz,
            List<GeneratedSectionData> sections,
            Map<Long, List<RegionWorldGenLevel.OverhangBlock>> neighborOverhangs,
            boolean surfaceOnlyPass
    ) {
        public GeneratedLodColumn(int lodLevel, int sx, int sz, List<GeneratedSectionData> sections) {
            this(lodLevel, sx, sz, sections, Collections.emptyMap(), false);
        }

        public GeneratedLodColumn(
                int lodLevel,
                int sx,
                int sz,
                List<GeneratedSectionData> sections,
                Map<Long, List<RegionWorldGenLevel.OverhangBlock>> neighborOverhangs
        ) {
            this(lodLevel, sx, sz, sections, neighborOverhangs, false);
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

        this.fallbackOakTemplate = CoarseCanopyModel.buildFallbackTreeTemplate(oakLogId, oakLeavesId, 5, 2);
        this.fallbackSpruceTemplate = CoarseCanopyModel.buildFallbackTreeTemplate(spruceLogId, spruceLeavesId, 7, 2);
        this.surfaceClassifier = new MacroSurfaceClassifier(this);
        this.caveCarver = new CoarseCaveCarver(this);
        this.canopyModel = new CoarseCanopyModel(this);
        this.coarseGenerator = new CoarseLodColumnGenerator(this, surfaceClassifier, caveCarver, canopyModel);
        this.detailGenerator = new DetailLodChunkGenerator(this, surfaceClassifier, caveCarver);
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

        this.fallbackOakTemplate = CoarseCanopyModel.buildFallbackTreeTemplate(oakLogId, oakLeavesId, 5, 2);
        this.fallbackSpruceTemplate = CoarseCanopyModel.buildFallbackTreeTemplate(spruceLogId, spruceLeavesId, 7, 2);
        this.surfaceClassifier = new MacroSurfaceClassifier(this);
        this.caveCarver = new CoarseCaveCarver(this);
        this.canopyModel = new CoarseCanopyModel(this);
        this.coarseGenerator = new CoarseLodColumnGenerator(this, surfaceClassifier, caveCarver, canopyModel);
        this.detailGenerator = new DetailLodChunkGenerator(this, surfaceClassifier, caveCarver);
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

    @Nullable
    BakedCacheStorage.BakedWorldData getBakedWorldData() {
        return bakedWorldData;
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

    @Nullable
    public OrigeonCompat getOrigeonCompat() {
        return origeonCompat;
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

    public void setOrigeonCompat(@Nullable OrigeonCompat origeonCompat) {
        this.origeonCompat = origeonCompat;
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

    /**
     * Generates a coarse LOD column (N = 2..128) directly using compiled heightmap + biome sampling.
     * Evaluates chunk-accurate SurfaceRules on LOD1..LOD2 without 16x16 chunk-wrap aliasing.
     */
    public GeneratedLodColumn generateCoarseColumn(int lodLevel, int sx, int sz) {
        return coarseGenerator.generateCoarseColumn(lodLevel, sx, sz);
    }

    /**
     * Progressive LOD0 generation pass mode:
     * <ul>
     *   <li>{@link #SURFACE_ONLY}: Pass 1 — fast surface terrain, SurfaceRules, water/ice, and snow cap only.</li>
     *   <li>{@link #SURFACE_FEATURES}: Pass 2 (surface) — structures, trees, streams, boulders, and flora without deep caves.</li>
     *   <li>{@link #FULL_WITH_CAVES}: Pass 2 (underground) — full surface features plus 3D caves and sparse cavity extraction.</li>
     * </ul>
     */
    public enum DetailPassMode {
        SURFACE_ONLY,
        SURFACE_FEATURES,
        FULL_WITH_CAVES
    }

    /**
     * Generates a high-detail N=1 (lodLevel=0) chunk using a single NoiseChunk for 256 heights + SurfaceRules,
     * Surface Shell cave slicing, seed-exact PlacedFeature trees, and FreezeTopLayer snow plates.
     */
    public GeneratedLodColumn generateDetailChunk(int cx, int cz) {
        return generateDetailChunk(cx, cz, DetailPassMode.FULL_WITH_CAVES);
    }

    /**
     * Fast autonomous LOD0 generator using compiled heights + SurfaceRules + optional shell slicing + trees.
     * When {@code fastSurfaceOnly} is true, runs surface features without 3D deep cave density queries.
     */
    public GeneratedLodColumn generateDetailChunk(int cx, int cz, boolean fastSurfaceOnly) {
        return generateDetailChunk(
                cx,
                cz,
                fastSurfaceOnly ? DetailPassMode.SURFACE_FEATURES : DetailPassMode.FULL_WITH_CAVES
        );
    }

    /**
     * Generates an autonomous LOD0 chunk at the requested {@link DetailPassMode} pass.
     */
    public GeneratedLodColumn generateDetailChunk(int cx, int cz, DetailPassMode passMode) {
        return detailGenerator.generateDetailChunk(cx, cz, passMode);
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

    public int chooseMacroSurfaceBlockId(int biomeId, int wx, int y, int wz, int seaLevel, float slopePerBlock) {
        return surfaceClassifier.chooseMacroSurfaceBlockId(biomeId, wx, y, wz, seaLevel, slopePerBlock);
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
        return MacroSurfaceClassifier.classifyMacroSurface(
                worldSeed, key, baseTemperature, wx, y, wz, seaLevel, slopePerBlock);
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
        return MacroSurfaceClassifier.selectBadlandsTerracottaStratum(y, bandOffset, regularTerracotta,
                orangeTerracotta, yellowTerracotta, brownTerracotta, redTerracotta, whiteTerracotta, lightGrayTerracotta);
    }

    public static int computeDetailShellMinY(int sy, int minNeighbor8, boolean fastSurfaceOnly) {
        return CoarseCaveCarver.computeDetailShellMinY(sy, minNeighbor8, fastSurfaceOnly);
    }

    @FunctionalInterface
    public interface CavityVoxelSink {
        void emit(int lx, int wy, int lz, int cellGx, int cellGy, int cellGz, boolean isFloorCap);
    }

    public static int extractSparseCavityGrid(
            double[] corners5xNy5,
            int ny,
            int baseY,
            int[] colFillFloorY,
            CavityVoxelSink sink
    ) {
        return CoarseCaveCarver.extractSparseCavityGrid(corners5xNy5, ny, baseY, colFillFloorY, sink);
    }

    public static int extractSparseCavityGrid(
            double[] corners,
            int gridSpan,
            int ny,
            int baseY,
            int[] colFillFloorY,
            CavityVoxelSink sink
    ) {
        return CoarseCaveCarver.extractSparseCavityGrid(corners, gridSpan, ny, baseY, colFillFloorY, sink);
    }

    public static int computeLod3CanopyVoxelHeight(float excess, float crownHash) {
        return CoarseCanopyModel.computeLod3CanopyVoxelHeight(excess, crownHash);
    }

    public static int computeLod4CanopyVoxelHeight(float excess, float crownHash) {
        return CoarseCanopyModel.computeLod4CanopyVoxelHeight(excess, crownHash);
    }

    public static int blendForestCarpetSrgb(int groundColor, int leafColor, float excess) {
        return CoarseCanopyModel.blendForestCarpetSrgb(groundColor, leafColor, excess);
    }

    public static int computeCoarseCanopyLayers(int lodLevel, int scaleY) {
        return CoarseCanopyModel.computeCoarseCanopyLayers(lodLevel, scaleY);
    }

    public static float resolveCoarseTargetCoverage(String lowerBiomeKey, float bakedTreesPerChunk) {
        return CoarseCanopyModel.resolveCoarseTargetCoverage(lowerBiomeKey, bakedTreesPerChunk);
    }

    public static float sampleClusteredForestExcess(
            long seed,
            int wx,
            int wz,
            int scaleXZ,
            int lodLevel,
            float targetCoverage
    ) {
        return CoarseCanopyModel.sampleClusteredForestExcess(seed, wx, wz, scaleXZ, lodLevel, targetCoverage);
    }
}

