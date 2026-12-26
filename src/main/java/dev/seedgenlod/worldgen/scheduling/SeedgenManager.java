package dev.seedgenlod.worldgen.scheduling;

import dev.seedgenlod.worldgen.terrain.SeedTerrainGenerator;

import dev.seedgenlod.Config;
import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.visual.BiomeColorMap;
import dev.seedgenlod.visual.BlockPalette;
import dev.seedgenlod.bake.NoiseGraphCompiler;
import dev.seedgenlod.bake.WorldBakeManager;
import dev.seedgenlod.compat.common.CompatFlags;
import dev.seedgenlod.compat.railways.RailwayCompat;
import dev.seedgenlod.compat.origeon.OrigeonCompat;
import dev.seedgenlod.compat.streamsreflowing.StreamsReflowingRunner;
import dev.seedgenlod.lod.LodWorldPyramid;
import dev.seedgenlod.worldgen.AutonomousWorldGenEngine;
import dev.seedgenlod.worldgen.structures.ExactSeedStructurePlacer;
import dev.seedgenlod.worldgen.trees.ExactSeedTreePlacer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.LayeredRegistryAccess;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.RegistryLayer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ProtoChunk;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Coordinates background seed-based chunk generation for the active client world.
 */
public final class SeedgenManager {
    private static final int MAX_IN_FLIGHT_PER_THREAD = 4;

    private final SeedStorage seedStorage;
    private final SpiralChunkQueue queue = new SpiralChunkQueue();
    private final AtomicInteger inFlight = new AtomicInteger(0);
    private final AtomicLong sessionEpoch = new AtomicLong(0);
    private final Object statsLock = new Object();
    private final java.util.Set<Long> inFlightTasks = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.ConcurrentLinkedQueue<Long> missingHealingQueue = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final AtomicLong totalGenerated = new AtomicLong(0);
    private final AtomicLong diskCacheHits = new AtomicLong(0);
    private final AtomicLong windowGenerated = new AtomicLong(0);
    private final AtomicInteger loggedTaskSamples = new AtomicInteger(0);
    private final AtomicInteger loggedTaskErrors = new AtomicInteger(0);
    private final java.util.concurrent.ConcurrentHashMap<Long, Integer> taskFailures = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<Long> upgradedUndergroundQueued = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.Queue<Long> upgradedUndergroundOrder = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final java.util.Set<Long> undergroundCavesCompleted = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.Queue<Long> undergroundCavesOrder = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final java.util.Deque<Long> detailUpgradeQueue = new java.util.concurrent.ConcurrentLinkedDeque<>();
    private final java.util.Set<Long> detailUpgradeQueuedSet = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.Set<Long> detailUpgradeCompleted = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.Queue<Long> detailUpgradeOrder = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final java.util.Set<Long> demandDirectFeatureKeys = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.Deque<Long> riverRefreshQueue = new java.util.concurrent.ConcurrentLinkedDeque<>();
    private final java.util.Set<Long> riverRefreshQueuedSet = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.Set<Long> riverRefreshCompleted = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.Queue<Long> riverRefreshOrder = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private volatile boolean undergroundMode = false;
    private volatile double avgChunkGenMs = 0.0;
    private volatile double avgLod0Pass1Ms = 0.0;
    private volatile double avgLod0UpgradeMs = 0.0;
    private volatile double avgCoarseMs = 0.0;

    private volatile ThreadPoolExecutor executor;
    private volatile RegistryAccess cachedVanillaWorldgenRegistries;
    private volatile SeedTerrainGenerator activeGenerator;
    private volatile AutonomousWorldGenEngine activeAutonomousEngine;
    private volatile LodWorldPyramid lodPyramid;
    private volatile dev.seedgenlod.lod.LodQuadTree quadTree;
    private volatile WorldBakeManager worldBakeManager;
    private volatile java.util.function.Function<BiomeColorMap, AutonomousWorldGenEngine.VoxelVisualMapper> visualMapperFactory;
    private volatile String activeWorldKey;
    private volatile ResourceKey<Level> activeDimension;
    private volatile Long activeSeed;
    private volatile long lastRateSampleTimeMs = System.currentTimeMillis();
    private volatile double lastChunksPerSecond = 0.0;
    private volatile boolean waitingForExternalWorldgen = false;
    private volatile boolean diskPreloadScheduled = false;
    private final java.util.concurrent.atomic.AtomicBoolean healScanInFlight = new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean maintenanceInFlight = new java.util.concurrent.atomic.AtomicBoolean(false);
    private int maintenanceTickCounter = 0;
    private int healTickCounter = 0;
    private int sessionTickCounter = 0;

    @Nullable
    private volatile Consumer<ProtoChunk> chunkConsumer;
    @Nullable
    private volatile Consumer<SeedTerrainGenerator.GeneratedChunkResult> chunkResultConsumer;
    @Nullable
    private volatile Consumer<SeedTerrainGenerator.FastLodSectionColumn> fastLodConsumer;
    @Nullable
    private volatile Consumer<AutonomousWorldGenEngine.GeneratedLodColumn> autonomousConsumer;

    public SeedgenManager() {
        this(new SeedStorage());
    }

    private SeedgenManager(@Nullable SeedStorage seedStorage) {
        this.seedStorage = seedStorage;
        int threads = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
        this.executor = createExecutor(threads);
    }

    public static SeedgenManager createHeadlessForTests() {
        return new SeedgenManager(null);
    }

    public void setChunkConsumer(@Nullable Consumer<ProtoChunk> consumer) {
        this.chunkConsumer = consumer;
    }

    public void setChunkResultConsumer(@Nullable Consumer<SeedTerrainGenerator.GeneratedChunkResult> consumer) {
        this.chunkResultConsumer = consumer;
    }

    public void setFastLodConsumer(@Nullable Consumer<SeedTerrainGenerator.FastLodSectionColumn> consumer) {
        this.fastLodConsumer = consumer;
    }

    public void setAutonomousConsumer(@Nullable Consumer<AutonomousWorldGenEngine.GeneratedLodColumn> consumer) {
        this.autonomousConsumer = consumer;
    }

    public void setBakeDependencies(
            @Nullable WorldBakeManager bakeManager,
            @Nullable java.util.function.Function<BiomeColorMap, AutonomousWorldGenEngine.VoxelVisualMapper> mapperFactory
    ) {
        this.worldBakeManager = bakeManager;
        this.visualMapperFactory = mapperFactory;
    }

    public void setQuadTree(@Nullable dev.seedgenlod.lod.LodQuadTree quadTree) {
        this.quadTree = quadTree;
    }

    public void setLodPyramid(@Nullable LodWorldPyramid pyramid) {
        this.lodPyramid = pyramid;
    }

    public SeedStorage getSeedStorage() {
        return seedStorage;
    }

