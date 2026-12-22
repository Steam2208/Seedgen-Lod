package dev.seedgenlod.visual;

import dev.seedgenlod.lod.LodSection;

import dev.seedgenlod.visual.BlockPalette;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BushBlock;
import net.minecraft.world.level.block.CarpetBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.material.MapColor;

import javax.annotation.Nullable;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Resolves BlockState + Biome into both packed ARGB tint/fallback color
 * and packed 16-bit normalized BLOCK_ATLAS UVs (u0, v0, du, dv).
 */
public final class BlockVisualResolver {
    private static final int WATER_FALLBACK = 0xB83F76E4;
    private static final int LAVA_COLOR = 0xFFFF5A14;

    @FunctionalInterface
    public interface ClientTintBridge {
        @Nullable
        Integer resolveColorOrNull(BlockState state, @Nullable Biome biome, int worldX, int worldZ, int shapeTag, boolean hasAtlasUv);
    }

    private static final ConcurrentHashMap<BlockState, Long> ATLAS_UV_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<BlockState, Integer> SUBBOX_CACHE = new ConcurrentHashMap<>();
    @Nullable
    private static volatile ClientTintBridge clientTintBridge;

    private BlockVisualResolver() {
    }

    public static void setClientTintBridge(@Nullable ClientTintBridge bridge) {
        clientTintBridge = bridge;
    }

    public static void clearCache() {
        ATLAS_UV_CACHE.clear();
        SUBBOX_CACHE.clear();
    }

    /**
     * Returns packed ARGB tint/color (0 = air/invisible).
     * When an atlas texture is used, tinted blocks (grass, leaves, water) return their biome tint,
     * while untinted blocks return 0xFFFFFFFF (white tint) or alpha-encoded tint.
     */
    public static int resolveColor(BlockState state, Biome biome, int worldX, int worldZ, boolean hasAtlasUv) {
        if (state.isAir()) {
            return 0;
        }
        if (state.is(Blocks.WATER) || (!state.canOcclude() && state.getFluidState().is(FluidTags.WATER))) {
            int waterColor = biome != null ? biome.getWaterColor() : WATER_FALLBACK;
            return (LodSection.TAG_WATER << 24) | (waterColor & 0x00FFFFFF);
        }
        if (state.is(Blocks.LAVA) || (!state.canOcclude() && state.getFluidState().is(FluidTags.LAVA))) {
            return (LodSection.TAG_LAVA << 24) | (LAVA_COLOR & 0x00FFFFFF);
        }

        int shapeTag = resolveShapeTag(state);
        if (shapeTag == 0) {
            return 0;
        }
        boolean renderPlants = dev.seedgenlod.Config.SPEC.isLoaded() && dev.seedgenlod.Config.RENDER_SMALL_PLANTS.get();
        if (!renderPlants && shapeTag == LodSection.TAG_CROSS) {
            return 0;
        }

        return applyEmissiveTag(resolveBaseColor(state, biome, worldX, worldZ, shapeTag, hasAtlasUv), state);
    }

    private static int applyEmissiveTag(int color, BlockState state) {
        if (color == 0) {
            return 0;
        }
        if (state.getLightEmission() < 3) {
            return color;
        }
        int tag = (color >>> 24) & 0xFF;
        if (LodSection.isTerrainOrWoodOpaqueTag(tag) || tag == LodSection.TAG_CAVE_OPAQUE) {
            return (LodSection.TAG_EMISSIVE_OPAQUE << 24) | (color & 0x00FFFFFF);
        }
        if ((tag & 0xF0) == 0xD0) {
            return ((tag | LodSection.EMISSIVE_PARTIAL_BIT) << 24) | (color & 0x00FFFFFF);
        }
        return color;
    }

