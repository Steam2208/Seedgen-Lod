package dev.seedgenlod.compat.streamsreflowing;

import dev.seedgenlod.compat.common.CompatFlags;
import dev.seedgenlod.compat.common.ModCompat;
import dev.seedgenlod.compat.common.ReflectLookup;

import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.bake.NoiseGraphCompiler;
import dev.seedgenlod.worldgen.context.RegionWorldGenLevel;
import dev.seedgenlod.worldgen.decoration.DecorationFeatureSequence;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;

import javax.annotation.Nullable;
import java.lang.invoke.MethodHandle;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongConsumer;

/**
 * Optional StreamsReflowing integration for LOD0..LOD7 chunk generation.
 * Discovers PlacedFeatures in namespace "streamsreflowing" at LAKES,
 * LOCAL_MODIFICATIONS, and TOP_LAYER_MODIFICATION steps and queries
 * StreamsReflowing's RiverEngine via {@link MethodHandle} without compile-time
 * references to StreamsReflowing classes. Self-disables when mod is absent.
 */
public final class StreamsReflowingRunner implements ModCompat {
    public static final String MOD_ID = "streamsreflowing";

    private static final String STREAMS_WORLDGEN_CLASS = "dev.streamsreflowing.worldgen.StreamsWorldgen";
    private static final String RIVER_ENGINE_CLASS = "dev.streamsreflowing.core.RiverEngine";
    private static final String COLUMN_PLAN_CLASS = "dev.streamsreflowing.core.compose.ColumnPlan";
    private static final String LAKE_CLASS = "dev.streamsreflowing.core.river.Lake";

    private static final int LAKES_STEP = GenerationStep.Decoration.LAKES.ordinal();
    private static final int LOCAL_MOD_STEP = GenerationStep.Decoration.LOCAL_MODIFICATIONS.ordinal();
    private static final int TOP_LAYER_STEP = GenerationStep.Decoration.TOP_LAYER_MODIFICATION.ordinal();
    private static final AtomicInteger LOGGED_ERRORS = new AtomicInteger(0);
    private static final AtomicInteger LOGGED_BRIDGE_ERRORS = new AtomicInteger(0);

    private static volatile boolean bridgeLookupAttempted = false;
    private static volatile boolean bridgeAvailable = false;
    private static volatile MethodHandle mhEngineIfPresent;
    private static volatile MethodHandle mhEngineFromWorldGen;
    private static volatile MethodHandle mhActiveEngine;
    private static volatile MethodHandle mhPlanLean;
    private static volatile MethodHandle mhLakeAt;
    private static volatile MethodHandle mhPlatesReadyNear;
    private static volatile MethodHandle mhWhenPlatesReadyNear;
    private static volatile MethodHandle mhPlanInChannel;
    private static volatile MethodHandle mhPlanInCorridor;
    private static volatile MethodHandle mhPlanWaterSurfaceY;
    private static volatile MethodHandle mhPlanBedY;
    private static volatile MethodHandle mhPlanDistance;
    private static volatile MethodHandle mhPlanWidth;
    private static volatile MethodHandle mhPlanBankBlend;
    private static volatile MethodHandle mhLakeLevel;
    private static volatile MethodHandle mhLakeDigDepth;

    private final NoiseGraphCompiler.CompiledTerrainEvaluator terrain;
    private final DecorationFeatureSequence featureSequence;
    @Nullable
    private final ServerLevel serverLevel;
    private final StepMask lakesMask;
    private final StepMask localModMask;
    private final StepMask topLayerMask;
    @Nullable
    private volatile Object cachedRiverEngine;
    @Nullable
    private volatile LongConsumer deferredRefreshCallback;
    private final Set<Long> pendingPlateBuckets = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<Long, Set<Long>> waitingColumnsByBucket = new ConcurrentHashMap<>();

    /**
     * Reusable zero-allocation probe populated by {@link #sampleRiverColumn}.
     */
    public static final class RiverColumnProbe {
        public int carvedSurfaceY;
        public int waterTopY;
        public boolean inCorridor;
        public boolean inChannel;

