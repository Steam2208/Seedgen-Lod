package dev.seedgenlod.worldgen;

import dev.seedgenlod.bake.NoiseGraphCompiler;
import dev.seedgenlod.compat.origeon.OrigeonCompat;
import dev.seedgenlod.compat.streamsreflowing.StreamsReflowingRunner;
import dev.seedgenlod.lod.LodSection;
import dev.seedgenlod.lod.LodVoxelDownsampler;
import dev.seedgenlod.visual.BlockPalette;
import dev.seedgenlod.worldgen.context.RegionWorldGenLevel;
import dev.seedgenlod.worldgen.context.VoxelRegionContext;
import dev.seedgenlod.worldgen.structures.ExactSeedStructurePlacer;
import dev.seedgenlod.worldgen.trees.ExactSeedTreePlacer;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.levelgen.structure.StructureStart;

import javax.annotation.Nullable;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Generates seed-exact LOD1 visual features (trees, vegetation, streams, and structures) across
 * the 2x2 chunk quad backing a single LOD1 column and downsamples them with LOD0->LOD1 rules
 * so 1x1 trunks and cross flora transitions match LOD0 smoothly without stumps or noise blobs.
 */
final class Lod1ExactFeatureOverlay {
    final int[] colMinVY = new int[256];
    final int[] colMaxVY = new int[256];
    final Int2ObjectOpenHashMap<int[]> colorSections = new Int2ObjectOpenHashMap<>(8);
    final Int2ObjectOpenHashMap<long[]> uvSections = new Int2ObjectOpenHashMap<>(8);
    @Nullable
    Int2ObjectOpenHashMap<int[]> waterSubSections;
    int minReachVY = Integer.MAX_VALUE;
    int maxReachVY = Integer.MIN_VALUE;

    private Lod1ExactFeatureOverlay() {
        Arrays.fill(colMinVY, Integer.MAX_VALUE);
        Arrays.fill(colMaxVY, Integer.MIN_VALUE);
    }

