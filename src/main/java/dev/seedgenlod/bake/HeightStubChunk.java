package dev.seedgenlod.bake;

import net.minecraft.core.Registry;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * Lightweight chunk stub providing precomputed column surface heights to vanilla
 * {@link net.minecraft.world.level.levelgen.SurfaceRules.Context} without allocating block storage.
 */
final class HeightStubChunk extends ProtoChunk {
    final int[] surfaceYs;
    private final int seaLevel;

    HeightStubChunk(
            ChunkPos pos,
            LevelHeightAccessor heightAccessor,
            Registry<Biome> biomeRegistry,
            int[] surfaceYs,
            int seaLevel
    ) {
        super(pos, UpgradeData.EMPTY, heightAccessor, biomeRegistry, null);
        this.surfaceYs = surfaceYs;
        this.seaLevel = seaLevel;
    }

    @Override
    public int getHeight(Heightmap.Types type, int x, int z) {
        int idx = ((z & 15) << 4) | (x & 15);
        int sy = surfaceYs[idx];
        if (type == Heightmap.Types.WORLD_SURFACE_WG || type == Heightmap.Types.WORLD_SURFACE) {
            return Math.max(sy, seaLevel - 1);
        }
        return sy;
    }
}

