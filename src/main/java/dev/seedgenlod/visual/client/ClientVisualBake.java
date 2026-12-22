package dev.seedgenlod.visual.client;

import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.bake.BakedCacheStorage;
import dev.seedgenlod.bake.BakedFingerprint;
import dev.seedgenlod.visual.BiomeColorMap;
import dev.seedgenlod.visual.BlockPalette;
import dev.seedgenlod.visual.BlockShapeKind;
import dev.seedgenlod.bake.WorldBakeManager;
import dev.seedgenlod.visual.BakedQuadTemplate;
import dev.seedgenlod.visual.BlockVisualResolver;
import dev.seedgenlod.lod.LodSection;
import dev.seedgenlod.worldgen.AutonomousWorldGenEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.block.BlockModelShaper;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;

import javax.annotation.Nullable;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicIntegerArray;

/**
 * Client-only model & texture baker: extracts BakedQuad UVs, tintIndex, exact AABB bounds,
 * and averaged sprite RGBA colors for every entry in BlockPalette, cached by mod/pack fingerprint.
 */
public final class ClientVisualBake {
    private static final int I_STRIDE = 8; // DefaultVertexFormat.BLOCK: 8 ints per vertex
    public static final byte TINT_NONE = 0;
    public static final byte TINT_GRASS = 1;
    public static final byte TINT_FOLIAGE = 2;
    public static final byte TINT_WATER = 3;
    public static final byte TINT_FIXED = 4;
    public static final byte TINT_CUSTOM_BIOME = 5;

    private volatile BlockPalette palette;
    private final BakedCacheStorage cacheStorage;

    private volatile int[] avgRgba = new int[0];
    private volatile long[] primaryUv = new long[0];
    private volatile int[] tintIndex = new int[0];
    private volatile byte[] resolvedShapes = new byte[0];
    private volatile float[] resolvedBounds6 = new float[0];
    private volatile byte[] tintModes = new byte[0];
    private volatile int[] fixedTintRgb = new int[0];
    private volatile String activeVisualHash = "";

    private final ConcurrentHashMap<TextureAtlasSprite, Integer> spriteAvgCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, AtomicIntegerArray> customBiomeTintCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, ConcurrentHashMap<Biome, Integer>> directBiomeTintCache = new ConcurrentHashMap<>();
    private final BakedModelQuadCache modelQuadCache = new BakedModelQuadCache();

    public ClientVisualBake(BakedCacheStorage cacheStorage) {
        this.cacheStorage = cacheStorage;
    }

    public BakedModelQuadCache getModelQuadCache() {
        return modelQuadCache;
    }

    @Nullable
    public BakedQuadTemplate ensureModelQuadsOnRenderThread(int blockId) {
        BlockPalette pal = this.palette != null ? this.palette : WorldBakeManager.getOrBakePalette();
        return modelQuadCache.ensureBaked(blockId, pal);
    }

    @Nullable
    public BakedQuadTemplate getModelQuads(int blockId) {
        return modelQuadCache.get(blockId);
    }

    public long getActiveContentStamp() {
        BlockPalette pal = this.palette;
        String combined = activeVisualHash + "|" + (pal != null ? pal.getPaletteHash() : "");
        long h = 0xCBF29CE484222325L;
        for (int i = 0; i < combined.length(); i++) {
            h ^= combined.charAt(i);
            h *= 0x100000001B3L;
        }
        return h == 0L ? 1L : h;
    }

    public void clearWorldBiomeCaches() {
        this.customBiomeTintCache.clear();
        this.directBiomeTintCache.clear();
    }

    public void invalidate() {
        this.activeVisualHash = "";
        this.spriteAvgCache.clear();
        clearWorldBiomeCaches();
        this.modelQuadCache.clear();
        BlockVisualResolver.clearCache();
        BlockVisualResolver.setClientTintBridge(null);
    }