    static Lod1ExactFeatureOverlay build(
            AutonomousWorldGenEngine engine,
            ExactSeedTreePlacer treePlacer,
            @Nullable ExactSeedStructurePlacer structurePlacer,
            @Nullable StreamsReflowingRunner streamsRunner,
            int sx,
            int sz,
            int seaLevel,
            int[] coarseTopBlockIds,
            int[] coarseSubBlockIds,
            int[] coarseCliffBlockIds,
            int[] coarseTopVys
    ) {
        Lod1ExactFeatureOverlay overlay = new Lod1ExactFeatureOverlay();
        NoiseGraphCompiler.CompiledTerrainEvaluator terrain = engine.terrain;
        BlockPalette palette = engine.getPalette();
        AutonomousWorldGenEngine.VoxelVisualMapper visualMapper = engine.visualMapper;
        int baseCx = sx << 1;
        int baseCz = sz << 1;
        int minBuildY = terrain.getMinY();
        int minSectionY = Math.floorDiv(minBuildY, 16);

        @SuppressWarnings("unchecked")
        Int2ObjectOpenHashMap<int[]>[] quadBlocks = new Int2ObjectOpenHashMap[4];
        @SuppressWarnings("unchecked")
        Int2ObjectOpenHashMap<int[]>[] quadBiomes = new Int2ObjectOpenHashMap[4];
        int[][] quadBoxMinFloorY = new int[4][64];
        @SuppressWarnings("unchecked")
        Map<Long, List<RegionWorldGenLevel.OverhangBlock>>[] quadOverhangs = new Map[4];
        OrigeonCompat origeon = engine.getOrigeonCompat();
        boolean useOrigeon = origeon != null && origeon.isAvailable();
        int origeonLavaId = useOrigeon ? origeon.getLavaId() : BlockPalette.AIR_ID;
        OrigeonCompat.ColumnProbe origeonProbe = useOrigeon ? new OrigeonCompat.ColumnProbe() : null;
        int maxBuildY = terrain.getMaxY();

        try {
        for (int subZ = 0; subZ < 2; subZ++) {
            for (int subX = 0; subX < 2; subX++) {
                int qIdx = (subZ << 1) | subX;
                int cx = baseCx + subX;
                int cz = baseCz + subZ;
                int baseWx = cx << 4;
                int baseWz = cz << 4;

                int[] chunkSurfaceYs = terrain.getOrComputeChunkHeights(cx, cz);
                List<StructureStart> overlappingStarts = (structurePlacer != null)
                        ? structurePlacer.collectOverlappingStarts(cx, cz)
                        : Collections.emptyList();
                if (!overlappingStarts.isEmpty()) {
                    chunkSurfaceYs = chunkSurfaceYs.clone();
                    boolean[] graded = new boolean[256];
                    MacroSurfaceClassifier.applyStructureTerrainGradingAndComputeFloorY(
                            overlappingStarts, baseWx, baseWz, chunkSurfaceYs, graded);
                }

                int[] chunkBiomeIds = new int[256];
                int[] chunkWaterTops = new int[256];
                boolean[] chunkOrigeonLava = useOrigeon ? new boolean[256] : null;
                int[] chunkOrigeonTerraceTop = useOrigeon ? new int[256] : null;
                int[] chunkOrigeonSpanCount = useOrigeon ? new int[256] : null;
                int[][] chunkOrigeonSpanLo = useOrigeon ? new int[256][] : null;
                int[][] chunkOrigeonSpanHi = useOrigeon ? new int[256][] : null;
                byte[][] chunkOrigeonSpanKind = useOrigeon ? new byte[256][] : null;
                for (int lz = 0; lz < 16; lz++) {
                    int wz = baseWz + lz;
                    for (int lx = 0; lx < 16; lx++) {
                        int colIdx = (lz << 4) | lx;
                        int sy = chunkSurfaceYs[colIdx];
                        int wx = baseWx + lx;
                        chunkBiomeIds[colIdx] = terrain.sampleBiomeId(wx, sy, wz);
                        int wTop = terrain.resolveEffectiveWaterTopY(wx, sy, wz);
                        if (useOrigeon && origeon.sampleColumn(wx, wz, sy, false, origeonProbe)) {
                            int clampedFluidTopY = Math.min(maxBuildY, origeonProbe.fluidTopY);
                            if (clampedFluidTopY > wTop) {
                                wTop = clampedFluidTopY;
                                chunkOrigeonLava[colIdx] = origeonProbe.isLava;
                            } else if (origeonProbe.isLava && clampedFluidTopY > sy && clampedFluidTopY == wTop) {
                                chunkOrigeonLava[colIdx] = true;
                            }
                            if (origeonProbe.isTerraceOverride && origeonProbe.overrideTopBlockId > 0) {
                                chunkOrigeonTerraceTop[colIdx] = origeonProbe.overrideTopBlockId;
                            }
                            if (origeonProbe.spanCount > 0
                                    && origeonProbe.spanLo != null
                                    && origeonProbe.spanHi != null
                                    && origeonProbe.spanKind != null) {
                                chunkOrigeonSpanCount[colIdx] = origeonProbe.spanCount;
                                chunkOrigeonSpanLo[colIdx] = origeonProbe.spanLo;
                                chunkOrigeonSpanHi[colIdx] = origeonProbe.spanHi;
                                chunkOrigeonSpanKind[colIdx] = origeonProbe.spanKind;
                            }
                        }
                        chunkWaterTops[colIdx] = wTop;
                    }
                }

                int[] boxMinFloorY = quadBoxMinFloorY[qIdx];
                int[] colFillFloorY = new int[256];
                for (int bz = 0; bz < 8; bz++) {
                    for (int bx = 0; bx < 8; bx++) {
                        int c00 = ((bz * 2) << 4) | (bx * 2);
                        int c10 = c00 + 1;
                        int c01 = c00 + 16;
                        int c11 = c01 + 1;
                        int minSy = Math.min(
                                Math.min(chunkSurfaceYs[c00], chunkSurfaceYs[c10]),
                                Math.min(chunkSurfaceYs[c01], chunkSurfaceYs[c11])
                        );
                        int lodCellIdx = ((subZ * 8 + bz) << 4) | (subX * 8 + bx);
                        int rawFloorY = Math.min(minSy - 2, coarseTopVys[lodCellIdx] * 2);
                        int floorY = Math.max(minBuildY, rawFloorY & ~1);
                        boxMinFloorY[(bz << 3) | bx] = floorY;
                    }
                }

                // Extend LOD1 overlay floor beneath StreamsReflowing riverbeds & banks so carved channels are not clipped
                if (streamsRunner != null && streamsRunner.hasRiverEngineBridge()
                        && streamsRunner.isAreaReadyOrRequest(
                                dev.seedgenlod.lod.LodWorldPyramid.packKey(1, sx, 0, sz),
                                baseWx + 8, baseWz + 8, 64.0, true)) {
                    StreamsReflowingRunner.RiverColumnProbe probe = new StreamsReflowingRunner.RiverColumnProbe();
                    for (int lz = 0; lz < 16; lz++) {
                        int wz = baseWz + lz;
                        int bz = lz >> 1;
                        for (int lx = 0; lx < 16; lx++) {
                            int wx = baseWx + lx;
                            int bx = lx >> 1;
                            int colIdx = (lz << 4) | lx;
                            if (streamsRunner.sampleRiverColumn(wx, wz, chunkSurfaceYs[colIdx], seaLevel, 1, false, probe)) {
                                int carveFloor = Math.max(minBuildY, (probe.carvedSurfaceY - 2) & ~1);
                                int boxIdx = (bz << 3) | bx;
                                if (carveFloor < boxMinFloorY[boxIdx]) {
                                    boxMinFloorY[boxIdx] = carveFloor;
                                }
                            }
                        }
                    }
                    int[] snapshot = boxMinFloorY.clone();
                    for (int bz = 0; bz < 8; bz++) {
                        for (int bx = 0; bx < 8; bx++) {
                            int boxIdx = (bz << 3) | bx;
                            int f = snapshot[boxIdx];
                            if (bx > 0) f = Math.min(f, snapshot[boxIdx - 1]);
                            if (bx < 7) f = Math.min(f, snapshot[boxIdx + 1]);
                            if (bz > 0) f = Math.min(f, snapshot[boxIdx - 8]);
                            if (bz < 7) f = Math.min(f, snapshot[boxIdx + 8]);
                            boxMinFloorY[boxIdx] = f;
                        }
                    }
                }

                for (int bz = 0; bz < 8; bz++) {
                    for (int bx = 0; bx < 8; bx++) {
                        int floorY = boxMinFloorY[(bz << 3) | bx];
                        int c00 = ((bz * 2) << 4) | (bx * 2);
                        colFillFloorY[c00] = floorY;
                        colFillFloorY[c00 + 1] = floorY;
                        colFillFloorY[c00 + 16] = floorY;
                        colFillFloorY[c00 + 17] = floorY;
                    }
                }

                Int2ObjectOpenHashMap<int[]> blockSections = new Int2ObjectOpenHashMap<>(8);
                Int2ObjectOpenHashMap<int[]> biomeSections = new Int2ObjectOpenHashMap<>(8);
                quadBlocks[qIdx] = blockSections;
                quadBiomes[qIdx] = biomeSections;
                for (int lz = 0; lz < 16; lz++) {
                    int lodLz = subZ * 8 + (lz >> 1);
                    for (int lx = 0; lx < 16; lx++) {
                        int colIdx = (lz << 4) | lx;
                        int lodIdx = (lodLz << 4) | (subX * 8 + (lx >> 1));
                        int sy = chunkSurfaceYs[colIdx];
                        int bId = chunkBiomeIds[colIdx];
                        int floorY = colFillFloorY[colIdx];
                        int topId = (useOrigeon && chunkOrigeonTerraceTop[colIdx] > 0)
                                ? chunkOrigeonTerraceTop[colIdx]
                                : coarseTopBlockIds[lodIdx];
                        int subId = coarseSubBlockIds[lodIdx];
                        int cliffId = coarseCliffBlockIds[lodIdx];
                        for (int y = floorY; y <= sy; y++) {
                            int id = (y == sy) ? topId : (y >= sy - 2 ? subId : cliffId);
                            if (id != BlockPalette.AIR_ID) {
                                CoarseCaveCarver.setVoxel(blockSections, biomeSections, lx, y, lz, id, bId);
                            }
                        }
                        int waterTopY = chunkWaterTops[colIdx];
                        boolean isLavaCol = useOrigeon && chunkOrigeonLava[colIdx];
                        int wx = baseWx + lx;
                        int wz = baseWz + lz;
                        boolean freezeTop = !isLavaCol && waterTopY > sy
                                && terrain.shouldSnowAt(wx, waterTopY + 1, wz);
                        for (int y = Math.max(minBuildY, sy + 1); y <= waterTopY; y++) {
                            int id = isLavaCol
                                    ? origeonLavaId
                                    : ((freezeTop && y == waterTopY) ? engine.iceId : engine.waterId);
                            CoarseCaveCarver.setVoxel(blockSections, biomeSections, lx, y, lz, id, bId);
                        }
                        if (useOrigeon && chunkOrigeonSpanCount[colIdx] > 0) {
                            int sCount = chunkOrigeonSpanCount[colIdx];
                            int[] sLo = chunkOrigeonSpanLo[colIdx];
                            int[] sHi = chunkOrigeonSpanHi[colIdx];
                            byte[] sKind = chunkOrigeonSpanKind[colIdx];
                            for (int s = 0; s < sCount; s++) {
                                int lo = Math.max(minBuildY, sLo[s]);
                                int hiExcl = sHi[s];
                                int hi = Math.min(maxBuildY, hiExcl - 1);
                                byte kind = sKind[s];
                                for (int y = lo; y <= hi; y++) {
                                    int spanBlockId = origeon.resolveSpanBlockId(kind, y, hiExcl);
                                    if (spanBlockId != BlockPalette.AIR_ID) {
                                        CoarseCaveCarver.setVoxel(blockSections, biomeSections, lx, y, lz, spanBlockId, bId);
                                    }
                                }
                            }
                        }
                    }
                }

                int[] treeSurfaceYs = null;
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        int colIdx = (lz << 4) | lx;
                        int sy = chunkSurfaceYs[colIdx];
                        if (useOrigeon && chunkOrigeonSpanCount[colIdx] > 0) {
                            int sCount = chunkOrigeonSpanCount[colIdx];
                            int[] sLo = chunkOrigeonSpanLo[colIdx];
                            int[] sHi = chunkOrigeonSpanHi[colIdx];
                            for (int s = 0; s < sCount; s++) {
                                int lo = Math.max(minBuildY, sLo[s]);
                                int hi = Math.min(maxBuildY, sHi[s] - 1);
                                if (lo > sy + 2 && hi >= lo) {
                                    if (treeSurfaceYs == null) {
                                        treeSurfaceYs = chunkSurfaceYs.clone();
                                    }
                                    if (hi > treeSurfaceYs[colIdx]) {
                                        treeSurfaceYs[colIdx] = hi;
                                    }
                                }
                            }
                        }
                    }
                }
                VoxelRegionContext ctx = treePlacer.createContext(
                        cx, cz, seaLevel, treeSurfaceYs != null ? treeSurfaceYs : chunkSurfaceYs,
                        chunkBiomeIds, blockSections, biomeSections);
                ctx.setColFillFloorY(colFillFloorY);

                if (streamsRunner != null) {
                    streamsRunner.runPreStructureSteps(
                            ctx.getGenLevel(), cx, cz, chunkSurfaceYs, ctx.getRandom(), ctx.getDecorationSeed());
                }
                StructureManager customStructMgr = null;
                if (structurePlacer != null) {
                    if (!overlappingStarts.isEmpty()) {
                        structurePlacer.placeSurfaceStructures(ctx.getGenLevel(), cx, cz, overlappingStarts);
                    }
                    if (treePlacer.hasCustomBiomeDecorator()) {
                        customStructMgr = structurePlacer.bindAndCreateStructureManager(ctx.getGenLevel().getCenterChunk());
                    }
                }
                treePlacer.placeVisualFeaturesOn(ctx, cx, cz, true, false, customStructMgr);
                if (streamsRunner != null) {
                    streamsRunner.runPostDecorationSteps(
                            ctx.getGenLevel(), cx, cz, chunkSurfaceYs, ctx.getRandom(), ctx.getDecorationSeed());
                }

                applySnowTopPlates(engine, palette, terrain, baseWx, baseWz, seaLevel, origeonLavaId, chunkSurfaceYs, chunkBiomeIds, blockSections, biomeSections);

                quadOverhangs[qIdx] = ctx.getGenLevel().exportNeighborOverhangs();
            }
        }

