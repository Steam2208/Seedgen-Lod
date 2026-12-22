package dev.seedgenlod.compat.reterraforged;

import dev.seedgenlod.compat.common.ModCompat;
import dev.seedgenlod.compat.common.ReflectLookup;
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

import java.lang.invoke.MethodHandle;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Optional ReTerraForged surface erosion bridge (stone, granite, diorite, scree on steep cliff cuts).
 * Self-disables with zero overhead or compile dependency when ReTerraForged is absent.
 */
public final class ReTerraForgedCompat implements ModCompat {
    public static final ReTerraForgedCompat INSTANCE = new ReTerraForgedCompat();

    private static final String RTF_RANDOM_STATE = "raccoonman.reterraforged.world.worldgen.RTFRandomState";
    private static final String PRESET_FEATURES = "raccoonman.reterraforged.data.worldgen.preset.PresetPlacedFeatures";
    private static final String SURFACE_BIOMES = "raccoonman.reterraforged.world.worldgen.surface.SurfaceBiomes";
    private static final String ERODE_FEATURE = "raccoonman.reterraforged.world.worldgen.feature.ErodeFeature";

    private static volatile boolean lookupAttempted = false;
    private static volatile Class<?> rtfRandomStateCls = null;
    private static volatile MethodHandle genContextHandle = null;
    private static volatile ResourceKey<PlacedFeature> erodePlacedKey = null;
    private static volatile Class<?> erodeConfigCls = null;
    private static volatile MethodHandle surfaceBiomesErosionHandle = null;
    private static volatile MethodHandle erodeChunkHandle = null;
    private static final AtomicInteger LOGGED_ERRORS = new AtomicInteger(0);

    private ReTerraForgedCompat() {
    }

    @Override
    public String modId() {
        return "reterraforged";
    }

    @Override
    public boolean isAvailable() {
        return isPresent();
    }

    public static boolean isPresent() {
        ensureInit();
        return rtfRandomStateCls != null && erodeChunkHandle != null && erodePlacedKey != null;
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
            Object genContext = genContextHandle.invoke(randomState);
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
            BiomeManager erodedBiomes = (BiomeManager) surfaceBiomesErosionHandle.invoke(
                    genContext, biomeManager, chunkGenerator, randomState
            );
            Function<BlockPos, Holder<Biome>> biomeLookup = erodedBiomes::getBiome;
            erodeChunkHandle.invoke(cfg, genContext, chunkGenerator, chunk, biomeLookup, null);
        } catch (Throwable t) {
            ReflectLookup.warnThrottled(LOGGED_ERRORS, 3, "ReTerraForged erodeChunk bridge failed at {}: {}",
                    chunk.getPos(), t.toString());
        }
    }

    @SuppressWarnings("unchecked")
    private static void ensureInit() {
        if (lookupAttempted) {
            return;
        }
        synchronized (ReTerraForgedCompat.class) {
            if (lookupAttempted) {
                return;
            }
            try {
                Class<?> rtfRs = ReflectLookup.findClass(RTF_RANDOM_STATE);
                Class<?> presetCls = ReflectLookup.findClass(PRESET_FEATURES);
                Class<?> surfBiomesCls = ReflectLookup.findClass(SURFACE_BIOMES);
                Class<?> erodeCls = ReflectLookup.findClass(ERODE_FEATURE);
                Class<?> cfgCls = ReflectLookup.findClass(ERODE_FEATURE + "$Config");
                Class<?> erodedColCls = ReflectLookup.findClass(ERODE_FEATURE + "$ErodedColumn");
                if (rtfRs == null || presetCls == null || surfBiomesCls == null
                        || erodeCls == null || cfgCls == null || erodedColCls == null) {
                    return;
                }
                var mCtx = rtfRs.getMethod("generatorContext");
                MethodHandle hCtx = ReflectLookup.findVirtual(rtfRs, "generatorContext");
                Object erodeObj = ReflectLookup.readStaticField(presetCls, "ERODE");
                Class<?> genCtxCls = mCtx.getReturnType();
                MethodHandle hErosionBiomes = ReflectLookup.findStatic(
                        surfBiomesCls, "erosion", genCtxCls, BiomeManager.class, ChunkGenerator.class, RandomState.class
                );
                MethodHandle hErodeChunk = ReflectLookup.findStatic(
                        erodeCls, "erodeChunk",
                        cfgCls, genCtxCls, ChunkGenerator.class, ChunkAccess.class, Function.class, erodedColCls
                );
                if (!(erodeObj instanceof ResourceKey<?> rawKey) || hCtx == null || hErosionBiomes == null || hErodeChunk == null) {
                    return;
                }
                rtfRandomStateCls = rtfRs;
                genContextHandle = hCtx;
                erodePlacedKey = (ResourceKey<PlacedFeature>) rawKey;
                erodeConfigCls = cfgCls;
                surfaceBiomesErosionHandle = hErosionBiomes;
                erodeChunkHandle = hErodeChunk;
            } catch (Throwable ignored) {
                rtfRandomStateCls = null;
                erodeChunkHandle = null;
            } finally {
                lookupAttempted = true;
            }
        }
    }
}