    private static int resolveBaseColor(BlockState state, Biome biome, int worldX, int worldZ, int shapeTag, boolean hasAtlasUv) {

        if (state.is(Blocks.GRASS_BLOCK) || state.is(Blocks.SHORT_GRASS) || state.is(Blocks.TALL_GRASS)
                || state.is(Blocks.FERN) || state.is(Blocks.LARGE_FERN)) {
            if (biome != null) {
                int grass = biome.getGrassColor(worldX, worldZ);
                return (shapeTag << 24) | (grass & 0x00FFFFFF);
            }
        }
        if (state.is(Blocks.SUGAR_CANE) || state.is(Blocks.VINE)) {
            if (biome != null) {
                int foliage = biome.getFoliageColor();
                return (shapeTag << 24) | (foliage & 0x00FFFFFF);
            }
        }
        if (state.is(Blocks.LILY_PAD)) {
            return (LodSection.TAG_PARTIAL << 24) | 0x00208030;
        }
        if (BlockPalette.isRailOrTrack(state)) {
            return (LodSection.TAG_PARTIAL << 24) | (hasAtlasUv ? 0x00FFFFFF : 0x006A645E);
        }
        ClientTintBridge bridge = clientTintBridge;
        if (bridge != null) {
            Integer bridged = bridge.resolveColorOrNull(state, biome, worldX, worldZ, shapeTag, hasAtlasUv);
            if (bridged != null) {
                return bridged;
            }
        }
        if (state.is(BlockTags.LEAVES)) {
            // Untinted pink/blossom leaves must stay white-multiplied so their texture stays pink/white
            if (state.is(Blocks.CHERRY_LEAVES) || state.is(Blocks.AZALEA_LEAVES) || state.is(Blocks.FLOWERING_AZALEA_LEAVES)) {
                return (shapeTag << 24) | 0x00FFFFFF;
            }
            if (state.is(Blocks.SPRUCE_LEAVES)) {
                return (shapeTag << 24) | 0x00619961;
            }
            if (state.is(Blocks.BIRCH_LEAVES)) {
                return (shapeTag << 24) | 0x0080A755;
            }
            if (biome != null) {
                int foliage = biome.getFoliageColor();
                return (shapeTag << 24) | (foliage & 0x00FFFFFF);
            }
        }

        if (hasAtlasUv) {
            // Untinted textured block: white multiplier so texture shows true colors
            return (shapeTag << 24) | 0x00FFFFFF;
        }

        MapColor mapColor = state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        if (mapColor == MapColor.NONE) {
            return 0;
        }
        int rgb = mapColor.col & 0x00FFFFFF;
        if (rgb == 0 && !state.is(Blocks.BLACK_CONCRETE) && !state.is(Blocks.OBSIDIAN) && !state.is(Blocks.COAL_BLOCK)) {
            return (shapeTag << 24) | 0x00282828;
        }
        return (shapeTag << 24) | rgb;
    }

    private static int resolveShapeTag(BlockState state) {
        return switch (BlockPalette.classifyShape(state)) {
            case AIR -> 0;
            case FULL_CUBE -> state.is(BlockTags.LEAVES)
                    ? LodSection.TAG_FOLIAGE_OPAQUE
                    : (state.is(BlockTags.LOGS) ? LodSection.TAG_LOG_OPAQUE : LodSection.TAG_OPAQUE);
            case CROSS_MODEL -> LodSection.TAG_CROSS;
            case PARTIAL_BOX -> {
                if (state.is(Blocks.SNOW)) {
                    int layers = state.hasProperty(SnowLayerBlock.LAYERS) ? state.getValue(SnowLayerBlock.LAYERS) : 1;
                    yield layers <= 2 ? LodSection.TAG_THIN : (layers <= 5 ? LodSection.TAG_SLAB : LodSection.TAG_OPAQUE);
                }
                yield LodSection.TAG_PARTIAL;
            }
        };
    }

    /**
     * Packs 1/16th-block quantized bounds [0..16] into 24 bits. Returns 0 for full cubes / non-partial blocks.
     */
    public static int packSubBox(int x0, int y0, int z0, int x1, int y1, int z1) {
        int cx0 = Math.max(0, Math.min(15, x0));
        int cy0 = Math.max(0, Math.min(15, y0));
        int cz0 = Math.max(0, Math.min(15, z0));
        int cx1 = Math.max(cx0 + 1, Math.min(16, x1));
        int cy1 = Math.max(cy0 + 1, Math.min(16, y1));
        int cz1 = Math.max(cz0 + 1, Math.min(16, z1));
        if (cx0 == 0 && cx1 == 16 && cy0 == 0 && cy1 == 16 && cz0 == 0 && cz1 == 16) {
            return 0;
        }
        return (cx0 & 0xF)
                | (((cx1 - 1) & 0xF) << 4)
                | ((cy0 & 0xF) << 8)
                | (((cy1 - 1) & 0xF) << 12)
                | ((cz0 & 0xF) << 16)
                | (((cz1 - 1) & 0xF) << 20);
    }

