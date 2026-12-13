package dev.seedgenlod.worldgen;

import dev.seedgenlod.Config;
import dev.seedgenlod.bake.BakedCacheStorage;
import dev.seedgenlod.bake.BakedTemplate;
import dev.seedgenlod.bake.NoiseGraphCompiler;
import dev.seedgenlod.compat.streamsreflowing.StreamsReflowingRunner;
import dev.seedgenlod.lod.LodSection;
import dev.seedgenlod.visual.BlockPalette;
import dev.seedgenlod.worldgen.context.RegionWorldGenLevel;
import dev.seedgenlod.worldgen.context.VoxelRegionContext;
import dev.seedgenlod.worldgen.context.ZeroLockPrng;
import dev.seedgenlod.worldgen.structures.ExactSeedStructurePlacer;
import dev.seedgenlod.worldgen.trees.ExactSeedTreePlacer;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.StructureStart;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Generates high-detail autonomous N=1 (lodLevel=0) chunks using compiled heights,
 * SurfaceRules, sparse 3D cavity slicing, exact or zero-lock trees, structures,
 * ground flora, and cold snow caps.
 */
final class DetailLodChunkGenerator {
    private static final int MAX_POOLED_SECTION_ARRAYS = 48;

    private static final class DetailChunkScratch {
        final int[] biomeIds = new int[256];
        final int[] resolvedTopBlocks = new int[256];
        final int[] colFillFloorY = new int[256];
        final boolean[] gradedColumns = new boolean[256];
        final Int2ObjectOpenHashMap<int[]> blockSections = new Int2ObjectOpenHashMap<>(16);
        final Int2ObjectOpenHashMap<int[]> biomeSections = new Int2ObjectOpenHashMap<>(16);
        final Int2ObjectOpenHashMap<long[]> caveShellMask = new Int2ObjectOpenHashMap<>(16);
        final java.util.ArrayDeque<int[]> int4096Pool = new java.util.ArrayDeque<>(32);
        final java.util.ArrayDeque<long[]> long64Pool = new java.util.ArrayDeque<>(16);

        int[] borrowSectionInts() {
            int[] arr = int4096Pool.pollLast();
            if (arr != null) {
                java.util.Arrays.fill(arr, 0);
                return arr;
            }
            return new int[LodSection.VOLUME];
        }

        long[] borrowMaskLongs() {
            long[] arr = long64Pool.pollLast();
            if (arr != null) {
                java.util.Arrays.fill(arr, 0L);
                return arr;
            }
            return new long[64];
        }

        void recycleAndClear() {
            for (int[] arr : blockSections.values()) {
                if (int4096Pool.size() < MAX_POOLED_SECTION_ARRAYS) {
                    int4096Pool.addLast(arr);
                }
            }
            blockSections.clear();
            for (int[] arr : biomeSections.values()) {
                if (int4096Pool.size() < MAX_POOLED_SECTION_ARRAYS) {
                    int4096Pool.addLast(arr);
                }
            }
            biomeSections.clear();
            for (long[] bits : caveShellMask.values()) {
                if (long64Pool.size() < 24) {
                    long64Pool.addLast(bits);
                }
            }
            caveShellMask.clear();
        }
    }

    private static final ThreadLocal<DetailChunkScratch> SCRATCH = ThreadLocal.withInitial(DetailChunkScratch::new);

    static int[] borrowSectionInts() {
        return SCRATCH.get().borrowSectionInts();
    }

    static long[] borrowMaskLongs() {
        return SCRATCH.get().borrowMaskLongs();
    }

    private final AutonomousWorldGenEngine engine;
    private final MacroSurfaceClassifier surfaceClassifier;
    private final CoarseCaveCarver caveCarver;

    DetailLodChunkGenerator(
            AutonomousWorldGenEngine engine,
            MacroSurfaceClassifier surfaceClassifier,
            CoarseCaveCarver caveCarver
    ) {
        this.engine = engine;
        this.surfaceClassifier = surfaceClassifier;
        this.caveCarver = caveCarver;
    }

