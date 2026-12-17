package dev.seedgenlod.worldgen;

import dev.seedgenlod.bake.BakedCacheStorage;
import dev.seedgenlod.bake.BakedTemplate;
import dev.seedgenlod.lod.LodWorldPyramid;
import dev.seedgenlod.worldgen.context.ZeroLockPrng;

import java.util.ArrayList;
import java.util.List;

/**
 * Coarse multi-ring canopy height, forest coverage noise, tree species palette selection,
 * and fallback tree template construction for {@link AutonomousWorldGenEngine}.
 */
public final class CoarseCanopyModel {
    private final AutonomousWorldGenEngine engine;

    CoarseCanopyModel(AutonomousWorldGenEngine engine) {
        this.engine = engine;
    }

    static int computeLod3CanopyVoxelHeight(float excess, float crownHash) {
        if (excess > 0.62f && crownHash > 0.35f) {
            return 3; // 6m tall crown peaks
        }
        if (excess > 0.30f || crownHash > 0.58f) {
            return 2; // 4m mid-canopy dome
        }
        return 1; // 2m crown edge
    }

    static int computeLod4CanopyVoxelHeight(float excess, float crownHash) {
        if (excess > 0.62f && crownHash > 0.35f) {
            return 2; // 4m tall crown peaks bridging LOD3 -> LOD5
        }
        return 1; // 2m tapered dome
    }

    static int blendForestCarpetSrgb(int groundColor, int leafColor, float excess) {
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

    static boolean isWaterOrAridBiome(String biomeKey) {
        String lower = biomeKey.toLowerCase();
        return lower.contains("ocean") || lower.contains("river") || lower.contains("desert") || lower.contains("beach");
    }

    static int computeCoarseCanopyLayers(int lodLevel, int scaleY) {
        if (lodLevel <= 0 || lodLevel >= 5) {
            return 0;
        }
        return (scaleY <= 1) ? 2 : 1;
    }

    float sampleCoarseTreeExcess(int biomeId, int wx, int syBlock, int wz, int scaleXZ, int lodLevel) {
        String key = engine.biomeColorMap.getBiomeKey(biomeId).toLowerCase();
        if (engine.terrain.hasGeneratorForestCover()) {
            if (isWaterOrAridBiome(key) || key.contains("jagged_peaks") || key.contains("frozen")
                    || key.contains("stony_peaks") || key.contains("snowy_slopes")) {
                return 0.0f;
            }
            double snowLine = engine.terrain.sampleGeneratorSnowLine(wx, wz);
            if (!Double.isNaN(snowLine) && syBlock > snowLine - 13.0) {
                return 0.0f;
            }
            double fc = engine.terrain.sampleGeneratorForestCover(wx, syBlock, wz);
            if (lodLevel == 2) {
                return sampleExactLod2ForestCoverExcess(fc);
            }
            if (fc <= 0.0) {
                return 0.0f;
            }
            float targetCov = (float) Math.min(0.78, fc * 1.45);
            return sampleClusteredForestExcess(engine.worldSeed, wx, wz, scaleXZ, lodLevel, targetCov);
        }
        BakedCacheStorage.BakedWorldData baked = engine.getBakedWorldData();
        float bakedSum = -1.0f;
        if (baked != null) {
            var entries = baked.biomeTreeEntries().get(engine.biomeColorMap.getBiomeKey(biomeId));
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
        return sampleClusteredForestExcess(engine.worldSeed, wx, wz, scaleXZ, lodLevel, targetCoverage);
    }

    /**
     * Converts a generator-supplied forest cover value into LOD2 canopy excess strictly at
     * true forested coordinates (no synthetic cluster/grove displacement).
     */
    public static float sampleExactLod2ForestCoverExcess(double forestCover) {
        if (forestCover <= 0.04) {
            return 0.0f;
        }
        return (float) Math.min(1.0, (forestCover - 0.04) / 0.45);
    }

    static float resolveCoarseTargetCoverage(String lowerBiomeKey, float bakedTreesPerChunk) {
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

    static float sampleValueNoise2D(long seed, int wx, int wz, int periodBlocks, long salt) {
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

    long pickCoarseTreeBlocks(int biomeId, int wx, int wz) {
        String key = engine.biomeColorMap.getBiomeKey(biomeId).toLowerCase();
        int log = engine.oakLogId;
        int leaves = engine.oakLeavesId;
        if (key.contains("cherry")) {
            log = engine.cherryLogId;
            leaves = engine.cherryLeavesId;
        } else if (key.contains("birch")) {
            log = engine.birchLogId;
            leaves = engine.birchLeavesId;
        } else if (key.contains("dark_forest")) {
            log = engine.darkOakLogId;
            leaves = engine.darkOakLeavesId;
        } else if (key.contains("jungle") || key.contains("bamboo")) {
            log = engine.jungleLogId;
            leaves = engine.jungleLeavesId;
        } else if (key.contains("savanna")) {
            log = engine.acaciaLogId;
            leaves = engine.acaciaLeavesId;
        } else if (key.contains("taiga") || key.contains("grove") || key.contains("snowy")
                || key.contains("alpine") || key.contains("highlands") || key.contains("windswept")
                || engine.biomeColorMap.getBaseTemperature(biomeId) < 0.35f) {
            log = engine.spruceLogId;
            leaves = engine.spruceLeavesId;
        } else if (key.contains("forest") || key.contains("meadow")) {
            float mix = ZeroLockPrng.nextFloat(ZeroLockPrng.hashCoords(
                    engine.worldSeed, Math.floorDiv(wx, 8), Math.floorDiv(wz, 8), ZeroLockPrng.TREE_SALT ^ 0xA24BAED4963EE407L));
            if (mix < 0.28f) {
                log = engine.birchLogId;
                leaves = engine.birchLeavesId;
            }
        }
        return (((long) log) << 32) | (leaves & 0xFFFFFFFFL);
    }

    static BakedTemplate buildFallbackTreeTemplate(int logId, int leavesId, int trunkHeight, int radius) {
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