    public void tick(Minecraft mc) {
        if (!Config.SEEDGEN_ENABLED.get() || mc.level == null || mc.player == null) {
            if (activeGenerator != null) {
                resetSession();
            }
            return;
        }

        ClientLevel level = mc.level;
        ResourceKey<Level> dimension = level.dimension();
        if (!SeedTerrainGenerator.isSupportedDimension(dimension)) {
            if (activeGenerator != null) {
                resetSession();
            }
            return;
        }

        String worldKey = seedStorage.getCurrentWorldKey(mc);
        Long seed = seedStorage.getEffectiveSeed(mc);
        if (seed == null || worldKey == null) {
            if (activeGenerator != null) {
                resetSession();
            }
            return;
        }

        if (!Objects.equals(worldKey, activeWorldKey)
                || !Objects.equals(dimension, activeDimension)
                || !Objects.equals(seed, activeSeed)) {
            startSession(level, worldKey, dimension, seed, mc.player.chunkPosition());
        }

        int desiredThreads = resolveThreadCount();
        resizeExecutorPool(executor, desiredThreads);

        ChunkPos playerChunk = mc.player.chunkPosition();
        LodWorldPyramid activePyramid = this.lodPyramid;
        if (activePyramid != null) {
            activePyramid.setPriorityCenterChunk(playerChunk.x, playerChunk.z);
        }
        int radius = Config.LOD_DISTANCE_CHUNKS.get();
        float detailScale = Config.getActiveDetailPreset().distanceScale();
        dev.seedgenlod.lod.LodQuadTree qt = this.quadTree;
        double altAboveGround = qt != null ? qt.getLastAltitudeAboveGround() : 0.0;
        double altThreshold = Config.SPEC.isLoaded() ? Config.ALTITUDE_DEGRADE_THRESHOLD.get() : 96.0;
        queue.setMinAltitudeLod(dev.seedgenlod.lod.LodQuadTree.computeMinAltitudeLod(altAboveGround, altThreshold));
        queue.setDetailScale(detailScale);
        queue.recenterIfMoved(playerChunk.x, playerChunk.z, radius);

        boolean spyglassZoom = qt != null && qt.isSpyglassZoomActive();
        queue.setSpyglassPriorityMode(spyglassZoom);
        boolean viewConeOn = !Config.SPEC.isLoaded() || Config.VIEW_CONE_CPU_SCHEDULING.get();
        queue.setViewConeEnabled(viewConeOn);
        var playerLook = mc.player.getLookAngle();
        queue.setLookDirection((float) playerLook.x, (float) playerLook.z);
        int surfH = sampleSurfaceHeightForFocus(mc.player.getBlockX(), mc.player.getBlockZ(), mc.level.getSeaLevel());
        boolean isUnderground = surfH != Integer.MIN_VALUE
                && mc.player.getBlockY() < surfH - 10
                && !mc.level.canSeeSky(mc.player.blockPosition());
        this.undergroundMode = isUnderground;
        if (isUnderground && activePyramid != null && this.activeAutonomousEngine != null
                && (!Config.SPEC.isLoaded() || Config.ENABLE_LOD_CAVES.get())) {
            queueUndergroundRefresh(playerChunk, activePyramid, this.activeAutonomousEngine);
        }
        if (!diskPreloadScheduled && activePyramid != null && activePyramid.getStorage() != null && this.activeGenerator != null) {
            diskPreloadScheduled = true;
            final SeedTerrainGenerator expectedGen = this.activeGenerator;
            final long expectedEpoch = sessionEpoch.get();
            final int minAltLod = queue.getMinAltitudeLod();
            final int scanCenterX = playerChunk.x;
            final int scanCenterZ = playerChunk.z;
            executor.execute(() -> {
                if (expectedEpoch != sessionEpoch.get() || expectedGen != this.activeGenerator) {
                    return;
                }
                List<Long> preloadKeys = activePyramid.findSavedNearColumnsForPreload(
                        scanCenterX, scanCenterZ, minAltLod, 3, radius, 384
                );
                if (!preloadKeys.isEmpty() && expectedEpoch == sessionEpoch.get() && expectedGen == this.activeGenerator) {
                    int enqueued = queue.enqueueDiskPreloadBatch(preloadKeys);
                    if (enqueued > 0) {
                        SeedgenLodMod.LOGGER.info(
                                "Pre-hydrated {} cached LOD0..3 columns from .sreg disk cache around ({}, {})",
                                enqueued, scanCenterX, scanCenterZ
                        );
                    }
                }
            });
        }
        if (qt != null && activePyramid != null) {
            int demandCap = 256;
            enqueueDemandKeys(qt.getLatestDemandKeys(), activePyramid, demandCap);
            dev.seedgenlod.lod.DetailRequestQueue detailQueue = qt.getDetailRequestQueue();
            if (detailQueue != null) {
                enqueueDemandKeys(detailQueue.drainUpTo(demandCap), activePyramid, demandCap);
            }
        }

        int vanillaRenderDist = mc.options != null ? Math.max(2, mc.options.getEffectiveRenderDistance()) : 12;
        boolean pausedForRailways = RailwayCompat.isPlanningBusy();
        this.waitingForExternalWorldgen = pausedForRailways;
        int maxInFlight = desiredThreads * 2;
        int availableSlots = pausedForRailways ? 0 : (maxInFlight - inFlight.get());
        int dirtyMeshCount = activePyramid != null ? activePyramid.getDirtyMeshCount() : 0;
        int dirtyDiskCount = activePyramid != null ? activePyramid.getDirtyDiskCount() : 0;
        boolean hasDemand = queue.hasDemandPending();
        int bgSlots = computeBackgroundSlots(availableSlots, dirtyMeshCount, dirtyDiskCount, desiredThreads, hasDemand);
        if (availableSlots > 0 && (bgSlots > 0 || hasDemand)) {
            int effectiveSlots = hasDemand ? availableSlots : bgSlots;
            boolean allowBackgroundUpgrades = !undergroundMode
                    && !detailUpgradeQueue.isEmpty()
                    && !hasDemand
                    && bgSlots == availableSlots;
            int upgradeReserve = allowBackgroundUpgrades
                    ? (queue.hasImmediateWork() ? Math.max(1, effectiveSlots / 2) : effectiveSlots)
                    : 0;
            int pass1Budget = effectiveSlots - upgradeReserve;
            int batchLimit = Math.min(pass1Budget, Math.max(8, desiredThreads * 2));
            long[] batch = new long[batchLimit];
            int count = batchLimit > 0 ? queue.pollBatch(batch, batch.length) : 0;
            SeedTerrainGenerator generator = this.activeGenerator;
            long taskEpoch = sessionEpoch.get();
            if (generator != null) {
                for (int i = 0; i < count; i++) {
                    long key = batch[i];
                    submitTrackedTask(key, () -> runTask(generator, taskEpoch, key, playerChunk.x, playerChunk.z, spyglassZoom, vanillaRenderDist, false));
                }
                int remainingSlots = effectiveSlots - count;
                if (remainingSlots > 0 && allowBackgroundUpgrades) {
                    int maxUpgrades = queue.hasImmediateWork()
                            ? Math.min(remainingSlots, Math.max(2, desiredThreads))
                            : remainingSlots;
                    int queuedUpgrades = 0;
                    Long upgradeKey;
                    while (queuedUpgrades < maxUpgrades && (upgradeKey = detailUpgradeQueue.poll()) != null) {
                        long uKey = upgradeKey;
                        detailUpgradeQueuedSet.remove(uKey);
                        int ux = LodWorldPyramid.unpackSx(uKey);
                        int uz = LodWorldPyramid.unpackSz(uKey);
                        if ((activePyramid != null && activePyramid.isChunkAuthored(ux, uz))
                                || detailUpgradeCompleted.contains(uKey)
                                || inFlightTasks.contains(uKey)) {
                            continue;
                        }
                        queuedUpgrades++;
                        submitTrackedTask(uKey, () -> runTask(generator, taskEpoch, uKey, playerChunk.x, playerChunk.z, spyglassZoom, vanillaRenderDist, true));
                    }
                    remainingSlots -= queuedUpgrades;
                }
                if (remainingSlots > 0 && !riverRefreshQueue.isEmpty() && !queue.hasDemandPending() && !queue.hasImmediateWork()) {
                    int maxRiverRefreshes = Math.min(remainingSlots, Math.max(1, desiredThreads / 2));
                    int queuedRivers = 0;
                    Long riverKey;
                    while (queuedRivers < maxRiverRefreshes && (riverKey = riverRefreshQueue.poll()) != null) {
                        long rKey = riverKey;
                        riverRefreshQueuedSet.remove(rKey);
                        int rLevel = LodWorldPyramid.unpackLevel(rKey);
                        int rx = LodWorldPyramid.unpackSx(rKey);
                        int rz = LodWorldPyramid.unpackSz(rKey);
                        if ((rLevel == 0 && activePyramid != null && activePyramid.isChunkAuthored(rx, rz))
                                || riverRefreshCompleted.contains(rKey)
                                || inFlightTasks.contains(rKey)) {
                            continue;
                        }
                        queuedRivers++;
                        NoiseGraphCompiler.recordAndTrimSet(riverRefreshCompleted, riverRefreshOrder, rKey, 16384);
                        submitTrackedTask(rKey, () -> runTask(generator, taskEpoch, rKey, playerChunk.x, playerChunk.z, spyglassZoom, vanillaRenderDist, true));
                    }
                }
            }
        }

        long now = System.currentTimeMillis();
        long elapsed = now - lastRateSampleTimeMs;
        if (elapsed >= 1000L) {
            long count = windowGenerated.getAndSet(0);
            lastChunksPerSecond = (count * 1000.0) / elapsed;
            lastRateSampleTimeMs = now;
        }

        sessionTickCounter++;
        healTickCounter++;
        if (sessionTickCounter >= 80 && !pausedForRailways && healTickCounter >= 30) {
            healTickCounter = 0;
            LodWorldPyramid pyramid = this.lodPyramid;
            SeedTerrainGenerator generator = this.activeGenerator;
            if (pyramid != null && generator != null) {
                int healed = 0;
                Long missingKey;
                while (healed < 32 && (missingKey = missingHealingQueue.poll()) != null) {
                    healed++;
                    int mLevel = LodWorldPyramid.unpackLevel(missingKey);
                    int msx = LodWorldPyramid.unpackSx(missingKey);
                    int msz = LodWorldPyramid.unpackSz(missingKey);
                    boolean covered = (mLevel == 0)
                            ? pyramid.hasAnyNonEmptySection(0, msx, msz)
                            : pyramid.hasAllFourQuadrantsContent(mLevel, msx, msz);
                    if (covered || inFlightTasks.contains(missingKey)) {
                        continue;
                    }
                    if (mLevel == 0) {
                        var realChunk = level.getChunkSource().getChunkNow(msx, msz);
                        if (realChunk != null && !realChunk.isEmpty()) {
                            pyramid.ingestChunk(realChunk, true);
                            if (pyramid.hasAnyNonEmptySection(0, msx, msz)) {
                                markChunkKnown(msx, msz);
                                continue;
                            }
                        }
                        pyramid.clearAuthoredIfEmpty(msx, msz);
                    }
                    queue.forceEnqueuePriority(missingKey);
                }

                if (missingHealingQueue.isEmpty() && healScanInFlight.compareAndSet(false, true)) {
                    int px = playerChunk.x;
                    int pz = playerChunk.z;
                    int healRadius = computeHealRadiusSections(
                            0, vanillaRenderDist, radius, altAboveGround, altThreshold, detailScale);
                    final long healEpoch = sessionEpoch.get();
                    executor.execute(() -> {
                        try {
                            if (healEpoch != sessionEpoch.get() || this.activeGenerator != generator) {
                                return;
                            }
                            if (healRadius > 0) {
                                for (Long mk : pyramid.findMissingNearColumns(0, px, pz, healRadius, 48)) {
                                    if (!inFlightTasks.contains(mk) && taskFailures.getOrDefault(mk, 0) <= 2) {
                                        missingHealingQueue.offer(mk);
                                    }
                                }
                            }
                            if (Config.FAST_SURFACE_MODE.get() || Config.USE_AUTONOMOUS_ENGINE.get()) {
                                for (int healLevel = 1; healLevel <= 6; healLevel++) {
                                    int scale = 1 << healLevel;
                                    int maxR = computeHealRadiusSections(
                                            healLevel, vanillaRenderDist, radius, altAboveGround, altThreshold, detailScale);
                                    if (maxR <= 0) {
                                        continue;
                                    }
                                    int limit = (healLevel <= 2) ? 24 : 16;
                                    for (Long mk : pyramid.findMissingNearColumns(
                                            healLevel, Math.floorDiv(px, scale), Math.floorDiv(pz, scale), maxR, limit)) {
                                        if (!inFlightTasks.contains(mk) && taskFailures.getOrDefault(mk, 0) <= 2) {
                                            missingHealingQueue.offer(mk);
                                        }
                                    }
                                }
                            }
                        } finally {
                            healScanInFlight.set(false);
                        }
                    });
                }
            }
        }

        maintenanceTickCounter++;
        LodWorldPyramid flushPyramid = this.lodPyramid;
        int flushDirtyCount = flushPyramid != null ? flushPyramid.getDirtyDiskCount() : 0;
        int flushIntervalTicks = flushDirtyCount > 512 ? 10 : 25;
        if (maintenanceTickCounter % flushIntervalTicks == 0) {
            if (flushPyramid != null && flushPyramid.getStorage() != null) {
                int batchSize = computeDynamicFlushBatch(flushDirtyCount);
                final long flushEpoch = sessionEpoch.get();
                executor.execute(() -> {
                    if (flushEpoch == sessionEpoch.get() && this.lodPyramid == flushPyramid) {
                        flushPyramid.flushDirtyBatch(batchSize);
                    }
                });
            }
        }
        if (maintenanceTickCounter >= 100) {
            maintenanceTickCounter = 0;
            LodWorldPyramid pyramid = this.lodPyramid;
            if (pyramid != null && maintenanceInFlight.compareAndSet(false, true)) {
                int px = playerChunk.x;
                int pz = playerChunk.z;
                int lod0Keep = computeLod0KeepChunks(vanillaRenderDist, detailScale);
                dev.seedgenlod.lod.LodQuadTree evictQt = this.quadTree;
                double evictAlt = evictQt != null ? evictQt.getLastAltitudeAboveGround() : 0.0;
                int fcx = evictQt != null ? evictQt.getPinnedFocusChunkX() : 0;
                int fcz = evictQt != null ? evictQt.getPinnedFocusChunkZ() : 0;
                int fRad = evictQt != null ? evictQt.getPinnedFocusRadiusChunks() : 0;
                final long maintEpoch = sessionEpoch.get();
                pruneDetailUpgradeQueue(px, pz, lod0Keep, fcx, fcz, fRad);
                executor.execute(() -> {
                    try {
                        if (maintEpoch != sessionEpoch.get() || this.lodPyramid != pyramid) {
                            return;
                        }
                        int denseCap = dev.seedgenlod.lod.LodSection.computeMaxDenseStagingSections(
                                Runtime.getRuntime().maxMemory());
                        int excessDense = dev.seedgenlod.lod.LodSection.getActiveDenseStagingCount() - denseCap;
                        if (excessDense > 0) {
                            pyramid.commitExcessDenseStaging(Math.min(1024, excessDense));
                        }
                        var evicted = pyramid.evictDistantFineLods(
                                px, pz, lod0Keep, true,
                                evictQt != null ? evictQt::isColumnGpuReady : null,
                                evictAlt, altThreshold, fcx, fcz, fRad, detailScale
                        );
                        queue.forgetAll(evicted);
                        var horizonEvicted = pyramid.evictBeyondRenderDistance(px, pz, radius);
                        if (!horizonEvicted.isEmpty()) {
                            queue.forgetAll(horizonEvicted);
                        }
                        if (evictQt != null) {
                            evictQt.pruneBeyondDistance((px + 0.5) * 16.0, (pz + 0.5) * 16.0, radius * 16.0f);
                        }
                    } finally {
                        maintenanceInFlight.set(false);
                    }
                });
            }
        }
    }