    AutonomousWorldGenEngine.GeneratedLodColumn generateDetailChunk(
            int cx,
            int cz,
            AutonomousWorldGenEngine.DetailPassMode passMode
    ) {
        boolean surfaceOnly = passMode == AutonomousWorldGenEngine.DetailPassMode.SURFACE_ONLY;
        boolean allowDeepCaves = passMode == AutonomousWorldGenEngine.DetailPassMode.FULL_WITH_CAVES;
        var terrain = engine.terrain;
        var palette = engine.palette;
        var visualMapper = engine.visualMapper;

        int seaLevel = terrain.getSeaLevel();
        int baseWx = cx * 16;
        int baseWz = cz * 16;

        NoiseGraphCompiler.ChunkTerrainSession chunkSession = terrain.openChunkSession(cx, cz);
        int[] surfaceYs = chunkSession != null ? chunkSession.surfaceYs() : terrain.getOrComputeChunkHeights(cx, cz);
        NoiseGraphCompiler.SurfaceRuleSession surfaceSession = chunkSession != null ? chunkSession.surfaceSession() : null;

        ExactSeedStructurePlacer structurePlacer = surfaceOnly ? null : engine.getExactStructurePlacer();
        List<StructureStart> overlappingStarts = (structurePlacer != null)
                ? structurePlacer.collectOverlappingStarts(cx, cz)
                : Collections.emptyList();
        DetailChunkScratch scratch = SCRATCH.get();
        Int2ObjectOpenHashMap<int[]> blockSections = scratch.blockSections;
        Int2ObjectOpenHashMap<int[]> biomeSections = scratch.biomeSections;
        blockSections.clear();
        biomeSections.clear();
        scratch.caveShellMask.clear();
        try {
        int chunkStructFloorY = Integer.MAX_VALUE;
        boolean[] gradedColumns = null;
        if (!overlappingStarts.isEmpty()) {
            surfaceYs = surfaceYs.clone();
            gradedColumns = scratch.gradedColumns;
            java.util.Arrays.fill(gradedColumns, false);
            chunkStructFloorY = MacroSurfaceClassifier.applyStructureTerrainGradingAndComputeFloorY(
                    overlappingStarts, baseWx, baseWz, surfaceYs, gradedColumns
            );
        }

        int[] biomeIds = scratch.biomeIds;
        for (int lz = 0; lz < 16; lz++) {
            int wz = baseWz + lz;
            for (int lx = 0; lx < 16; lx++) {
                int wx = baseWx + lx;
                int idx = (lz << 4) | lx;
                biomeIds[idx] = terrain.sampleBiomeId(wx, surfaceYs[idx], wz);
            }
        }

        int waterTopBlockY = seaLevel - 1;
        int[] resolvedTopBlocks = scratch.resolvedTopBlocks;

        // Cached 1-NoiseChunk-per-chunk neighbor heights prevent vertical cliff sky slits along chunk edges
        int[] leftChunkYs = terrain.getOrComputeChunkHeights(cx - 1, cz);
        int[] rightChunkYs = terrain.getOrComputeChunkHeights(cx + 1, cz);
        int[] upChunkYs = terrain.getOrComputeChunkHeights(cx, cz - 1);
        int[] downChunkYs = terrain.getOrComputeChunkHeights(cx, cz + 1);
        int[] colFillFloorY = scratch.colFillFloorY;
        int maxFillFloorY = AutonomousWorldGenEngine.SECTION_SY_MIN * 16;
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

                // Vertical block faces only ever adjoin the 4 cardinal neighbors; avoiding diagonal
                // sampleSurfaceY prevents 4 extra cross-chunk height builds per generated chunk.
                int minNeighbor = Math.min(sy, Math.min(Math.min(hLeft, hRight), Math.min(hUp, hDown)));
                float slope = Math.max(Math.max(Math.abs(sy - hLeft), Math.abs(sy - hRight)),
                        Math.max(Math.abs(sy - hUp), Math.abs(sy - hDown)));

                int bId = biomeIds[colIdx];
                int fallbackTop = surfaceClassifier.chooseTopBlockId(bId, sy, seaLevel, slope);
                int fallbackSub = surfaceClassifier.chooseSubsurfaceBlockId(bId, sy, seaLevel, slope);
                int shellMinY = CoarseCaveCarver.computeDetailShellMinY(sy, minNeighbor, !allowDeepCaves);
                int fillFloorY = !allowDeepCaves
                        ? shellMinY
                        : Math.max(AutonomousWorldGenEngine.SECTION_SY_MIN * 16, shellMinY - 2);
                if (chunkStructFloorY != Integer.MAX_VALUE) {
                    int structColFloorY = Math.max(AutonomousWorldGenEngine.SECTION_SY_MIN * 16, Math.min(sy - 20, chunkStructFloorY));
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
                int maxSolidCoverBeforeAir = 0;
                boolean isGradedColumn = gradedColumns != null && gradedColumns[colIdx];
                for (int y = columnMaxY; y >= fillFloorY; y--) {
                    int blockId;
                    if (y > sy) {
                        stoneDepthAbove = 0;
                        boolean freezeWater = (y == waterTopBlockY)
                                && (terrain.shouldSnowAt(wx, seaLevel, wz) || surfaceClassifier.isColdBiome(bId, sy));
                        blockId = freezeWater ? engine.iceId : engine.waterId;
                    } else if (!allowDeepCaves || isGradedColumn || y < shellMinY) {
                        stoneDepthAbove++;
                        if (surfaceSession != null) {
                            int ruleId = surfaceSession.sampleBlockId(wx, y, wz, stoneDepthAbove, 64, waterHeight);
                            blockId = ruleId >= 0 ? ruleId : (y == sy ? fallbackTop : (y >= sy - 3 ? fallbackSub : (y < 0 ? engine.deepslateId : engine.stoneId)));
                        } else {
                            blockId = (y == sy) ? fallbackTop : (y >= sy - 3 ? fallbackSub : (y < 0 ? engine.deepslateId : engine.stoneId));
                        }
                        if (y == sy && blockId != BlockPalette.AIR_ID) {
                            resolvedTopBlock = blockId;
                        }
                    } else {
                        int densityBlock = terrain.sampleShellVoxel(wx, y, wz, sy);
                        if (densityBlock == BlockPalette.AIR_ID || densityBlock == engine.waterId) {
                            if (maxSolidCoverBeforeAir >= 4) {
                                seenAirBelowSurface = true;
                            }
                            stoneDepthAbove = 0;
                            blockId = densityBlock;
                        } else {
                            stoneDepthAbove++;
                            if (!seenAirBelowSurface && stoneDepthAbove > maxSolidCoverBeforeAir) {
                                maxSolidCoverBeforeAir = stoneDepthAbove;
                            }
                            if (surfaceSession != null && y >= sy - 16) {
                                int ruleId = surfaceSession.sampleBlockId(wx, y, wz, stoneDepthAbove, 64, waterHeight);
                                blockId = ruleId >= 0 ? ruleId : (y < 0 ? engine.deepslateId : engine.stoneId);
                            } else if (!seenAirBelowSurface && y == sy) {
                                blockId = fallbackTop;
                            } else if (!seenAirBelowSurface && y >= sy - 3) {
                                blockId = fallbackSub;
                            } else {
                                blockId = y < 0 ? engine.deepslateId : engine.stoneId;
                            }
                            if (y == sy && blockId != BlockPalette.AIR_ID) {
                                resolvedTopBlock = blockId;
                            }
                        }
                    }

                    if (blockId != BlockPalette.AIR_ID) {
                        CoarseCaveCarver.setVoxel(blockSections, biomeSections, lx, y, lz, blockId, bId);
                        if (seenAirBelowSurface && y >= shellMinY && blockId != engine.waterId && y < sy - 4) {
                            if (caveShellMask == null) {
                                caveShellMask = scratch.caveShellMask;
                            }
                            CoarseCaveCarver.markCaveShellBit(caveShellMask, lx, y, lz);
                        }
                    }
                }
                resolvedTopBlocks[colIdx] = resolvedTopBlock;
            }
        }

        // Stage 8.6: 4x8x4 sparse trilinear cavity-shell extraction for colossal underground caverns
        boolean enableCaves = allowDeepCaves && terrain.has3dDensity()
                && (!Config.SPEC.isLoaded() || Config.ENABLE_LOD_CAVES.get());
        if (enableCaves && maxFillFloorY > AutonomousWorldGenEngine.SECTION_SY_MIN * 16 + 8) {
            if (caveShellMask == null) {
                caveShellMask = scratch.caveShellMask;
            }
            caveCarver.extractChunkSparseCavityShell(
                    baseWx, baseWz, maxFillFloorY, colFillFloorY, blockSections, biomeSections, caveShellMask
            );
        }

        // Unified chunk decoration pipeline (skipped in Pass 1 SURFACE_ONLY)
        Map<Long, List<RegionWorldGenLevel.OverhangBlock>> neighborOverhangs;
        if (surfaceOnly) {
            neighborOverhangs = Collections.emptyMap();
        } else {
            ExactSeedTreePlacer treePlacer = engine.getExactTreePlacer();
            StreamsReflowingRunner streamsRunner = engine.getStreamsReflowingRunner();
            if (treePlacer != null) {
                VoxelRegionContext ctx = treePlacer.createContext(
                        cx, cz, seaLevel, surfaceYs, biomeIds, blockSections, biomeSections
                );
                ctx.setColFillFloorY(colFillFloorY);
                if (streamsRunner != null) {
                    streamsRunner.runPreStructureSteps(
                            ctx.getGenLevel(), cx, cz, surfaceYs, ctx.getRandom(), ctx.getDecorationSeed()
                    );
                }
                if (structurePlacer != null && !overlappingStarts.isEmpty()) {
                    structurePlacer.placeSurfaceStructures(ctx.getGenLevel(), cx, cz, overlappingStarts);
                }
                treePlacer.placeVisualFeaturesOn(ctx, cx, cz, allowDeepCaves);
                if (streamsRunner != null) {
                    streamsRunner.runPostDecorationSteps(
                            ctx.getGenLevel(), cx, cz, surfaceYs, ctx.getRandom(), ctx.getDecorationSeed()
                    );
                }
                neighborOverhangs = ctx.getGenLevel().exportNeighborOverhangs();
            } else {
                placeZeroLockTrees(cx, cz, seaLevel, surfaceYs, biomeIds, blockSections, biomeSections);
                neighborOverhangs = Collections.emptyMap();
            }
        }

        // Step 10 (TOP_LAYER_MODIFICATION) + ground flora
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

                    int minScanSec = Math.max(AutonomousWorldGenEngine.SECTION_SY_MIN, (sy >> 4) - 1);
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
                            if (id == BlockPalette.AIR_ID || id == engine.snowLayerId) {
                                continue;
                            }
                            if (palette.isOccluding(id) || id == engine.waterId || id == engine.iceId
                                    || palette.toBlockState(id).is(BlockTags.LEAVES)) {
                                highestSolidY = (secY << 4) | ly;
                                highestId = id;
                                break outerScan;
                            }
                        }
                    }

                    if (highestSolidY >= seaLevel - 1
                            && !palette.isWaterTinted(highestId) && highestId != engine.iceId && highestId != engine.snowLayerId
                            && terrain.shouldSnowAt(wx, highestSolidY + 1, wz)) {
                        if (CoarseCaveCarver.getVoxel(blockSections, lx, highestSolidY + 1, lz) == BlockPalette.AIR_ID) {
                            CoarseCaveCarver.setVoxel(blockSections, biomeSections, lx, highestSolidY + 1, lz, engine.snowLayerId, bId);
                        }
                    } else if (!surfaceOnly && sy >= seaLevel && resolvedTop == engine.grassBlockId && highestSolidY == sy
                            && CoarseCaveCarver.getVoxel(blockSections, lx, sy + 1, lz) == BlockPalette.AIR_ID) {
                        int decorId = surfaceClassifier.pickGroundDetail(bId, wx, wz, sy, resolvedTop);
                        if (decorId != BlockPalette.AIR_ID) {
                            CoarseCaveCarver.setVoxel(blockSections, biomeSections, lx, sy + 1, lz, decorId, bId);
                        }
                    }
                }
            }
        }

        // Convert ID sections into culled colored/UV LodSection payloads
        List<AutonomousWorldGenEngine.GeneratedSectionData> resultSections = new ArrayList<>(blockSections.size());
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
            if (anyVisible) {
                resultSections.add(new AutonomousWorldGenEngine.GeneratedSectionData(secY, colors, uvs, subBoxes, blockIds));
            }
        }
        return new AutonomousWorldGenEngine.GeneratedLodColumn(0, cx, cz, resultSections, neighborOverhangs);
        } finally {
            scratch.recycleAndClear();
        }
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

        BakedCacheStorage.BakedWorldData baked = engine.getBakedWorldData();

        for (int ncz = cz - 1; ncz <= cz + 1; ncz++) {
            for (int ncx = cx - 1; ncx <= cx + 1; ncx++) {
                long chunkRand = ZeroLockPrng.hashCoords(engine.worldSeed, ncx, ncz, ZeroLockPrng.TREE_SALT);
                int centerProbeX = ncx * 16 + 8;
                int centerProbeZ = ncz * 16 + 8;
                int centerBiomeId = (ncx == cx && ncz == cz)
                        ? centerBiomeIds[8 * 16 + 8]
                        : engine.terrain.sampleBiomeId(centerProbeX, seaLevel + 8, centerProbeZ);

                String biomeKey = engine.biomeColorMap.getBiomeKey(centerBiomeId);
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

                    BakedTemplate tmpl = pickTreeTemplate(baked, entries, centerBiomeId, stepSeed);
                    if (tmpl == null || tmpl.blockCount() == 0) {
                        continue;
                    }
                    if (tx + tmpl.maxX < chunkMinX || tx + tmpl.minX > chunkMaxX
                            || tz + tmpl.maxZ < chunkMinZ || tz + tmpl.minZ > chunkMaxZ) {
                        continue;
                    }

                    int rootY = (ncx == cx && ncz == cz)
                            ? centerSurfaceYs[(lz << 4) | lx]
                            : engine.terrain.sampleSurfaceY(tx, tz);
                    if (rootY < seaLevel || rootY > engine.terrain.getMaxY() - 24) {
                        continue;
                    }

                    int localBiomeId = (ncx == cx && ncz == cz)
                            ? centerBiomeIds[(lz << 4) | lx]
                            : centerBiomeId;
                    String localBiomeKey = engine.biomeColorMap.getBiomeKey(localBiomeId);
                    if (CoarseCanopyModel.isWaterOrAridBiome(localBiomeKey)) {
                        continue;
                    }
                    List<BakedCacheStorage.BiomeFeatureEntry> localEntries =
                            baked != null ? baked.biomeTreeEntries().get(localBiomeKey) : entries;
                    if (!localBiomeKey.equals(biomeKey) && (localEntries == null || localEntries.isEmpty())) {
                        continue;
                    }
                    BakedTemplate localTmpl = (!localBiomeKey.equals(biomeKey))
                            ? pickTreeTemplate(baked, localEntries, localBiomeId, stepSeed)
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
                        if (wy < AutonomousWorldGenEngine.SECTION_SY_MIN * 16 || wy > engine.terrain.getMaxY()) {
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

    private static int resolveTreeAttempts(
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
        return engine.biomeColorMap.getBaseTemperature(biomeId) < 0.35f
                ? engine.fallbackSpruceTemplate
                : engine.fallbackOakTemplate;
    }

    private void setTreeVoxel(
            Int2ObjectOpenHashMap<int[]> blockSections,
            Int2ObjectOpenHashMap<int[]> biomeSections,
            int lx, int wy, int lz,
            int blockId, int biomeId
    ) {
        int sy = wy >> 4;
        if (sy < AutonomousWorldGenEngine.SECTION_SY_MIN) {
            return;
        }
        int[] blocks = blockSections.get(sy);
        int[] biomes = biomeSections.get(sy);
        if (blocks == null) {
            blocks = borrowSectionInts();
            biomes = borrowSectionInts();
            blockSections.put(sy, blocks);
            biomeSections.put(sy, biomes);
        }
        int idx = LodSection.index(lx, wy & 15, lz);
        int existing = blocks[idx];
        // Preserve solid ground or existing trunks when pasting leaf canopies
        if (existing != BlockPalette.AIR_ID && engine.palette.isOccluding(existing) && !engine.palette.isOccluding(blockId)) {
            return;
        }
        if (existing != BlockPalette.AIR_ID && isLog(existing) && !isLog(blockId)) {
            return;
        }
        blocks[idx] = blockId;
        biomes[idx] = biomeId;
    }

    private boolean isLog(int blockId) {
        BlockState state = engine.palette.toBlockState(blockId);
        return state.is(BlockTags.LOGS);
    }
}