        public void reset(int baseSurfaceY) {
            this.carvedSurfaceY = baseSurfaceY;
            this.waterTopY = Integer.MIN_VALUE;
            this.inCorridor = false;
            this.inChannel = false;
        }
    }

    public StreamsReflowingRunner(
            ChunkGenerator generator,
            RegistryAccess registries,
            NoiseGraphCompiler.CompiledTerrainEvaluator terrain
    ) {
        this(generator, registries, terrain, new DecorationFeatureSequence(generator, registries, null), null);
    }

    public StreamsReflowingRunner(
            ChunkGenerator generator,
            RegistryAccess registries,
            NoiseGraphCompiler.CompiledTerrainEvaluator terrain,
            DecorationFeatureSequence featureSequence
    ) {
        this(generator, registries, terrain, featureSequence, null);
    }

    public StreamsReflowingRunner(
            ChunkGenerator generator,
            RegistryAccess registries,
            NoiseGraphCompiler.CompiledTerrainEvaluator terrain,
            DecorationFeatureSequence featureSequence,
            @Nullable ServerLevel serverLevel
    ) {
        this.terrain = terrain;
        this.featureSequence = featureSequence;
        this.serverLevel = serverLevel;

        Registry<PlacedFeature> placedReg = registries.registryOrThrow(Registries.PLACED_FEATURE);
        List<FeatureSorter.StepFeatureData> steps = generator.featuresPerStep.get();

        this.lakesMask = buildMask(LAKES_STEP, steps, placedReg);
        this.localModMask = buildMask(LOCAL_MOD_STEP, steps, placedReg);
        this.topLayerMask = buildMask(TOP_LAYER_STEP, steps, placedReg);

        boolean engineBridgeReady = CompatFlags.HAS_STREAMS_REFLOWING && ensureBridgeInit();
        SeedgenLodMod.LOGGER.info(
                "StreamsReflowingRunner indexed features (lakes={}, local_mod={}, top_layer={}, riverEngineBridge={})",
                lakesMask.activeCount, localModMask.activeCount, topLayerMask.activeCount, engineBridgeReady
        );
    }

    @Override
    public String modId() {
        return MOD_ID;
    }

    @Override
    public boolean isAvailable() {
        return CompatFlags.HAS_STREAMS_REFLOWING && hasAnyFeatures();
    }

    @Override
    public void reset() {
        cachedRiverEngine = null;
        pendingPlateBuckets.clear();
        waitingColumnsByBucket.clear();
    }

    public void setDeferredRefreshCallback(@Nullable LongConsumer callback) {
        this.deferredRefreshCallback = callback;
    }

    /**
     * Non-blocking check whether StreamsReflowing plates covering {@code (centerWx, centerWz, radiusBlocks)}
     * are already built. When not ready and {@code requestAsyncBuild} is true, schedules StreamsReflowing's
     * own async plate build and remembers {@code packedLodKey} so it can be refreshed once ready.
     */
    public boolean isAreaReadyOrRequest(
            long packedLodKey,
            int centerWx,
            int centerWz,
            double radiusBlocks,
            boolean requestAsyncBuild
    ) {
        if (!hasRiverEngineBridge()) {
            return false;
        }
        try {
            Object engine = resolveRiverEngine(false);
            if (engine == null) {
                return false;
            }
            if (mhPlatesReadyNear == null) {
                return false;
            }
            double checkRadius = Math.max(64.0, radiusBlocks);
            boolean ready = (Boolean) mhPlatesReadyNear.invoke(engine, centerWx + 0.5, centerWz + 0.5, checkRadius);
            if (ready) {
                return true;
            }
            if (requestAsyncBuild) {
                requestAsyncPlateBuild(engine, centerWx, centerWz, checkRadius, packedLodKey);
            }
            return false;
        } catch (Throwable t) {
            ReflectLookup.warnThrottled(LOGGED_BRIDGE_ERRORS, 3,
                    "StreamsReflowing platesReadyNear failed at ({}, {}): {}", centerWx, centerWz, t.toString());
            return false;
        }
    }