    private void queueUndergroundRefresh(
            ChunkPos playerChunk,
            LodWorldPyramid activePyramid,
            AutonomousWorldGenEngine engine
    ) {
        if (engine.getTerrain().supportsCoarseCaves()) {
            int coarseBudget = 48;
            for (int r = 0; r <= 14 && coarseBudget > 0; r++) {
                for (int lvl = 3; lvl >= 1 && coarseBudget > 0; lvl--) {
                    if (r > (lvl == 3 ? 12 : 14)) {
                        continue;
                    }
                    int scale = 1 << lvl;
                    int pSecX = Math.floorDiv(playerChunk.x, scale);
                    int pSecZ = Math.floorDiv(playerChunk.z, scale);
                    for (int dz = -r; dz <= r && coarseBudget > 0; dz++) {
                        for (int dx = -r; dx <= r && coarseBudget > 0; dx++) {
                            if (Math.max(Math.abs(dx), Math.abs(dz)) != r) {
                                continue;
                            }
                            long lk = LodWorldPyramid.packKey(lvl, pSecX + dx, 0, pSecZ + dz);
                            if (!upgradedUndergroundQueued.contains(lk)
                                    && !undergroundCavesCompleted.contains(lk)
                                    && !inFlightTasks.contains(lk)) {
                                if (!queue.enqueueUndergroundPriority(lk)) {
                                    coarseBudget = 0;
                                    break;
                                }
                                NoiseGraphCompiler.recordAndTrimSet(upgradedUndergroundQueued, upgradedUndergroundOrder, lk, 16384);
                                coarseBudget--;
                            }
                        }
                    }
                }
            }
        }
        boolean needsLod0Upgrade = !engine.getTerrain().has3dDensity() && this.chunkConsumer != null;
        if (needsLod0Upgrade) {
            int lod0Budget = 16;
            for (int r = 0; r <= 14 && lod0Budget > 0; r++) {
                for (int dz = -r; dz <= r && lod0Budget > 0; dz++) {
                    for (int dx = -r; dx <= r && lod0Budget > 0; dx++) {
                        if (Math.max(Math.abs(dx), Math.abs(dz)) != r) {
                            continue;
                        }
                        int cx = playerChunk.x + dx;
                        int cz = playerChunk.z + dz;
                        if (activePyramid.isChunkAuthored(cx, cz)) {
                            continue;
                        }
                        long lk = LodWorldPyramid.packKey(0, cx, 0, cz);
                        if (!upgradedUndergroundQueued.contains(lk)
                                && !undergroundCavesCompleted.contains(lk)
                                && !inFlightTasks.contains(lk)) {
                            if (!queue.enqueueUndergroundPriority(lk)) {
                                return;
                            }
                            NoiseGraphCompiler.recordAndTrimSet(upgradedUndergroundQueued, upgradedUndergroundOrder, lk, 16384);
                            lod0Budget--;
                        }
                    }
                }
            }
        }
    }

