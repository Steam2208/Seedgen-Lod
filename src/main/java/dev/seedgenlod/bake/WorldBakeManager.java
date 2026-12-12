package dev.seedgenlod.bake;

import dev.seedgenlod.visual.BiomeColorMap;
import dev.seedgenlod.visual.BlockPalette;

import dev.seedgenlod.SeedgenLodMod;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkGenerator;

import javax.annotation.Nullable;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Coordinates Stage 1 headless baking (BlockPalette + BiomeColorMap + tree/structure templates)
 * with automatic persistent disk caching and invalidation on mod/datapack changes.
 */
public final class WorldBakeManager {
    private static volatile BlockPalette sharedPalette;

    private final BakedCacheStorage cacheStorage;
    private volatile BakedCacheStorage.BakedWorldData activeWorldData;

    public WorldBakeManager(Path gameOrServerDir) {
        this.cacheStorage = new BakedCacheStorage(gameOrServerDir);
    }

    public static BlockPalette getOrBakePalette() {
        BlockPalette existing = sharedPalette;
        if (existing != null && existing.toInternalId(Blocks.STONE.defaultBlockState()) != BlockPalette.AIR_ID) {
            return existing;
        }
        synchronized (WorldBakeManager.class) {
            if (sharedPalette == null || sharedPalette.toInternalId(Blocks.STONE.defaultBlockState()) == BlockPalette.AIR_ID) {
                long start = System.currentTimeMillis();
                sharedPalette = BlockPalette.bakeFromRegistries();
                SeedgenLodMod.LOGGER.info("Baked BlockPalette ({} states, hash {}...) in {} ms",
                        sharedPalette.size(),
                        sharedPalette.getPaletteHash().substring(0, 8),
                        System.currentTimeMillis() - start);
            }
            return sharedPalette;
        }
    }

    public BakedCacheStorage getCacheStorage() {
        return cacheStorage;
    }

    @Nullable
    public BakedCacheStorage.BakedWorldData getActiveWorldData() {
        return activeWorldData;
    }

    /**
     * Loads baked world artifacts if mod + datapack fingerprint matches, otherwise runs baking and persists.
     */
    public synchronized BakedCacheStorage.BakedWorldData bakeOrLoadWorld(
            RegistryAccess registries,
            ChunkGenerator chunkGenerator,
            @Nullable ServerLevel serverLevel,
            long sampleSeed
    ) {
        BlockPalette palette = getOrBakePalette();
        Registry<Biome> biomeRegistry = registries.registryOrThrow(Registries.BIOME);

        List<String> biomeKeys = new ArrayList<>(biomeRegistry.size());
        for (var e : biomeRegistry.entrySet()) {
            biomeKeys.add(e.getKey().location().toString());
        }

        var featureRegistry = registries.registryOrThrow(Registries.PLACED_FEATURE);
        List<String> featureKeys = new ArrayList<>(featureRegistry.size());
        for (var e : featureRegistry.entrySet()) {
            featureKeys.add(e.getKey().location().toString());
        }

        String worldFp = BakedFingerprint.computeWorldBakeHash(
                BakedFingerprint.getLoadedModSignatures(),
                palette.getPaletteHash(),
                biomeKeys,
                featureKeys
        );

        BakedCacheStorage.BakedWorldData existing = this.activeWorldData;
        if (existing != null && worldFp.equals(existing.fingerprint())) {
            return existing;
        }

        BakedCacheStorage.BakedWorldData cached = cacheStorage.loadWorldBake(worldFp, palette.getPaletteHash());
        if (cached != null) {
            this.activeWorldData = cached;
            SeedgenLodMod.LOGGER.info("Loaded baked world cache from disk ({} biomes, {} feature templates)",
                    cached.biomeColorMap().size(), cached.featureTemplates().size());
            return cached;
        }

        BiomeColorMap biomeMap = BiomeColorMap.bakeFromRegistry(biomeRegistry);
        FeatureSandboxBaker.BakeOutput featOut = FeatureSandboxBaker.bakeTreesForBiomes(
                registries, chunkGenerator, palette, serverLevel, sampleSeed
        );

        BakedCacheStorage.BakedWorldData fresh = new BakedCacheStorage.BakedWorldData(
                worldFp,
                palette.getPaletteHash(),
                biomeMap,
                featOut.templatesByFeature(),
                featOut.biomeTreeEntries()
        );
        cacheStorage.saveWorldBake(fresh);
        this.activeWorldData = fresh;
        return fresh;
    }

    @Nullable
    public BakedTemplate pickTreeVariant(String biomeKey, long deterministicHash) {
        BakedCacheStorage.BakedWorldData data = this.activeWorldData;
        if (data == null) {
            return null;
        }
        List<BakedCacheStorage.BiomeFeatureEntry> entries = data.biomeTreeEntries().get(biomeKey);
        if (entries == null || entries.isEmpty()) {
            return null;
        }
        int entryIdx = Math.floorMod((int) (deterministicHash ^ (deterministicHash >>> 16)), entries.size());
        List<BakedTemplate> variants = data.featureTemplates().get(entries.get(entryIdx).featureKey());
        if (variants == null || variants.isEmpty()) {
            return null;
        }
        int varIdx = Math.floorMod((int) (deterministicHash >>> 32), variants.size());
        return variants.get(varIdx);
    }

    public static String resourceKey(ResourceLocation loc) {
        return loc.toString();
    }
}

