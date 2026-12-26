package dev.seedgenlod.worldgen;

import dev.seedgenlod.Config;
import dev.seedgenlod.bake.BakedCacheStorage;
import dev.seedgenlod.bake.BakedTemplate;
import dev.seedgenlod.bake.NoiseGraphCompiler;
import dev.seedgenlod.compat.origeon.OrigeonCompat;
import dev.seedgenlod.compat.streamsreflowing.StreamsReflowingRunner;
import dev.seedgenlod.lod.LodSection;
import dev.seedgenlod.lod.LodSkyLightSolver;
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
        final int[] colShellMinY = new int[256];
        final int[] colFallbackTop = new int[256];
        final int[] colFallbackSub = new int[256];
        final int[] colRiverWaterTopY = new int[256];
        final int[] colRiverCarvedFloorY = new int[256];
        final boolean[] gradedColumns = new boolean[256];
        final StreamsReflowingRunner.RiverColumnProbe riverProbe = new StreamsReflowingRunner.RiverColumnProbe();
        final OrigeonCompat.ColumnProbe origeonProbe = new OrigeonCompat.ColumnProbe();
        final Int2ObjectOpenHashMap<int[]> blockSections = new Int2ObjectOpenHashMap<>(16);
        final Int2ObjectOpenHashMap<int[]> biomeSections = new Int2ObjectOpenHashMap<>(16);
        final Int2ObjectOpenHashMap<long[]> caveShellMask = new Int2ObjectOpenHashMap<>(16);
        final java.util.ArrayDeque<int[]> int4096Pool = new java.util.ArrayDeque<>(32);
        final java.util.ArrayDeque<long[]> long4096Pool = new java.util.ArrayDeque<>(24);
        final java.util.ArrayDeque<long[]> long64Pool = new java.util.ArrayDeque<>(16);
        double[] shellDensityCorners = new double[5 * 8 * 5];

        double[] borrowShellCorners(int needed) {
            if (shellDensityCorners.length < needed) {
                shellDensityCorners = new double[needed];
            }
            return shellDensityCorners;
        }

        int[] borrowSectionInts() {
            int[] arr = int4096Pool.pollLast();
            if (arr != null) {
                java.util.Arrays.fill(arr, 0);
                return arr;
            }
            return new int[LodSection.VOLUME];
        }

        long[] borrowSectionLongs() {
            long[] arr = long4096Pool.pollLast();
            if (arr != null) {
                java.util.Arrays.fill(arr, 0L);
                return arr;
            }
            return new long[LodSection.VOLUME];
        }

        void returnSectionInts(int[] arr) {
            if (arr != null && arr.length == LodSection.VOLUME && int4096Pool.size() < MAX_POOLED_SECTION_ARRAYS) {
                int4096Pool.addLast(arr);
            }
        }

        void returnSectionLongs(long[] arr) {
            if (arr != null && arr.length == LodSection.VOLUME && long4096Pool.size() < 24) {
                long4096Pool.addLast(arr);
            }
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

    static void returnSectionInts(@Nullable Int2ObjectOpenHashMap<int[]> sections) {
        if (sections == null || sections.isEmpty()) {
            return;
        }
        DetailChunkScratch scratch = SCRATCH.get();
        for (int[] arr : sections.values()) {
            if (arr != null && scratch.int4096Pool.size() < MAX_POOLED_SECTION_ARRAYS) {
                scratch.int4096Pool.addLast(arr);
            }
        }
        sections.clear();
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
        int minBuildY = terrain.getMinY();
        int minSy = Math.floorDiv(minBuildY, 16);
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
        boolean clonedSurfaceYs = false;
        if (!overlappingStarts.isEmpty()) {
            surfaceYs = surfaceYs.clone();
            clonedSurfaceYs = true;
            gradedColumns = scratch.gradedColumns;
            java.util.Arrays.fill(gradedColumns, false);
            chunkStructFloorY = MacroSurfaceClassifier.applyStructureTerrainGradingAndComputeFloorY(
                    overlappingStarts, baseWx, baseWz, surfaceYs, gradedColumns
            );
        }

        StreamsReflowingRunner streamsBridge = engine.getStreamsReflowingRunner();
        boolean anyRiverInChunk = false;
        int[] colRiverWaterTopY = scratch.colRiverWaterTopY;
        int[] colRiverCarvedFloorY = scratch.colRiverCarvedFloorY;
        if (streamsBridge != null && streamsBridge.hasRiverEngineBridge()
                && streamsBridge.isAreaReadyOrRequest(
                        dev.seedgenlod.lod.LodWorldPyramid.packKey(0, cx, 0, cz),
                        baseWx + 8, baseWz + 8, 64.0, true)) {
            StreamsReflowingRunner.RiverColumnProbe probe = scratch.riverProbe;
            for (int lz = 0; lz < 16; lz++) {
                int wz = baseWz + lz;
                for (int lx = 0; lx < 16; lx++) {
                    int wx = baseWx + lx;
                    int idx = (lz << 4) | lx;
                    if (streamsBridge.sampleRiverColumn(wx, wz, surfaceYs[idx], seaLevel, 1, false, probe)) {
                        if (!anyRiverInChunk) {
                            java.util.Arrays.fill(colRiverWaterTopY, Integer.MIN_VALUE);
                            java.util.Arrays.fill(colRiverCarvedFloorY, Integer.MAX_VALUE);
                            anyRiverInChunk = true;
                        }
                        colRiverCarvedFloorY[idx] = Math.max(minBuildY, probe.carvedSurfaceY - 2);
                        if (surfaceOnly) {
                            if (!clonedSurfaceYs) {
                                surfaceYs = surfaceYs.clone();
                                clonedSurfaceYs = true;
                            }
                            surfaceYs[idx] = probe.carvedSurfaceY;
                            if (probe.inChannel && probe.waterTopY > probe.carvedSurfaceY) {
                                colRiverWaterTopY[idx] = probe.waterTopY;
                            }
                        }
                    }
                }
            }
        }

        if (clonedSurfaceYs && surfaceSession != null) {
            surfaceSession = terrain.createSurfaceRuleSession(cx, cz, surfaceYs);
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
        int[] colShellMinY = scratch.colShellMinY;
        int[] colFallbackTop = scratch.colFallbackTop;
        int[] colFallbackSub = scratch.colFallbackSub;
        int maxFillFloorY = minBuildY;
        int minShellGridY = Integer.MAX_VALUE;
        int maxShellGridY = Integer.MIN_VALUE;
        Int2ObjectOpenHashMap<long[]> caveShellMask = null;

        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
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
                colFallbackTop[colIdx] = surfaceClassifier.chooseTopBlockId(bId, sy, seaLevel, slope);
                colFallbackSub[colIdx] = surfaceClassifier.chooseSubsurfaceBlockId(bId, sy, seaLevel, slope);
                int shellMinY = AutonomousWorldGenEngine.computeDetailShellMinY(sy, minNeighbor, !allowDeepCaves, minBuildY);
                int fillFloorY = !allowDeepCaves
                        ? shellMinY
                        : Math.max(minBuildY, shellMinY - 2);
                if (chunkStructFloorY != Integer.MAX_VALUE) {
                    int structColFloorY = Math.max(minBuildY, Math.min(sy - 20, chunkStructFloorY));
                    if (structColFloorY < fillFloorY) {
                        fillFloorY = structColFloorY;
                    }
                }
                if (anyRiverInChunk) {
                    int riverFloor = colRiverCarvedFloorY[colIdx];
                    if (lx > 0) riverFloor = Math.min(riverFloor, colRiverCarvedFloorY[colIdx - 1]);
                    if (lx < 15) riverFloor = Math.min(riverFloor, colRiverCarvedFloorY[colIdx + 1]);
                    if (lz > 0) riverFloor = Math.min(riverFloor, colRiverCarvedFloorY[colIdx - 16]);
                    if (lz < 15) riverFloor = Math.min(riverFloor, colRiverCarvedFloorY[colIdx + 16]);
                    if (riverFloor < fillFloorY) {
                        fillFloorY = riverFloor;
                    }
                }
                colShellMinY[colIdx] = shellMinY;
                colFillFloorY[colIdx] = fillFloorY;
                if (fillFloorY > maxFillFloorY) {
                    maxFillFloorY = fillFloorY;
                }
                boolean isGradedColumn = gradedColumns != null && gradedColumns[colIdx];
                if (allowDeepCaves && !isGradedColumn && sy >= shellMinY) {
                    int colShellLow = Math.max(shellMinY, sy - NoiseGraphCompiler.SURFACE_SHELL_DEPTH);
                    if (colShellLow < minShellGridY) {
                        minShellGridY = colShellLow;
                    }
                    if (sy > maxShellGridY) {
                        maxShellGridY = sy;
                    }
                }
            }
        }

        int cellW = terrain.getCellWidth();
        int cellH = terrain.getCellHeight();
        boolean useTrilinearShell = allowDeepCaves && terrain.has3dDensity()
                && (cellW > 1 || cellH > 1) && minShellGridY <= maxShellGridY;
        double[] shellCorners = null;
        int shellGridSpan = 0;
        int shellNy = 0;
        int shellGridBaseY = 0;
        if (useTrilinearShell) {
            shellGridSpan = Math.max(1, (16 + cellW - 1) / cellW) + 1;
            int minCellY = Math.floorDiv(minShellGridY, cellH);
            int maxCellY = Math.floorDiv(maxShellGridY, cellH) + 1;
            shellGridBaseY = minCellY * cellH;
            shellNy = (maxCellY - minCellY) + 1;
            shellCorners = scratch.borrowShellCorners(shellGridSpan * shellNy * shellGridSpan);
            int strideY = shellGridSpan * shellGridSpan;
            for (int gy = 0; gy < shellNy; gy++) {
                int wy = shellGridBaseY + gy * cellH;
                int yOff = gy * strideY;
                for (int gz = 0; gz < shellGridSpan; gz++) {
                    int wz = baseWz + gz * cellW;
                    int zOff = yOff + gz * shellGridSpan;
                    for (int gx = 0; gx < shellGridSpan; gx++) {
                        shellCorners[zOff + gx] = terrain.sampleDensity(baseWx + gx * cellW, wy, wz);
                    }
                }
            }
        }

        OrigeonCompat origeon = engine.getOrigeonCompat();
        boolean useOrigeon = origeon != null && origeon.isAvailable();
        int origeonLavaId = useOrigeon ? origeon.getLavaId() : BlockPalette.AIR_ID;
        int maxBuildY = terrain.getMaxY();
        OrigeonCompat.ColumnProbe origeonProbe = scratch.origeonProbe;
        int[] treeSurfaceYs = null;
        int[] floatingSpanLo = null;

        for (int lz = 0; lz < 16; lz++) {
            int wz = baseWz + lz;
            for (int lx = 0; lx < 16; lx++) {
                int wx = baseWx + lx;
                int colIdx = (lz << 4) | lx;
                int sy = surfaceYs[colIdx];
                int bId = biomeIds[colIdx];
                int fallbackTop = colFallbackTop[colIdx];
                int fallbackSub = colFallbackSub[colIdx];
                int shellMinY = colShellMinY[colIdx];
                int fillFloorY = colFillFloorY[colIdx];
                int colWaterTopY = terrain.resolveEffectiveWaterTopY(wx, sy, wz);
                if (anyRiverInChunk && surfaceOnly && colRiverWaterTopY[colIdx] > colWaterTopY) {
                    colWaterTopY = colRiverWaterTopY[colIdx];
                }
                boolean isOrigeonLava = false;
                int origeonTerraceTopId = -1;
                boolean hasOrigeonSample = useOrigeon && origeon.sampleColumn(wx, wz, sy, false, origeonProbe);
                if (hasOrigeonSample) {
                    int clampedFluidTopY = Math.min(maxBuildY, origeonProbe.fluidTopY);
                    if (clampedFluidTopY > colWaterTopY) {
                        colWaterTopY = clampedFluidTopY;
                        isOrigeonLava = origeonProbe.isLava;
                    } else if (origeonProbe.isLava && clampedFluidTopY > sy && clampedFluidTopY == colWaterTopY) {
                        isOrigeonLava = true;
                    }
                    if (origeonProbe.isTerraceOverride && origeonProbe.overrideTopBlockId > 0) {
                        origeonTerraceTopId = origeonProbe.overrideTopBlockId;
                    }
                }
                int columnMaxY = Math.max(sy, colWaterTopY);

                if (surfaceSession != null) {
                    surfaceSession.beginColumn(wx, wz);
                }
                int waterHeight = colWaterTopY > sy ? (colWaterTopY + 1) : (sy < seaLevel ? seaLevel : Integer.MIN_VALUE);
                int stoneDepthAbove = 0;
                int resolvedTopBlock = fallbackTop;
                boolean seenAirBelowSurface = false;
                int maxSolidCoverBeforeAir = 0;
                boolean isGradedColumn = gradedColumns != null && gradedColumns[colIdx];
                for (int y = columnMaxY; y >= fillFloorY; y--) {
                    int blockId;
                    if (y > sy) {
                        stoneDepthAbove = 0;
                        if (isOrigeonLava) {
                            blockId = origeonLavaId;
                        } else {
                            boolean freezeWater = (y == colWaterTopY)
                                    && (terrain.shouldSnowAt(wx, colWaterTopY + 1, wz) || surfaceClassifier.isColdBiome(bId, sy));
                            blockId = freezeWater ? engine.iceId : engine.waterId;
                        }
                    } else if (!allowDeepCaves || isGradedColumn || y < shellMinY) {
                        stoneDepthAbove++;
                        if (y == sy && origeonTerraceTopId > 0) {
                            blockId = origeonTerraceTopId;
                        } else if (surfaceSession != null) {
                            int ruleId = surfaceSession.sampleBlockId(wx, y, wz, stoneDepthAbove, 64, waterHeight);
                            blockId = ruleId >= 0 ? ruleId : (y == sy ? fallbackTop : (y >= sy - 3 ? fallbackSub : (y < 0 ? engine.deepslateId : engine.stoneId)));
                        } else {
                            blockId = (y == sy) ? fallbackTop : (y >= sy - 3 ? fallbackSub : (y < 0 ? engine.deepslateId : engine.stoneId));
                        }
                        if (y == sy && blockId != BlockPalette.AIR_ID) {
                            resolvedTopBlock = blockId;
                        }
                    } else {
                        int densityBlock;
                        if (shellCorners != null) {
                            if (y < sy - NoiseGraphCompiler.SURFACE_SHELL_DEPTH) {
                                densityBlock = terrain.getDefaultBlockId();
                            } else {
                                double d = evalShellTrilinear(
                                        shellCorners, shellGridSpan, shellNy,
                                        cellW, cellH, shellGridBaseY, lx, y, lz);
                                if (d > 0.0) {
                                    densityBlock = terrain.getDefaultBlockId();
                                } else {
                                    densityBlock = (y < seaLevel) ? terrain.getDefaultFluidId() : BlockPalette.AIR_ID;
                                }
                            }
                        } else {
                            densityBlock = terrain.sampleShellVoxel(wx, y, wz, sy);
                        }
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
                if (hasOrigeonSample && origeonProbe.spanCount > 0
                        && origeonProbe.spanLo != null && origeonProbe.spanHi != null && origeonProbe.spanKind != null) {
                    int minSpanY = minBuildY;
                    int maxSpanY = maxBuildY;
                    for (int s = 0; s < origeonProbe.spanCount; s++) {
                        int lo = Math.max(minSpanY, origeonProbe.spanLo[s]);
                        int hiExcl = origeonProbe.spanHi[s];
                        int hi = Math.min(maxSpanY, hiExcl - 1);
                        byte kind = origeonProbe.spanKind[s];
                        for (int y = lo; y <= hi; y++) {
                            int spanBlockId = origeon.resolveSpanBlockId(kind, y, hiExcl);
                            if (spanBlockId != BlockPalette.AIR_ID) {
                                CoarseCaveCarver.setVoxel(blockSections, biomeSections, lx, y, lz, spanBlockId, bId);
                            }
                        }
                        if (lo > sy + 2 && hi >= lo) {
                            if (treeSurfaceYs == null) {
                                treeSurfaceYs = surfaceYs.clone();
                                floatingSpanLo = new int[256];
                                java.util.Arrays.fill(floatingSpanLo, Integer.MIN_VALUE);
                            }
                            if (hi > treeSurfaceYs[colIdx]) {
                                treeSurfaceYs[colIdx] = hi;
                            }
                            if (floatingSpanLo[colIdx] == Integer.MIN_VALUE || lo < floatingSpanLo[colIdx]) {
                                floatingSpanLo[colIdx] = lo;
                            }
                        }
                    }
                }
            }
        }

        // Stage 8.6: 4x8x4 sparse trilinear cavity-shell extraction for colossal underground caverns
        boolean enableCaves = allowDeepCaves && terrain.has3dDensity()
                && (!Config.SPEC.isLoaded() || Config.ENABLE_LOD_CAVES.get());
        if (enableCaves && maxFillFloorY > minBuildY + 8) {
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
                int[] decoSurfaceYs = treeSurfaceYs != null ? treeSurfaceYs : surfaceYs;
                VoxelRegionContext ctx = treePlacer.createContext(
                        cx, cz, seaLevel, decoSurfaceYs, biomeIds, blockSections, biomeSections
                );
                ctx.setColFillFloorY(colFillFloorY);
                if (streamsRunner != null) {
                    streamsRunner.runPreStructureSteps(
                            ctx.getGenLevel(), cx, cz, surfaceYs, ctx.getRandom(), ctx.getDecorationSeed()
                    );
                }
                net.minecraft.world.level.StructureManager customStructureMgr = null;
                if (structurePlacer != null) {
                    if (!overlappingStarts.isEmpty()) {
                        structurePlacer.placeSurfaceStructures(ctx.getGenLevel(), cx, cz, overlappingStarts);
                    }
                    if (treePlacer.hasCustomBiomeDecorator()) {
                        customStructureMgr = structurePlacer.bindAndCreateStructureManager(ctx.getGenLevel().getCenterChunk());
                    }
                }
                treePlacer.placeVisualFeaturesOn(ctx, cx, cz, true, allowDeepCaves, customStructureMgr);
                if (streamsRunner != null) {
                    streamsRunner.runPostDecorationSteps(
                            ctx.getGenLevel(), cx, cz, surfaceYs, ctx.getRandom(), ctx.getDecorationSeed()
                    );
                }
                neighborOverhangs = ctx.getGenLevel().exportNeighborOverhangs();
            } else {
                placeZeroLockTrees(cx, cz, seaLevel, treeSurfaceYs != null ? treeSurfaceYs : surfaceYs, biomeIds, blockSections, biomeSections);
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
            ExactSeedTreePlacer groundTreePlacer = engine.getExactTreePlacer();
            boolean skipSyntheticGroundFlora = (groundTreePlacer != null);
            for (int lz = 0; lz < 16; lz++) {
                int wz = baseWz + lz;
                for (int lx = 0; lx < 16; lx++) {
                    int wx = baseWx + lx;
                    int colIdx = (lz << 4) | lx;
                    int sy = surfaceYs[colIdx];
                    int bId = biomeIds[colIdx];
                    int resolvedTop = resolvedTopBlocks[colIdx];

                    int minScanSec = Math.max(minSy, (sy >> 4) - 1);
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
                            if (isOccludingBlock(id) || id == engine.waterId || id == engine.iceId
                                    || (palette != null && palette.toBlockState(id).is(BlockTags.LEAVES))) {
                                highestSolidY = (secY << 4) | ly;
                                highestId = id;
                                break outerScan;
                            }
                        }
                    }

                    if (highestSolidY >= seaLevel - 1
                            && (palette == null || !palette.isWaterTinted(highestId))
                            && highestId != engine.waterId && highestId != engine.iceId && highestId != engine.snowLayerId
                            && highestId != origeonLavaId
                            && terrain.shouldSnowAt(wx, highestSolidY + 1, wz)) {
                        boolean isFoliageOrWood = palette != null && (
                                palette.toBlockState(highestId).is(BlockTags.LEAVES)
                                        || palette.toBlockState(highestId).is(BlockTags.LOGS));
                        if (!isFoliageOrWood && isOccludingBlock(highestId)) {
                            // Keep snow visible under DH shaders (which skip TAG_THIN) and across LOD0->LOD1 downsampling.
                            CoarseCaveCarver.setVoxel(blockSections, biomeSections, lx, highestSolidY, lz, engine.snowBlockId, bId);
                        } else if (CoarseCaveCarver.getVoxel(blockSections, lx, highestSolidY + 1, lz) == BlockPalette.AIR_ID) {
                            CoarseCaveCarver.setVoxel(blockSections, biomeSections, lx, highestSolidY + 1, lz, engine.snowLayerId, bId);
                        }
                    } else if (!surfaceOnly && !skipSyntheticGroundFlora && sy >= seaLevel
                            && resolvedTop == engine.grassBlockId && highestSolidY == sy
                            && CoarseCaveCarver.getVoxel(blockSections, lx, sy + 1, lz) == BlockPalette.AIR_ID) {
                        int decorId = surfaceClassifier.pickGroundDetail(bId, wx, wz, sy, resolvedTop);
                        if (decorId != BlockPalette.AIR_ID) {
                            CoarseCaveCarver.setVoxel(blockSections, biomeSections, lx, sy + 1, lz, decorId, bId);
                        }
                    }
                }
            }
        }

        // Propagate blocklight from emissive blocks (including invisible Blocks.LIGHT) and karst cave lights
        Int2ObjectOpenHashMap<byte[]> lightSections = computeChunkBlockLights(
                palette, baseWx, baseWz, allowDeepCaves && terrain.hasGeneratorForestCover(),
                blockSections, caveShellMask
        );

        // Convert ID sections into culled colored/UV LodSection payloads
        List<AutonomousWorldGenEngine.GeneratedSectionData> resultSections = new ArrayList<>(blockSections.size());
        Int2ObjectOpenHashMap<int[]> colorSections = new Int2ObjectOpenHashMap<>(blockSections.size());
        int minVisibleSecY = Integer.MAX_VALUE;
        int maxVisibleSecY = Integer.MIN_VALUE;
        for (Int2ObjectOpenHashMap.Entry<int[]> entry : blockSections.int2ObjectEntrySet()) {
            int secY = entry.getIntKey();
            int[] ids = entry.getValue();
            int[] bIds = biomeSections.get(secY);
            long[] caveBits = caveShellMask != null ? caveShellMask.get(secY) : null;
            byte[] secLights = lightSections != null ? lightSections.get(secY) : null;
            int[] colors = scratch.borrowSectionInts();
            long[] uvs = scratch.borrowSectionLongs();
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
                                && isOccludingBlock(id)
                                && isOccludingBlock(ids[idx + 1]) && isOccludingBlock(ids[idx - 1])
                                && isOccludingBlock(ids[idx + 16]) && isOccludingBlock(ids[idx - 16])
                                && isOccludingBlock(ids[idx + 256]) && isOccludingBlock(ids[idx - 256])) {
                            colors[idx] = LodSection.SOLID_INTERIOR_SENTINEL;
                            continue;
                        }
                        int bId = bIds != null ? bIds[idx] : 0;
                        int c = visualMapper.resolveColor(id, bId, baseWx + x, wz);
                        if (c != 0) {
                            if (caveBits != null && ((caveBits[idx >>> 6] & (1L << (idx & 63))) != 0L)
                                    && LodSection.isTerrainOrWoodOpaqueTag((c >>> 24) & 0xFF)) {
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
                colorSections.put(secY, colors);
                if (secY < minVisibleSecY) minVisibleSecY = secY;
                if (secY > maxVisibleSecY) maxVisibleSecY = secY;
                resultSections.add(new AutonomousWorldGenEngine.GeneratedSectionData(
                        secY, colors, uvs, subBoxes, blockIds, secLights, null));
            } else if (secLights != null) {
                resultSections.add(new AutonomousWorldGenEngine.GeneratedSectionData(
                        secY, colors, uvs, null, null, secLights, null));
            } else {
                scratch.returnSectionInts(colors);
                scratch.returnSectionLongs(uvs);
            }
        }
        if (lightSections != null) {
            for (Int2ObjectOpenHashMap.Entry<byte[]> entry : lightSections.int2ObjectEntrySet()) {
                int secY = entry.getIntKey();
                if (!blockSections.containsKey(secY)) {
                    resultSections.add(new AutonomousWorldGenEngine.GeneratedSectionData(
                            secY, scratch.borrowSectionInts(), scratch.borrowSectionLongs(),
                            null, null, entry.getValue(), null));
                }
            }
        }
        if (!resultSections.isEmpty() && !colorSections.isEmpty()) {
            Int2ObjectOpenHashMap<byte[]> skySections =
                    LodSkyLightSolver.solveColumnSkyLight(colorSections, minVisibleSecY, maxVisibleSecY);
            if (floatingSpanLo != null) {
                for (Int2ObjectOpenHashMap.Entry<byte[]> entry : skySections.int2ObjectEntrySet()) {
                    int secY = entry.getIntKey();
                    int baseWy = secY << 4;
                    byte[] sl = entry.getValue();
                    int[] colors = colorSections.get(secY);
                    if (colors == null) {
                        continue;
                    }
                    for (int lz = 0; lz < 16; lz++) {
                        int colRow = lz << 4;
                        for (int lx = 0; lx < 16; lx++) {
                            int col = colRow | lx;
                            int spanLo = floatingSpanLo[col];
                            if (spanLo == Integer.MIN_VALUE) {
                                continue;
                            }
                            int loY = Math.max(baseWy, surfaceYs[col] - 2);
                            int hiY = Math.min(baseWy + 15, spanLo - 1);
                            for (int wy = loY; wy <= hiY; wy++) {
                                int idx = LodSection.index(lx, wy & 15, lz);
                                int c = colors[idx];
                                boolean lightBlocking = c != 0 && LodSection.isLightBlockingOpaqueTag((c >>> 24) & 0xFF);
                                if (!lightBlocking && (sl[idx] & 0xFF) < 15) {
                                    sl[idx] = 15;
                                }
                            }
                        }
                    }
                }
            }
            for (int i = 0; i < resultSections.size(); i++) {
                AutonomousWorldGenEngine.GeneratedSectionData secData = resultSections.get(i);
                byte[] sl = skySections.get(secData.sy());
                if (sl != null) {
                    resultSections.set(i, new AutonomousWorldGenEngine.GeneratedSectionData(
                            secData.sy(), secData.colors(), secData.uvs(),
                            secData.subBoxes(), secData.blockIds(), secData.blockLights(), sl));
                }
            }
        }
        return new AutonomousWorldGenEngine.GeneratedLodColumn(
                0, cx, cz, resultSections, neighborOverhangs, surfaceOnly);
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
        int minBuildY = engine.getMinBuildY();
        int minSy = Math.floorDiv(minBuildY, 16);
        int maxBuildY = engine.terrain.getMaxY();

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
                        if (wy < minBuildY || wy > maxBuildY) {
                            continue;
                        }
                        int blockId = localTmpl.blockIds[k];
                        if (blockId == BlockPalette.AIR_ID) {
                            continue;
                        }
                        setTreeVoxel(blockSections, biomeSections, wx & 15, wy, wz & 15, blockId, localBiomeId, minSy);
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
            int blockId, int biomeId,
            int minSy
    ) {
        int sy = Math.floorDiv(wy, 16);
        if (sy < minSy) {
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
        if (existing != BlockPalette.AIR_ID && isOccludingBlock(existing) && !isOccludingBlock(blockId)) {
            return;
        }
        if (existing != BlockPalette.AIR_ID && isLog(existing) && !isLog(blockId)) {
            return;
        }
        blocks[idx] = blockId;
        biomes[idx] = biomeId;
    }

    private boolean isOccludingBlock(int blockId) {
        if (blockId == BlockPalette.AIR_ID) {
            return false;
        }
        if (engine.palette != null) {
            return engine.palette.isOccluding(blockId);
        }
        return blockId != engine.waterId
                && blockId != engine.snowLayerId
                && blockId != engine.shortGrassId
                && blockId != engine.fernId
                && blockId != engine.dandelionId
                && blockId != engine.poppyId
                && blockId != engine.oakLeavesId
                && blockId != engine.birchLeavesId
                && blockId != engine.spruceLeavesId
                && blockId != engine.darkOakLeavesId
                && blockId != engine.jungleLeavesId
                && blockId != engine.acaciaLeavesId
                && blockId != engine.cherryLeavesId;
    }

    private boolean isLog(int blockId) {
        if (engine.palette == null) {
            return blockId == engine.oakLogId || blockId == engine.birchLogId || blockId == engine.spruceLogId
                    || blockId == engine.darkOakLogId || blockId == engine.jungleLogId
                    || blockId == engine.acaciaLogId || blockId == engine.cherryLogId;
        }
        BlockState state = engine.palette.toBlockState(blockId);
        return state.is(BlockTags.LOGS);
    }

    @Nullable
    private Int2ObjectOpenHashMap<byte[]> computeChunkBlockLights(
            @Nullable BlockPalette palette,
            int baseWx,
            int baseWz,
            boolean synthesizeKarstCaveAirLights,
            Int2ObjectOpenHashMap<int[]> blockSections,
            @Nullable Int2ObjectOpenHashMap<long[]> caveShellMask
    ) {
        if (blockSections.isEmpty()) {
            return null;
        }
        Int2ObjectOpenHashMap<byte[]> lights = null;
        it.unimi.dsi.fastutil.ints.IntArrayList queue = null;

        for (Int2ObjectOpenHashMap.Entry<int[]> entry : blockSections.int2ObjectEntrySet()) {
            int secY = entry.getIntKey();
            int[] ids = entry.getValue();
            long[] caveBits = caveShellMask != null ? caveShellMask.get(secY) : null;
            int baseWy = secY << 4;
            for (int y = 0; y < 16; y++) {
                int yOff = y << 8;
                int wy = baseWy + y;
                for (int z = 0; z < 16; z++) {
                    int zOff = yOff | (z << 4);
                    int wz = baseWz + z;
                    for (int x = 0; x < 16; x++) {
                        int idx = zOff | x;
                        int id = ids[idx];
                        int emit = 0;
                        if (id != BlockPalette.AIR_ID && palette != null) {
                            if (id != engine.stoneId && id != engine.deepslateId && id != engine.waterId
                                    && id != engine.grassBlockId && id != engine.dirtId) {
                                BlockState st = palette.toBlockState(id);
                                emit = st.getLightEmission();
                            }
                        } else if (synthesizeKarstCaveAirLights && id == BlockPalette.AIR_ID && caveBits != null) {
                            boolean nearShell = (x > 0 && (caveBits[(idx - 1) >>> 6] & (1L << ((idx - 1) & 63))) != 0L)
                                    || (x < 15 && (caveBits[(idx + 1) >>> 6] & (1L << ((idx + 1) & 63))) != 0L)
                                    || (z > 0 && (caveBits[(idx - 16) >>> 6] & (1L << ((idx - 16) & 63))) != 0L)
                                    || (z < 15 && (caveBits[(idx + 16) >>> 6] & (1L << ((idx + 16) & 63))) != 0L);
                            if (nearShell && ((x + wy + z) & 3) == 0) {
                                int wx = baseWx + x;
                                double wave = Math.sin(0.065 * wx - 0.055 * wz + 0.08 * wy);
                                if (wave > 0.72) {
                                    emit = 11;
                                }
                            }
                        }
                        if (emit > 0) {
                            if (lights == null) {
                                lights = new Int2ObjectOpenHashMap<>(blockSections.size());
                                queue = new it.unimi.dsi.fastutil.ints.IntArrayList(64);
                            }
                            byte[] secL = lights.get(secY);
                            if (secL == null) {
                                secL = new byte[LodSection.VOLUME];
                                lights.put(secY, secL);
                            }
                            if ((secL[idx] & 0xFF) < emit) {
                                secL[idx] = (byte) emit;
                                queue.add((secY << 12) | idx);
                            }
                        }
                    }
                }
            }
        }
        if (lights == null || queue == null || queue.isEmpty()) {
            return null;
        }

        int[] dxs = {1, -1, 0, 0, 0, 0};
        int[] dys = {0, 0, 1, -1, 0, 0};
        int[] dzs = {0, 0, 0, 0, 1, -1};
        int minLightSecY = engine.getMinSectionY() - 1;
        int maxLightSecY = Math.floorDiv(engine.terrain.getMaxY(), 16) + 1;
        int head = 0;
        while (head < queue.size()) {
            int packed = queue.getInt(head++);
            int secY = packed >> 12;
            int idx = packed & 0xFFF;
            byte[] curSecL = lights.get(secY);
            int curL = curSecL != null ? (curSecL[idx] & 0xFF) : 0;
            if (curL <= 1) {
                continue;
            }
            int nextL = curL - 1;
            int lx = idx & 0xF;
            int lz = (idx >> 4) & 0xF;
            int ly = (idx >> 8) & 0xF;
            for (int d = 0; d < 6; d++) {
                int nx = lx + dxs[d];
                int ny = ly + dys[d];
                int nz = lz + dzs[d];
                if (nx < 0 || nx > 15 || nz < 0 || nz > 15) {
                    continue;
                }
                int nSecY = secY;
                if (ny < 0) {
                    nSecY = secY - 1;
                    ny = 15;
                } else if (ny > 15) {
                    nSecY = secY + 1;
                    ny = 0;
                }
                if (nSecY < minLightSecY || nSecY > maxLightSecY) {
                    continue;
                }
                int[] nIds = blockSections.get(nSecY);
                int nIdx = LodSection.index(nx, ny, nz);
                int nId = nIds != null ? nIds[nIdx] : BlockPalette.AIR_ID;
                boolean blocksLight = (nId != BlockPalette.AIR_ID) && isOccludingBlock(nId);
                byte[] nSecL = lights.get(nSecY);
                if (nSecL == null) {
                    nSecL = new byte[LodSection.VOLUME];
                    lights.put(nSecY, nSecL);
                }
                if ((nSecL[nIdx] & 0xFF) < nextL) {
                    nSecL[nIdx] = (byte) nextL;
                    if (!blocksLight && nextL > 1) {
                        queue.add((nSecY << 12) | nIdx);
                    }
                }
            }
        }
        return lights;
    }

    private static double evalShellTrilinear(
            double[] corners,
            int gridSpanXZ,
            int ny,
            int cellW,
            int cellH,
            int gridBaseY,
            int lx,
            int wy,
            int lz
    ) {
        int gx = Math.min(gridSpanXZ - 2, Math.max(0, lx / cellW));
        int gz = Math.min(gridSpanXZ - 2, Math.max(0, lz / cellW));
        int relY = wy - gridBaseY;
        int gy = Math.min(ny - 2, Math.max(0, Math.floorDiv(relY, cellH)));

        double tx = Math.max(0.0, Math.min(1.0, (lx - gx * cellW) / (double) cellW));
        double ty = Math.max(0.0, Math.min(1.0, (relY - gy * cellH) / (double) cellH));
        double tz = Math.max(0.0, Math.min(1.0, (lz - gz * cellW) / (double) cellW));

        int strideY = gridSpanXZ * gridSpanXZ;
        int yOff0 = gy * strideY;
        int yOff1 = (gy + 1) * strideY;
        int zOff0 = gz * gridSpanXZ;
        int zOff1 = (gz + 1) * gridSpanXZ;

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
}