    private void enqueueDemandKeys(long[] demandKeys, LodWorldPyramid activePyramid, int demandCap) {
        for (int i = 0; i < demandKeys.length; i++) {
            long dk = demandKeys[i];
            if (inFlightTasks.contains(dk) || taskFailures.getOrDefault(dk, 0) > 2) {
                continue;
            }
            int dLevel = LodWorldPyramid.unpackLevel(dk);
            int dsx = LodWorldPyramid.unpackSx(dk);
            int dsz = LodWorldPyramid.unpackSz(dk);
            boolean inRam = (dLevel == 0)
                    ? activePyramid.hasAnyNonEmptySection(0, dsx, dsz)
                    : activePyramid.hasAllFourQuadrantsContent(dLevel, dsx, dsz);
            if (!inRam) {
                if (queue.enqueueDemandPriority(dk, demandCap) && dLevel == 0) {
                    demandDirectFeatureKeys.add(dk);
                }
            } else if (dLevel == 0
                    && !detailUpgradeCompleted.contains(dk)
                    && !activePyramid.isChunkAuthored(dsx, dsz)
                    && detailUpgradeQueuedSet.add(dk)) {
                detailUpgradeQueue.offerFirst(dk);
            }
        }
    }

    public void markChunkKnown(int chunkX, int chunkZ) {
        queue.markCompleted(ChunkPos.asLong(chunkX, chunkZ));
    }