    private void requestAsyncPlateBuild(
            Object engine,
            int centerWx,
            int centerWz,
            double checkRadius,
            long packedLodKey
    ) {
        if (mhWhenPlatesReadyNear == null) {
            return;
        }
        long bucketKey = (((long) (centerWx >> 9)) << 32) | ((centerWz >> 9) & 0xFFFFFFFFL);
        if (packedLodKey != Long.MIN_VALUE && waitingColumnsByBucket.size() < 512) {
            Set<Long> waiters = waitingColumnsByBucket.computeIfAbsent(bucketKey, k -> ConcurrentHashMap.newKeySet());
            if (waiters.size() < 128) {
                waiters.add(packedLodKey);
            }
        }
        if (pendingPlateBuckets.size() >= 256 || !pendingPlateBuckets.add(bucketKey)) {
            return;
        }
        try {
            @SuppressWarnings("unchecked")
            CompletableFuture<Void> fut = (CompletableFuture<Void>) mhWhenPlatesReadyNear.invoke(
                    engine, centerWx + 0.5, centerWz + 0.5, checkRadius);
            if (fut == null) {
                pendingPlateBuckets.remove(bucketKey);
                waitingColumnsByBucket.remove(bucketKey);
                return;
            }
            fut.whenComplete((ignored, err) -> {
                pendingPlateBuckets.remove(bucketKey);
                Set<Long> waiters = waitingColumnsByBucket.remove(bucketKey);
                if (err == null && waiters != null) {
                    LongConsumer cb = deferredRefreshCallback;
                    if (cb != null) {
                        for (Long key : waiters) {
                            cb.accept(key);
                        }
                    }
                }
            });
        } catch (Throwable t) {
            pendingPlateBuckets.remove(bucketKey);
            waitingColumnsByBucket.remove(bucketKey);
            ReflectLookup.warnThrottled(LOGGED_BRIDGE_ERRORS, 3,
                    "StreamsReflowing async plate request failed at ({}, {}): {}", centerWx, centerWz, t.toString());
        }
    }

    public boolean hasAnyFeatures() {
        return lakesMask.activeCount > 0 || localModMask.activeCount > 0 || topLayerMask.activeCount > 0;
    }

    public boolean hasRiverEngineBridge() {
        return CompatFlags.HAS_STREAMS_REFLOWING && hasAnyFeatures() && ensureBridgeInit();
    }

