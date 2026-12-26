package dev.seedgenlod.worldgen;

import dev.seedgenlod.Config;
import dev.seedgenlod.bake.NoiseGraphCompiler;
import dev.seedgenlod.compat.origeon.OrigeonCompat;
import dev.seedgenlod.compat.streamsreflowing.StreamsReflowingRunner;
import dev.seedgenlod.lod.ColumnSpanBuffer;
import dev.seedgenlod.lod.LodSection;
import dev.seedgenlod.lod.LodSkyLightSolver;
import dev.seedgenlod.lod.LodWorldPyramid;
import dev.seedgenlod.lod.SpanSectionWriter;
import dev.seedgenlod.worldgen.context.ZeroLockPrng;
import dev.seedgenlod.worldgen.structures.ExactSeedStructurePlacer;
import dev.seedgenlod.worldgen.terrain.LodTerrainProvider;
import dev.seedgenlod.worldgen.trees.ExactSeedTreePlacer;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.world.level.ChunkPos;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Generates coarse LOD columns (N = 2..128) using compiled heightmap + biome sampling,
 * SurfaceRules on LOD1..2, macro rivers/structures/caves, and multi-ring forest canopies.
 */
final class CoarseLodColumnGenerator {
    private static final int GRID_PAD_SIZE = 18;
    private static final int GRID_PAD_VOL = GRID_PAD_SIZE * GRID_PAD_SIZE;
    private static final int PLAIN_COARSE_MIN_SCALE_XZ = 4;

    static boolean isPlainCoarseLevel(int scaleXZ) {
        return scaleXZ >= PLAIN_COARSE_MIN_SCALE_XZ;
    }

    static boolean shouldEmitCoarseSpan(int rawLo, int rawHiInclusive, int scaleY, boolean plainProfile) {
        if (rawHiInclusive < rawLo) {
            return false;
        }
        if (!plainProfile) {
            return true;
        }
        return (rawHiInclusive - rawLo + 1) >= Math.max(1, scaleY);
    }

    static boolean shouldEmitCoarseSnowLayer(int scaleY, boolean plainProfile) {
        return !plainProfile && scaleY <= 2;
    }

    private static final class CoarseGridScratch {
        final int[] heights = new int[GRID_PAD_VOL];
        final int[] waterTops = new int[GRID_PAD_VOL];
        final int[] topIds = new int[GRID_PAD_VOL];
        final int[] subIds = new int[GRID_PAD_VOL];
        final int[] biomeIds = new int[GRID_PAD_VOL];

        final int[] colSurfaceYs = new int[256];
        final int[] colBiomeIds = new int[256];
        final int[] colTopBlockIds = new int[256];
        final int[] colSubBlockIds = new int[256];
        final int[] colCliffBlockIds = new int[256];
        final int[] colTopVys = new int[256];
        final int[] colBottomVY = new int[256];
        final int[] colWaterTopBlockY = new int[256];
        final int[] colWaterTopVY = new int[256];
        final int[] providerTopIds = new int[256];
        final int[] providerSubIds = new int[256];
        final boolean[] hasWaterColumn = new boolean[256];
        final boolean[] uplandRiver = new boolean[256];
        final boolean[] snowColumn = new boolean[256];
        final float[] slopePerBlock = new float[256];

        final boolean[] structureOccupied = new boolean[256];
        final int[] structBaseVY = new int[256];
        final int[] structWallTopVY = new int[256];
        final int[] structRoofTopVY = new int[256];
        final int[] structWallBlock = new int[256];
        final int[] structRoofBlock = new int[256];

        final int[] stageColors = new int[LodSection.VOLUME];
        final long[] stageUvs = new long[LodSection.VOLUME];
        final ColumnSpanBuffer spanBuffer = new ColumnSpanBuffer();
        final SpanSectionWriter spanWriter = new SpanSectionWriter();
        final int[] colWaterSubBox = new int[256];
        final int[] colWaterSubVY = new int[256];
        final StreamsReflowingRunner.RiverColumnProbe riverProbe = new StreamsReflowingRunner.RiverColumnProbe();
        final OrigeonCompat.ColumnProbe origeonProbe = new OrigeonCompat.ColumnProbe();
        final boolean[] origeonLavaColumn = new boolean[256];
        final int[] origeonTopOverride = new int[256];
        final int[] origeonSubOverride = new int[256];
        final int[] origeonSpanCount = new int[256];
        final int[][] origeonSpanLo = new int[256][];
        final int[][] origeonSpanHi = new int[256][];
        final byte[][] origeonSpanKind = new byte[256][];
    }

    private static final ThreadLocal<CoarseGridScratch> GRID_SCRATCH = ThreadLocal.withInitial(CoarseGridScratch::new);

    private final AutonomousWorldGenEngine engine;
    private final MacroSurfaceClassifier surfaceClassifier;
    private final CoarseCaveCarver caveCarver;
    private final CoarseCanopyModel canopyModel;

    CoarseLodColumnGenerator(
            AutonomousWorldGenEngine engine,
            MacroSurfaceClassifier surfaceClassifier,
            CoarseCaveCarver caveCarver,
            CoarseCanopyModel canopyModel
    ) {
        this.engine = engine;
        this.surfaceClassifier = surfaceClassifier;
        this.caveCarver = caveCarver;
        this.canopyModel = canopyModel;
    }

    private static int quantizeSurfaceVoxelY(int syBlock, int scaleY, int colWaterTopY, int colWaterVY, boolean isRiverCell) {
        int topVY = (scaleY == 1) ? syBlock : Math.floorDiv(syBlock, scaleY);
        if (scaleY > 1 && colWaterTopY > syBlock && !isRiverCell) {
            return Math.min(topVY, colWaterVY - 1);
        }
        return topVY;
    }