    public static int packSubBoxFromFloats(float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        if (maxX <= minX || maxY <= minY || maxZ <= minZ) {
            return 0;
        }
        int x0 = Math.max(0, Math.min(15, (int) Math.floor(minX * 16.0f + 0.05f)));
        int y0 = Math.max(0, Math.min(15, (int) Math.floor(minY * 16.0f + 0.05f)));
        int z0 = Math.max(0, Math.min(15, (int) Math.floor(minZ * 16.0f + 0.05f)));
        int x1 = Math.max(x0 + 1, Math.min(16, (int) Math.ceil(maxX * 16.0f - 0.05f)));
        int y1 = Math.max(y0 + 1, Math.min(16, (int) Math.ceil(maxY * 16.0f - 0.05f)));
        int z1 = Math.max(z0 + 1, Math.min(16, (int) Math.ceil(maxZ * 16.0f - 0.05f)));
        return packSubBox(x0, y0, z0, x1, y1, z1);
    }

    /**
     * Resolves 24-bit packed 1/16th bounds for non-full blocks (lanterns, fences, walls, rails, top slabs, etc.).
     */
    public static int resolveSubBox(BlockState state) {
        if (state.isAir()
                || state.is(Blocks.WATER)
                || state.is(Blocks.LAVA)
                || (!state.canOcclude() && !state.getFluidState().isEmpty())
                || state.is(Blocks.SNOW)
                || state.is(BlockTags.LEAVES)
                || BlockPalette.isFullBlockGeometry(state)) {
            return 0;
        }
        Integer cached = SUBBOX_CACHE.get(state);
        if (cached != null) {
            return cached;
        }
        int packed = computeSubBox(state);
        SUBBOX_CACHE.putIfAbsent(state, packed);
        return packed;
    }

