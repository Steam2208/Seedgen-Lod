package dev.seedgenlod.visual;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.MapColor;

/**
 * Thread-safe resolver converting BlockState + Biome into packed ARGB colors for LOD voxels.
 */
public final class BlockColorResolver {
    private static final int WATER_FALLBACK = 0xB83F76E4;
    private static final int LAVA_COLOR = 0xFFFF5A14;

    private BlockColorResolver() {
    }

    /**
     * Returns packed ARGB color (0 = air/invisible).
     */
    public static int resolveColor(BlockState state, Biome biome, int worldX, int worldZ) {
        if (state.isAir()) {
            return 0;
        }
        if (state.is(Blocks.WATER)) {
            int waterColor = biome != null ? biome.getWaterColor() : WATER_FALLBACK;
            return 0xB8000000 | (waterColor & 0x00FFFFFF);
        }
        if (state.is(Blocks.LAVA)) {
            return LAVA_COLOR;
        }
        if (state.is(Blocks.GRASS_BLOCK) || state.is(Blocks.SHORT_GRASS) || state.is(Blocks.TALL_GRASS)
                || state.is(Blocks.FERN) || state.is(Blocks.LARGE_FERN)) {
            if (biome != null) {
                int grass = biome.getGrassColor(worldX, worldZ);
                return 0xFF000000 | (grass & 0x00FFFFFF);
            }
        }
        if (state.is(BlockTags.LEAVES)) {
            if (biome != null) {
                int foliage = biome.getFoliageColor();
                return 0xFF000000 | (foliage & 0x00FFFFFF);
            }
        }

        MapColor mapColor = state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        if (mapColor == MapColor.NONE) {
            return 0;
        }

        int rgb = mapColor.col & 0x00FFFFFF;
        if (rgb == 0 && !state.is(Blocks.BLACK_CONCRETE) && !state.is(Blocks.OBSIDIAN) && !state.is(Blocks.COAL_BLOCK)) {
            return 0xFF282828;
        }
        int alpha = state.canOcclude() ? 0xFF : 0xD0;
        return (alpha << 24) | rgb;
    }
}