    public int sampleSurfaceHeightForFocus(int wx, int wz, int defaultSeaLevel) {
        AutonomousWorldGenEngine engine = this.activeAutonomousEngine;
        if (engine != null) {
            int cached = engine.getTerrain().sampleCachedSurfaceYOrMin(wx, wz);
            if (cached != Integer.MIN_VALUE) {
                return cached;
            }
        }
        LodWorldPyramid pyramid = this.lodPyramid;
        if (pyramid != null) {
            int cx = wx >> 4;
            int cz = wz >> 4;
            int[] yRange = pyramid.sampleColumnSurfaceYRange(0, cx, cz);
            if (yRange == null) {
                yRange = pyramid.sampleColumnSurfaceYRange(2, Math.floorDiv(cx, 4), Math.floorDiv(cz, 4));
            }
            if (yRange != null) {
                return Math.max(defaultSeaLevel, yRange[1] - 4);
            }
        }
        return defaultSeaLevel;
    }

    public void resetSession() {
        sessionEpoch.incrementAndGet();
        activeGenerator = null;
        activeAutonomousEngine = null;
        activeWorldKey = null;
        activeDimension = null;
        activeSeed = null;
        List<Runnable> dropped = new ArrayList<>();
        executor.getQueue().drainTo(dropped);
        int droppedTracked = 0;
        for (Runnable r : dropped) {
            if (r instanceof TrackedTask) {
                droppedTracked++;
            }
        }
        if (droppedTracked > 0) {
            final int dec = droppedTracked;
            inFlight.updateAndGet(cur -> Math.max(0, cur - dec));
        }
        inFlightTasks.clear();
        taskFailures.clear();
        missingHealingQueue.clear();
        upgradedUndergroundQueued.clear();
        upgradedUndergroundOrder.clear();
        undergroundCavesCompleted.clear();
        undergroundCavesOrder.clear();
        detailUpgradeQueue.clear();
        detailUpgradeQueuedSet.clear();
        detailUpgradeCompleted.clear();
        detailUpgradeOrder.clear();
        demandDirectFeatureKeys.clear();
        riverRefreshQueue.clear();
        riverRefreshQueuedSet.clear();
        riverRefreshCompleted.clear();
        riverRefreshOrder.clear();
        healScanInFlight.set(false);
        maintenanceInFlight.set(false);
        undergroundMode = false;
        sessionTickCounter = 0;
        healTickCounter = 0;
        totalGenerated.set(0);
        diskCacheHits.set(0);
        windowGenerated.set(0);
        loggedTaskSamples.set(0);
        loggedTaskErrors.set(0);
        synchronized (statsLock) {
            avgChunkGenMs = 0.0;
            avgLod0Pass1Ms = 0.0;
            avgLod0UpgradeMs = 0.0;
            avgCoarseMs = 0.0;
        }
        lastChunksPerSecond = 0.0;
        waitingForExternalWorldgen = false;
        diskPreloadScheduled = false;
        RailwayCompat.clearActivePyramid();
    }

    private void submitTrackedTask(long taskKey, Runnable action) {
        inFlightTasks.add(taskKey);
        inFlight.incrementAndGet();
        try {
            executor.execute(new TrackedTask(action));
        } catch (RuntimeException e) {
            inFlightTasks.remove(taskKey);
            inFlight.updateAndGet(cur -> Math.max(0, cur - 1));
            throw e;
        }
    }

    void pruneDetailUpgradeQueue(
            int playerChunkX,
            int playerChunkZ,
            int maxKeepDistChunks,
            int focusChunkX,
            int focusChunkZ,
            int focusRadiusChunks
    ) {
        if (detailUpgradeQueue.isEmpty()) {
            return;
        }
        LodWorldPyramid pyramid = this.lodPyramid;
        Iterator<Long> it = detailUpgradeQueue.iterator();
        while (it.hasNext()) {
            long uk = it.next();
            int ux = LodWorldPyramid.unpackSx(uk);
            int uz = LodWorldPyramid.unpackSz(uk);
            boolean withinPlayer = Math.max(Math.abs(ux - playerChunkX), Math.abs(uz - playerChunkZ)) <= maxKeepDistChunks;
            boolean withinFocus = focusRadiusChunks > 0
                    && Math.max(Math.abs(ux - focusChunkX), Math.abs(uz - focusChunkZ)) <= focusRadiusChunks;
            boolean obsolete = detailUpgradeCompleted.contains(uk)
                    || (pyramid != null && pyramid.isChunkAuthored(ux, uz));
            if (obsolete || (!withinPlayer && !withinFocus)) {
                it.remove();
                detailUpgradeQueuedSet.remove(uk);
            }
        }
    }

    private static final class TrackedTask implements Runnable {
        private final Runnable delegate;

        private TrackedTask(Runnable delegate) {
            this.delegate = delegate;
        }

        @Override
        public void run() {
            delegate.run();
        }
    }

    public void shutdown() {
        resetSession();
        executor.shutdownNow();
    }

    public long getTotalGenerated() {
        return totalGenerated.get();
    }

    public double getChunksPerSecond() {
        return lastChunksPerSecond;
    }

    public double getAverageChunkGenMs() {
        return avgChunkGenMs;
    }

    public long getDiskCacheHits() {
        return diskCacheHits.get();
    }

    public int getInFlightCount() {
        return inFlight.get();
    }

    public boolean isWaitingForExternalWorldgen() {
        return waitingForExternalWorldgen;
    }

    public int getActivePoolThreads() {
        ThreadPoolExecutor exec = this.executor;
        return exec != null ? exec.getActiveCount() : 0;
    }

    public int getConfiguredThreads() {
        return resolveThreadCount();
    }

    public int getPrimaryQueueSize() {
        return queue.getPendingCount();
    }

    public int getDetailUpgradeQueueSize() {
        return detailUpgradeQueue.size();
    }

    public double getAvgLod0Pass1Ms() {
        return avgLod0Pass1Ms;
    }

    public double getAvgLod0UpgradeMs() {
        return avgLod0UpgradeMs;
    }

    public double getAvgCoarseMs() {
        return avgCoarseMs;
    }

    @Nullable
    public Long getActiveSeed() {
        return activeSeed;
    }