    AutonomousWorldGenEngine.GeneratedLodColumn generateCoarseColumn(int lodLevel, int sx, int sz) {
        var terrain = engine.terrain;
        var biomeColorMap = engine.biomeColorMap;
        var visualMapper = engine.visualMapper;

        int scaleXZ = LodWorldPyramid.scaleXZ(lodLevel);
        int scaleY = LodWorldPyramid.scaleY(lodLevel);
        boolean plainCoarse = isPlainCoarseLevel(scaleXZ);
        boolean emitSnowLayer = shouldEmitCoarseSnowLayer(scaleY, plainCoarse);
        int seaLevel = terrain.getSeaLevel();
        int minBuildY = terrain.getMinY();
        int maxBuildY = terrain.getMaxY();
        int minFloorVY = Math.floorDiv(minBuildY, scaleY);

        CoarseGridScratch gs = GRID_SCRATCH.get();
        int[] surfaceYs = gs.colSurfaceYs;
        int[] biomeIds = gs.colBiomeIds;
        int[] topBlockIds = gs.colTopBlockIds;
        int[] subBlockIds = gs.colSubBlockIds;
        int[] cliffBlockIds = gs.colCliffBlockIds;
        int[] colTopVys = gs.colTopVys;
        int[] colBottomVY = gs.colBottomVY;
        int[] colWaterTopBlockY = gs.colWaterTopBlockY;
        int[] colWaterTopVY = gs.colWaterTopVY;
        boolean[] hasWaterColumn = gs.hasWaterColumn;
        boolean[] uplandRiver = gs.uplandRiver;
        Arrays.fill(colWaterTopBlockY, Integer.MIN_VALUE);
        Arrays.fill(colWaterTopVY, Integer.MIN_VALUE);
        Arrays.fill(hasWaterColumn, false);
        Arrays.fill(uplandRiver, false);

        int minVoxelY = Integer.MAX_VALUE;
        int maxVoxelY = Integer.MIN_VALUE;
        int maxWaterVY = Integer.MIN_VALUE;

        int originWx = sx * 16 * scaleXZ;
        int originWz = sz * 16 * scaleXZ;
        int sampleOffset = scaleXZ >> 1;

        boolean useExactChunkCache = (lodLevel <= 1);
        boolean[] snowColumn = gs.snowColumn;
        Arrays.fill(snowColumn, false);
        LodTerrainProvider terrainProvider = terrain.getTerrainProvider();
        int[] providerGridH = null;
        int[] providerTopIds = null;
        int[] providerSubIds = null;

        if (terrainProvider != null) {
            Arrays.fill(gs.waterTops, Integer.MIN_VALUE);
            terrainProvider.sampleGridWithWater(
                    originWx + sampleOffset - scaleXZ,
                    originWz + sampleOffset - scaleXZ,
                    GRID_PAD_SIZE,
                    scaleXZ,
                    gs.heights,
                    gs.waterTops,
                    gs.topIds,
                    gs.subIds,
                    gs.biomeIds
            );
            providerGridH = gs.heights;
            providerTopIds = gs.providerTopIds;
            providerSubIds = gs.providerSubIds;
            for (int lz = 0; lz < 16; lz++) {
                int gRow = (lz + 1) * GRID_PAD_SIZE;
                for (int lx = 0; lx < 16; lx++) {
                    int gIdx = gRow + (lx + 1);
                    int idx = (lz << 4) | lx;
                    int sy = gs.heights[gIdx];
                    surfaceYs[idx] = sy;
                    biomeIds[idx] = gs.biomeIds[gIdx];
                    providerTopIds[idx] = gs.topIds[gIdx];
                    providerSubIds[idx] = gs.subIds[gIdx];

                    int waterTopY = gs.waterTops[gIdx];
                    if (waterTopY > sy) {
                        int waterVY = (scaleY == 1) ? waterTopY : Math.floorDiv(waterTopY, scaleY);
                        hasWaterColumn[idx] = true;
                        colWaterTopBlockY[idx] = waterTopY;
                        colWaterTopVY[idx] = waterVY;
                        if (waterVY > maxWaterVY) {
                            maxWaterVY = waterVY;
                        }
                    }

                    int topY = quantizeSurfaceVoxelY(sy, scaleY, colWaterTopBlockY[idx], colWaterTopVY[idx], false);
                    if (topY < minVoxelY) minVoxelY = topY;
                    if (topY > maxVoxelY) maxVoxelY = topY;
                }
            }
        } else {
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

                    int waterTopY = terrain.resolveEffectiveWaterTopY(wx, sy, wz);
                    if (waterTopY > sy) {
                        int waterVY = (scaleY == 1) ? waterTopY : Math.floorDiv(waterTopY, scaleY);
                        hasWaterColumn[idx] = true;
                        colWaterTopBlockY[idx] = waterTopY;
                        colWaterTopVY[idx] = waterVY;
                        if (waterVY > maxWaterVY) {
                            maxWaterVY = waterVY;
                        }
                    }

                    int topY = quantizeSurfaceVoxelY(sy, scaleY, colWaterTopBlockY[idx], colWaterTopVY[idx], false);
                    if (topY < minVoxelY) minVoxelY = topY;
                    if (topY > maxVoxelY) maxVoxelY = topY;
                }
            }
        }

        StreamsReflowingRunner streamsBridge = engine.getStreamsReflowingRunner();
        boolean useRiverEngineCoarse = lodLevel >= 2
                && streamsBridge != null
                && streamsBridge.hasRiverEngineBridge()
                && streamsBridge.isAreaReadyOrRequest(
                        LodWorldPyramid.packKey(lodLevel, sx, 0, sz),
                        originWx + 8 * scaleXZ,
                        originWz + 8 * scaleXZ,
                        Math.max(64.0, scaleXZ * 10.0),
                        lodLevel <= 3);
        boolean allowRiverPlateBuild = false;
        if (useRiverEngineCoarse) {
            StreamsReflowingRunner.RiverColumnProbe probe = gs.riverProbe;
            for (int lz = 0; lz < 16; lz++) {
                int wz = originWz + lz * scaleXZ + sampleOffset;
                for (int lx = 0; lx < 16; lx++) {
                    int wx = originWx + lx * scaleXZ + sampleOffset;
                    int idx = (lz << 4) | lx;
                    int baseSy = surfaceYs[idx];
                    if (streamsBridge.sampleRiverColumn(wx, wz, baseSy, seaLevel, scaleXZ, allowRiverPlateBuild, probe)) {
                        int sy = probe.carvedSurfaceY;
                        surfaceYs[idx] = sy;
                        if (providerGridH != null) {
                            providerGridH[(lz + 1) * GRID_PAD_SIZE + (lx + 1)] = sy;
                        }
                        if (probe.inChannel && probe.waterTopY >= sy) {
                            int effWaterBlockY = Math.max(colWaterTopBlockY[idx], probe.waterTopY);
                            int effWaterVY = (scaleY == 1) ? effWaterBlockY : Math.floorDiv(effWaterBlockY, scaleY);
                            hasWaterColumn[idx] = true;
                            colWaterTopBlockY[idx] = effWaterBlockY;
                            colWaterTopVY[idx] = effWaterVY;
                            uplandRiver[idx] = true;
                            if (effWaterVY > maxWaterVY) {
                                maxWaterVY = effWaterVY;
                            }
                        }
                        int topY = quantizeSurfaceVoxelY(sy, scaleY, colWaterTopBlockY[idx], colWaterTopVY[idx], uplandRiver[idx]);
                        if (topY < minVoxelY) minVoxelY = topY;
                        if (topY > maxVoxelY) maxVoxelY = topY;
                    }
                }
            }
            // Carve 1-cell border ring in providerGridH so Tier 2/3 slope & cliff heights match river carving
            if (providerGridH != null) {
                for (int gz = 0; gz < GRID_PAD_SIZE; gz++) {
                    int wz = originWz + sampleOffset + (gz - 1) * scaleXZ;
                    boolean zBorder = (gz == 0 || gz == GRID_PAD_SIZE - 1);
                    int gRow = gz * GRID_PAD_SIZE;
                    for (int gx = 0; gx < GRID_PAD_SIZE; gx++) {
                        if (!zBorder && gx > 0 && gx < GRID_PAD_SIZE - 1) {
                            continue;
                        }
                        int wx = originWx + sampleOffset + (gx - 1) * scaleXZ;
                        int gIdx = gRow + gx;
                        if (streamsBridge.sampleRiverColumn(wx, wz, providerGridH[gIdx], seaLevel, scaleXZ, allowRiverPlateBuild, probe)) {
                            providerGridH[gIdx] = probe.carvedSurfaceY;
                        }
                    }
                }
            }
        }

        OrigeonCompat origeon = engine.getOrigeonCompat();
        boolean useOrigeon = origeon != null && origeon.isAvailable();
        boolean[] origeonLavaColumn = gs.origeonLavaColumn;
        int[] origeonTopOverride = gs.origeonTopOverride;
        int[] origeonSubOverride = gs.origeonSubOverride;
        int[] origeonSpanCount = gs.origeonSpanCount;
        int[][] origeonSpanLo = gs.origeonSpanLo;
        int[][] origeonSpanHi = gs.origeonSpanHi;
        byte[][] origeonSpanKind = gs.origeonSpanKind;
        int minOrigeonSpanVY = Integer.MAX_VALUE;
        int maxOrigeonSpanVY = Integer.MIN_VALUE;
        boolean anyOrigeonSpans = false;
        if (useOrigeon) {
            Arrays.fill(origeonLavaColumn, false);
            Arrays.fill(origeonTopOverride, -1);
            Arrays.fill(origeonSubOverride, -1);
            Arrays.fill(origeonSpanCount, 0);
            OrigeonCompat.ColumnProbe oProbe = gs.origeonProbe;
            boolean includeMacroSoil = (lodLevel >= 2);
            for (int lz = 0; lz < 16; lz++) {
                int wz = originWz + lz * scaleXZ + sampleOffset;
                for (int lx = 0; lx < 16; lx++) {
                    int wx = originWx + lx * scaleXZ + sampleOffset;
                    int idx = (lz << 4) | lx;
                    int sy = surfaceYs[idx];
                    if (origeon.sampleColumn(wx, wz, sy, includeMacroSoil, oProbe)) {
                        int clampedFluidY = Math.min(maxBuildY, oProbe.fluidTopY);
                        if (clampedFluidY > sy) {
                            int effFluidY = Math.max(colWaterTopBlockY[idx], clampedFluidY);
                            int effFluidVY = (scaleY == 1) ? effFluidY : Math.floorDiv(effFluidY, scaleY);
                            hasWaterColumn[idx] = true;
                            colWaterTopBlockY[idx] = effFluidY;
                            colWaterTopVY[idx] = effFluidVY;
                            if (oProbe.isLava) {
                                origeonLavaColumn[idx] = true;
                            }
                            if (effFluidVY > maxWaterVY) {
                                maxWaterVY = effFluidVY;
                            }
                        }
                        if (oProbe.overrideTopBlockId > 0) {
                            origeonTopOverride[idx] = oProbe.overrideTopBlockId;
                            origeonSubOverride[idx] = oProbe.overrideSubBlockId;
                        }
                        if (oProbe.spanCount > 0
                                && oProbe.spanLo != null && oProbe.spanHi != null && oProbe.spanKind != null) {
                            int sCount = Math.min(oProbe.spanCount,
                                    Math.min(oProbe.spanLo.length, Math.min(oProbe.spanHi.length, oProbe.spanKind.length)));
                            int kept = 0;
                            for (int s = 0; s < sCount; s++) {
                                int rawLo = Math.max(minBuildY, oProbe.spanLo[s]);
                                int rawHi = Math.min(maxBuildY, oProbe.spanHi[s] - 1);
                                if (shouldEmitCoarseSpan(rawLo, rawHi, scaleY, plainCoarse)) {
                                    kept++;
                                }
                            }
                            if (kept > 0) {
                                int[] sLo;
                                int[] sHi;
                                byte[] sKind;
                                if (kept == sCount) {
                                    sLo = Arrays.copyOf(oProbe.spanLo, sCount);
                                    sHi = Arrays.copyOf(oProbe.spanHi, sCount);
                                    sKind = Arrays.copyOf(oProbe.spanKind, sCount);
                                } else {
                                    sLo = new int[kept];
                                    sHi = new int[kept];
                                    sKind = new byte[kept];
                                    int out = 0;
                                    for (int s = 0; s < sCount; s++) {
                                        int rawLo = Math.max(minBuildY, oProbe.spanLo[s]);
                                        int rawHi = Math.min(maxBuildY, oProbe.spanHi[s] - 1);
                                        if (shouldEmitCoarseSpan(rawLo, rawHi, scaleY, plainCoarse)) {
                                            sLo[out] = oProbe.spanLo[s];
                                            sHi[out] = oProbe.spanHi[s];
                                            sKind[out] = oProbe.spanKind[s];
                                            out++;
                                        }
                                    }
                                }
                                origeonSpanCount[idx] = kept;
                                origeonSpanLo[idx] = sLo;
                                origeonSpanHi[idx] = sHi;
                                origeonSpanKind[idx] = sKind;
                                anyOrigeonSpans = true;
                                for (int s = 0; s < kept; s++) {
                                    int rawLo = Math.max(minBuildY, sLo[s]);
                                    int rawHi = Math.min(maxBuildY, sHi[s] - 1);
                                    int loVY = (scaleY == 1) ? rawLo : Math.floorDiv(rawLo, scaleY);
                                    int hiVY = (scaleY == 1) ? rawHi : Math.floorDiv(rawHi, scaleY);
                                    if (loVY < minOrigeonSpanVY) {
                                        minOrigeonSpanVY = loVY;
                                    }
                                    if (hiVY > maxOrigeonSpanVY) {
                                        maxOrigeonSpanVY = hiVY;
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        boolean evalSurfaceRules = (providerGridH == null) && (lodLevel <= 1) && terrain.hasSurfaceRules();
        Long2ObjectOpenHashMap<NoiseGraphCompiler.SurfaceRuleSession> chunkSurfaceSessions =
                evalSurfaceRules ? new Long2ObjectOpenHashMap<>(16) : null;

        // Sample 1-cell border outside this section so cliff walls connect seamlessly with neighboring coarse sections
        int minColBottomVY = Integer.MAX_VALUE;
        int cachedLowerBiomeId = Integer.MIN_VALUE;
        String cachedLowerBiomeKey = "";
        for (int lz = 0; lz < 16; lz++) {
            int wz = originWz + lz * scaleXZ + sampleOffset;
            for (int lx = 0; lx < 16; lx++) {
                int wx = originWx + lx * scaleXZ + sampleOffset;
                int idx = (lz << 4) | lx;
                int h = surfaceYs[idx];
                int hL, hR, hU, hD, hLU, hRU, hLD, hRD;
                if (providerGridH != null) {
                    int gx = lx + 1;
                    int gz = lz + 1;
                    int r0 = gz * GRID_PAD_SIZE;
                    int rU = (gz - 1) * GRID_PAD_SIZE;
                    int rD = (gz + 1) * GRID_PAD_SIZE;
                    hL = providerGridH[r0 + (gx - 1)];
                    hR = providerGridH[r0 + (gx + 1)];
                    hU = providerGridH[rU + gx];
                    hD = providerGridH[rD + gx];
                    hLU = providerGridH[rU + (gx - 1)];
                    hRU = providerGridH[rU + (gx + 1)];
                    hLD = providerGridH[rD + (gx - 1)];
                    hRD = providerGridH[rD + (gx + 1)];
                } else {
                    hL = lx > 0 ? surfaceYs[idx - 1]
                            : sampleBorderHeight(terrain, useExactChunkCache, wx - scaleXZ, wz, seaLevel, scaleXZ,
                                    useRiverEngineCoarse ? streamsBridge : null, allowRiverPlateBuild, gs.riverProbe);
                    hR = lx < 15 ? surfaceYs[idx + 1]
                            : sampleBorderHeight(terrain, useExactChunkCache, wx + scaleXZ, wz, seaLevel, scaleXZ,
                                    useRiverEngineCoarse ? streamsBridge : null, allowRiverPlateBuild, gs.riverProbe);
                    hU = lz > 0 ? surfaceYs[idx - 16]
                            : sampleBorderHeight(terrain, useExactChunkCache, wx, wz - scaleXZ, seaLevel, scaleXZ,
                                    useRiverEngineCoarse ? streamsBridge : null, allowRiverPlateBuild, gs.riverProbe);
                    hD = lz < 15 ? surfaceYs[idx + 16]
                            : sampleBorderHeight(terrain, useExactChunkCache, wx, wz + scaleXZ, seaLevel, scaleXZ,
                                    useRiverEngineCoarse ? streamsBridge : null, allowRiverPlateBuild, gs.riverProbe);
                    hLU = (lx > 0 && lz > 0) ? surfaceYs[idx - 17]
                            : sampleBorderHeight(terrain, useExactChunkCache, wx - scaleXZ, wz - scaleXZ, seaLevel, scaleXZ,
                                    useRiverEngineCoarse ? streamsBridge : null, allowRiverPlateBuild, gs.riverProbe);
                    hRU = (lx < 15 && lz > 0) ? surfaceYs[idx - 15]
                            : sampleBorderHeight(terrain, useExactChunkCache, wx + scaleXZ, wz - scaleXZ, seaLevel, scaleXZ,
                                    useRiverEngineCoarse ? streamsBridge : null, allowRiverPlateBuild, gs.riverProbe);
                    hLD = (lx > 0 && lz < 15) ? surfaceYs[idx + 15]
                            : sampleBorderHeight(terrain, useExactChunkCache, wx - scaleXZ, wz + scaleXZ, seaLevel, scaleXZ,
                                    useRiverEngineCoarse ? streamsBridge : null, allowRiverPlateBuild, gs.riverProbe);
                    hRD = (lx < 15 && lz < 15) ? surfaceYs[idx + 17]
                            : sampleBorderHeight(terrain, useExactChunkCache, wx + scaleXZ, wz + scaleXZ, seaLevel, scaleXZ,
                                    useRiverEngineCoarse ? streamsBridge : null, allowRiverPlateBuild, gs.riverProbe);
                }
                int rawSlope = Math.max(Math.max(Math.abs(h - hL), Math.abs(h - hR)),
                        Math.max(Math.abs(h - hU), Math.abs(h - hD)));
                float slopePerBlock = rawSlope / (float) scaleXZ;
                gs.slopePerBlock[idx] = slopePerBlock;
                int bId = biomeIds[idx];
                int fallbackTop = (lodLevel >= 2)
                        ? surfaceClassifier.chooseMacroSurfaceBlockId(bId, wx, h, wz, seaLevel, slopePerBlock)
                        : surfaceClassifier.chooseTopBlockId(bId, h, seaLevel, slopePerBlock);
                int fallbackSub = surfaceClassifier.chooseSubsurfaceBlockId(bId, h, seaLevel, slopePerBlock);
                int coarseCliff = surfaceClassifier.chooseMacroCliffBlockId(bId, wx, h, wz);
                int minNeighborH = Math.min(h, Math.min(
                        Math.min(Math.min(hL, hR), Math.min(hU, hD)),
                        Math.min(Math.min(hLU, hRU), Math.min(hLD, hRD))
                ));
                int maxNeighborH = Math.max(h, Math.max(Math.max(hL, hR), Math.max(hU, hD)));
                if (bId != cachedLowerBiomeId) {
                    cachedLowerBiomeId = bId;
                    cachedLowerBiomeKey = biomeColorMap.getBiomeKey(bId).toLowerCase();
                }
                String lowerBiomeKey = cachedLowerBiomeKey;

                if (lodLevel >= 1 && lodLevel <= 5) {
                    StreamsReflowingRunner streams = engine.getStreamsReflowingRunner();
                    int riverTopY = (streams != null)
                            ? streams.sampleMacroRiverWaterTopY(h, lowerBiomeKey, seaLevel, minNeighborH, maxNeighborH)
                            : StreamsReflowingRunner.estimateMacroRiverWaterTopY(false, h, lowerBiomeKey, seaLevel, minNeighborH, maxNeighborH);
                    if (riverTopY != Integer.MIN_VALUE && riverTopY >= h) {
                        int effWaterBlockY = Math.max(colWaterTopBlockY[idx], riverTopY);
                        int effWaterVY = (scaleY == 1) ? effWaterBlockY : Math.floorDiv(effWaterBlockY, scaleY);
                        hasWaterColumn[idx] = true;
                        colWaterTopBlockY[idx] = effWaterBlockY;
                        colWaterTopVY[idx] = effWaterVY;
                        uplandRiver[idx] = true;
                        if (effWaterVY > maxWaterVY) {
                            maxWaterVY = effWaterVY;
                        }
                    }
                }

                if (providerTopIds != null) {
                    int ruleTop = providerTopIds[idx];
                    int ruleSub = providerSubIds[idx];
                    int chosenCliff = terrain.getDefaultBlockId();
                    if (ruleTop > 0 && (ruleTop == engine.snowBlockId
                            || slopePerBlock < 1.25f || h < seaLevel || terrain.shouldSnowAt(wx, h + 1, wz))) {
                        topBlockIds[idx] = ruleTop;
                        subBlockIds[idx] = ruleSub > 0 ? ruleSub : fallbackSub;
                    } else if (slopePerBlock >= 1.25f && h >= seaLevel && !terrain.shouldSnowAt(wx, h + 1, wz)) {
                        topBlockIds[idx] = chosenCliff;
                        subBlockIds[idx] = chosenCliff;
                    } else {
                        topBlockIds[idx] = fallbackTop;
                        subBlockIds[idx] = fallbackSub;
                    }
                    cliffBlockIds[idx] = chosenCliff;
                } else if (chunkSurfaceSessions != null) {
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
                        int waterH = colWaterTopBlockY[idx] > h
                                ? (colWaterTopBlockY[idx] + 1)
                                : (h < seaLevel ? seaLevel : Integer.MIN_VALUE);
                        int ruleTop = session.sampleBlockId(wx, h, wz, 1, 64, waterH);
                        int ruleSub = session.sampleBlockId(wx, h - 1, wz, 2, 64, waterH);
                        int cliffY = Math.max(minBuildY, Math.min(h - 4, (h + minNeighborH) >> 1));
                        int cliffDepthAbove = Math.max(5, h - cliffY + 1);
                        int ruleCliff = session.sampleBlockId(wx, cliffY, wz, cliffDepthAbove, 64, waterH);
                        int chosenCliff = ruleCliff >= 0 ? ruleCliff : (cliffY < 0 ? engine.deepslateId : coarseCliff);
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

                if (useOrigeon && origeonTopOverride[idx] > 0) {
                    topBlockIds[idx] = origeonTopOverride[idx];
                    if (origeonSubOverride[idx] > 0) {
                        subBlockIds[idx] = origeonSubOverride[idx];
                        cliffBlockIds[idx] = origeonSubOverride[idx];
                    }
                }

                if (h >= seaLevel - 1 && !(useOrigeon && origeonLavaColumn[idx]) && terrain.shouldSnowAt(wx, h + 1, wz)) {
                    int tid = topBlockIds[idx];
                    if (scaleY == 1 || (providerTopIds != null && providerTopIds[idx] > 0)
                            || lowerBiomeKey.contains("snowy_taiga")) {
                        if (tid != engine.waterId && tid != engine.iceId
                                && tid != engine.snowLayerId && tid != engine.snowBlockId
                                && (slopePerBlock < 2.2f || tid != terrain.getDefaultBlockId())) {
                            snowColumn[idx] = true;
                        }
                    } else if (slopePerBlock < 2.2f) {
                        topBlockIds[idx] = engine.snowBlockId;
                    }
                }

                int topVY = quantizeSurfaceVoxelY(h, scaleY, colWaterTopBlockY[idx], colWaterTopVY[idx], uplandRiver[idx]);
                colTopVys[idx] = topVY;
                int neighborVY = scaleY == 1 ? minNeighborH : Math.floorDiv(minNeighborH, scaleY);
                int bottomVY;
                if (lodLevel >= 4) {
                    // Seal coarse LOD4..7 columns down to world floor; interior hidden voxels are culled by exposedFaceMask
                    // while exposed cliffs never hover over empty sky across lower vanilla/LOD borders.
                    bottomVY = minFloorVY;
                } else {
                    bottomVY = Math.max(minFloorVY, Math.min(topVY - Math.max(1, 4 / scaleY), neighborVY - 1));
                    if (lodLevel == 3) {
                        bottomVY = Math.max(minFloorVY, Math.min(bottomVY, topVY - Math.max(4, 64 / scaleY)));
                    }
                }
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

        ExactSeedStructurePlacer structurePlacer = engine.getExactStructurePlacer();
        ExactSeedTreePlacer treePlacer = engine.getExactTreePlacer();
        Lod1ExactFeatureOverlay lod1Overlay = (lodLevel == 1 && treePlacer != null)
                ? Lod1ExactFeatureOverlay.build(
                        engine, treePlacer, structurePlacer, engine.getStreamsReflowingRunner(),
                        sx, sz, seaLevel, topBlockIds, subBlockIds, cliffBlockIds, colTopVys)
                : null;
        if (lod1Overlay != null) {
            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    int idx = (lz << 4) | lx;
                    int minOv = lod1Overlay.colMinVY[idx];
                    if (lx > 0) minOv = Math.min(minOv, lod1Overlay.colMinVY[idx - 1]);
                    if (lx < 15) minOv = Math.min(minOv, lod1Overlay.colMinVY[idx + 1]);
                    if (lz > 0) minOv = Math.min(minOv, lod1Overlay.colMinVY[idx - 16]);
                    if (lz < 15) minOv = Math.min(minOv, lod1Overlay.colMinVY[idx + 16]);
                    if (minOv != Integer.MAX_VALUE) {
                        int sealedBottom = Math.max(minFloorVY, minOv - 1);
                        if (sealedBottom < colBottomVY[idx]) {
                            colBottomVY[idx] = sealedBottom;
                            if (sealedBottom < minColBottomVY) {
                                minColBottomVY = sealedBottom;
                            }
                        }
                    }
                }
            }
        }
        if (lod1Overlay == null && lodLevel >= 1 && lodLevel <= 3 && structurePlacer != null) {
            int maxWx = originWx + 16 * scaleXZ - 1;
            int maxWz = originWz + 16 * scaleXZ - 1;
            List<ExactSeedStructurePlacer.MacroStructureBox> macroBoxes =
                    structurePlacer.collectMacroFootprints(originWx, originWz, maxWx, maxWz);
            if (!macroBoxes.isEmpty()) {
                structureOccupied = gs.structureOccupied;
                structBaseVY = gs.structBaseVY;
                structWallTopVY = gs.structWallTopVY;
                structRoofTopVY = gs.structRoofTopVY;
                structWallBlock = gs.structWallBlock;
                structRoofBlock = gs.structRoofBlock;
                Arrays.fill(structureOccupied, false);
                Arrays.fill(structRoofTopVY, Integer.MIN_VALUE);

                for (int lz = 0; lz < 16; lz++) {
                    int cellZ0 = originWz + lz * scaleXZ;
                    int cellZ1 = cellZ0 + scaleXZ - 1;
                    for (int lx = 0; lx < 16; lx++) {
                        int cellX0 = originWx + lx * scaleXZ;
                        int cellX1 = cellX0 + scaleXZ - 1;
                        int idx = (lz << 4) | lx;
                        int sbId = biomeIds[idx];
                        if (sbId != cachedLowerBiomeId) {
                            cachedLowerBiomeId = sbId;
                            cachedLowerBiomeKey = biomeColorMap.getBiomeKey(sbId).toLowerCase();
                        }
                        String bKey = cachedLowerBiomeKey;
                        int surfY = surfaceYs[idx];
                        int topVY = quantizeSurfaceVoxelY(surfY, scaleY, colWaterTopBlockY[idx], colWaterTopVY[idx], uplandRiver[idx]);

                        for (int bIdx = 0; bIdx < macroBoxes.size(); bIdx++) {
                            ExactSeedStructurePlacer.MacroStructureBox box = macroBoxes.get(bIdx);
                            if (!box.intersectsXZ(cellX0, cellZ0, cellX1, cellZ1)) {
                                continue;
                            }
                            structureOccupied[idx] = true;
                            if (box.kind() == ExactSeedStructurePlacer.MacroKind.ROAD_OR_PLATFORM) {
                                if (!uplandRiver[idx] && !hasWaterColumn[idx] && surfY >= seaLevel - 1) {
                                    topBlockIds[idx] = (bKey.contains("desert") || bKey.contains("badlands"))
                                            ? engine.sandstoneId
                                            : engine.dirtPathId;
                                    snowColumn[idx] = false;
                                }
                                continue;
                            }

                            long packedPalette = surfaceClassifier.pickMacroStructureBlocks(box.kind(), bKey);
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
        CoarseCaveCarver.CoarseCaveGrid caveGrid = includeCoarseCaves
                ? caveCarver.buildCoarseCaveGrid(originWx, originWz, scaleXZ, scaleY, sampleOffset, useExactChunkCache, surfaceYs)
                : null;

        int maxCanopyReach = (lodLevel >= 1 && lodLevel <= 4)
                ? (Math.max(2, 8 / scaleY) + (emitSnowLayer ? 1 : 0))
                : (emitSnowLayer ? 2 : 1);
        int topReachY = Math.max(maxVoxelY + maxCanopyReach, Math.max(maxWaterVY, Math.max(maxStructureVY, maxOrigeonSpanVY)));
        int bottomReachY = Math.max(minFloorVY, Math.min(minVoxelY - 3, minColBottomVY));
        if (minOrigeonSpanVY != Integer.MAX_VALUE) {
            bottomReachY = Math.min(bottomReachY, Math.max(minFloorVY, minOrigeonSpanVY));
        }
        if (lod1Overlay != null && lod1Overlay.minReachVY != Integer.MAX_VALUE) {
            bottomReachY = Math.min(bottomReachY, lod1Overlay.minReachVY);
            topReachY = Math.max(topReachY, lod1Overlay.maxReachVY);
        }
        if (caveGrid != null) {
            bottomReachY = Math.min(bottomReachY, caveGrid.floorVY);
        }
        int minSecY = Math.floorDiv(bottomReachY, 16);
        int maxSecY = Math.floorDiv(topReachY, 16);

        List<AutonomousWorldGenEngine.GeneratedSectionData> sections = new ArrayList<>();
        Int2ObjectOpenHashMap<int[]> colorSections = new Int2ObjectOpenHashMap<>(Math.max(4, maxSecY - minSecY + 1));
        int minVisibleSecY = Integer.MAX_VALUE;
        int maxVisibleSecY = Integer.MIN_VALUE;
        if (lod1Overlay == null && caveGrid == null && lodLevel >= 2) {
            int[] visRange = buildCoarseSectionsViaSpans(
                    gs, lodLevel, scaleXZ, scaleY, plainCoarse, emitSnowLayer,
                    originWx, originWz, sampleOffset, seaLevel, minBuildY, maxBuildY,
                    minFloorVY, topReachY, useOrigeon, origeon, anyOrigeonSpans,
                    structureOccupied, structBaseVY, structWallTopVY, structRoofTopVY,
                    structWallBlock, structRoofBlock,
                    sections, colorSections
            );
            minVisibleSecY = visRange[0];
            maxVisibleSecY = visRange[1];
        } else
        for (int secY = minSecY; secY <= maxSecY; secY++) {
            int[] colors = gs.stageColors;
            long[] uvs = gs.stageUvs;
            Arrays.fill(colors, 0);
            Arrays.fill(uvs, 0L);
            int[] subBoxes = null;
            boolean any = false;
            int secBaseVY = secY * 16;
            int[] ovColors = (lod1Overlay != null) ? lod1Overlay.colorSections.get(secY) : null;
            long[] ovUvs = (lod1Overlay != null) ? lod1Overlay.uvSections.get(secY) : null;
            int[] ovSubs = (lod1Overlay != null && lod1Overlay.waterSubSections != null)
                    ? lod1Overlay.waterSubSections.get(secY) : null;

            for (int lz = 0; lz < 16; lz++) {
                int wz = originWz + lz * scaleXZ + sampleOffset;
                for (int lx = 0; lx < 16; lx++) {
                    int wx = originWx + lx * scaleXZ + sampleOffset;
                    int colIdx = (lz << 4) | lx;
                    int syBlock = surfaceYs[colIdx];
                    boolean isRiverCell = uplandRiver[colIdx];
                    boolean hasWater = hasWaterColumn[colIdx];
                    int topVY = quantizeSurfaceVoxelY(syBlock, scaleY, colWaterTopBlockY[colIdx], colWaterTopVY[colIdx], isRiverCell);
                    int bId = biomeIds[colIdx];
                    int topId = topBlockIds[colIdx];
                    int subId = subBlockIds[colIdx];
                    int cliffId = cliffBlockIds[colIdx];

                    int effWaterVY = colWaterTopVY[colIdx];
                    int effWaterBlockY = colWaterTopBlockY[colIdx];
                    int colOvMinVY = (lod1Overlay != null) ? lod1Overlay.colMinVY[colIdx] : Integer.MAX_VALUE;
                    int localMin = Math.max(secBaseVY, colBottomVY[colIdx]);
                    int rawColMax = hasWater ? Math.max(topVY, effWaterVY) : topVY;
                    if (lod1Overlay != null && colOvMinVY <= rawColMax) {
                        rawColMax = colOvMinVY - 1;
                    }
                    int localMax = Math.min(secBaseVY + 15, rawColMax);
                    boolean isOrigeonLava = useOrigeon && origeonLavaColumn[colIdx];
                    boolean freezeWater = hasWater && !isOrigeonLava
                            && ((effWaterVY >= localMin && effWaterVY <= localMax && effWaterVY > topVY)
                            || (isRiverCell && effWaterVY == topVY))
                            && terrain.shouldSnowAt(wx, effWaterBlockY + 1, wz);
                    for (int vy = localMin; vy <= localMax; vy++) {
                        int ly = vy - secBaseVY;
                        int vIdx = LodSection.index(lx, ly, lz);
                        if (caveGrid != null && vy <= topVY - 2 && vy >= caveGrid.floorVY && vy <= caveGrid.maxCaveVY) {
                            byte cell = caveGrid.cellAt(lx, vy, lz);
                            if (cell != 0) {
                                byte fPart = caveGrid.formationPartAt(lx, vy, lz);
                                if (fPart != 0) {
                                    caveCarver.emitCoarseFormationVoxel(fPart, bId, wx, wz, vIdx, colors, uvs);
                                    any = true;
                                } else if (caveCarver.emitCoarseCaveFluidVoxel(cell, bId, wx, wz, vIdx, colors, uvs)) {
                                    any = true;
                                }
                                continue;
                            }
                            int exposedTheme = caveGrid.adjacentNonSolidTheme(lx, vy, lz);
                            if (exposedTheme != 0) {
                                caveCarver.emitCoarseCaveWallVoxel(exposedTheme, bId, lx, vy * scaleY, lz, wx, wz, vIdx, colors, uvs);
                                any = true;
                                continue;
                            }
                        }
                        int blockId;
                        int subDepth = Math.max(1, 2 / scaleY);
                        if (vy > topVY || (isRiverCell && vy == topVY && effWaterVY >= topVY)) {
                            blockId = isOrigeonLava
                                    ? origeon.getLavaId()
                                    : ((vy == effWaterVY && freezeWater) ? engine.iceId : engine.waterId);
                        } else {
                            blockId = (vy == topVY ? topId : (vy >= topVY - subDepth ? subId : cliffId));
                        }
                        int color = visualMapper.resolveColor(blockId, bId, wx, wz);
                        if (color != 0) {
                            colors[vIdx] = color;
                            uvs[vIdx] = visualMapper.resolveAtlasUv(blockId);
                            if (scaleY > 1 && vy == effWaterVY && blockId == engine.waterId) {
                                int waterSub = LodSection.encodeSurfaceWaterTopSubBox(effWaterBlockY, vy, scaleY, seaLevel);
                                if (waterSub != 0) {
                                    if (subBoxes == null) {
                                        subBoxes = new int[LodSection.VOLUME];
                                    }
                                    subBoxes[vIdx] = waterSub;
                                }
                            }
                            any = true;
                        }
                    }

                    if (caveGrid != null) {
                        int caveStartVY = Math.max(secBaseVY, caveGrid.floorVY);
                        int caveEndVY = Math.min(secBaseVY + 15, Math.min(caveGrid.maxCaveVY, colBottomVY[colIdx] - 1));
                        if (caveStartVY <= caveEndVY && caveCarver.emitCoarseCaveColumnVoxels(
                                caveGrid, lx, lz, wx, wz, scaleY, secBaseVY, caveStartVY, caveEndVY, bId, colors, uvs)) {
                            any = true;
                        }
                    }

                    if (lod1Overlay != null) {
                        if (ovColors != null && colOvMinVY <= lod1Overlay.colMaxVY[colIdx]) {
                            int ovStart = Math.max(secBaseVY, colOvMinVY);
                            int ovEnd = Math.min(secBaseVY + 15, lod1Overlay.colMaxVY[colIdx]);
                            for (int vy = ovStart; vy <= ovEnd; vy++) {
                                int vIdx = LodSection.index(lx, vy - secBaseVY, lz);
                                int oc = ovColors[vIdx];
                                if (oc != 0) {
                                    colors[vIdx] = oc;
                                    if (ovUvs != null) {
                                        uvs[vIdx] = ovUvs[vIdx];
                                    }
                                    if (ovSubs != null && ovSubs[vIdx] != 0) {
                                        if (subBoxes == null) {
                                            subBoxes = new int[LodSection.VOLUME];
                                        }
                                        subBoxes[vIdx] = ovSubs[vIdx];
                                    }
                                    any = true;
                                }
                            }
                        }
                        if (useOrigeon && anyOrigeonSpans && origeonSpanCount[colIdx] > 0
                                && emitOrigeonSpans(origeon, origeonSpanCount[colIdx],
                                        origeonSpanLo[colIdx], origeonSpanHi[colIdx], origeonSpanKind[colIdx],
                                        visualMapper, wx, wz,
                                        minBuildY, maxBuildY,
                                        scaleY, plainCoarse, secBaseVY, lx, lz, bId, colors, uvs)) {
                            any = true;
                        }
                        continue;
                    }

                    if (useOrigeon && anyOrigeonSpans && origeonSpanCount[colIdx] > 0
                            && emitOrigeonSpans(origeon, origeonSpanCount[colIdx],
                                    origeonSpanLo[colIdx], origeonSpanHi[colIdx], origeonSpanKind[colIdx],
                                    visualMapper, wx, wz,
                                    minBuildY, maxBuildY,
                                    scaleY, plainCoarse, secBaseVY, lx, lz, bId, colors, uvs)) {
                        any = true;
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

                    // Thin snow layer on near LOD1 mountains & cliffs; on plain coarse levels tint top voxel directly
                    // instead of bloating a 1/8-block snow_layer into a scaleY-tall floating cap.
                    if (snowColumn[colIdx] && !cellHasStruct && !isRiverCell) {
                        if (emitSnowLayer) {
                            int snowVY = topVY + 1;
                            if (snowVY >= secBaseVY && snowVY <= secBaseVY + 15) {
                                int snowColor = visualMapper.resolveColor(engine.snowLayerId, bId, wx, wz);
                                if (snowColor != 0) {
                                    int vIdx = LodSection.index(lx, snowVY - secBaseVY, lz);
                                    colors[vIdx] = snowColor;
                                    uvs[vIdx] = visualMapper.resolveAtlasUv(engine.snowLayerId);
                                    any = true;
                                }
                            }
                        } else if (!hasWater && gs.slopePerBlock[colIdx] < 2.2f
                                && topVY >= secBaseVY && topVY <= secBaseVY + 15) {
                            int snowColor = visualMapper.resolveColor(engine.snowBlockId, bId, wx, wz);
                            if (snowColor != 0) {
                                int vIdx = LodSection.index(lx, topVY - secBaseVY, lz);
                                colors[vIdx] = snowColor;
                                uvs[vIdx] = visualMapper.resolveAtlasUv(engine.snowBlockId);
                                any = true;
                            }
                        }
                    }

                    // Smooth, clustered multi-ring forest transition across LOD1..LOD7
                    boolean underFloatingSpan = useOrigeon && anyOrigeonSpans
                            && hasFloatingSpanAbove(origeonSpanCount[colIdx], origeonSpanLo[colIdx], syBlock);
                    float maxTreeSlope = terrain.hasGeneratorForestCover() ? 0.65f : 0.78f;
                    if (lodLevel >= 1 && !cellHasStruct && !isRiverCell && !hasWater && !underFloatingSpan
                            && syBlock >= seaLevel && syBlock >= effWaterBlockY
                            && gs.slopePerBlock[colIdx] <= maxTreeSlope
                            && surfaceClassifier.canSupportCoarseTrees(bId, topId)) {
                        float excess = canopyModel.sampleCoarseTreeExcess(bId, wx, syBlock, wz, scaleXZ, lodLevel);
                        if (excess > 0.0f) {
                            long speciesPacked = canopyModel.pickCoarseTreeBlocks(bId, wx, wz);
                            int canopyBlock = (int) speciesPacked;
                            int leafColor = visualMapper.resolveColor(canopyBlock, bId, wx, wz);
                            long leafUv = visualMapper.resolveAtlasUv(canopyBlock);
                            if (leafColor != 0) {
                                if (lodLevel <= 2) {
                                    float crownHash = ZeroLockPrng.nextFloat(ZeroLockPrng.hashCoords(
                                            engine.worldSeed, Math.floorDiv(wx, scaleXZ * 2), Math.floorDiv(wz, scaleXZ * 2),
                                            ZeroLockPrng.TREE_SALT ^ 0xD6E8FEB86659FD93L));
                                    int crownH;
                                    if (scaleY <= 1) {
                                        crownH = (lodLevel == 1)
                                                ? (excess > 0.55f ? 5 : (excess > 0.25f ? 4 : 3))
                                                : (excess > 0.50f ? 4 : 3);
                                    } else if (scaleY == 2) {
                                        crownH = (excess > 0.60f && crownHash > 0.30f) ? 3
                                                : ((excess > 0.25f || crownHash > 0.50f) ? 2 : 1);
                                    } else {
                                        crownH = (excess > 0.55f && crownHash > 0.35f) ? 2 : 1;
                                    }
                                    for (int dy = 1; dy <= crownH; dy++) {
                                        int vy = topVY + dy;
                                        if (vy < secBaseVY || vy > secBaseVY + 15) {
                                            continue;
                                        }
                                        int vIdx = LodSection.index(lx, vy - secBaseVY, lz);
                                        colors[vIdx] = leafColor;
                                        uvs[vIdx] = leafUv;
                                        any = true;
                                    }
                                    int canopyTop = topVY + crownH;
                                    if (emitSnowLayer && snowColumn[colIdx] && canopyTop + 1 >= secBaseVY && canopyTop + 1 <= secBaseVY + 15) {
                                        int snowColor = visualMapper.resolveColor(engine.snowLayerId, bId, wx, wz);
                                        if (snowColor != 0) {
                                            int sIdx = LodSection.index(lx, canopyTop + 1 - secBaseVY, lz);
                                            colors[sIdx] = snowColor;
                                            uvs[sIdx] = visualMapper.resolveAtlasUv(engine.snowLayerId);
                                            any = true;
                                        }
                                    }
                                } else if (lodLevel == 3) {
                                    float crownHash = ZeroLockPrng.nextFloat(ZeroLockPrng.hashCoords(
                                            engine.worldSeed, Math.floorDiv(wx, 8), Math.floorDiv(wz, 8),
                                            ZeroLockPrng.TREE_SALT ^ 0xD6E8FEB86659FD93L));
                                    int rawLayers = CoarseCanopyModel.computeLod3CanopyVoxelHeight(excess, crownHash);
                                    int layers = (scaleY <= 2) ? rawLayers : ((scaleY == 4) ? Math.max(1, (rawLayers + 1) >> 1) : 1);
                                    int canopyTop = topVY + layers;
                                    for (int vy = Math.max(secBaseVY, topVY + 1); vy <= Math.min(secBaseVY + 15, canopyTop); vy++) {
                                        int vIdx = LodSection.index(lx, vy - secBaseVY, lz);
                                        colors[vIdx] = leafColor;
                                        uvs[vIdx] = leafUv;
                                        any = true;
                                    }
                                    if (emitSnowLayer && snowColumn[colIdx] && canopyTop + 1 >= secBaseVY && canopyTop + 1 <= secBaseVY + 15) {
                                        int snowColor = visualMapper.resolveColor(engine.snowLayerId, bId, wx, wz);
                                        if (snowColor != 0) {
                                            int sIdx = LodSection.index(lx, canopyTop + 1 - secBaseVY, lz);
                                            colors[sIdx] = snowColor;
                                            uvs[sIdx] = visualMapper.resolveAtlasUv(engine.snowLayerId);
                                            any = true;
                                        }
                                    }
                                } else if (lodLevel == 4) {
                                    float crownHash = ZeroLockPrng.nextFloat(ZeroLockPrng.hashCoords(
                                            engine.worldSeed, Math.floorDiv(wx, 16), Math.floorDiv(wz, 16),
                                            ZeroLockPrng.TREE_SALT ^ 0xD6E8FEB86659FD93L));
                                    int rawLayers = CoarseCanopyModel.computeLod4CanopyVoxelHeight(excess, crownHash);
                                    int layers = (scaleY <= 2) ? rawLayers : ((scaleY == 4) ? Math.max(1, (rawLayers + 1) >> 1) : 1);
                                    int canopyTop = topVY + layers;
                                    for (int vy = Math.max(secBaseVY, topVY + 1); vy <= Math.min(secBaseVY + 15, canopyTop); vy++) {
                                        int vIdx = LodSection.index(lx, vy - secBaseVY, lz);
                                        colors[vIdx] = leafColor;
                                        uvs[vIdx] = leafUv;
                                        any = true;
                                    }
                                    if (emitSnowLayer && snowColumn[colIdx] && canopyTop + 1 >= secBaseVY && canopyTop + 1 <= secBaseVY + 15) {
                                        int snowColor = visualMapper.resolveColor(engine.snowLayerId, bId, wx, wz);
                                        if (snowColor != 0) {
                                            int sIdx = LodSection.index(lx, canopyTop + 1 - secBaseVY, lz);
                                            colors[sIdx] = snowColor;
                                            uvs[sIdx] = visualMapper.resolveAtlasUv(engine.snowLayerId);
                                            any = true;
                                        }
                                    }
                                } else {
                                    int groundColor = visualMapper.resolveColor(topId, bId, wx, wz);
                                    int blendedColor = (groundColor != 0)
                                            ? CoarseCanopyModel.blendForestCarpetSrgb(groundColor, leafColor, excess)
                                            : leafColor;
                                    if (topVY >= secBaseVY && topVY <= secBaseVY + 15) {
                                        int vIdx = LodSection.index(lx, topVY - secBaseVY, lz);
                                        colors[vIdx] = blendedColor;
                                        uvs[vIdx] = leafUv;
                                        any = true;
                                    }
                                    if (lodLevel == 5 && scaleY <= 16 && excess > 0.60f) {
                                        float peakHash = ZeroLockPrng.nextFloat(ZeroLockPrng.hashCoords(
                                                engine.worldSeed, Math.floorDiv(wx, 32), Math.floorDiv(wz, 32),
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
                int[] committedColors = colors.clone();
                long[] committedUvs = uvs.clone();
                colorSections.put(secY, committedColors);
                if (secY < minVisibleSecY) minVisibleSecY = secY;
                if (secY > maxVisibleSecY) maxVisibleSecY = secY;
                sections.add(new AutonomousWorldGenEngine.GeneratedSectionData(
                        secY, committedColors, committedUvs, subBoxes, null, null, null));
            }
        }
        if (anyOrigeonSpans) {
            Arrays.fill(origeonSpanLo, null);
            Arrays.fill(origeonSpanHi, null);
            Arrays.fill(origeonSpanKind, null);
        }
        if (!sections.isEmpty()) {
            Int2ObjectOpenHashMap<byte[]> skySections =
                    LodSkyLightSolver.solveColumnSkyLight(colorSections, minVisibleSecY, maxVisibleSecY);
            for (int i = 0; i < sections.size(); i++) {
                AutonomousWorldGenEngine.GeneratedSectionData secData = sections.get(i);
                byte[] sl = skySections.get(secData.sy());
                if (sl != null) {
                    sections.set(i, new AutonomousWorldGenEngine.GeneratedSectionData(
                            secData.sy(), secData.colors(), secData.uvs(),
                            secData.subBoxes(), secData.blockIds(), secData.blockLights(), sl));
                }
            }
        }
        return new AutonomousWorldGenEngine.GeneratedLodColumn(lodLevel, sx, sz, sections);
    }

    private int[] buildCoarseSectionsViaSpans(
            CoarseGridScratch gs,
            int lodLevel,
            int scaleXZ,
            int scaleY,
            boolean plainCoarse,
            boolean emitSnowLayer,
            int originWx,
            int originWz,
            int sampleOffset,
            int seaLevel,
            int minBuildY,
            int maxBuildY,
            int minFloorVY,
            int topReachY,
            boolean useOrigeon,
            OrigeonCompat origeon,
            boolean anyOrigeonSpans,
            @javax.annotation.Nullable boolean[] structureOccupied,
            @javax.annotation.Nullable int[] structBaseVY,
            @javax.annotation.Nullable int[] structWallTopVY,
            @javax.annotation.Nullable int[] structRoofTopVY,
            @javax.annotation.Nullable int[] structWallBlock,
            @javax.annotation.Nullable int[] structRoofBlock,
            List<AutonomousWorldGenEngine.GeneratedSectionData> outSections,
            Int2ObjectOpenHashMap<int[]> outColorSections
    ) {
        var terrain = engine.terrain;
        var visualMapper = engine.visualMapper;
        ColumnSpanBuffer buf = gs.spanBuffer;
        SpanSectionWriter writer = gs.spanWriter;
        int maxVYBound = Math.max(minFloorVY, topReachY + 16);
        buf.reset(minFloorVY, maxVYBound);
        Arrays.fill(gs.colWaterSubBox, 0);
        Arrays.fill(gs.colWaterSubVY, Integer.MIN_VALUE);

        int[] surfaceYs = gs.colSurfaceYs;
        int[] biomeIds = gs.colBiomeIds;
        int[] topBlockIds = gs.colTopBlockIds;
        int[] subBlockIds = gs.colSubBlockIds;
        int[] cliffBlockIds = gs.colCliffBlockIds;
        int[] colBottomVY = gs.colBottomVY;
        int[] colWaterTopBlockY = gs.colWaterTopBlockY;
        int[] colWaterTopVY = gs.colWaterTopVY;
        boolean[] hasWaterColumn = gs.hasWaterColumn;
        boolean[] uplandRiver = gs.uplandRiver;
        boolean[] snowColumn = gs.snowColumn;
        boolean[] origeonLavaColumn = gs.origeonLavaColumn;
        int[] origeonSpanCount = gs.origeonSpanCount;
        int[][] origeonSpanLo = gs.origeonSpanLo;
        int[][] origeonSpanHi = gs.origeonSpanHi;
        byte[][] origeonSpanKind = gs.origeonSpanKind;
        int subDepth = Math.max(1, 2 / scaleY);
        float maxTreeSlope = terrain.hasGeneratorForestCover() ? 0.65f : 0.78f;
        int origeonLavaId = useOrigeon ? origeon.getLavaId() : engine.lavaId;

        for (int lz = 0; lz < 16; lz++) {
            int wz = originWz + lz * scaleXZ + sampleOffset;
            for (int lx = 0; lx < 16; lx++) {
                int wx = originWx + lx * scaleXZ + sampleOffset;
                int colIdx = (lz << 4) | lx;
                int syBlock = surfaceYs[colIdx];
                boolean isRiverCell = uplandRiver[colIdx];
                boolean hasWater = hasWaterColumn[colIdx];
                int effWaterVY = colWaterTopVY[colIdx];
                int effWaterBlockY = colWaterTopBlockY[colIdx];
                int topVY = quantizeSurfaceVoxelY(syBlock, scaleY, effWaterBlockY, effWaterVY, isRiverCell);
                int bId = biomeIds[colIdx];
                int topId = topBlockIds[colIdx];
                int subId = subBlockIds[colIdx];
                int cliffId = cliffBlockIds[colIdx];
                int localMin = colBottomVY[colIdx];
                boolean isOrigeonLava = useOrigeon && origeonLavaColumn[colIdx];
                boolean freezeWater = hasWater && !isOrigeonLava
                        && (effWaterVY > topVY || (isRiverCell && effWaterVY == topVY))
                        && terrain.shouldSnowAt(wx, effWaterBlockY + 1, wz);
                boolean cellHasStruct = (structureOccupied != null && structureOccupied[colIdx]);

                // Pre-compute snow/canopy once per column (instead of once per section Y)
                boolean plainSnowTop = snowColumn[colIdx] && !cellHasStruct && !isRiverCell
                        && !emitSnowLayer && !hasWater && gs.slopePerBlock[colIdx] < 2.2f;
                int canopyLayers = 0;
                int leafColor = 0;
                long leafUv = 0L;
                int carpetColor = 0;
                boolean underFloatingSpan = useOrigeon && anyOrigeonSpans
                        && hasFloatingSpanAbove(origeonSpanCount[colIdx], origeonSpanLo[colIdx], syBlock);
                if (!cellHasStruct && !isRiverCell && !hasWater && !underFloatingSpan
                        && syBlock >= seaLevel && syBlock >= effWaterBlockY
                        && gs.slopePerBlock[colIdx] <= maxTreeSlope
                        && surfaceClassifier.canSupportCoarseTrees(bId, topId)) {
                    float excess = canopyModel.sampleCoarseTreeExcess(bId, wx, syBlock, wz, scaleXZ, lodLevel);
                    if (excess > 0.0f) {
                        int canopyBlock = (int) canopyModel.pickCoarseTreeBlocks(bId, wx, wz);
                        leafColor = visualMapper.resolveColor(canopyBlock, bId, wx, wz);
                        if (leafColor != 0) {
                            leafUv = visualMapper.resolveAtlasUv(canopyBlock);
                            if (lodLevel == 2) {
                                float crownHash = ZeroLockPrng.nextFloat(ZeroLockPrng.hashCoords(
                                        engine.worldSeed, Math.floorDiv(wx, scaleXZ * 2), Math.floorDiv(wz, scaleXZ * 2),
                                        ZeroLockPrng.TREE_SALT ^ 0xD6E8FEB86659FD93L));
                                if (scaleY <= 1) {
                                    canopyLayers = excess > 0.50f ? 4 : 3;
                                } else if (scaleY == 2) {
                                    canopyLayers = (excess > 0.60f && crownHash > 0.30f) ? 3
                                            : ((excess > 0.25f || crownHash > 0.50f) ? 2 : 1);
                                } else {
                                    canopyLayers = (excess > 0.55f && crownHash > 0.35f) ? 2 : 1;
                                }
                            } else if (lodLevel == 3) {
                                float crownHash = ZeroLockPrng.nextFloat(ZeroLockPrng.hashCoords(
                                        engine.worldSeed, Math.floorDiv(wx, 8), Math.floorDiv(wz, 8),
                                        ZeroLockPrng.TREE_SALT ^ 0xD6E8FEB86659FD93L));
                                int rawLayers = CoarseCanopyModel.computeLod3CanopyVoxelHeight(excess, crownHash);
                                canopyLayers = (scaleY <= 2) ? rawLayers : ((scaleY == 4) ? Math.max(1, (rawLayers + 1) >> 1) : 1);
                            } else if (lodLevel == 4) {
                                float crownHash = ZeroLockPrng.nextFloat(ZeroLockPrng.hashCoords(
                                        engine.worldSeed, Math.floorDiv(wx, 16), Math.floorDiv(wz, 16),
                                        ZeroLockPrng.TREE_SALT ^ 0xD6E8FEB86659FD93L));
                                int rawLayers = CoarseCanopyModel.computeLod4CanopyVoxelHeight(excess, crownHash);
                                canopyLayers = (scaleY <= 2) ? rawLayers : ((scaleY == 4) ? Math.max(1, (rawLayers + 1) >> 1) : 1);
                            } else {
                                int groundColor = visualMapper.resolveColor(topId, bId, wx, wz);
                                carpetColor = (groundColor != 0)
                                        ? CoarseCanopyModel.blendForestCarpetSrgb(groundColor, leafColor, excess)
                                        : leafColor;
                                if (lodLevel == 5 && scaleY <= 16 && excess > 0.60f) {
                                    float peakHash = ZeroLockPrng.nextFloat(ZeroLockPrng.hashCoords(
                                            engine.worldSeed, Math.floorDiv(wx, 32), Math.floorDiv(wz, 32),
                                            ZeroLockPrng.TREE_SALT ^ 0x94D049BB133111EBL));
                                    if (peakHash > 0.44f) {
                                        canopyLayers = 1;
                                        leafColor = carpetColor;
                                    }
                                }
                            }
                        }
                    }
                }

                buf.beginColumn(lx, lz);
                int cliffTopExcl = Math.min(topVY, topVY - subDepth);
                if (localMin < cliffTopExcl) {
                    int cliffColor = visualMapper.resolveColor(cliffId, bId, wx, wz);
                    if (cliffColor != 0) {
                        buf.addSpan(localMin, cliffTopExcl, cliffColor,
                                visualMapper.resolveAtlasUv(cliffId), ColumnSpanBuffer.FLAG_SOLID);
                    }
                }
                int subStart = Math.max(localMin, topVY - subDepth);
                if (subStart < topVY) {
                    int subColor = visualMapper.resolveColor(subId, bId, wx, wz);
                    if (subColor != 0) {
                        buf.addSpan(subStart, topVY, subColor,
                                visualMapper.resolveAtlasUv(subId), ColumnSpanBuffer.FLAG_SOLID);
                    }
                }
                if (topVY >= localMin) {
                    if (isRiverCell && effWaterVY >= topVY) {
                        int blockId = isOrigeonLava ? origeonLavaId : ((topVY == effWaterVY && freezeWater) ? engine.iceId : engine.waterId);
                        int c = visualMapper.resolveColor(blockId, bId, wx, wz);
                        if (c != 0) {
                            byte fl = isOrigeonLava ? ColumnSpanBuffer.FLAG_LAVA
                                    : (blockId == engine.iceId ? ColumnSpanBuffer.FLAG_SOLID : ColumnSpanBuffer.FLAG_WATER);
                            buf.addVoxel(topVY, c, visualMapper.resolveAtlasUv(blockId), fl);
                            if (scaleY > 1 && topVY == effWaterVY && blockId == engine.waterId) {
                                gs.colWaterSubBox[colIdx] = LodSection.encodeSurfaceWaterTopSubBox(effWaterBlockY, topVY, scaleY, seaLevel);
                                gs.colWaterSubVY[colIdx] = effWaterVY;
                            }
                        }
                    } else if (carpetColor != 0) {
                        buf.addVoxel(topVY, carpetColor, leafUv, ColumnSpanBuffer.FLAG_SOLID);
                    } else if (plainSnowTop) {
                        int sc = visualMapper.resolveColor(engine.snowBlockId, bId, wx, wz);
                        if (sc != 0) {
                            buf.addVoxel(topVY, sc, visualMapper.resolveAtlasUv(engine.snowBlockId), ColumnSpanBuffer.FLAG_SOLID);
                        }
                    } else {
                        int tc = visualMapper.resolveColor(topId, bId, wx, wz);
                        if (tc != 0) {
                            buf.addVoxel(topVY, tc, visualMapper.resolveAtlasUv(topId), ColumnSpanBuffer.FLAG_SOLID);
                        }
                    }
                }
                if (hasWater && effWaterVY > topVY) {
                    int fluidStart = Math.max(localMin, topVY + 1);
                    int bodyEnd = freezeWater ? effWaterVY : (effWaterVY + 1);
                    if (fluidStart < bodyEnd) {
                        int fid = isOrigeonLava ? origeonLavaId : engine.waterId;
                        int fc = visualMapper.resolveColor(fid, bId, wx, wz);
                        if (fc != 0) {
                            byte fl = isOrigeonLava ? ColumnSpanBuffer.FLAG_LAVA : ColumnSpanBuffer.FLAG_WATER;
                            buf.addSpan(fluidStart, bodyEnd, fc, visualMapper.resolveAtlasUv(fid), fl);
                            if (!freezeWater && scaleY > 1 && fid == engine.waterId) {
                                gs.colWaterSubBox[colIdx] = LodSection.encodeSurfaceWaterTopSubBox(effWaterBlockY, effWaterVY, scaleY, seaLevel);
                                gs.colWaterSubVY[colIdx] = effWaterVY;
                            }
                        }
                    }
                    if (freezeWater && effWaterVY >= localMin) {
                        int ic = visualMapper.resolveColor(engine.iceId, bId, wx, wz);
                        if (ic != 0) {
                            buf.addVoxel(effWaterVY, ic, visualMapper.resolveAtlasUv(engine.iceId), ColumnSpanBuffer.FLAG_SOLID);
                        }
                    }
                }

                if (useOrigeon && anyOrigeonSpans && origeonSpanCount[colIdx] > 0) {
                    int sCount = origeonSpanCount[colIdx];
                    int[] sLo = origeonSpanLo[colIdx];
                    int[] sHi = origeonSpanHi[colIdx];
                    byte[] sKind = origeonSpanKind[colIdx];
                    if (sLo != null && sHi != null && sKind != null) {
                        for (int s = 0; s < sCount; s++) {
                            int rawLo = Math.max(minBuildY, sLo[s]);
                            int rawHiExcl = sHi[s];
                            int rawHi = Math.min(maxBuildY, rawHiExcl - 1);
                            if (!shouldEmitCoarseSpan(rawLo, rawHi, scaleY, plainCoarse)) {
                                continue;
                            }
                            int loVY = (scaleY == 1) ? rawLo : Math.floorDiv(rawLo, scaleY);
                            int hiVY = (scaleY == 1) ? rawHi : Math.floorDiv(rawHi, scaleY);
                            byte kind = sKind[s];
                            byte fl = (kind == 7) ? ColumnSpanBuffer.FLAG_LAVA
                                    : (kind == 10 ? ColumnSpanBuffer.FLAG_WATER : ColumnSpanBuffer.FLAG_SOLID);
                            for (int vy = loVY; vy <= hiVY; vy++) {
                                int sampleY = resolveOrigeonSpanSampleY(vy, hiVY, rawHiExcl, scaleY);
                                int blockId = origeon.resolveSpanBlockId(kind, sampleY, rawHiExcl);
                                if (blockId == dev.seedgenlod.visual.BlockPalette.AIR_ID) {
                                    continue;
                                }
                                int c = visualMapper.resolveColor(blockId, bId, wx, wz);
                                if (c != 0) {
                                    buf.addVoxel(vy, c, visualMapper.resolveAtlasUv(blockId), fl);
                                }
                            }
                        }
                    }
                }

                if (cellHasStruct && structRoofTopVY[colIdx] != Integer.MIN_VALUE) {
                    int bVY = structBaseVY[colIdx];
                    int wTop = structWallTopVY[colIdx];
                    int rVY = structRoofTopVY[colIdx];
                    if (bVY <= wTop) {
                        int wc = visualMapper.resolveColor(structWallBlock[colIdx], bId, wx, wz);
                        if (wc != 0) {
                            buf.addSpan(bVY, wTop + 1, wc,
                                    visualMapper.resolveAtlasUv(structWallBlock[colIdx]), ColumnSpanBuffer.FLAG_SOLID);
                        }
                    }
                    if (wTop + 1 <= rVY) {
                        int rc = visualMapper.resolveColor(structRoofBlock[colIdx], bId, wx, wz);
                        if (rc != 0) {
                            buf.addSpan(wTop + 1, rVY + 1, rc,
                                    visualMapper.resolveAtlasUv(structRoofBlock[colIdx]), ColumnSpanBuffer.FLAG_SOLID);
                        }
                    }
                }

                if (snowColumn[colIdx] && !cellHasStruct && !isRiverCell && emitSnowLayer) {
                    int sc = visualMapper.resolveColor(engine.snowLayerId, bId, wx, wz);
                    if (sc != 0) {
                        buf.addVoxel(topVY + 1, sc, visualMapper.resolveAtlasUv(engine.snowLayerId), ColumnSpanBuffer.FLAG_SOLID);
                    }
                }
                if (canopyLayers > 0 && leafColor != 0) {
                    buf.addSpan(topVY + 1, topVY + 1 + canopyLayers, leafColor, leafUv, ColumnSpanBuffer.FLAG_SOLID);
                    if (emitSnowLayer && snowColumn[colIdx]) {
                        int sc = visualMapper.resolveColor(engine.snowLayerId, bId, wx, wz);
                        if (sc != 0) {
                            buf.addVoxel(topVY + 1 + canopyLayers, sc,
                                    visualMapper.resolveAtlasUv(engine.snowLayerId), ColumnSpanBuffer.FLAG_SOLID);
                        }
                    }
                }
            }
        }

        Int2ObjectOpenHashMap<long[]> uvSections = new Int2ObjectOpenHashMap<>(8);
        Int2ObjectOpenHashMap<int[]> subSections = null;
        int minVis = Integer.MAX_VALUE;
        int maxVis = Integer.MIN_VALUE;
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                int count = buf.getSpanCount(lx, lz);
                if (count == 0) {
                    continue;
                }
                int colIdx = (lz << 4) | lx;
                int waterSub = gs.colWaterSubBox[colIdx];
                int waterSubVY = gs.colWaterSubVY[colIdx];
                int off = buf.getSpanOffset(lx, lz);
                int end = off + count;
                for (int i = off; i < end; i++) {
                    int color = buf.colorAt(i);
                    if (color == 0) {
                        continue;
                    }
                    byte flags = buf.flagsAt(i);
                    if (flags == 0) {
                        continue;
                    }
                    long uv = buf.uvAt(i);
                    int lo = buf.bottomAt(i);
                    int hi = buf.topExclAt(i);
                    boolean isWater = (flags & ColumnSpanBuffer.FLAG_WATER) != 0;
                    for (int vy = lo; vy < hi; vy++) {
                        int outColor = resolveSpanVoxelColor(writer, buf, lx, lz, vy, flags, color);
                        if (outColor == 0) {
                            continue;
                        }
                        int secY = vy >> 4;
                        int vIdx = LodSection.index(lx, vy & 15, lz);
                        int[] cArr = outColorSections.get(secY);
                        long[] uArr;
                        if (cArr == null) {
                            cArr = new int[LodSection.VOLUME];
                            uArr = new long[LodSection.VOLUME];
                            outColorSections.put(secY, cArr);
                            uvSections.put(secY, uArr);
                            if (secY < minVis) minVis = secY;
                            if (secY > maxVis) maxVis = secY;
                        } else {
                            uArr = uvSections.get(secY);
                        }
                        cArr[vIdx] = outColor;
                        uArr[vIdx] = (outColor == LodSection.SOLID_INTERIOR_SENTINEL) ? 0L : uv;
                        if (isWater && waterSub != 0 && vy == waterSubVY) {
                            if (subSections == null) {
                                subSections = new Int2ObjectOpenHashMap<>(4);
                            }
                            int[] sArr = subSections.get(secY);
                            if (sArr == null) {
                                sArr = new int[LodSection.VOLUME];
                                subSections.put(secY, sArr);
                            }
                            sArr[vIdx] = waterSub;
                        }
                    }
                }
            }
        }
        if (minVis != Integer.MAX_VALUE) {
            for (int secY = minVis; secY <= maxVis; secY++) {
                int[] cArr = outColorSections.get(secY);
                if (cArr == null) {
                    continue;
                }
                int[] sArr = subSections != null ? subSections.get(secY) : null;
                outSections.add(new AutonomousWorldGenEngine.GeneratedSectionData(
                        secY, cArr, uvSections.get(secY), sArr, null, null, null));
            }
        }
        return new int[]{minVis, maxVis};
    }

    static int resolveSpanVoxelColor(
            SpanSectionWriter writer,
            ColumnSpanBuffer buf,
            int lx,
            int lz,
            int vy,
            byte flags,
            int color
    ) {
        if ((flags & (ColumnSpanBuffer.FLAG_WATER | ColumnSpanBuffer.FLAG_LAVA)) != 0) {
            return color;
        }
        if (writer.computeExposedFaceMask(buf, lx, lz, vy, flags) != 0) {
            return color;
        }
        return ((flags & ColumnSpanBuffer.FLAG_SOLID) != 0) ? LodSection.SOLID_INTERIOR_SENTINEL : 0;
    }

    private static int sampleBorderHeight(
            NoiseGraphCompiler.CompiledTerrainEvaluator terrain,
            boolean useExactChunkCache,
            int wx,
            int wz,
            int seaLevel,
            int scaleXZ,
            @javax.annotation.Nullable StreamsReflowingRunner streamsBridge,
            boolean allowRiverPlateBuild,
            StreamsReflowingRunner.RiverColumnProbe probe
    ) {
        int h = useExactChunkCache
                ? terrain.sampleSurfaceY(wx, wz)
                : terrain.sampleFastCoarseSurfaceY(wx, wz);
        if (streamsBridge != null
                && streamsBridge.sampleRiverColumn(wx, wz, h, seaLevel, scaleXZ, allowRiverPlateBuild, probe)) {
            return probe.carvedSurfaceY;
        }
        return h;
    }

    static boolean hasFloatingSpanAbove(int spanCount, @javax.annotation.Nullable int[] spanLo, int surfaceBlockY) {
        if (spanCount <= 0 || spanLo == null) {
            return false;
        }
        int limit = Math.min(spanCount, spanLo.length);
        for (int s = 0; s < limit; s++) {
            if (spanLo[s] > surfaceBlockY + 2) {
                return true;
            }
        }
        return false;
    }

    static int resolveOrigeonSpanSampleY(int vy, int hiVY, int rawHiExcl, int scaleY) {
        if (scaleY == 1) {
            return vy;
        }
        if (vy == hiVY) {
            return rawHiExcl - 1;
        }
        return Math.min(rawHiExcl - 1, vy * scaleY + (scaleY >> 1));
    }

    private static boolean emitOrigeonSpans(
            OrigeonCompat origeon,
            int spanCount,
            int[] spanLo,
            int[] spanHi,
            byte[] spanKind,
            AutonomousWorldGenEngine.VoxelVisualMapper visualMapper,
            int wx,
            int wz,
            int minBuildY,
            int maxBuildY,
            int scaleY,
            boolean plainProfile,
            int secBaseVY,
            int lx,
            int lz,
            int biomeId,
            int[] colors,
            long[] uvs
    ) {
        if (spanCount <= 0 || spanLo == null || spanHi == null || spanKind == null) {
            return false;
        }
        boolean wrote = false;
        int secTopVY = secBaseVY + 15;
        for (int s = 0; s < spanCount; s++) {
            int rawLo = Math.max(minBuildY, spanLo[s]);
            int rawHiExcl = spanHi[s];
            int rawHi = Math.min(maxBuildY, rawHiExcl - 1);
            if (!shouldEmitCoarseSpan(rawLo, rawHi, scaleY, plainProfile)) {
                continue;
            }
            int loVY = (scaleY == 1) ? rawLo : Math.floorDiv(rawLo, scaleY);
            int hiVY = (scaleY == 1) ? rawHi : Math.floorDiv(rawHi, scaleY);
            int startVY = Math.max(secBaseVY, loVY);
            int endVY = Math.min(secTopVY, hiVY);
            if (startVY > endVY) {
                continue;
            }
            byte kind = spanKind[s];
            for (int vy = startVY; vy <= endVY; vy++) {
                int sampleY = resolveOrigeonSpanSampleY(vy, hiVY, rawHiExcl, scaleY);
                int blockId = origeon.resolveSpanBlockId(kind, sampleY, rawHiExcl);
                if (blockId == dev.seedgenlod.visual.BlockPalette.AIR_ID) {
                    continue;
                }
                int c = visualMapper.resolveColor(blockId, biomeId, wx, wz);
                if (c != 0) {
                    int vIdx = LodSection.index(lx, vy - secBaseVY, lz);
                    colors[vIdx] = c;
                    uvs[vIdx] = visualMapper.resolveAtlasUv(blockId);
                    wrote = true;
                }
            }
        }
        return wrote;
    }
}