    /**
     * Queries StreamsReflowing's live {@code RiverEngine} for river channel/bank carving and
     * upland lakes at {@code (wx, wz)}. When {@code allowBuild} is false, returns false without
     * blocking if the owning river plate has not been built yet.
     */
    public boolean sampleRiverColumn(
            int wx,
            int wz,
            int baseSurfaceY,
            int seaLevel,
            int scaleXZ,
            boolean allowBuild,
            RiverColumnProbe out
    ) {
        out.reset(baseSurfaceY);
        if (!hasRiverEngineBridge()) {
            return false;
        }
        try {
            Object engine = resolveRiverEngine(false);
            if (engine == null) {
                return false;
            }
            if (mhPlatesReadyNear != null) {
                double checkRadius = Math.max(64.0, scaleXZ * 2.0);
                boolean ready = (Boolean) mhPlatesReadyNear.invoke(engine, wx + 0.5, wz + 0.5, checkRadius);
                if (!ready) {
                    if (allowBuild) {
                        requestAsyncPlateBuild(engine, wx, wz, checkRadius, Long.MIN_VALUE);
                    }
                    return false;
                }
            } else if (!allowBuild) {
                return false;
            }

            Object plan = mhPlanLean.invoke(engine, wx, wz);
            if (plan != null && (Boolean) mhPlanInCorridor.invoke(plan)) {
                boolean rawChannel = (Boolean) mhPlanInChannel.invoke(plan);
                int waterY = (Integer) mhPlanWaterSurfaceY.invoke(plan);
                int bedY = (Integer) mhPlanBedY.invoke(plan);
                double dist = (Double) mhPlanDistance.invoke(plan);
                double width = (Double) mhPlanWidth.invoke(plan);
                double bankBlend = (Double) mhPlanBankBlend.invoke(plan);

                boolean hitChannel = rawChannel || (scaleXZ > 1 && dist <= width + scaleXZ * 0.35);
                out.inCorridor = true;
                if (hitChannel) {
                    out.inChannel = true;
                    out.carvedSurfaceY = Math.min(baseSurfaceY, bedY);
                    if (waterY >= seaLevel - 1) {
                        out.waterTopY = waterY;
                    }
                } else if (baseSurfaceY > waterY) {
                    double clampedBlend = Math.max(0.0, Math.min(1.0, bankBlend));
                    int gradedY = waterY + (int) Math.round((baseSurfaceY - waterY) * clampedBlend);
                    out.carvedSurfaceY = Math.min(baseSurfaceY, Math.max(bedY, gradedY));
                }
            }

            if (mhLakeAt != null) {
                Object lake = mhLakeAt.invoke(engine, wx, wz);
                if (lake != null) {
                    int lakeLevel = (Integer) mhLakeLevel.invoke(lake);
                    int digDepth = (Integer) mhLakeDigDepth.invoke(lake);
                    if (digDepth > 0) {
                        int lakeBedY = lakeLevel - digDepth;
                        out.inCorridor = true;
                        out.inChannel = true;
                        out.carvedSurfaceY = Math.min(out.carvedSurfaceY, lakeBedY);
                        out.waterTopY = Math.max(out.waterTopY, lakeLevel);
                    } else if (out.carvedSurfaceY < lakeLevel) {
                        out.inCorridor = true;
                        out.inChannel = true;
                        out.waterTopY = Math.max(out.waterTopY, lakeLevel);
                    }
                }
            }
            return out.inCorridor;
        } catch (Throwable t) {
            ReflectLookup.warnThrottled(LOGGED_BRIDGE_ERRORS, 3,
                    "StreamsReflowing RiverEngine query failed at ({}, {}): {}", wx, wz, t.toString());
            return false;
        }
    }

    @Nullable
    private Object resolveRiverEngine(boolean allowBuild) throws Throwable {
        Object engine = cachedRiverEngine;
        if (engine != null) {
            return engine;
        }
        if (serverLevel != null && mhEngineIfPresent != null) {
            engine = mhEngineIfPresent.invoke(serverLevel);
        }
        if (engine == null && mhActiveEngine != null) {
            engine = mhActiveEngine.invoke();
        }
        if (engine == null && allowBuild && serverLevel != null && mhEngineFromWorldGen != null) {
            engine = mhEngineFromWorldGen.invoke((WorldGenLevel) serverLevel);
        }
        if (engine != null) {
            cachedRiverEngine = engine;
        }
        return engine;
    }