        // Stitch neighbor overhangs falling inside the 2x2 chunk quad
        for (int qIdx = 0; qIdx < 4; qIdx++) {
            Map<Long, List<RegionWorldGenLevel.OverhangBlock>> overhangs = quadOverhangs[qIdx];
            if (overhangs == null || overhangs.isEmpty()) {
                continue;
            }
            for (Map.Entry<Long, List<RegionWorldGenLevel.OverhangBlock>> entry : overhangs.entrySet()) {
                long ck = entry.getKey();
                int targetSubX = ChunkPos.getX(ck) - baseCx;
                int targetSubZ = ChunkPos.getZ(ck) - baseCz;
                if (targetSubX < 0 || targetSubX > 1 || targetSubZ < 0 || targetSubZ > 1) {
                    continue;
                }
                int targetQIdx = (targetSubZ << 1) | targetSubX;
                Int2ObjectOpenHashMap<int[]> dstBlocks = quadBlocks[targetQIdx];
                Int2ObjectOpenHashMap<int[]> dstBiomes = quadBiomes[targetQIdx];
                for (RegionWorldGenLevel.OverhangBlock ob : entry.getValue()) {
                    if (palette == null || ob.state().isAir()) {
                        continue;
                    }
                    int secY = Math.floorDiv(ob.y(), 16);
                    if (secY < minSectionY) {
                        continue;
                    }
                    int lx = ob.x() & 15;
                    int lz = ob.z() & 15;
                    int[] bSec = dstBlocks.get(secY);
                    if (bSec != null && bSec[LodSection.index(lx, ob.y() & 15, lz)] != BlockPalette.AIR_ID) {
                        continue;
                    }
                    int blockId = palette.toInternalId(ob.state());
                    if (blockId != BlockPalette.AIR_ID) {
                        int bId = terrain.sampleBiomeId(ob.x(), ob.y(), ob.z());
                        CoarseCaveCarver.setVoxel(dstBlocks, dstBiomes, lx, ob.y(), lz, blockId, bId);
                    }
                }
            }
        }

