package dev.seedgenlod.compat.reterraforged;

import dev.seedgenlod.SeedgenLodMod;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;

import java.lang.reflect.Method;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Optional ReTerraForged surface erosion bridge (stone, granite, diorite, scree on steep cliff cuts).
 * Self-disables with zero overhead or compile dependency when ReTerraForged is absent.
 */
public final class ReTerraForgedCompat {
    private static final String RTF_RANDOM_STATE = "raccoonman.reterraforged.world.worldgen.RTFRandomState";
    private static final String PRESET_FEATURES = "raccoonman.reterraforged.data.worldgen.preset.PresetPlacedFeatures";
    private static final String SURFACE_BIOMES = "raccoonman.reterraforged.world.worldgen.surface.SurfaceBiomes";
    private static final String ERODE_FEATURE = "raccoonman.reterraforged.world.worldgen.feature.ErodeFeature";

    private static volatile boolean lookupAttempted = false;
    private static volatile Class<?> rtfRandomStateCls = null;
    private static volatile Method genContextMethod = null;
    private static volatile ResourceKey<PlacedFeature> erodePlacedKey = null;
    private static volatile Class<?> erodeConfigCls = null;
    private static volatile Method surfaceBiomesErosionMethod = null;
    private static volatile Method erodeChunkMethod = null;
    private static final AtomicInteger LOGGED_ERRORS = new AtomicInteger(0);

    private ReTerraForgedCompat() {
    }

    public static boolean isPresent() {
        ensureInit();
        return rtfRandomStateCls != null && erodeChunkMethod != null && erodePlacedKey != null;
    }

    /**
     * Runs ReTerraForged's ErodeFeature.erodeChunk on a post-buildSurface ProtoChunk so steep
     * slopes expose bedrock/granite/diorite/scree identically to ServerLevel.
     */
    @SuppressWarnings("unchecked")
    public static void erodeChunk(
            RegistryAccess registries,
            ChunkGenerator chunkGenerator,
            RandomState randomState,
            BiomeManager biomeManager,
            ChunkAccess chunk
    ) {
        if (!isPresent() || !rtfRandomStateCls.isInstance(randomState)) {
            return;
        }
        try {
            Object genContext = genContextMethod.invoke(randomState);
            if (genContext == null) {
                return;
            }
            Registry<PlacedFeature> placedReg = registries.registryOrThrow(Registries.PLACED_FEATURE);
            Optional<Holder.Reference<PlacedFeature>> holderOpt = placedReg.getHolder(erodePlacedKey);
            if (holderOpt.isEmpty()) {
                return;
            }
            ConfiguredFeature<?, ?> cf = holderOpt.get().value().feature().value();
            Object cfg = cf.config();
            if (!erodeConfigCls.isInstance(cfg)) {
                return;
            }
            BiomeManager erodedBiomes = (BiomeManager) surfaceBiomesErosionMethod.invoke(
                    null, genContext, biomeManager, chunkGenerator, randomState
            );
            Function<BlockPos, Holder<Biome>> biomeLookup = erodedBiomes::getBiome;
            erodeChunkMethod.invoke(null, cfg, genContext, chunkGenerator, chunk, biomeLookup, null);
        } catch (Throwable t) {
            if (LOGGED_ERRORS.incrementAndGet() <= 3) {
                SeedgenLodMod.LOGGER.warn("ReTerraForged erodeChunk bridge failed at {}: {}", chunk.getPos(), t.toString());
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void ensureInit() {
        if (lookupAttempted) {
            return;
        }
        lookupAttempted = true;
        try {
            Class<?> rtfRs = Class.forName(RTF_RANDOM_STATE);
            Method mCtx = rtfRs.getMethod("generatorContext");

            Class<?> presetCls = Class.forName(PRESET_FEATURES);
            ResourceKey<PlacedFeature> erodeKey = (ResourceKey<PlacedFeature>) presetCls.getField("ERODE").get(null);

            Class<?> genCtxCls = mCtx.getReturnType();
            Class<?> surfBiomesCls = Class.forName(SURFACE_BIOMES);
            Method mErosionBiomes = surfBiomesCls.getMethod(
                    "erosion", genCtxCls, BiomeManager.class, ChunkGenerator.class, RandomState.class
            );

            Class<?> erodeCls = Class.forName(ERODE_FEATURE);
            Class<?> cfgCls = Class.forName(ERODE_FEATURE + "$Config");
            Class<?> erodedColCls = Class.forName(ERODE_FEATURE + "$ErodedColumn");
            Method mErodeChunk = erodeCls.getMethod(
                    "erodeChunk",
                    cfgCls, genCtxCls, ChunkGenerator.class, ChunkAccess.class, Function.class, erodedColCls
            );

            rtfRandomStateCls = rtfRs;
            genContextMethod = mCtx;
            erodePlacedKey = erodeKey;
            erodeConfigCls = cfgCls;
            surfaceBiomesErosionMethod = mErosionBiomes;
            erodeChunkMethod = mErodeChunk;
        } catch (Throwable ignored) {
            rtfRandomStateCls = null;
            erodeChunkMethod = null;
        }
    }
}

