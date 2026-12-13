package dev.seedgenlod.worldgen;

import dev.seedgenlod.visual.BlockPalette;
import dev.seedgenlod.worldgen.context.ZeroLockPrng;
import dev.seedgenlod.worldgen.structures.ExactSeedStructurePlacer;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.TerrainAdjustment;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;

import java.util.Arrays;
import java.util.List;

/**
 * Macro/micro surface block selection, badlands strata, structure foundation grading,
 * and ground detail classification for {@link AutonomousWorldGenEngine}.
 */
final class MacroSurfaceClassifier {
    private final AutonomousWorldGenEngine engine;

    MacroSurfaceClassifier(AutonomousWorldGenEngine engine) {
        this.engine = engine;
    }

    int chooseTopBlockId(int biomeId, int y, int seaLevel, float slopePerBlock) {
        String key = engine.biomeColorMap.getBiomeKey(biomeId).toLowerCase();
        if (y < seaLevel - 1) {
            return slopePerBlock >= 1.8f ? engine.gravelId : engine.sandId;
        }
        if (key.contains("stony_peaks") || key.contains("gravelly") || key.contains("stony_shore")) {
            return key.contains("gravelly") ? engine.gravelId : engine.stoneId;
        }
        if (key.contains("badlands")) {
            return (y > 86 && key.contains("wooded")) ? engine.grassBlockId : (y < seaLevel + 8 ? engine.redSandId : engine.terracottaId);
        }
        if (slopePerBlock >= 1.25f) {
            return engine.stoneId;
        }
        if (key.contains("desert") || key.contains("beach") || key.contains("dunes")) {
            return engine.sandId;
        }
        if (key.contains("mushroom")) {
            return engine.myceliumId;
        }
        if (key.contains("snow") || key.contains("frozen") || key.contains("ice_spikes")
                || key.contains("jagged_peaks") || isColdBiome(biomeId, y)) {
            return slopePerBlock >= 2.0f ? engine.stoneId : engine.snowBlockId;
        }
        return engine.grassBlockId;
    }

    int chooseSubsurfaceBlockId(int biomeId, int y, int seaLevel, float slopePerBlock) {
        if (slopePerBlock >= 1.15f) {
            return engine.stoneId;
        }
        String key = engine.biomeColorMap.getBiomeKey(biomeId).toLowerCase();
        if (key.contains("stony_peaks") || key.contains("stony_shore")) {
            return engine.stoneId;
        }
        if (key.contains("badlands")) {
            return engine.terracottaId;
        }
        if (key.contains("desert") || key.contains("dunes")) {
            return engine.sandstoneId;
        }
        if (y < seaLevel - 1 || key.contains("beach")) {
            return engine.sandId;
        }
        return engine.dirtId;
    }

    int pickGroundDetail(int biomeId, int wx, int wz, int y, int topBlock) {
        long h = ZeroLockPrng.hashCoords(engine.worldSeed, wx, wz, ZeroLockPrng.FLORA_SALT);
        if (topBlock == engine.grassBlockId && isColdBiome(biomeId, y)) {
            return engine.snowLayerId;
        }
        if (topBlock != engine.grassBlockId) {
            return BlockPalette.AIR_ID;
        }
        float r = ZeroLockPrng.nextFloat(h);
        if (r < 0.16f) {
            return (ZeroLockPrng.nextInt(h >>> 8, 5) == 0) ? engine.fernId : engine.shortGrassId;
        }
        if (r < 0.185f) {
            return (ZeroLockPrng.nextInt(h >>> 12, 2) == 0) ? engine.dandelionId : engine.poppyId;
        }
        return BlockPalette.AIR_ID;
    }

    boolean isColdBiome(int biomeId, int y) {
        float temp = engine.biomeColorMap.getBaseTemperature(biomeId) - Math.max(0, y - 80) * 0.00125f;
        return temp < 0.15f;
    }

    int chooseMacroSurfaceBlockId(int biomeId, int wx, int y, int wz, int seaLevel, float slopePerBlock) {
        AutonomousWorldGenEngine.MacroSurfaceKind kind = classifyMacroSurface(
                engine.worldSeed,
                engine.biomeColorMap.getBiomeKey(biomeId).toLowerCase(),
                engine.biomeColorMap.getBaseTemperature(biomeId),
                wx, y, wz, seaLevel, slopePerBlock);
        return switch (kind) {
            case STONE -> engine.stoneId;
            case GRASS -> engine.grassBlockId;
            case SAND -> engine.sandId;
            case RED_SAND -> engine.redSandId;
            case GRAVEL -> engine.gravelId;
            case SNOW_BLOCK -> engine.snowBlockId;
            case PACKED_ICE -> engine.packedIceId;
            case MYCELIUM -> engine.myceliumId;
            case PODZOL -> engine.podzolId;
            case COARSE_DIRT -> engine.coarseDirtId;
            case MUD -> engine.mudId;
            case TERRACOTTA -> engine.terracottaId;
            case ORANGE_TERRACOTTA -> engine.orangeTerracottaId;
            case YELLOW_TERRACOTTA -> engine.yellowTerracottaId;
            case BROWN_TERRACOTTA -> engine.brownTerracottaId;
            case RED_TERRACOTTA -> engine.redTerracottaId;
            case WHITE_TERRACOTTA -> engine.whiteTerracottaId;
            case LIGHT_GRAY_TERRACOTTA -> engine.lightGrayTerracottaId;
        };
    }