        // Downsample each chunk's upper feature+surface sections using LOD0->LOD1 box voting rules
        for (int subZ = 0; subZ < 2; subZ++) {
            for (int subX = 0; subX < 2; subX++) {
                int qIdx = (subZ << 1) | subX;
                downsampleSubChunkToLod1(
                        overlay,
                        visualMapper,
                        baseCx + subX,
                        baseCz + subZ,
                        subX,
                        subZ,
                        quadBlocks[qIdx],
                        quadBiomes[qIdx],
                        quadBoxMinFloorY[qIdx]
                );
            }
        }
        return overlay;
        } finally {
            for (int qIdx = 0; qIdx < 4; qIdx++) {
                DetailLodChunkGenerator.returnSectionInts(quadBlocks[qIdx]);
                DetailLodChunkGenerator.returnSectionInts(quadBiomes[qIdx]);
            }
        }
    }

    private static void applySnowTopPlates(
            AutonomousWorldGenEngine engine,
            @Nullable BlockPalette palette,
            NoiseGraphCompiler.CompiledTerrainEvaluator terrain,
            int baseWx,
            int baseWz,
            int seaLevel,
            int origeonLavaId,
            int[] chunkSurfaceYs,
            int[] chunkBiomeIds,
            Int2ObjectOpenHashMap<int[]> blockSections,
            Int2ObjectOpenHashMap<int[]> biomeSections
    ) {
        int maxSecY = Integer.MIN_VALUE;
        for (int secY : blockSections.keySet()) {
            if (secY > maxSecY) {
                maxSecY = secY;
            }
        }
        if (maxSecY == Integer.MIN_VALUE) {
            return;
        }
        int minSy = Math.floorDiv(terrain.getMinY(), 16);
        for (int lz = 0; lz < 16; lz++) {
            int wz = baseWz + lz;
            for (int lx = 0; lx < 16; lx++) {
                int wx = baseWx + lx;
                int colIdx = (lz << 4) | lx;
                int minScanSec = Math.max(minSy, (chunkSurfaceYs[colIdx] >> 4) - 1);
                int highestY = Integer.MIN_VALUE;
                int highestId = BlockPalette.AIR_ID;
                outer:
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
                        if (id == engine.waterId || id == engine.iceId
                                || (palette != null && (palette.toBlockState(id).blocksMotion() || palette.toBlockState(id).is(BlockTags.LEAVES)))) {
                            highestY = (secY << 4) | ly;
                            highestId = id;
                            break outer;
                        }
                    }
                }
                if (highestY >= seaLevel - 1 && terrain.shouldSnowAt(wx, highestY + 1, wz)) {
                    if (highestId == engine.waterId) {
                        CoarseCaveCarver.setVoxel(blockSections, biomeSections, lx, highestY, lz, engine.iceId, chunkBiomeIds[colIdx]);
                    } else if ((palette == null || !palette.isWaterTinted(highestId))
                            && highestId != engine.iceId
                            && highestId != engine.snowLayerId && highestId != origeonLavaId) {
                        boolean isFoliageOrWood = palette != null && (
                                palette.toBlockState(highestId).is(BlockTags.LEAVES)
                                        || palette.toBlockState(highestId).is(BlockTags.LOGS));
                        if (!isFoliageOrWood) {
                            // Paint the solid ground voxel directly so snow survives both 2x2x2 downsampling
                            // and DH shader expansion (which skips TAG_THIN sub-voxel snow layers).
                            CoarseCaveCarver.setVoxel(blockSections, biomeSections, lx, highestY, lz, engine.snowBlockId, chunkBiomeIds[colIdx]);
                        } else if (CoarseCaveCarver.getVoxel(blockSections, lx, highestY + 1, lz) == BlockPalette.AIR_ID) {
                            CoarseCaveCarver.setVoxel(blockSections, biomeSections, lx, highestY + 1, lz, engine.snowLayerId, chunkBiomeIds[colIdx]);
                        }
                    }
                }
            }
        }
    }

    private static void downsampleSubChunkToLod1(
            Lod1ExactFeatureOverlay overlay,
            AutonomousWorldGenEngine.VoxelVisualMapper visualMapper,
            int cx,
            int cz,
            int subX,
            int subZ,
            Int2ObjectOpenHashMap<int[]> blockSections,
            Int2ObjectOpenHashMap<int[]> biomeSections,
            int[] boxMinFloorY
    ) {
        if (blockSections.isEmpty()) {
            return;
        }
        int baseWx = cx << 4;
        int baseWz = cz << 4;
        int minSecY = Integer.MAX_VALUE;
        int maxSecY = Integer.MIN_VALUE;
        for (int secY : blockSections.keySet()) {
            if (secY < minSecY) minSecY = secY;
            if (secY > maxSecY) maxSecY = secY;
        }

        Int2ObjectOpenHashMap<int[]> chunkColorSecs = new Int2ObjectOpenHashMap<>(blockSections.size());
        Int2ObjectOpenHashMap<long[]> chunkUvSecs = new Int2ObjectOpenHashMap<>(blockSections.size());
        for (Int2ObjectOpenHashMap.Entry<int[]> entry : blockSections.int2ObjectEntrySet()) {
            int secY = entry.getIntKey();
            int[] ids = entry.getValue();
            int[] bIds = biomeSections.get(secY);
            int[] colors = new int[LodSection.VOLUME];
            long[] uvs = new long[LodSection.VOLUME];
            for (int y = 0; y < 16; y++) {
                int yOff = y << 8;
                int wy = (secY << 4) | y;
                for (int z = 0; z < 16; z++) {
                    int zOff = yOff | (z << 4);
                    int wz = baseWz + z;
                    for (int x = 0; x < 16; x++) {
                        int idx = zOff | x;
                        int id = ids[idx];
                        if (id == BlockPalette.AIR_ID) {
                            continue;
                        }
                        int bId = bIds != null ? bIds[idx] : 0;
                        int c = visualMapper.resolveColor(id, bId, baseWx + x, wz);
                        if (c != 0) {
                            colors[idx] = c;
                            uvs[idx] = visualMapper.resolveAtlasUv(id);
                        }
                    }
                }
            }
            chunkColorSecs.put(secY, colors);
            chunkUvSecs.put(secY, uvs);
        }

        int maxVyGlobal = Math.floorDiv((maxSecY << 4) + 15, 2);
        for (int bz = 0; bz < 8; bz++) {
            int lodLz = subZ * 8 + bz;
            for (int bx = 0; bx < 8; bx++) {
                int lodLx = subX * 8 + bx;
                int lodColIdx = (lodLz << 4) | lodLx;
                int minCellFloorY = boxMinFloorY[(bz << 3) | bx];
                int minCellVY = Math.floorDiv(minCellFloorY, 2);
                int maxPlacedVY = minCellVY - 1;

                for (int vy = minCellVY; vy <= maxVyGlobal; vy++) {
                    int wy0 = vy * 2;
                    int secY = wy0 >> 4;
                    int[] childColors = chunkColorSecs.get(secY);
                    if (childColors == null) {
                        continue;
                    }
                    long[] childUvs = chunkUvSecs.get(secY);
                    int[] aboveColors = chunkColorSecs.get(secY + 1);
                    int by = wy0 & 15;
                    int color = LodVoxelDownsampler.downsampleBoxArrayWithAbove(
                            childColors, aboveColors, bx << 1, by, bz << 1, 2);
                    if (color == 0 || color == LodSection.SOLID_INTERIOR_SENTINEL) {
                        continue;
                    }
                    int tag = (color >>> 24) & 0xFF;
                    long uv = (color != LodSection.SOLID_INTERIOR_SENTINEL && childUvs != null)
                            ? LodVoxelDownsampler.downsampleUvBoxArrayForTag(childColors, childUvs, bx << 1, by, bz << 1, 2, tag)
                            : 0L;
                    int subBox = (tag == LodSection.TAG_WATER)
                            ? LodVoxelDownsampler.downsampleWaterTopSubBox(childColors, null, bx << 1, by, bz << 1, 2, 1, 2)
                            : 0;
                    overlay.setVoxel(lodLx, vy, lodLz, color, uv, subBox);
                    if (vy > maxPlacedVY) {
                        maxPlacedVY = vy;
                    }
                }

                overlay.colMinVY[lodColIdx] = minCellVY;
                overlay.colMaxVY[lodColIdx] = maxPlacedVY;
                if (minCellVY < overlay.minReachVY) overlay.minReachVY = minCellVY;
                if (maxPlacedVY > overlay.maxReachVY) overlay.maxReachVY = maxPlacedVY;
            }
        }
    }

    private void setVoxel(int lodLx, int vy, int lodLz, int color, long uv, int subBox) {
        int lodSecY = Math.floorDiv(vy, 16);
        int ly = vy - lodSecY * 16;
        int idx = LodSection.index(lodLx, ly, lodLz);
        int[] cSec = colorSections.computeIfAbsent(lodSecY, k -> new int[LodSection.VOLUME]);
        long[] uSec = uvSections.computeIfAbsent(lodSecY, k -> new long[LodSection.VOLUME]);
        cSec[idx] = color;
        uSec[idx] = uv;
        if (subBox != 0) {
            if (waterSubSections == null) {
                waterSubSections = new Int2ObjectOpenHashMap<>(4);
            }
            int[] sSec = waterSubSections.computeIfAbsent(lodSecY, k -> new int[LodSection.VOLUME]);
            sSec[idx] = subBox;
        }
    }
}