    private void startSession(
            ClientLevel level,
            String worldKey,
            ResourceKey<Level> dimension,
            long seed,
            ChunkPos playerChunk) {
        resetSession();
        this.activeWorldKey = worldKey;
        this.activeDimension = dimension;
        this.activeSeed = seed;
        RailwayCompat.setActivePyramid(this.lodPyramid, dimension);
        Minecraft mc = Minecraft.getInstance();
        ChunkGenerator serverGenerator = null;
        ServerLevel serverLevel = null;
        IntegratedServer sp = mc.getSingleplayerServer();
        if (sp != null) {
            serverLevel = sp.getLevel(dimension);
            if (serverLevel != null) {
                serverGenerator = serverLevel.getChunkSource().getGenerator();
            }
        }
        SeedTerrainGenerator terrainGen = new SeedTerrainGenerator(resolveWorldgenRegistries(), dimension, level, seed, serverGenerator, serverLevel);
        sessionEpoch.incrementAndGet();
        this.activeGenerator = terrainGen;
        if (dimension == Level.OVERWORLD && Config.USE_AUTONOMOUS_ENGINE.get() && visualMapperFactory != null) {
            try {
                BlockPalette palette = WorldBakeManager.getOrBakePalette();
                BiomeColorMap quickBiomes = BiomeColorMap.bakeFromRegistry(terrainGen.getBiomeRegistry());
                NoiseGraphCompiler.CompiledTerrainEvaluator evaluator = NoiseGraphCompiler.compileUniversal(
                        terrainGen.getChunkGenerator(),
                        terrainGen.getRandomState(),
                        palette,
                        quickBiomes,
                        level,
                        terrainGen.getBiomeRegistry(),
                        terrainGen.getServerLevel(),
                        seed,
                        terrainGen.getTerrainTier(),
                        terrainGen.getCustomTerrainProvider()
                );
                WorldBakeManager bakeMgr = this.worldBakeManager;
                AutonomousWorldGenEngine engine = new AutonomousWorldGenEngine(
                        seed,
                        palette,
                        evaluator,
                        quickBiomes,
                        bakeMgr != null ? bakeMgr.getActiveWorldData() : null,
                        visualMapperFactory.apply(quickBiomes)
                );
                ExactSeedTreePlacer treePlacer = new ExactSeedTreePlacer(
                        seed,
                        terrainGen.getChunkGenerator(),
                        terrainGen.getRegistries(),
                        terrainGen.getServerLevel(),
                        level,
                        palette,
                        evaluator,
                        quickBiomes
                );
                engine.setExactTreePlacer(treePlacer);
                if (terrainGen.getServerLevel() != null) {
                    engine.setExactStructurePlacer(new ExactSeedStructurePlacer(
                            seed,
                            terrainGen.getChunkGenerator(),
                            terrainGen.getRandomState(),
                            terrainGen.getRegistries(),
                            terrainGen.getServerLevel(),
                            level
                    ));
                    if (CompatFlags.HAS_STREAMS_REFLOWING) {
                        StreamsReflowingRunner srRunner = new StreamsReflowingRunner(
                                terrainGen.getChunkGenerator(),
                                terrainGen.getRegistries(),
                                evaluator,
                                treePlacer.getFeatureSequence(),
                                terrainGen.getServerLevel()
                        );
                        final long srEpoch = sessionEpoch.get();
                        srRunner.setDeferredRefreshCallback(lodKey -> {
                            if (srEpoch == sessionEpoch.get()
                                    && !riverRefreshCompleted.contains(lodKey)
                                    && riverRefreshQueuedSet.size() < 4096
                                    && riverRefreshQueuedSet.add(lodKey)) {
                                riverRefreshQueue.offer(lodKey);
                            }
                        });
                        engine.setStreamsReflowingRunner(srRunner);
                    }
                    if (CompatFlags.HAS_ORIGEON) {
                        engine.setOrigeonCompat(OrigeonCompat.tryCreate(
                                terrainGen.getRandomState(),
                                palette
                        ));
                    }
                }
                this.activeAutonomousEngine = engine;
                SeedgenLodMod.LOGGER.info("Autonomous engine init: {}",
                        engine.diagnoseSample(playerChunk.getMinBlockX(), playerChunk.getMinBlockZ()));
                if (bakeMgr != null) {
                    var regs = terrainGen.getRegistries();
                    var cg = terrainGen.getChunkGenerator();
                    var sl = terrainGen.getServerLevel();
                    final long bakeEpoch = sessionEpoch.get();
                    executor.execute(() -> {
                        if (bakeEpoch == sessionEpoch.get() && this.activeAutonomousEngine == engine) {
                            engine.setBakedWorldData(bakeMgr.bakeOrLoadWorld(regs, cg, sl, seed));
                        }
                    });
                }
            } catch (Throwable t) {
                SeedgenLodMod.LOGGER.warn("Failed to init autonomous engine, falling back to SeedTerrainGenerator", t);
                this.activeAutonomousEngine = null;
            }
        }
        this.queue.setDetailScale(Config.getActiveDetailPreset().distanceScale());
        this.queue.reset(playerChunk.x, playerChunk.z, Config.LOD_DISTANCE_CHUNKS.get());
        SeedgenLodMod.LOGGER.info(
                "Started seedgen session for {} ({}) with seed {}",
                worldKey,
                dimension.location(),
                seed
        );
    }

