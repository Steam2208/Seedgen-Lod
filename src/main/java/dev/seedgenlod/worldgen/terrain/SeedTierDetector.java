package dev.seedgenlod.worldgen.terrain;

import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Probes server {@link ChunkGenerator} implementations to pick the fastest compatible
 * {@link LodTerrainProvider.Tier}, strips ore veins on standalone noise routers, and checks
 * supported dimensions.
 */
final class SeedTierDetector {
    private static final ConcurrentHashMap<Class<?>, Boolean> FILL_OVERRIDE_CACHE = new ConcurrentHashMap<>();

    private SeedTierDetector() {
    }

    static boolean overridesTerrainFill(NoiseBasedChunkGenerator gen) {
        Class<?> cls = gen.getClass();
        if (cls == NoiseBasedChunkGenerator.class) {
            return false;
        }
        return FILL_OVERRIDE_CACHE.computeIfAbsent(cls, c -> {
            try {
                var m = c.getMethod("fillFromNoise", Blender.class, RandomState.class, StructureManager.class, ChunkAccess.class);
                if (m.getDeclaringClass() != NoiseBasedChunkGenerator.class && m.getDeclaringClass() != ChunkGenerator.class) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
            try {
                var m2 = c.getMethod("getBaseHeight", int.class, int.class, Heightmap.Types.class, LevelHeightAccessor.class, RandomState.class);
                if (m2.getDeclaringClass() != NoiseBasedChunkGenerator.class && m2.getDeclaringClass() != ChunkGenerator.class) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
            return false;
        });
    }

    static LodTerrainProvider.Tier detectCustomTier(
            ChunkGenerator gen,
            LevelHeightAccessor heightAccessor,
            RandomState rs
    ) {
        LodTerrainProvider custom = LodTerrainProvider.findCustomProvider(gen);
        if (custom != null) {
            return LodTerrainProvider.Tier.CUSTOM;
        }
        if (gen instanceof NoiseBasedChunkGenerator nb && !overridesTerrainFill(nb)) {
            return LodTerrainProvider.Tier.NOISE_ROUTER;
        }
        int minY = heightAccessor.getMinBuildHeight();
        int maxY = minY + heightAccessor.getHeight();
        int[][] probeCoords = {{0, 0}, {64, 64}, {-64, 48}};
        for (int[] xz : probeCoords) {
            try {
                int h = gen.getBaseHeight(xz[0], xz[1], Heightmap.Types.WORLD_SURFACE_WG, heightAccessor, rs);
                if (h > minY && h <= maxY) {
                    NoiseColumn col = gen.getBaseColumn(xz[0], xz[1], heightAccessor, rs);
                    if (col != null) {
                        int probeTop = Math.min(maxY - 1, h);
                        int probeBot = Math.max(minY, h - 8);
                        for (int y = probeTop; y >= probeBot; y--) {
                            if (!col.getBlock(y).isAir()) {
                                return LodTerrainProvider.Tier.BASE_COLUMN;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return LodTerrainProvider.Tier.PROTO_SURFACE;
    }

    static Holder<NoiseGeneratorSettings> stripOreVeins(Holder<NoiseGeneratorSettings> originalHolder) {
        NoiseGeneratorSettings orig = originalHolder.value();
        if (!orig.oreVeinsEnabled()) {
            return originalHolder;
        }
        NoiseRouter r = orig.noiseRouter();
        DensityFunction zero = DensityFunctions.zero();
        NoiseRouter strippedRouter = new NoiseRouter(
                r.barrierNoise(),
                r.fluidLevelFloodednessNoise(),
                r.fluidLevelSpreadNoise(),
                r.lavaNoise(),
                r.temperature(),
                r.vegetation(),
                r.continents(),
                r.erosion(),
                r.depth(),
                r.ridges(),
                r.initialDensityWithoutJaggedness(),
                r.finalDensity(),
                zero,
                zero,
                zero
        );
        NoiseGeneratorSettings stripped = new NoiseGeneratorSettings(
                orig.noiseSettings(),
                orig.defaultBlock(),
                orig.defaultFluid(),
                strippedRouter,
                orig.surfaceRule(),
                orig.spawnTarget(),
                orig.seaLevel(),
                orig.disableMobGeneration(),
                orig.aquifersEnabled(),
                false,
                orig.useLegacyRandomSource()
        );
        return Holder.direct(stripped);
    }

    static boolean isSupportedDimension(ResourceKey<Level> dimension) {
        return dimension == Level.OVERWORLD || dimension == Level.NETHER || dimension == Level.END;
    }
}