    private static int computeSubBox(BlockState state) {
        if (BlockPalette.isRailOrTrack(state)
                || state.is(Blocks.MOSS_CARPET) || state.is(BlockTags.WOOL_CARPETS)
                || state.is(Blocks.PINK_PETALS) || state.is(Blocks.LILY_PAD)
                || state.getBlock() instanceof CarpetBlock) {
            return packSubBox(0, 0, 0, 16, 1, 16);
        }
        if (state.getBlock() instanceof SlabBlock && state.hasProperty(SlabBlock.TYPE)
                && state.getValue(SlabBlock.TYPE) == SlabType.BOTTOM) {
            return 0; // Handled by fast greedy TAG_SLAB
        }
        if (state.is(BlockTags.FLOWERS) || state.is(BlockTags.SAPLINGS) || state.is(BlockTags.CROPS)
                || state.is(Blocks.SHORT_GRASS) || state.is(Blocks.TALL_GRASS)
                || state.is(Blocks.FERN) || state.is(Blocks.LARGE_FERN)
                || state.is(Blocks.DEAD_BUSH)
                || state.is(Blocks.SUGAR_CANE) || state.is(Blocks.BAMBOO)
                || state.is(Blocks.RED_MUSHROOM) || state.is(Blocks.BROWN_MUSHROOM)
                || state.is(Blocks.SWEET_BERRY_BUSH)
                || state.getBlock() instanceof BushBlock) {
            return 0;
        }
        try {
            var shape = state.getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            if (!shape.isEmpty()) {
                var box = shape.bounds();
                return packSubBoxFromFloats(
                        (float) box.minX, (float) box.minY, (float) box.minZ,
                        (float) box.maxX, (float) box.maxY, (float) box.maxZ
                );
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    /**
     * Returns packed 64-bit atlas UV:
     *   bits  0..15: u0 (0..65535)
     *   bits 16..31: v0 (0..65535)
     *   bits 32..47: du (0..65535)
     *   bits 48..63: dv (0..65535)
     * Returns 0L if unavailable.
     */
    public static long resolveAtlasUv(BlockState state) {
        if (state.isAir()) {
            return 0L;
        }
        if (!state.is(Blocks.WATER) && state.getFluidState().is(FluidTags.WATER) && !state.canOcclude()) {
            state = Blocks.WATER.defaultBlockState();
        }
        Long cached = ATLAS_UV_CACHE.get(state);
        if (cached != null) {
            return cached;
        }
        long packed = 0L;
        try {
            Minecraft mc = Minecraft.getInstance();
            var shaper = mc.getBlockRenderer().getBlockModelShaper();
            BakedModel model = shaper.getBlockModel(state);
            BakedQuad quad = pickPrimaryQuad(model, state, RandomSource.create(42L));
            if (quad != null && !isMissingSprite(quad.getSprite())) {
                packed = packQuadAtlasUv(quad);
            } else {
                TextureAtlasSprite sprite = resolveBestBlockSprite(mc, state, RandomSource.create(42L));
                packed = packAtlasUv(sprite);
                if (packed != 0L && BlockPalette.isRailOrTrack(state) && sprite != null) {
                    String path = sprite.contents().name().getPath();
                    if (path.contains("standard_track")) {
                        // standard_track_mip is a 4-tile sheet: crop cleanly to the straight-track quadrant
                        int u0 = clampU16(sprite.getU0());
                        int v0 = clampU16(sprite.getV0());
                        int du = Math.max(1, clampU16((sprite.getU1() - sprite.getU0()) * 0.5f));
                        int dv = Math.max(1, clampU16((sprite.getV1() - sprite.getV0()) * 0.5f));
                        packed = (u0 & 0xFFFFL) | ((v0 & 0xFFFFL) << 16) | ((du & 0xFFFFL) << 32) | ((dv & 0xFFFFL) << 48);
                    }
                }
            }
        } catch (Throwable ignored) {
            // Fallback to MapColor if model lookup fails off-thread; do not poison cache with 0L
            return 0L;
        }
        ATLAS_UV_CACHE.put(state, packed);
        return packed;
    }

    public static boolean isMissingSprite(@Nullable TextureAtlasSprite sprite) {
        if (sprite == null) {
            return true;
        }
        return "missingno".equals(sprite.contents().name().getPath());
    }

    @Nullable
    public static TextureAtlasSprite resolveBestBlockSprite(Minecraft mc, BlockState state, RandomSource rand) {
        if (state.is(Blocks.GRASS_BLOCK)) {
            TextureAtlasSprite s = mc.getTextureAtlas(InventoryMenu.BLOCK_ATLAS)
                    .apply(ResourceLocation.withDefaultNamespace("block/grass_block_top"));
            return isMissingSprite(s) ? null : s;
        }
        var shaper = mc.getBlockRenderer().getBlockModelShaper();
        BakedModel model = shaper.getBlockModel(state);
        BakedQuad quad = pickPrimaryQuad(model, state, rand);
        if (quad != null && !isMissingSprite(quad.getSprite())) {
            return quad.getSprite();
        }
        TextureAtlasSprite particle = shaper.getParticleIcon(state);
        if (!isMissingSprite(particle)) {
            return particle;
        }
        if (BlockPalette.isRailOrTrack(state)) {
            return resolveRailFallbackSprite(mc, state);
        }
        return null;
    }

    @Nullable
    public static BakedQuad pickPrimaryQuad(BakedModel model, BlockState state, RandomSource rand) {
        boolean preferSide = state.is(BlockTags.LOGS) || state.getBlock() instanceof RotatedPillarBlock;
        Direction firstDir = preferSide ? Direction.NORTH : Direction.UP;
        BakedQuad candidate = pickQuadFromList(model.getQuads(state, firstDir, rand));
        if (candidate != null) {
            return candidate;
        }
        candidate = pickQuadFromList(model.getQuads(state, null, rand));
        if (candidate != null) {
            return candidate;
        }
        for (Direction dir : Direction.values()) {
            if (dir == firstDir) continue;
            candidate = pickQuadFromList(model.getQuads(state, dir, rand));
            if (candidate != null) {
                return candidate;
            }
        }
        return null;
    }

    @Nullable
    private static BakedQuad pickQuadFromList(List<BakedQuad> quads) {
        if (quads.isEmpty()) {
            return null;
        }
        BakedQuad fallback = null;
        for (BakedQuad q : quads) {
            if (isMissingSprite(q.getSprite())) {
                continue;
            }
            if (q.isTinted()) {
                return q;
            }
            if (fallback == null) {
                fallback = q;
            }
        }
        return fallback != null ? fallback : quads.get(0);
    }

    @Nullable
    private static TextureAtlasSprite resolveRailFallbackSprite(Minecraft mc, BlockState state) {
        var atlas = mc.getTextureAtlas(InventoryMenu.BLOCK_ATLAS);
        ResourceLocation key = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        if (key != null) {
            String ns = key.getNamespace();
            String path = key.getPath();
            ResourceLocation[] candidates = new ResourceLocation[]{
                    ResourceLocation.fromNamespaceAndPath(ns, "block/standard_track"),
                    ResourceLocation.fromNamespaceAndPath(ns, "block/standard_track_mip"),
                    ResourceLocation.fromNamespaceAndPath(ns, "block/" + path),
                    ResourceLocation.withDefaultNamespace("block/rail")
            };
            for (ResourceLocation loc : candidates) {
                TextureAtlasSprite s = atlas.apply(loc);
                if (!isMissingSprite(s)) {
                    return s;
                }
            }
        }
        TextureAtlasSprite fallback = atlas.apply(ResourceLocation.withDefaultNamespace("block/rail"));
        return isMissingSprite(fallback) ? null : fallback;
    }

    public static long packQuadAtlasUv(@Nullable BakedQuad quad) {
        if (quad == null || isMissingSprite(quad.getSprite())) {
            return 0L;
        }
        TextureAtlasSprite sprite = quad.getSprite();
        int[] v = quad.getVertices();
        float minU = 1.0f, minV = 1.0f, maxU = 0.0f, maxV = 0.0f;
        boolean found = false;
        // BakedQuad vertex format: 8 ints/vertex, UV0 at offsets 4 and 5
        for (int i = 0; i < 4 && i * 8 + 5 < v.length; i++) {
            float u = Float.intBitsToFloat(v[i * 8 + 4]);
            float tv = Float.intBitsToFloat(v[i * 8 + 5]);
            if (u < minU) minU = u;
            if (u > maxU) maxU = u;
            if (tv < minV) minV = tv;
            if (tv > maxV) maxV = tv;
            found = true;
        }
        if (found && maxU > minU && maxV > minV) {
            float uLo = Math.max(sprite.getU0(), Math.min(sprite.getU1(), minU));
            float uHi = Math.max(sprite.getU0(), Math.min(sprite.getU1(), maxU));
            float vLo = Math.max(sprite.getV0(), Math.min(sprite.getV1(), minV));
            float vHi = Math.max(sprite.getV0(), Math.min(sprite.getV1(), maxV));
            int u0 = clampU16(uLo);
            int v0 = clampU16(vLo);
            int du = clampU16(uHi - uLo);
            int dv = clampU16(vHi - vLo);
            if (du > 0 && dv > 0) {
                return (u0 & 0xFFFFL)
                        | ((v0 & 0xFFFFL) << 16)
                        | ((du & 0xFFFFL) << 32)
                        | ((dv & 0xFFFFL) << 48);
            }
        }
        return packAtlasUv(sprite);
    }

    public static long packAtlasUv(@Nullable TextureAtlasSprite sprite) {
        if (isMissingSprite(sprite)) {
            return 0L;
        }
        int u0 = clampU16(sprite.getU0());
        int v0 = clampU16(sprite.getV0());
        int du = clampU16(sprite.getU1() - sprite.getU0());
        int dv = clampU16(sprite.getV1() - sprite.getV0());
        if (du <= 0 || dv <= 0) {
            return 0L;
        }
        return (u0 & 0xFFFFL)
                | ((v0 & 0xFFFFL) << 16)
                | ((du & 0xFFFFL) << 32)
                | ((dv & 0xFFFFL) << 48);
    }

    private static int clampU16(float f) {
        int val = Math.round(f * 65535.0f);
        return Math.max(0, Math.min(65535, val));
    }
}