    private static boolean ensureBridgeInit() {
        if (bridgeLookupAttempted) {
            return bridgeAvailable;
        }
        synchronized (StreamsReflowingRunner.class) {
            if (bridgeLookupAttempted) {
                return bridgeAvailable;
            }
            try {
                Class<?> worldgenCls = ReflectLookup.findClass(STREAMS_WORLDGEN_CLASS);
                Class<?> engineCls = ReflectLookup.findClass(RIVER_ENGINE_CLASS);
                Class<?> planCls = ReflectLookup.findClass(COLUMN_PLAN_CLASS);
                Class<?> lakeCls = ReflectLookup.findClass(LAKE_CLASS);
                if (worldgenCls == null || engineCls == null || planCls == null) {
                    bridgeAvailable = false;
                    return false;
                }
                MethodHandle hIfPresent = ReflectLookup.findStatic(worldgenCls, "engineIfPresent", ServerLevel.class);
                MethodHandle hEngineWg = ReflectLookup.findStatic(worldgenCls, "engine", WorldGenLevel.class);
                MethodHandle hActive = ReflectLookup.findStatic(worldgenCls, "active");
                MethodHandle hPlanLean = ReflectLookup.findVirtual(engineCls, "planLean", int.class, int.class);
                MethodHandle hPlatesReady = ReflectLookup.findVirtual(engineCls, "platesReadyNear", double.class, double.class, double.class);
                MethodHandle hWhenPlatesReady = ReflectLookup.findVirtual(engineCls, "whenPlatesReadyNear", double.class, double.class, double.class);
                MethodHandle hInChannel = ReflectLookup.findVirtual(planCls, "inChannel");
                MethodHandle hInCorridor = ReflectLookup.findVirtual(planCls, "inCorridor");
                MethodHandle hWaterY = ReflectLookup.findVirtual(planCls, "waterSurfaceY");
                MethodHandle hBedY = ReflectLookup.findVirtual(planCls, "bedY");
                MethodHandle hDist = ReflectLookup.findVirtual(planCls, "distance");
                MethodHandle hWidth = ReflectLookup.findVirtual(planCls, "width");
                MethodHandle hBankBlend = ReflectLookup.findVirtual(planCls, "bankBlend");

                if ((hIfPresent == null && hActive == null && hEngineWg == null)
                        || hPlanLean == null || hInChannel == null || hInCorridor == null
                        || hWaterY == null || hBedY == null || hDist == null || hWidth == null || hBankBlend == null) {
                    bridgeAvailable = false;
                    return false;
                }

                MethodHandle hLakeAt = null;
                MethodHandle hLakeLevel = null;
                MethodHandle hLakeDigDepth = null;
                if (lakeCls != null) {
                    MethodHandle candidateLakeAt = ReflectLookup.findVirtual(engineCls, "lakeAt", int.class, int.class);
                    MethodHandle candidateLevel = ReflectLookup.findVirtual(lakeCls, "level");
                    MethodHandle candidateDig = ReflectLookup.findVirtual(lakeCls, "digDepth");
                    if (candidateLakeAt != null && candidateLevel != null && candidateDig != null) {
                        hLakeAt = candidateLakeAt;
                        hLakeLevel = candidateLevel;
                        hLakeDigDepth = candidateDig;
                    }
                }

                mhEngineIfPresent = hIfPresent;
                mhEngineFromWorldGen = hEngineWg;
                mhActiveEngine = hActive;
                mhPlanLean = hPlanLean;
                mhPlatesReadyNear = hPlatesReady;
                mhWhenPlatesReadyNear = hWhenPlatesReady;
                mhPlanInChannel = hInChannel;
                mhPlanInCorridor = hInCorridor;
                mhPlanWaterSurfaceY = hWaterY;
                mhPlanBedY = hBedY;
                mhPlanDistance = hDist;
                mhPlanWidth = hWidth;
                mhPlanBankBlend = hBankBlend;
                mhLakeAt = hLakeAt;
                mhLakeLevel = hLakeLevel;
                mhLakeDigDepth = hLakeDigDepth;
                bridgeAvailable = true;
                return true;
            } finally {
                bridgeLookupAttempted = true;
            }
        }
    }

    /**
     * Evaluates macro water surface elevation for LOD2..LOD5 mountain rivers & streams:
     * preserves continuous river/stream channels above sea level so high-elevation rivers
     * don't break into dry stone beds past LOD1.
     */
    public int sampleMacroRiverWaterTopY(
            int surfaceY,
            String lowerBiomeKey,
            int seaLevel,
            int minNeighborY,
            int maxNeighborY
    ) {
        return estimateMacroRiverWaterTopY(
                CompatFlags.HAS_STREAMS_REFLOWING && hasAnyFeatures(),
                surfaceY, lowerBiomeKey, seaLevel, minNeighborY, maxNeighborY
        );
    }