    static AutonomousWorldGenEngine.MacroSurfaceKind classifyMacroSurface(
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
                return AutonomousWorldGenEngine.MacroSurfaceKind.MUD;
            }
            if (slopePerBlock >= 1.65f || key.contains("stony")) {
                return AutonomousWorldGenEngine.MacroSurfaceKind.GRAVEL;
            }
            if (key.contains("cold") || key.contains("frozen") || key.contains("deep")) {
                float patch = CoarseCanopyModel.sampleValueNoise2D(worldSeed, wx, wz, 24, 0x3A219B5DL);
                return (patch >= 0.42f) ? AutonomousWorldGenEngine.MacroSurfaceKind.GRAVEL
                        : AutonomousWorldGenEngine.MacroSurfaceKind.SAND;
            }
            return AutonomousWorldGenEngine.MacroSurfaceKind.SAND;
        }
        if (key.contains("stony_peaks") || key.contains("gravelly") || key.contains("stony_shore")) {
            if (key.contains("gravelly")) {
                return AutonomousWorldGenEngine.MacroSurfaceKind.GRAVEL;
            }
            return (key.contains("stony_shore") && slopePerBlock < 0.85f)
                    ? AutonomousWorldGenEngine.MacroSurfaceKind.GRAVEL
                    : AutonomousWorldGenEngine.MacroSurfaceKind.STONE;
        }
        if (key.contains("badlands")) {
            if (key.contains("wooded") && y >= 86 && slopePerBlock < 1.40f) {
                float patch = CoarseCanopyModel.sampleValueNoise2D(worldSeed, wx, wz, 20, 0x71E92A4BL);
                return patch < 0.35f ? AutonomousWorldGenEngine.MacroSurfaceKind.COARSE_DIRT
                        : AutonomousWorldGenEngine.MacroSurfaceKind.GRASS;
            }
            if (y < seaLevel + 8 && slopePerBlock < 1.15f) {
                return AutonomousWorldGenEngine.MacroSurfaceKind.RED_SAND;
            }
            int bandOffset = (int) Math.floor(CoarseCanopyModel.sampleValueNoise2D(worldSeed, wx, wz, 48, 0x51A7B3C1L) * 4.0f);
            return selectBadlandsTerracottaStratum(y, bandOffset,
                    AutonomousWorldGenEngine.MacroSurfaceKind.TERRACOTTA,
                    AutonomousWorldGenEngine.MacroSurfaceKind.ORANGE_TERRACOTTA,
                    AutonomousWorldGenEngine.MacroSurfaceKind.YELLOW_TERRACOTTA,
                    AutonomousWorldGenEngine.MacroSurfaceKind.BROWN_TERRACOTTA,
                    AutonomousWorldGenEngine.MacroSurfaceKind.RED_TERRACOTTA,
                    AutonomousWorldGenEngine.MacroSurfaceKind.WHITE_TERRACOTTA,
                    AutonomousWorldGenEngine.MacroSurfaceKind.LIGHT_GRAY_TERRACOTTA);
        }
        if (key.contains("frozen_peaks") && slopePerBlock >= 1.55f) {
            return AutonomousWorldGenEngine.MacroSurfaceKind.PACKED_ICE;
        }
        float effectiveTemp = baseTemperature - Math.max(0, y - 80) * 0.00125f;
        boolean snowLine = key.contains("jagged_peaks") || key.contains("frozen_peaks")
                || key.contains("snowy") || key.contains("ice_spikes")
                || effectiveTemp < 0.15f
                || (y >= 116 && baseTemperature < 0.75f);
        if (snowLine) {
            float rockCutoff = (key.contains("jagged_peaks") || key.contains("stony")) ? 1.50f : 2.15f;
            return slopePerBlock >= rockCutoff ? AutonomousWorldGenEngine.MacroSurfaceKind.STONE
                    : AutonomousWorldGenEngine.MacroSurfaceKind.SNOW_BLOCK;
        }
        float rockThreshold = (key.contains("stony") || key.contains("jagged") || key.contains("peaks")) ? 1.20f : 1.75f;
        if (slopePerBlock >= rockThreshold) {
            return AutonomousWorldGenEngine.MacroSurfaceKind.STONE;
        }
        if (slopePerBlock >= 1.25f) {
            if (key.contains("windswept")) {
                return AutonomousWorldGenEngine.MacroSurfaceKind.COARSE_DIRT;
            }
            return classifyMacroSurface(worldSeed, key, baseTemperature, wx, y, wz, seaLevel, 0.8f);
        }
        if (key.contains("desert") || key.contains("beach") || key.contains("dunes")) {
            return AutonomousWorldGenEngine.MacroSurfaceKind.SAND;
        }
        if (key.contains("mushroom")) {
            return AutonomousWorldGenEngine.MacroSurfaceKind.MYCELIUM;
        }
        if (key.contains("mangrove")) {
            return AutonomousWorldGenEngine.MacroSurfaceKind.MUD;
        }
        if (key.contains("old_growth") && (key.contains("taiga") || key.contains("spruce"))) {
            float patch = CoarseCanopyModel.sampleValueNoise2D(worldSeed, wx, wz, 16, 0x9C4F8D21L);
            if (patch < 0.56f) {
                return AutonomousWorldGenEngine.MacroSurfaceKind.PODZOL;
            }
            return patch < 0.72f ? AutonomousWorldGenEngine.MacroSurfaceKind.COARSE_DIRT
                    : AutonomousWorldGenEngine.MacroSurfaceKind.GRASS;
        }
        if (key.contains("bamboo_jungle")) {
            float patch = CoarseCanopyModel.sampleValueNoise2D(worldSeed, wx, wz, 16, 0x62D8B19AL);
            return patch < 0.44f ? AutonomousWorldGenEngine.MacroSurfaceKind.PODZOL
                    : AutonomousWorldGenEngine.MacroSurfaceKind.GRASS;
        }
        if (key.contains("windswept")) {
            float patch = CoarseCanopyModel.sampleValueNoise2D(worldSeed, wx, wz, 20, 0x45B0E119L);
            return patch < 0.34f ? AutonomousWorldGenEngine.MacroSurfaceKind.COARSE_DIRT
                    : AutonomousWorldGenEngine.MacroSurfaceKind.GRASS;
        }
        return AutonomousWorldGenEngine.MacroSurfaceKind.GRASS;
    }

    static <T> T selectBadlandsTerracottaStratum(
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

    int chooseMacroCliffBlockId(int biomeId, int wx, int y, int wz) {
        String key = engine.biomeColorMap.getBiomeKey(biomeId).toLowerCase();
        if (key.contains("badlands")) {
            int bandOffset = (int) Math.floor(CoarseCanopyModel.sampleValueNoise2D(engine.worldSeed, wx, wz, 48, 0x51A7B3C1L) * 4.0f);
            return selectBadlandsTerracottaStratum(y, bandOffset, engine.terracottaId, engine.orangeTerracottaId,
                    engine.yellowTerracottaId, engine.brownTerracottaId, engine.redTerracottaId,
                    engine.whiteTerracottaId, engine.lightGrayTerracottaId);
        }
        if ((key.contains("desert") || key.contains("dunes")) && y > 40) {
            return engine.sandstoneId;
        }
        return y < 0 ? engine.deepslateId : engine.stoneId;
    }

    long pickMacroStructureBlocks(ExactSeedStructurePlacer.MacroKind kind, String lowerBiomeKey) {
        int wall = engine.cobblestoneId;
        int roof = engine.oakPlanksId;
        switch (kind) {
            case MONUMENT -> {
                wall = engine.prismarineId;
                roof = engine.darkPrismarineId;
            }
            case MANSION -> {
                wall = engine.darkOakPlanksId;
                roof = engine.cobblestoneId;
            }
            case OUTPOST -> {
                wall = engine.cobblestoneId;
                roof = engine.sprucePlanksId;
            }
            case BRIDGE -> {
                wall = engine.cobblestoneId;
                roof = engine.oakPlanksId;
            }
            case METEORITE -> {
                wall = engine.skyStoneId;
                roof = engine.skyStoneId;
            }
            default -> {
                if (lowerBiomeKey.contains("desert") || lowerBiomeKey.contains("badlands")) {
                    wall = engine.sandstoneId;
                    roof = engine.orangeTerracottaId;
                } else if (lowerBiomeKey.contains("taiga") || lowerBiomeKey.contains("snowy")) {
                    wall = engine.cobblestoneId;
                    roof = engine.sprucePlanksId;
                } else {
                    wall = engine.oakPlanksId;
                    roof = engine.bricksId;
                }
            }
        }
        return (((long) wall) << 32) | (roof & 0xFFFFFFFFL);
    }

    /**
     * Grades terrain surfaceYs around rigid structure pieces (Beardifier-style foundation pad and
     * hillside clearance) and returns the lowest Y needed for solid underground structure backing.
     */
    static int applyStructureTerrainGradingAndComputeFloorY(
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
        return minFloorY == Integer.MAX_VALUE ? Integer.MAX_VALUE
                : Math.max(AutonomousWorldGenEngine.SECTION_SY_MIN * 16, minFloorY);
    }

    boolean canSupportCoarseTrees(int biomeId, int topId) {
        if (topId == engine.grassBlockId || topId == engine.dirtId || topId == engine.podzolId
                || topId == engine.coarseDirtId || topId == engine.mudId) {
            return true;
        }
        if (topId == engine.snowBlockId) {
            String key = engine.biomeColorMap.getBiomeKey(biomeId).toLowerCase();
            return !key.contains("ice_spikes") && !key.contains("frozen")
                    && !key.contains("jagged_peaks") && !key.contains("snowy_slopes")
                    && !key.contains("snowy_plains");
        }
        return false;
    }
}