    /**
     * Loads from disk if resource pack + mod + block-atlas/model fingerprint matches;
     * otherwise extracts from BakedModels and saves.
     */
    public void bakeOrLoad(Minecraft mc) {
        BlockPalette currentPalette = WorldBakeManager.getOrBakePalette();
        this.palette = currentPalette;
        Collection<String> packIds = mc.getResourcePackRepository().getSelectedIds();
        String atlasDigest = computeAtlasAndModelDigest(mc);
        String visualFp = BakedFingerprint.computeClientVisualHash(
                BakedFingerprint.getLoadedModSignatures(),
                currentPalette.getPaletteHash(),
                packIds,
                atlasDigest
        );
        if (visualFp.equals(activeVisualHash)) {
            return;
        }
        BlockVisualResolver.clearCache();

        BakedCacheStorage.BakedVisualData cached = cacheStorage.loadVisualBake(
                visualFp, currentPalette.getPaletteHash(), currentPalette.size());
        if (cached != null) {
            this.avgRgba = cached.avgRgba();
            this.primaryUv = cached.primaryUv();
            this.tintIndex = cached.tintIndex();
            this.resolvedShapes = cached.resolvedShapes();
            this.resolvedBounds6 = cached.resolvedBounds6();
            this.tintModes = cached.tintModes();
            this.fixedTintRgb = cached.fixedTintRgb();
            this.customBiomeTintCache.clear();
            this.directBiomeTintCache.clear();
            this.activeVisualHash = visualFp;
            registerClientTintBridge(mc);
            SeedgenLodMod.LOGGER.info("Loaded baked client visual palette from disk ({} states)", currentPalette.size());
            return;
        }

        long startMs = System.currentTimeMillis();
        int n = currentPalette.size();
        int[] avg = currentPalette.copyFallbackRgba();
        long[] uvs = new long[n];
        int[] tints = new int[n];
        java.util.Arrays.fill(tints, -1);
        byte[] shapes = currentPalette.copyShapeCodes();
        float[] bounds6 = currentPalette.copyBoxBounds6();
        byte[] modes = new byte[n];
        int[] fixedTints = new int[n];

        BlockModelShaper shaper = mc.getBlockRenderer().getBlockModelShaper();
        BlockColors blockColors = mc.getBlockColors();
        ProbeBlockTintGetter probe = new ProbeBlockTintGetter(mc);
        RandomSource rand = RandomSource.create(42L);
        spriteAvgCache.clear();
        customBiomeTintCache.clear();
        directBiomeTintCache.clear();

        for (int id = 1; id < n; id++) {
            BlockState state = currentPalette.toBlockState(id);
            TextureAtlasSprite primarySprite = null;
            int extractedTint = -1;
            boolean hasAnyModelQuads = false;

            try {
                BakedModel model = shaper.getBlockModel(state);
                BakedQuad bestQuad = BlockVisualResolver.pickPrimaryQuad(model, state, rand);
                if (bestQuad != null) {
                    hasAnyModelQuads = true;
                    if (bestQuad.isTinted()) {
                        extractedTint = bestQuad.getTintIndex();
                    }
                    if (!BlockVisualResolver.isMissingSprite(bestQuad.getSprite())) {
                        primarySprite = bestQuad.getSprite();
                    }
                }
                if (primarySprite == null) {
                    primarySprite = BlockVisualResolver.resolveBestBlockSprite(mc, state, rand);
                }
                if (shapes[id] == BlockShapeKind.PARTIAL_BOX.code || shapes[id] == BlockShapeKind.CROSS_MODEL.code) {
                    extractModelAabbFromQuads(model, state, rand, bounds6, id * 6);
                }
            } catch (Throwable ignored) {
                // Keep fallback color/shape from BlockPalette
            }

            if (primarySprite != null) {
                uvs[id] = BlockVisualResolver.packAtlasUv(primarySprite);
                int spriteAvg = sampleSpriteAvgArgb(primarySprite);
                if (spriteAvg != 0) {
                    avg[id] = spriteAvg;
                }
            }
            if (!hasAnyModelQuads && extractedTint < 0 && (currentPalette.isGrassTinted(id) || currentPalette.isFoliageTinted(id))) {
                extractedTint = 0;
            }
            tints[id] = extractedTint;
            modes[id] = classifyTintMode(blockColors, probe, currentPalette, id, state, extractedTint, fixedTints);
        }

        this.avgRgba = avg;
        this.primaryUv = uvs;
        this.tintIndex = tints;
        this.resolvedShapes = shapes;
        this.resolvedBounds6 = bounds6;
        this.tintModes = modes;
        this.fixedTintRgb = fixedTints;
        this.activeVisualHash = visualFp;
        registerClientTintBridge(mc);

        cacheStorage.saveVisualBake(new BakedCacheStorage.BakedVisualData(
                visualFp, currentPalette.getPaletteHash(), n, avg, uvs, tints, shapes, bounds6, modes, fixedTints
        ));
        SeedgenLodMod.LOGGER.info("Baked client visual palette ({} states) in {} ms",
                n, System.currentTimeMillis() - startMs);
    }