    public static int estimateMacroRiverWaterTopY(
            boolean streamsModActive,
            int surfaceY,
            String lowerBiomeKey,
            int seaLevel,
            int minNeighborY,
            int maxNeighborY
    ) {
        if (surfaceY < seaLevel) {
            return seaLevel - 1;
        }
        boolean isRiverBiome = lowerBiomeKey.contains("river") || lowerBiomeKey.contains("stream");
        if (!isRiverBiome) {
            return Integer.MIN_VALUE;
        }
        // High-altitude river/stream channels sit recessed below surrounding valley banks
        int bankDiff = maxNeighborY - surfaceY;
        if (streamsModActive) {
            if (bankDiff >= 1 || surfaceY <= seaLevel + 2) {
                return Math.max(seaLevel - 1, surfaceY);
            }
            if (minNeighborY <= surfaceY && maxNeighborY >= surfaceY) {
                return Math.max(seaLevel - 1, surfaceY);
            }
        } else if (bankDiff >= 2 || surfaceY <= seaLevel + 1) {
            return Math.max(seaLevel - 1, surfaceY);
        }
        return Integer.MIN_VALUE;
    }

    /**
     * Runs LAKES (river carver) and LOCAL_MODIFICATIONS (water_skin) BEFORE structures & trees.
     */
    public void runPreStructureSteps(
            RegionWorldGenLevel genLevel,
            int cx,
            int cz,
            int[] centerSurfaceYs,
            WorldgenRandom random,
            long decorationSeed
    ) {
        if (!CompatFlags.HAS_STREAMS_REFLOWING || genLevel.getLevel() == null) {
            return;
        }
        runStep(lakesMask, genLevel, cx, cz, random, decorationSeed);
        runStep(localModMask, genLevel, cx, cz, random, decorationSeed);
    }

    /**
     * Runs TOP_LAYER_MODIFICATION (river_flow, snow_cleanup) AFTER trees.
     */
    public void runPostDecorationSteps(
            RegionWorldGenLevel genLevel,
            int cx,
            int cz,
            int[] centerSurfaceYs,
            WorldgenRandom random,
            long decorationSeed
    ) {
        if (!CompatFlags.HAS_STREAMS_REFLOWING || genLevel.getLevel() == null) {
            return;
        }
        runStep(topLayerMask, genLevel, cx, cz, random, decorationSeed);
    }

    private void runStep(
            StepMask stepMask,
            RegionWorldGenLevel genLevel,
            int cx,
            int cz,
            WorldgenRandom random,
            long decorationSeed
    ) {
        if (stepMask.activeCount == 0) {
            return;
        }
        if (hasRiverEngineBridge() && !isAreaReadyOrRequest(Long.MIN_VALUE, (cx << 4) + 8, (cz << 4) + 8, 64.0, true)) {
            return;
        }
        featureSequence.runSelectedFeaturesInStep(
                stepMask.stepOrdinal,
                stepMask.mask,
                genLevel,
                terrain,
                cx,
                cz,
                random,
                decorationSeed,
                LOGGED_ERRORS,
                "StreamsReflowing"
        );
    }

    private static StepMask buildMask(
            int stepOrdinal,
            List<FeatureSorter.StepFeatureData> steps,
            Registry<PlacedFeature> placedReg
    ) {
        if (stepOrdinal >= steps.size()) {
            return StepMask.EMPTY;
        }
        List<PlacedFeature> features = steps.get(stepOrdinal).features();
        boolean[] mask = new boolean[features.size()];
        int count = 0;
        for (int i = 0; i < features.size(); i++) {
            ResourceLocation key = placedReg.getKey(features.get(i));
            if (key != null && MOD_ID.equals(key.getNamespace())) {
                mask[i] = true;
                count++;
            }
        }
        return count == 0 ? StepMask.EMPTY : new StepMask(stepOrdinal, mask, count);
    }

    private record StepMask(int stepOrdinal, boolean[] mask, int activeCount) {
        static final StepMask EMPTY = new StepMask(-1, new boolean[0], 0);
    }
}

