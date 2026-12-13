package dev.seedgenlod.worldgen.terrain;

import net.minecraft.world.level.chunk.ChunkGenerator;

import javax.annotation.Nullable;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Modular SPI for terrain/surface/biome grid sampling across vanilla, datapack, and modded ChunkGenerators.
 * Third-party compat adapters can register custom providers without reworking the LOD streaming pipeline.
 */
public interface LodTerrainProvider {
    enum Tier {
        CUSTOM,
        NOISE_ROUTER,
        BASE_COLUMN,
        PROTO_SURFACE
    }

    CopyOnWriteArrayList<LodTerrainProvider> CUSTOM_REGISTRY = new CopyOnWriteArrayList<>();

    static void registerCustomProvider(LodTerrainProvider provider) {
        if (provider != null && !CUSTOM_PROVIDERS_CONTAINS(provider)) {
            CUSTOM_REGISTRY.add(0, provider);
        }
    }

    static boolean unregisterCustomProvider(LodTerrainProvider provider) {
        return provider != null && CUSTOM_REGISTRY.remove(provider);
    }

    static List<LodTerrainProvider> getCustomProviders() {
        return CUSTOM_REGISTRY;
    }

    @Nullable
    static LodTerrainProvider findCustomProvider(@Nullable ChunkGenerator generator) {
        if (generator == null || CUSTOM_REGISTRY.isEmpty()) {
            return null;
        }
        for (int i = 0; i < CUSTOM_REGISTRY.size(); i++) {
            LodTerrainProvider p = CUSTOM_REGISTRY.get(i);
            if (p != null && p.supports(generator)) {
                return p;
            }
        }
        return null;
    }

    private static boolean CUSTOM_PROVIDERS_CONTAINS(LodTerrainProvider provider) {
        for (int i = 0; i < CUSTOM_REGISTRY.size(); i++) {
            if (CUSTOM_REGISTRY.get(i) == provider) {
                return true;
            }
        }
        return false;
    }

    String id();

    Tier tier();

    boolean supports(ChunkGenerator generator);

    /**
     * Samples a flat row-major grid of {@code size x size} columns starting at world {@code (startWx, startWz)}
     * spaced by {@code step} blocks. Output arrays must have length {@code >= size * size}.
     */
    void sampleGrid(
            int startWx,
            int startWz,
            int size,
            int step,
            int[] outHeights,
            int[] outTopBlockIds,
            int[] outSubBlockIds,
            int[] outBiomeIds
    );

    /**
     * Samples the terrain grid along with surface water top Y per column ({@code Integer.MIN_VALUE} when dry).
     */
    default void sampleGridWithWater(
            int startWx,
            int startWz,
            int size,
            int step,
            int[] outHeights,
            int[] outWaterTopYs,
            int[] outTopBlockIds,
            int[] outSubBlockIds,
            int[] outBiomeIds
    ) {
        java.util.Arrays.fill(outWaterTopYs, 0, size * size, Integer.MIN_VALUE);
        sampleGrid(startWx, startWz, size, step, outHeights, outTopBlockIds, outSubBlockIds, outBiomeIds);
    }
}