    public int getAvgRgba(int id) {
        return (id > 0 && id < avgRgba.length) ? avgRgba[id] : 0;
    }

    public long getPrimaryUv(int id) {
        return (id > 0 && id < primaryUv.length) ? primaryUv[id] : 0L;
    }

    public int getTintIndex(int id) {
        return (id > 0 && id < tintIndex.length) ? tintIndex[id] : -1;
    }

    public BlockShapeKind getShapeKind(int id) {
        return (id > 0 && id < resolvedShapes.length)
                ? BlockShapeKind.fromCode(resolvedShapes[id])
                : BlockShapeKind.AIR;
    }

    public int getSubBox(int paletteId, BlockPalette pal) {
        if (paletteId <= 0 || paletteId >= resolvedShapes.length) {
            return 0;
        }
        BlockShapeKind kind = getShapeKind(paletteId);
        if (kind == BlockShapeKind.AIR || kind == BlockShapeKind.FULL_CUBE || kind == BlockShapeKind.CROSS_MODEL) {
            return 0;
        }
        BlockState state = pal.toBlockState(paletteId);
        if (state.is(Blocks.SNOW) || state.is(Blocks.WATER) || pal.isWaterTinted(paletteId)) {
            return 0;
        }
        if (BlockPalette.isRailOrTrack(state) || state.is(Blocks.LILY_PAD)
                || state.is(Blocks.MOSS_CARPET) || state.getBlock() instanceof net.minecraft.world.level.block.CarpetBlock) {
            return BlockVisualResolver.packSubBox(0, 0, 0, 16, 1, 16);
        }
        int resolved = BlockVisualResolver.resolveSubBox(state);
        if (resolved != 0) {
            return resolved;
        }
        int off = paletteId * 6;
        if (off + 5 < resolvedBounds6.length) {
            return BlockVisualResolver.packSubBoxFromFloats(
                    resolvedBounds6[off], resolvedBounds6[off + 1], resolvedBounds6[off + 2],
                    resolvedBounds6[off + 3], resolvedBounds6[off + 4], resolvedBounds6[off + 5]
            );
        }
        return 0;
    }

