package dev.seedgenlod.client.events;

import dev.seedgenlod.Config;
import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.bake.WorldBakeManager;
import dev.seedgenlod.compat.common.CompatFlags;
import dev.seedgenlod.compat.common.DirtyChunkRefreshQueue;
import dev.seedgenlod.compat.railways.RailwayCompat;
import dev.seedgenlod.client.ui.SeedlodPerfLogger;
import dev.seedgenlod.lod.FloatingIslandSkyLight;
import dev.seedgenlod.lod.LodRegionStorage;
import dev.seedgenlod.lod.LodWorldPyramid;
import dev.seedgenlod.render.common.LodMeshWorker;
import dev.seedgenlod.render.vanilla.LodRenderer;
import dev.seedgenlod.visual.client.ClientVisualBake;
import dev.seedgenlod.worldgen.scheduling.SeedgenManager;
import net.minecraft.client.Minecraft;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterClientReloadListenersEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.GameShuttingDownEvent;
import net.neoforged.neoforge.event.level.ChunkEvent;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Handles client NeoForge lifecycle events: resource reload, world/dimension disk cache switching,
 * chunk ingest scheduling, fog extension, render dispatch, and world logout cleanup.
 */
public final class ClientLifecycleHandler {
    @javax.annotation.Nullable
    private static volatile ClientLifecycleHandler activeInstance;

    private final SeedgenManager seedgenManager;
    private final LodWorldPyramid lodPyramid;
    private final LodMeshWorker meshWorker;
    private final LodRenderer lodRenderer;
    private final WorldBakeManager worldBakeManager;
    private final ClientVisualBake clientVisualBake;
    private final SeedlodPerfLogger perfLogger;
    private final ExecutorService chunkIngestExecutor;
    private final Set<Long> pendingChunkIngests = ConcurrentHashMap.newKeySet();
    private final Set<Long> reingestPending = ConcurrentHashMap.newKeySet();
    private final Set<Long> deferredReingestChunks = ConcurrentHashMap.newKeySet();
    private final AtomicInteger activeChunkIngests = new AtomicInteger(0);
    private final Object ingestQuiesceLock = new Object();
    private final AtomicLong worldEpoch = new AtomicLong(0L);
    private final AtomicBoolean shutdownDone = new AtomicBoolean(false);

    private String lastStorageKey;
    private volatile boolean visualBakeReady = false;
    private boolean worldBakeScheduled = false;