    private RegistryAccess resolveWorldgenRegistries() {
        Minecraft mc = Minecraft.getInstance();
        IntegratedServer sp = mc.getSingleplayerServer();
        if (sp != null) {
            return sp.registryAccess();
        }
        RegistryAccess cached = cachedVanillaWorldgenRegistries;
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            if (cachedVanillaWorldgenRegistries != null) {
                return cachedVanillaWorldgenRegistries;
            }
            LayeredRegistryAccess<RegistryLayer> layers = RegistryLayer.createRegistryAccess();
            RegistryAccess.Frozen loadingAccess = layers.getAccessForLoading(RegistryLayer.WORLDGEN);
            try (MultiPackResourceManager resources = new MultiPackResourceManager(
                    PackType.SERVER_DATA,
                    List.of(mc.getVanillaPackResources())
            )) {
                RegistryAccess.Frozen worldRegistries = RegistryDataLoader.load(
                        resources,
                        loadingAccess,
                        RegistryDataLoader.WORLDGEN_REGISTRIES
                );
                cachedVanillaWorldgenRegistries = layers.replaceFrom(RegistryLayer.WORLDGEN, worldRegistries)
                        .compositeAccess();
                return cachedVanillaWorldgenRegistries;
            }
        }
    }

    private void runTask(
            SeedTerrainGenerator generator,
            long epoch,
            long taskKey,
            int playerChunkX,
            int playerChunkZ,
            boolean spyglassActive,
            int vanillaRenderDist,
            boolean isDetailUpgradePass
    ) {
        boolean scheduleDetailUpgrade = false;
        try {
            if (epoch != sessionEpoch.get() || generator != this.activeGenerator) {
                return;
            }
            int lodLevel = LodWorldPyramid.unpackLevel(taskKey);
            int sx = LodWorldPyramid.unpackSx(taskKey);
            int sz = LodWorldPyramid.unpackSz(taskKey);

            LodWorldPyramid pyramid = this.lodPyramid;
            AutonomousWorldGenEngine autoEngine = this.activeAutonomousEngine;
            int distChunks = (lodLevel == 0)
                    ? Math.max(Math.abs(sx - playerChunkX), Math.abs(sz - playerChunkZ))
                    : 0;
            boolean forceUndergroundLod0 = (lodLevel == 0)
                    && undergroundMode
                    && autoEngine != null
                    && !autoEngine.getTerrain().has3dDensity()
                    && distChunks <= 14
                    && this.chunkConsumer != null
                    && (pyramid == null || !pyramid.isChunkAuthored(sx, sz))
                    && !undergroundCavesCompleted.contains(taskKey);
            boolean forceUndergroundCoarse = (lodLevel >= 1 && lodLevel <= 3)
                    && undergroundMode
                    && autoEngine != null
                    && autoEngine.getTerrain().supportsCoarseCaves()
                    && (!Config.SPEC.isLoaded() || Config.ENABLE_LOD_CAVES.get())
                    && !undergroundCavesCompleted.contains(taskKey);
            boolean bypassCacheForCaves = isDetailUpgradePass || forceUndergroundLod0 || forceUndergroundCoarse;
            if (pyramid != null && !bypassCacheForCaves) {
                boolean alreadyCompleteInRam = (lodLevel == 0)
                        ? pyramid.hasAnyNonEmptySection(0, sx, sz)
                        : pyramid.hasAllFourQuadrantsContent(lodLevel, sx, sz);
                if (alreadyCompleteInRam) {
                    return;
                }
                if (epoch != sessionEpoch.get() || generator != this.activeGenerator) {
                    return;
                }
                if (pyramid.tryLoadColumnFromDisk(lodLevel, sx, sz)) {
                    if (lodLevel == 0 || pyramid.hasAllFourQuadrantsContent(lodLevel, sx, sz)) {
                        if (epoch == sessionEpoch.get() && generator == this.activeGenerator) {
                            diskCacheHits.incrementAndGet();
                            totalGenerated.incrementAndGet();
                            windowGenerated.incrementAndGet();
                        }
                        return;
                    }
                }
            }

            long startNanos = System.nanoTime();
            Consumer<AutonomousWorldGenEngine.GeneratedLodColumn> autoCons = this.autonomousConsumer;
            Consumer<SeedTerrainGenerator.FastLodSectionColumn> fastConsumer = this.fastLodConsumer;
            if (forceUndergroundLod0) {
                ChunkPos chunkPos = new ChunkPos(sx, sz);
                SeedTerrainGenerator.GeneratedChunkResult result = generator.generateCarvedChunkWithOverhangs(chunkPos);
                if (epoch != sessionEpoch.get() || generator != this.activeGenerator) {
                    return;
                }
                Consumer<SeedTerrainGenerator.GeneratedChunkResult> resultConsumer = this.chunkResultConsumer;
                if (resultConsumer != null) {
                    resultConsumer.accept(result);
                } else {
                    Consumer<ProtoChunk> consumer = this.chunkConsumer;
                    if (consumer != null) {
                        consumer.accept(result.centerChunk());
                    }
                }
                NoiseGraphCompiler.recordAndTrimSet(undergroundCavesCompleted, undergroundCavesOrder, taskKey, 8192);
            } else if (Config.USE_AUTONOMOUS_ENGINE.get() && autoEngine != null && autoCons != null) {
                AutonomousWorldGenEngine.DetailPassMode passMode = AutonomousWorldGenEngine.DetailPassMode.SURFACE_ONLY;
                AutonomousWorldGenEngine.GeneratedLodColumn col;
                boolean isViewportDemand = demandDirectFeatureKeys.remove(taskKey);
                if (lodLevel == 0) {
                    float detailScale = Config.getActiveDetailPreset().distanceScale();
                    int directFeaturesRadiusChunks = Math.max(
                            vanillaRenderDist + 4,
                            dev.seedgenlod.lod.LodDetailPreset.scaleRadiusChunks(20, detailScale, 12));
                    if (undergroundMode) {
                        passMode = AutonomousWorldGenEngine.DetailPassMode.FULL_WITH_CAVES;
                    } else if (isDetailUpgradePass || spyglassActive || isViewportDemand
                            || distChunks <= directFeaturesRadiusChunks) {
                        passMode = AutonomousWorldGenEngine.DetailPassMode.SURFACE_FEATURES;
                    } else {
                        passMode = AutonomousWorldGenEngine.DetailPassMode.SURFACE_ONLY;
                    }
                    col = autoEngine.generateDetailChunk(sx, sz, passMode);
                } else {
                    col = autoEngine.generateCoarseColumn(lodLevel, sx, sz);
                }
                if (epoch != sessionEpoch.get() || generator != this.activeGenerator) {
                    return;
                }
                if (lodLevel == 0) {
                    if (passMode == AutonomousWorldGenEngine.DetailPassMode.SURFACE_ONLY) {
                        scheduleDetailUpgrade = !detailUpgradeCompleted.contains(taskKey)
                                && (pyramid == null || !pyramid.isChunkAuthored(sx, sz));
                    } else {
                        NoiseGraphCompiler.recordAndTrimSet(detailUpgradeCompleted, detailUpgradeOrder, taskKey, 65536);
                    }
                }
                if (forceUndergroundCoarse) {
                    NoiseGraphCompiler.recordAndTrimSet(undergroundCavesCompleted, undergroundCavesOrder, taskKey, 8192);
                }
                if (loggedTaskSamples.incrementAndGet() <= 5) {
                    int firstNonEmpty = col.sections().isEmpty() ? -1 : col.sections().get(0).sy();
                    SeedgenLodMod.LOGGER.info(
                            "AutoGen sample task(L={}, sx={}, sz={}) -> {} sections (first sy={}), pyramidSec={}",
                            lodLevel, sx, sz, col.sections().size(), firstNonEmpty,
                            pyramid != null ? pyramid.getSectionCount() : -1
                    );
                }
                autoCons.accept(col);
            } else if (Config.FAST_SURFACE_MODE.get() && lodLevel > 0 && fastConsumer != null) {
                SeedTerrainGenerator.FastLodSectionColumn col = generator.generateFastLodColumn(lodLevel, sx, sz);
                if (epoch != sessionEpoch.get() || generator != this.activeGenerator) {
                    return;
                }
                fastConsumer.accept(col);
            } else {
                int scale = 1 << lodLevel;
                ChunkPos chunkPos = new ChunkPos(sx * scale, sz * scale);
                Consumer<SeedTerrainGenerator.GeneratedChunkResult> resultConsumer = this.chunkResultConsumer;
                if (resultConsumer != null) {
                    SeedTerrainGenerator.GeneratedChunkResult result = generator.generateChunkWithOverhangs(chunkPos);
                    if (epoch != sessionEpoch.get() || generator != this.activeGenerator) {
                        return;
                    }
                    resultConsumer.accept(result);
                } else {
                    ProtoChunk chunk = generator.generateChunk(chunkPos);
                    if (epoch != sessionEpoch.get() || generator != this.activeGenerator) {
                        return;
                    }
                    Consumer<ProtoChunk> consumer = this.chunkConsumer;
                    if (consumer != null) {
                        consumer.accept(chunk);
                    }
                }
            }
            if (epoch != sessionEpoch.get() || generator != this.activeGenerator) {
                return;
            }
            double elapsedMs = (System.nanoTime() - startNanos) / 1_000_000.0;
            synchronized (statsLock) {
                if (epoch == sessionEpoch.get() && generator == this.activeGenerator) {
                    double prev = avgChunkGenMs;
                    avgChunkGenMs = prev == 0.0 ? elapsedMs : (prev * 0.85 + elapsedMs * 0.15);
                    if (lodLevel == 0) {
                        if (isDetailUpgradePass) {
                            double p2 = avgLod0UpgradeMs;
                            avgLod0UpgradeMs = p2 == 0.0 ? elapsedMs : (p2 * 0.85 + elapsedMs * 0.15);
                        } else {
                            double p1 = avgLod0Pass1Ms;
                            avgLod0Pass1Ms = p1 == 0.0 ? elapsedMs : (p1 * 0.85 + elapsedMs * 0.15);
                        }
                    } else {
                        double pc = avgCoarseMs;
                        avgCoarseMs = pc == 0.0 ? elapsedMs : (pc * 0.85 + elapsedMs * 0.15);
                    }
                }
            }
            totalGenerated.incrementAndGet();
            windowGenerated.incrementAndGet();
        } catch (Throwable e) {
            if (loggedTaskErrors.incrementAndGet() <= 10) {
                SeedgenLodMod.LOGGER.warn("Seedgen task failed for key {}", taskKey, e);
            }
            // Let the spiral queue retry a failed column once instead of leaving a permanent hole
            if (epoch == sessionEpoch.get() && generator == this.activeGenerator
                    && taskFailures.merge(taskKey, 1, Integer::sum) <= 2) {
                queue.forget(taskKey);
            }
        } finally {
            if (epoch == sessionEpoch.get()) {
                demandDirectFeatureKeys.remove(taskKey);
                inFlightTasks.remove(taskKey);
            }
            inFlight.updateAndGet(cur -> Math.max(0, cur - 1));
            if (scheduleDetailUpgrade && epoch == sessionEpoch.get() && generator == this.activeGenerator
                    && detailUpgradeQueuedSet.add(taskKey)) {
                detailUpgradeQueue.offer(taskKey);
            }
        }
    }

    public boolean has3dDensityTerrain() {
        AutonomousWorldGenEngine engine = this.activeAutonomousEngine;
        return engine == null || engine.getTerrain().has3dDensity();
    }

    public static int computeBackgroundSlots(
            int availableSlots,
            int dirtyMeshCount,
            int dirtyDiskCount,
            int configuredThreads,
            boolean hasDemandPending
    ) {
        if (availableSlots <= 0) {
            return 0;
        }
        if (hasDemandPending) {
            return availableSlots;
        }
        int threads = Math.max(1, configuredThreads);
        int softMeshCap = Math.max(512, threads * 192);
        int hardMeshCap = softMeshCap * 3;
        int hardDiskCap = Math.max(1024, threads * 512);
        if (dirtyMeshCount >= hardMeshCap || dirtyDiskCount >= hardDiskCap) {
            return 0;
        }
        if (dirtyMeshCount >= softMeshCap || dirtyDiskCount >= (hardDiskCap / 2)) {
            return Math.max(1, availableSlots / 2);
        }
        return availableSlots;
    }

    public static int computeLod0KeepChunks(int vanillaRenderDistChunks, float detailScale) {
        return Math.max(
                dev.seedgenlod.lod.LodDetailPreset.scaleRadiusChunks(30, detailScale, 12),
                Math.max(2, vanillaRenderDistChunks) + 12);
    }

    /**
     * Bounds missing-column healing strictly inside {@link LodWorldPyramid#computeFineKeepRadii}
     * so high-altitude eviction and background healing never ping-pong re-ingesting/evicting chunks.
     */
    public static int computeHealRadiusSections(
            int level,
            int vanillaRenderDistChunks,
            int lodDistChunks,
            double altitudeAboveGround,
            double altitudeThreshold,
            float detailScale
    ) {
        int ringMaxChunks = SpiralChunkQueue.getRingMaxChunks(level, detailScale);
        int boundedChunks = Math.min(ringMaxChunks, Math.max(0, lodDistChunks));
        int scale = 1 << Math.max(0, Math.min(LodWorldPyramid.MAX_LOD_LEVEL, level));
        if (level <= 3) {
            int lod0Keep = computeLod0KeepChunks(vanillaRenderDistChunks, detailScale);
            int[] keepRadii = LodWorldPyramid.computeFineKeepRadii(
                    lod0Keep, altitudeAboveGround, altitudeThreshold, detailScale);
            int marginChunks = (level == 0) ? 2 : scale;
            int safeKeepChunks = Math.max(0, keepRadii[level] - marginChunks);
            int allowedChunks = Math.min(boundedChunks, safeKeepChunks);
            return allowedChunks / scale;
        }
        return Math.min(ringMaxChunks / scale, Math.max(1, boundedChunks / scale));
    }

    public static int computeDynamicFlushBatch(int dirtyDiskCount) {
        if (dirtyDiskCount <= 256) {
            return 256;
        }
        return Math.min(2048, Math.max(256, dirtyDiskCount / 2));
    }

    private int resolveThreadCount() {
        int configured = Config.SPEC.isLoaded() ? Config.GENERATION_THREADS.get() : 0;
        if (configured > 0) {
            return configured;
        }
        int cores = Runtime.getRuntime().availableProcessors();
        return Math.max(2, Math.min(8, cores / 2));
    }

    static void resizeExecutorPool(ThreadPoolExecutor pool, int desiredThreads) {
        int clamped = Math.max(1, desiredThreads);
        if (pool.getCorePoolSize() == clamped && pool.getMaximumPoolSize() == clamped) {
            return;
        }
        // ThreadPoolExecutor enforces corePoolSize <= maximumPoolSize on every setter call.
        if (clamped > pool.getMaximumPoolSize()) {
            pool.setMaximumPoolSize(clamped);
            pool.setCorePoolSize(clamped);
        } else {
            pool.setCorePoolSize(clamped);
            pool.setMaximumPoolSize(clamped);
        }
    }

    private static ThreadPoolExecutor createExecutor(int threads) {
        AtomicInteger id = new AtomicInteger(1);
        ThreadFactory factory = r -> {
            Thread t = new Thread(r, "SeedgenLOD-Worker-" + id.getAndIncrement());
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY + 1);
            return t;
        };
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                threads,
                threads,
                30L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                factory
        );
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }
}