    /**
     * Creates a thread-safe visual color & UV mapper for AutonomousWorldGenEngine.
     */
    public AutonomousWorldGenEngine.VoxelVisualMapper toVisualMapper(BiomeColorMap biomeMap) {
        return new AutonomousWorldGenEngine.VoxelVisualMapper() {
            @Override
            public int resolveColor(int paletteId, int biomeId, int wx, int wz) {
                if (paletteId <= 0 || paletteId >= resolvedShapes.length) {
                    return 0;
                }
                BlockPalette pal = ClientVisualBake.this.palette != null
                        ? ClientVisualBake.this.palette
                        : WorldBakeManager.getOrBakePalette();
                BlockState state = pal.toBlockState(paletteId);
                if (state.is(Blocks.WATER) || (!state.canOcclude() && !state.getFluidState().isEmpty() && pal.isWaterTinted(paletteId))) {
                    return (LodSection.TAG_WATER << 24) | (biomeMap.getWaterColor(biomeId) & 0x00FFFFFF);
                }
                if (state.is(Blocks.LAVA) || (!state.canOcclude() && !state.getFluidState().isEmpty())) {
                    return (LodSection.TAG_LAVA << 24) | 0x00D96116;
                }
                int shapeTag = BlockPalette.usesCustomModel(state)
                        ? LodSection.TAG_PARTIAL
                        : switch (BlockShapeKind.fromCode(resolvedShapes[paletteId])) {
                    case CROSS_MODEL -> {
                        boolean renderPlants = dev.seedgenlod.Config.SPEC.isLoaded() && dev.seedgenlod.Config.RENDER_SMALL_PLANTS.get();
                        yield renderPlants ? LodSection.TAG_CROSS : 0;
                    }
                    case PARTIAL_BOX -> {
                        if (getSubBox(paletteId, pal) != 0) {
                            yield LodSection.TAG_PARTIAL;
                        }
                        float maxY = (paletteId * 6 + 4 < resolvedBounds6.length) ? resolvedBounds6[paletteId * 6 + 4] : 0.125f;
                        yield maxY <= 0.25f ? LodSection.TAG_THIN : LodSection.TAG_SLAB;
                    }
                    case FULL_CUBE -> state.is(BlockTags.LEAVES)
                            ? LodSection.TAG_FOLIAGE_OPAQUE
                            : (state.is(BlockTags.LOGS) ? LodSection.TAG_LOG_OPAQUE : LodSection.TAG_OPAQUE);
                    case AIR -> 0;
                };
                if (shapeTag == 0) {
                    return 0;
                }
                if (state.getLightEmission() >= 3) {
                    shapeTag = LodSection.isTerrainOrWoodOpaqueTag(shapeTag)
                            ? LodSection.TAG_EMISSIVE_OPAQUE
                            : (shapeTag | LodSection.EMISSIVE_PARTIAL_BIT);
                }
                if (pal.isWaterTinted(paletteId)) {
                    return (shapeTag << 24) | (biomeMap.getWaterColor(biomeId) & 0x00FFFFFF);
                }
                byte mode = (paletteId < tintModes.length) ? tintModes[paletteId] : TINT_NONE;
                if (mode == TINT_FIXED && paletteId < fixedTintRgb.length && fixedTintRgb[paletteId] != 0) {
                    return (shapeTag << 24) | (fixedTintRgb[paletteId] & 0x00FFFFFF);
                }
                if (mode == TINT_WATER) {
                    return (shapeTag << 24) | (biomeMap.getWaterColor(biomeId) & 0x00FFFFFF);
                }
                if (mode == TINT_GRASS) {
                    return (shapeTag << 24) | (biomeMap.getGrassColor(biomeId) & 0x00FFFFFF);
                }
                if (mode == TINT_FOLIAGE) {
                    return (shapeTag << 24) | (biomeMap.getFoliageColor(biomeId) & 0x00FFFFFF);
                }
                if (mode == TINT_CUSTOM_BIOME) {
                    int rgb = resolveCustomBiomeColor(paletteId, state, getTintIndex(paletteId), biomeMap, biomeId, wx, wz);
                    return (shapeTag << 24) | (rgb & 0x00FFFFFF);
                }
                if (getPrimaryUv(paletteId) != 0L) {
                    return (shapeTag << 24) | 0x00FFFFFF;
                }
                return (shapeTag << 24) | (getAvgRgba(paletteId) & 0x00FFFFFF);
            }

            @Override
            public long resolveAtlasUv(int paletteId) {
                return getPrimaryUv(paletteId);
            }

            @Override
            public int resolveSubBox(int paletteId) {
                BlockPalette pal = ClientVisualBake.this.palette != null
                        ? ClientVisualBake.this.palette
                        : WorldBakeManager.getOrBakePalette();
                return getSubBox(paletteId, pal);
            }

            @Override
            public boolean needsModelId(int paletteId) {
                BlockPalette pal = ClientVisualBake.this.palette != null
                        ? ClientVisualBake.this.palette
                        : WorldBakeManager.getOrBakePalette();
                return BlockPalette.usesCustomModel(pal.toBlockState(paletteId));
            }
        };
    }

    private static void extractModelAabbFromQuads(
            BakedModel model, BlockState state, RandomSource rand, float[] out, int offset
    ) {
        float minX = 1.0f, minY = 1.0f, minZ = 1.0f;
        float maxX = 0.0f, maxY = 0.0f, maxZ = 0.0f;
        boolean found = false;

        List<BakedQuad> unculled = model.getQuads(state, null, rand);
        for (BakedQuad q : unculled) {
            int[] v = q.getVertices();
            for (int i = 0; i < 4 && i * I_STRIDE + 2 < v.length; i++) {
                float x = Float.intBitsToFloat(v[i * I_STRIDE]);
                float y = Float.intBitsToFloat(v[i * I_STRIDE + 1]);
                float z = Float.intBitsToFloat(v[i * I_STRIDE + 2]);
                if (x < minX) minX = x;
                if (y < minY) minY = y;
                if (z < minZ) minZ = z;
                if (x > maxX) maxX = x;
                if (y > maxY) maxY = y;
                if (z > maxZ) maxZ = z;
                found = true;
            }
        }
        if (found && maxX > minX && maxY > minY && maxZ > minZ) {
            out[offset] = Math.max(0.0f, minX);
            out[offset + 1] = Math.max(0.0f, minY);
            out[offset + 2] = Math.max(0.0f, minZ);
            out[offset + 3] = Math.min(1.0f, maxX);
            out[offset + 4] = Math.min(1.0f, maxY);
            out[offset + 5] = Math.min(1.0f, maxZ);
        }
    }