    public ClientLifecycleHandler(
            SeedgenManager seedgenManager,
            LodWorldPyramid lodPyramid,
            LodMeshWorker meshWorker,
            LodRenderer lodRenderer,
            WorldBakeManager worldBakeManager,
            ClientVisualBake clientVisualBake,
            SeedlodPerfLogger perfLogger
    ) {
        this.seedgenManager = seedgenManager;
        this.lodPyramid = lodPyramid;
        this.meshWorker = meshWorker;
        this.lodRenderer = lodRenderer;
        this.worldBakeManager = worldBakeManager;
        this.clientVisualBake = clientVisualBake;
        this.perfLogger = perfLogger;
        AtomicInteger ingestThreadId = new AtomicInteger(1);
        this.chunkIngestExecutor = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "SeedgenLOD-Ingest-" + ingestThreadId.getAndIncrement());
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        });
        activeInstance = this;
        FloatingIslandSkyLight.setDirtyChunkListener(gap -> {
            FloatingIslandSkyLight.applyToPyramidChunk(lodPyramid, gap);
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.levelRenderer == null) {
                return;
            }
            mc.execute(() -> {
                if (mc.level == null || mc.levelRenderer == null) {
                    return;
                }
                int minSec = Math.max(mc.level.getMinSection(), (gap.minFloorY - 2) >> 4);
                int maxSec = Math.min(mc.level.getMaxSection() - 1, (gap.maxGapY + 1) >> 4);
                for (int sy = minSec; sy <= maxSec; sy++) {
                    mc.levelRenderer.setSectionDirty(gap.chunkX, sy, gap.chunkZ);
                }
            });
        });
        NeoForge.EVENT_BUS.addListener(this::onGameShuttingDown);
    }

    public static void requestVisualRebake() {
        ClientLifecycleHandler handler = activeInstance;
        if (handler != null) {
            handler.invalidateVisualBake();
        }
    }

    public void invalidateVisualBake() {
        clientVisualBake.invalidate();
        visualBakeReady = false;
    }

    public void onRegisterClientReloadListeners(RegisterClientReloadListenersEvent event) {
        event.registerReloadListener((ResourceManagerReloadListener) manager -> {
            clientVisualBake.invalidate();
            visualBakeReady = false;
        });
    }

    public void onClientTick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level != null) {
            Long worldSeed = seedgenManager.getSeedStorage().getEffectiveSeed(mc);
            if (!visualBakeReady) {
                visualBakeReady = true;
                clientVisualBake.bakeOrLoad(mc);
                LodRegionStorage activeStorage = lodPyramid.getStorage();
                if (activeStorage != null) {
                    long combinedStamp = LodRegionStorage.combineContentStamp(clientVisualBake.getActiveContentStamp(), worldSeed);
                    boolean stampChanged = activeStorage.getExpectedContentStamp() != 0L
                            && activeStorage.getExpectedContentStamp() != combinedStamp;
                    activeStorage.setExpectedContentStamp(combinedStamp);
                    if (stampChanged) {
                        worldEpoch.incrementAndGet();
                        seedgenManager.resetSession();
                        lodRenderer.clearWorld();
                        quiesceChunkIngests(1000L);
                        pendingChunkIngests.clear();
                        reingestPending.clear();
                        deferredReingestChunks.clear();
                        lodPyramid.clear();
                    }
                }
            }
            if (!worldBakeScheduled && mc.getSingleplayerServer() != null) {
                ServerLevel serverLevel = mc.getSingleplayerServer().getLevel(mc.level.dimension());
                if (serverLevel != null) {
                    worldBakeScheduled = true;
                    ChunkGenerator serverGen = serverLevel.getChunkSource().getGenerator();
                    long seed = serverLevel.getSeed();
                    var registries = mc.getSingleplayerServer().registryAccess();
                    CompletableFuture.runAsync(
                            () -> worldBakeManager.bakeOrLoadWorld(registries, serverGen, serverLevel, seed)
                    );
                }
            }
            String cacheWorldKey = seedgenManager.getSeedStorage().getCurrentCacheWorldKey(mc);
            String dimKey = mc.level.dimension().location().toString();
            String combined = cacheWorldKey + "|" + dimKey;
            if (!combined.equals(lastStorageKey) && cacheWorldKey != null) {
                lastStorageKey = combined;
                worldEpoch.incrementAndGet();
                seedgenManager.resetSession();
                RailwayCompat.clearActivePyramid();
                lodRenderer.clearWorld();
                quiesceChunkIngests(1000L);
                pendingChunkIngests.clear();
                reingestPending.clear();
                deferredReingestChunks.clear();
                DirtyChunkRefreshQueue.INSTANCE.clear();
                DirtyChunkRefreshQueue.VANILLA_INSTANCE.clear();
                FloatingIslandSkyLight.clear();
                lodPyramid.flushDirtyToDisk();
                lodPyramid.clear();
                lodPyramid.setSeaLevel(mc.level.getSeaLevel());
                clientVisualBake.clearWorldBiomeCaches();
                Path spWorldDir = seedgenManager.getSeedStorage().getSingleplayerWorldDir(mc);
                Path cacheDir = LodRegionStorage.resolveDimensionCacheDir(spWorldDir, cacheWorldKey, dimKey);
                LodRegionStorage newStorage = new LodRegionStorage(cacheDir);
                newStorage.setExpectedContentStamp(
                        LodRegionStorage.combineContentStamp(clientVisualBake.getActiveContentStamp(), worldSeed));
                lodPyramid.setStorage(newStorage);
                RailwayCompat.setActiveDimension(mc.level.dimension());
                SeedgenLodMod.LOGGER.info("LOD disk cache directory: {}", cacheDir);
            } else if (RailwayCompat.getActiveDimension() != mc.level.dimension()) {
                RailwayCompat.setActiveDimension(mc.level.dimension());
            }
            drainDeferredReingests(mc);
            long nowMs = System.currentTimeMillis();
            if (CompatFlags.hasAnyRailwayMod()) {
                DirtyChunkRefreshQueue.INSTANCE.drainReady(nowMs, 16, (cx, cz) -> {
                    var chunk = mc.level.getChunkSource().getChunkNow(cx, cz);
                    if (chunk != null && !chunk.isEmpty()) {
                        enqueueChunkIngest(chunk, true);
                    }
                });
            }
            DirtyChunkRefreshQueue.VANILLA_INSTANCE.drainReady(nowMs, 16, (cx, cz) -> {
                var chunk = mc.level.getChunkSource().getChunkNow(cx, cz);
                if (chunk != null && !chunk.isEmpty()) {
                    enqueueChunkIngest(chunk, true);
                }
            });
        }
        seedgenManager.tick(mc);
        perfLogger.tickPeriodicLog(mc, seedgenManager, meshWorker, lodRenderer, lodPyramid);
    }

    public void onRenderLevelStage(RenderLevelStageEvent event) {
        lodRenderer.onRenderLevelStage(event);
    }

    public void onChunkLoad(ChunkEvent.Load event) {
        if (!event.getLevel().isClientSide()) {
            return;
        }
        var chunk = event.getChunk();
        if (chunk == null || (chunk instanceof LevelChunk lc && lc.isEmpty())) {
            return;
        }
        seedgenManager.markChunkKnown(chunk.getPos().x, chunk.getPos().z);
        if (chunk instanceof LevelChunk lc && !LodRenderer.isClientChunkLightReady(
                lc.isLightCorrect(),
                lc.getLevel() != null ? lc.getLevel().getLightEngine() : null,
                lc.getPos())) {
            // Re-ingest once client skylight arrives so surface plants/models near border never turn cave-dark
            if (CompatFlags.hasAnyRailwayMod()) {
                DirtyChunkRefreshQueue.markBlockChanged(
                        chunk.getPos().getMinBlockX(), chunk.getPos().getMinBlockZ());
            } else {
                DirtyChunkRefreshQueue.markVanillaBlockChanged(
                        chunk.getPos().getMinBlockX(), chunk.getPos().getMinBlockZ());
            }
        }
        enqueueChunkIngest(chunk, true);
    }

    public void onClientLogout(ClientPlayerNetworkEvent.LoggingOut event) {
        worldEpoch.incrementAndGet();
        Minecraft mc = Minecraft.getInstance();
        Set<Long> flushedChunks = new HashSet<>();
        if (CompatFlags.hasAnyRailwayMod()) {
            if (mc.level != null) {
                DirtyChunkRefreshQueue.INSTANCE.drainReady(Long.MAX_VALUE, 2048, (cx, cz) -> {
                    if (flushedChunks.add(ChunkPos.asLong(cx, cz))) {
                        var chunk = mc.level.getChunkSource().getChunkNow(cx, cz);
                        if (chunk != null && !chunk.isEmpty()) {
                            lodPyramid.ingestChunk(chunk, true);
                        }
                    }
                });
            }
            RailwayCompat.flushAllServerChunks(mc.getSingleplayerServer());
        }
        if (mc.level != null) {
            DirtyChunkRefreshQueue.VANILLA_INSTANCE.drainReady(Long.MAX_VALUE, 2048, (cx, cz) -> {
                if (flushedChunks.add(ChunkPos.asLong(cx, cz))) {
                    var chunk = mc.level.getChunkSource().getChunkNow(cx, cz);
                    if (chunk != null && !chunk.isEmpty()) {
                        lodPyramid.ingestChunk(chunk, true);
                    }
                }
            });
        }
        DirtyChunkRefreshQueue.INSTANCE.clear();
        DirtyChunkRefreshQueue.VANILLA_INSTANCE.clear();
        FloatingIslandSkyLight.clear();
        pendingChunkIngests.clear();
        reingestPending.clear();
        deferredReingestChunks.clear();
        RailwayCompat.clearActivePyramid();
        seedgenManager.resetSession();
        lodRenderer.clearWorld();
        quiesceChunkIngests(1000L);
        lodPyramid.flushDirtyToDisk();
        lodPyramid.clear();
        lastStorageKey = null;
        worldBakeScheduled = false;
    }

    public void onGameShuttingDown(GameShuttingDownEvent event) {
        if (!shutdownDone.compareAndSet(false, true)) {
            return;
        }
        if (activeInstance == this) {
            activeInstance = null;
        }
        worldEpoch.incrementAndGet();
        DirtyChunkRefreshQueue.INSTANCE.clear();
        DirtyChunkRefreshQueue.VANILLA_INSTANCE.clear();
        FloatingIslandSkyLight.clear();
        FloatingIslandSkyLight.setDirtyChunkListener(null);
        pendingChunkIngests.clear();
        reingestPending.clear();
        deferredReingestChunks.clear();
        RailwayCompat.clearActivePyramid();
        seedgenManager.shutdown();
        meshWorker.clearQueueAndQuiesce(2000L);
        meshWorker.shutdown();
        chunkIngestExecutor.shutdown();
        quiesceChunkIngests(1000L);
        chunkIngestExecutor.shutdownNow();
        lodPyramid.flushDirtyToDisk();
        lodPyramid.close();
        lodRenderer.destroy();
        lastStorageKey = null;
        worldBakeScheduled = false;
    }

    private void drainDeferredReingests(Minecraft mc) {
        if (deferredReingestChunks.isEmpty() || mc.level == null) {
            return;
        }
        int drained = 0;
        Iterator<Long> it = deferredReingestChunks.iterator();
        while (it.hasNext() && drained < 16) {
            long chunkKey = it.next();
            it.remove();
            var chunk = mc.level.getChunkSource().getChunkNow(ChunkPos.getX(chunkKey), ChunkPos.getZ(chunkKey));
            if (chunk != null && !chunk.isEmpty()) {
                enqueueChunkIngest(chunk, true);
                drained++;
            }
        }
    }

    private void enqueueChunkIngest(ChunkAccess chunk, boolean fromRealClientChunk) {
        long chunkKey = chunk.getPos().toLong();
        if (!pendingChunkIngests.add(chunkKey)) {
            reingestPending.add(chunkKey);
            return;
        }
        LodWorldPyramid.ChunkSnapshot snap = LodWorldPyramid.snapshotChunk(chunk, fromRealClientChunk);
        if (snap == null) {
            pendingChunkIngests.remove(chunkKey);
            return;
        }
        long epoch = worldEpoch.get();
        try {
            chunkIngestExecutor.execute(() -> {
                activeChunkIngests.incrementAndGet();
                try {
                    if (worldEpoch.get() == epoch) {
                        lodPyramid.ingestSnapshotIfEpoch(snap, fromRealClientChunk, () -> worldEpoch.get() == epoch);
                    }
                } finally {
                    pendingChunkIngests.remove(chunkKey);
                    if (reingestPending.remove(chunkKey) && worldEpoch.get() == epoch) {
                        deferredReingestChunks.add(chunkKey);
                    }
                    if (activeChunkIngests.decrementAndGet() == 0) {
                        synchronized (ingestQuiesceLock) {
                            ingestQuiesceLock.notifyAll();
                        }
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            pendingChunkIngests.remove(chunkKey);
            reingestPending.remove(chunkKey);
        }
    }

    private void quiesceChunkIngests(long timeoutMs) {
        long deadlineNs = System.nanoTime() + Math.max(0L, timeoutMs) * 1_000_000L;
        boolean interrupted = false;
        synchronized (ingestQuiesceLock) {
            while (activeChunkIngests.get() > 0) {
                long remainingNs = deadlineNs - System.nanoTime();
                if (remainingNs <= 0L) {
                    break;
                }
                long waitMs = remainingNs / 1_000_000L;
                int waitNanos = (int) (remainingNs % 1_000_000L);
                try {
                    ingestQuiesceLock.wait(waitMs, waitNanos);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}