    private String computeAtlasAndModelDigest(Minecraft mc) {
        try {
            if (mc == null || mc.getBlockRenderer() == null) {
                return "";
            }
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            BlockModelShaper shaper = mc.getBlockRenderer().getBlockModelShaper();
            RandomSource rand = RandomSource.create(42L);
            for (Block block : BuiltInRegistries.BLOCK) {
                BlockState state = block.defaultBlockState();
                if (state.isAir()) {
                    continue;
                }
                ResourceLocation key = BuiltInRegistries.BLOCK.getKey(block);
                sha.update(key.toString().getBytes(StandardCharsets.UTF_8));
                sha.update((byte) '|');
                TextureAtlasSprite sprite = null;
                int tint = -1;
                boolean customRenderer = false;
                try {
                    BakedModel model = shaper.getBlockModel(state);
                    if (model != null) {
                        customRenderer = model.isCustomRenderer();
                        BakedQuad best = BlockVisualResolver.pickPrimaryQuad(model, state, rand);
                        if (best != null) {
                            if (best.isTinted()) {
                                tint = best.getTintIndex();
                            }
                            if (!BlockVisualResolver.isMissingSprite(best.getSprite())) {
                                sprite = best.getSprite();
                            }
                        }
                    }
                    if (sprite == null) {
                        sprite = BlockVisualResolver.resolveBestBlockSprite(mc, state, rand);
                    }
                } catch (Throwable ignored) {
                }
                updateDigestInt(sha, customRenderer ? 1 : 0);
                updateDigestInt(sha, tint);
                if (sprite != null) {
                    sha.update(sprite.contents().name().toString().getBytes(StandardCharsets.UTF_8));
                    updateDigestInt(sha, sprite.contents().width());
                    updateDigestInt(sha, sprite.contents().height());
                    updateDigestInt(sha, Float.floatToRawIntBits(sprite.getU0()));
                    updateDigestInt(sha, Float.floatToRawIntBits(sprite.getV0()));
                    updateDigestInt(sha, Float.floatToRawIntBits(sprite.getU1()));
                    updateDigestInt(sha, Float.floatToRawIntBits(sprite.getV1()));
                    updateDigestInt(sha, sampleSpriteAvgArgb(sprite));
                }
            }
            byte[] d = sha.digest();
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static void updateDigestInt(MessageDigest sha, int v) {
        sha.update((byte) (v >>> 24));
        sha.update((byte) (v >>> 16));
        sha.update((byte) (v >>> 8));
        sha.update((byte) v);
    }

    private int sampleSpriteAvgArgb(TextureAtlasSprite sprite) {
        return spriteAvgCache.computeIfAbsent(sprite, s -> {
            try {
                SpriteContents contents = s.contents();
                int w = contents.width();
                int h = contents.height();
                if (w <= 0 || h <= 0) {
                    return 0;
                }
                long sumR = 0, sumG = 0, sumB = 0, sumW = 0;
                int stepX = Math.max(1, w / 16);
                int stepY = Math.max(1, h / 16);
                for (int y = 0; y < h; y += stepY) {
                    for (int x = 0; x < w; x += stepX) {
                        int abgr = s.getPixelRGBA(0, x, y);
                        int a = (abgr >>> 24) & 0xFF;
                        if (a < 64) {
                            continue;
                        }
                        int b = (abgr >>> 16) & 0xFF;
                        int g = (abgr >>> 8) & 0xFF;
                        int r = abgr & 0xFF;
                        sumR += (long) r * a;
                        sumG += (long) g * a;
                        sumB += (long) b * a;
                        sumW += a;
                    }
                }
                if (sumW == 0) {
                    return 0;
                }
                int r = (int) (sumR / sumW);
                int g = (int) (sumG / sumW);
                int b = (int) (sumB / sumW);
                return 0xFF000000 | (r << 16) | (g << 8) | b;
            } catch (Throwable ignored) {
                return 0;
            }
        });
    }

    private static byte classifyTintMode(
            BlockColors blockColors,
            ProbeBlockTintGetter probe,
            BlockPalette pal,
            int id,
            BlockState state,
            int extractedTint,
            int[] outFixedRgb
    ) {
        if (pal.isWaterTinted(id)) {
            return TINT_WATER;
        }
        if (extractedTint < 0) {
            return TINT_NONE;
        }
        try {
            probe.setSentinel(state, null, 0x112233, 0x445566, 0x778899, 0x2266AA);
            int cA = blockColors.getColor(state, probe, BlockPos.ZERO, extractedTint);
            probe.setSentinel(state, null, 0x998877, 0x665544, 0x332211, 0xAA6622);
            int cB = blockColors.getColor(state, probe, BlockPos.ZERO, extractedTint);
            if (cA == -1 || cB == -1) {
                return pal.isGrassTinted(id) ? TINT_GRASS : (pal.isFoliageTinted(id) ? TINT_FOLIAGE : TINT_NONE);
            }
            int rgbA = cA & 0x00FFFFFF;
            int rgbB = cB & 0x00FFFFFF;
            if (rgbA == rgbB) {
                outFixedRgb[id] = 0xFF000000 | rgbA;
                return TINT_FIXED;
            }
            if (rgbA == 0x445566 && rgbB == 0x665544) {
                return TINT_FOLIAGE;
            }
            if (rgbA == 0x112233 && rgbB == 0x998877) {
                return TINT_GRASS;
            }
            if (rgbA == 0x778899 && rgbB == 0x332211) {
                return TINT_WATER;
            }
            return TINT_CUSTOM_BIOME;
        } catch (Throwable ignored) {
            return pal.isGrassTinted(id) ? TINT_GRASS : (pal.isFoliageTinted(id) ? TINT_FOLIAGE : TINT_NONE);
        }
    }

    private int resolveCustomBiomeColor(
            int paletteId,
            BlockState state,
            int tintIdx,
            BiomeColorMap biomeMap,
            int biomeId,
            int wx,
            int wz
    ) {
        int count = Math.max(1, biomeMap.size());
        int safeBiomeId = (biomeId >= 0 && biomeId < count) ? biomeId : 0;
        AtomicIntegerArray row = customBiomeTintCache.computeIfAbsent(paletteId, k -> new AtomicIntegerArray(count));
        if (safeBiomeId < row.length()) {
            int cached = row.get(safeBiomeId);
            if (cached != 0) {
                return cached;
            }
        }
        int resolved = biomeMap.getFoliageColor(safeBiomeId);
        try {
            Minecraft mc = Minecraft.getInstance();
            Biome biomeObj = null;
            if (mc.level != null) {
                var reg = mc.level.registryAccess().registryOrThrow(Registries.BIOME);
                ResourceLocation key = ResourceLocation.tryParse(biomeMap.getBiomeKey(safeBiomeId));
                if (key != null) {
                    biomeObj = reg.get(key);
                }
            }
            BlockPos probePos = new BlockPos(wx, 64, wz);
            ProbeBlockTintGetter probe = new ProbeBlockTintGetter(mc);
            probe.setSentinel(state, probePos, biomeObj,
                    biomeMap.getGrassColor(safeBiomeId),
                    biomeMap.getFoliageColor(safeBiomeId),
                    biomeMap.getWaterColor(safeBiomeId),
                    biomeMap.getFoliageColor(safeBiomeId));
            int c = mc.getBlockColors().getColor(state, probe, probePos, Math.max(0, tintIdx));
            if (c != -1) {
                resolved = 0xFF000000 | (c & 0x00FFFFFF);
            }
        } catch (Throwable ignored) {
        }
        if (safeBiomeId < row.length()) {
            row.set(safeBiomeId, resolved);
        }
        return resolved;
    }

    private void registerClientTintBridge(Minecraft mc) {
        BlockVisualResolver.setClientTintBridge((state, biome, worldX, worldZ, shapeTag, hasAtlasUv) -> {
            BlockPalette pal = this.palette != null ? this.palette : WorldBakeManager.getOrBakePalette();
            int pid = pal.toInternalId(state);
            if (pid <= 0 || pid >= tintModes.length) {
                return null;
            }
            byte mode = tintModes[pid];
            return switch (mode) {
                case TINT_NONE -> hasAtlasUv
                        ? ((shapeTag << 24) | 0x00FFFFFF)
                        : ((shapeTag << 24) | (getAvgRgba(pid) & 0x00FFFFFF));
                case TINT_FIXED -> {
                    int fixed = pid < fixedTintRgb.length ? fixedTintRgb[pid] : 0;
                    yield fixed != 0 ? ((shapeTag << 24) | (fixed & 0x00FFFFFF)) : null;
                }
                case TINT_GRASS -> {
                    int rgb = biome != null ? biome.getGrassColor(worldX, worldZ) : 0x79C05A;
                    yield (shapeTag << 24) | (rgb & 0x00FFFFFF);
                }
                case TINT_FOLIAGE -> {
                    int rgb = biome != null ? biome.getFoliageColor() : 0x59AE30;
                    yield (shapeTag << 24) | (rgb & 0x00FFFFFF);
                }
                case TINT_WATER -> {
                    int rgb = biome != null ? biome.getWaterColor() : 0x3F76E4;
                    yield (shapeTag << 24) | (rgb & 0x00FFFFFF);
                }
                case TINT_CUSTOM_BIOME -> {
                    if (biome == null) {
                        yield (shapeTag << 24) | 0x0059AE30;
                    }
                    var map = directBiomeTintCache.computeIfAbsent(pid, k -> new ConcurrentHashMap<>());
                    Integer cached = map.get(biome);
                    if (cached == null) {
                        int rgb = biome.getFoliageColor();
                        try {
                            BlockPos probePos = new BlockPos(worldX, 64, worldZ);
                            ProbeBlockTintGetter probe = new ProbeBlockTintGetter(mc);
                            probe.setSentinel(state, probePos, biome,
                                    biome.getGrassColor(worldX, worldZ),
                                    biome.getFoliageColor(),
                                    biome.getWaterColor(),
                                    biome.getFoliageColor());
                            int c = mc.getBlockColors().getColor(
                                    state, probe, probePos, Math.max(0, getTintIndex(pid)));
                            if (c != -1) {
                                rgb = c;
                            }
                        } catch (Throwable ignored) {
                        }
                        cached = rgb & 0x00FFFFFF;
                        map.putIfAbsent(biome, cached);
                    }
                    yield (shapeTag << 24) | cached;
                }
                default -> null;
            };
        });
    }

    private static final class ProbeBlockTintGetter implements BlockAndTintGetter {
        private final Minecraft mc;
        private BlockState currentState = Blocks.AIR.defaultBlockState();
        private BlockPos currentPos = BlockPos.ZERO;
        @Nullable
        private Biome biome;
        private int grassColor;
        private int foliageColor;
        private int waterColor;
        private int otherColor;

        ProbeBlockTintGetter(Minecraft mc) {
            this.mc = mc;
        }

        void setSentinel(BlockState state, @Nullable Biome biome, int grass, int foliage, int water, int other) {
            setSentinel(state, BlockPos.ZERO, biome, grass, foliage, water, other);
        }

        void setSentinel(BlockState state, BlockPos pos, @Nullable Biome biome, int grass, int foliage, int water, int other) {
            this.currentState = state;
            this.currentPos = pos;
            this.biome = biome;
            this.grassColor = grass;
            this.foliageColor = foliage;
            this.waterColor = water;
            this.otherColor = other;
        }

        @Override
        public float getShade(Direction direction, boolean shade) {
            return 1.0f;
        }

        @Override
        public LevelLightEngine getLightEngine() {
            return mc.level != null ? mc.level.getLightEngine() : null;
        }

        @Override
        public int getBlockTint(BlockPos pos, ColorResolver resolver) {
            if (biome != null) {
                return resolver.getColor(biome, pos.getX(), pos.getZ());
            }
            if (resolver == BiomeColors.FOLIAGE_COLOR_RESOLVER) {
                return foliageColor;
            }
            if (resolver == BiomeColors.GRASS_COLOR_RESOLVER) {
                return grassColor;
            }
            if (resolver == BiomeColors.WATER_COLOR_RESOLVER) {
                return waterColor;
            }
            return otherColor;
        }

        @Override
        public BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            return pos.equals(currentPos) ? currentState : Blocks.AIR.defaultBlockState();
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return pos.equals(currentPos) ? currentState.getFluidState() : Blocks.AIR.defaultBlockState().getFluidState();
        }

        @Override
        public int getHeight() {
            return 384;
        }

        @Override
        public int getMinBuildHeight() {
            return -64;
        }
    }
}
