package dev.seedgenlod.client.events;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.seedgenlod.Config;
import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.bake.WorldBakeManager;
import dev.seedgenlod.compat.common.CompatFlags;
import dev.seedgenlod.compat.common.DirtyChunkRefreshQueue;
import dev.seedgenlod.compat.railways.RailwayCompat;
import dev.seedgenlod.client.ui.SeedlodPerfLogger;
import dev.seedgenlod.lod.LodRegionStorage;
import dev.seedgenlod.lod.LodWorldPyramid;
import dev.seedgenlod.render.common.LodMeshWorker;
import dev.seedgenlod.render.vanilla.LodRenderer;
import dev.seedgenlod.visual.client.ClientVisualBake;
import dev.seedgenlod.worldgen.scheduling.SeedgenManager;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.FogRenderer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.FogType;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterClientReloadListenersEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.event.ViewportEvent;
import net.neoforged.neoforge.event.level.ChunkEvent;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Handles client NeoForge lifecycle events: resource reload, world/dimension disk cache switching,
 * chunk ingest scheduling, fog extension, render dispatch, and world logout cleanup.
 */
public final class ClientLifecycleHandler {
    private final SeedgenManager seedgenManager;
    private final LodWorldPyramid lodPyramid;
    private final LodMeshWorker meshWorker;
    private final LodRenderer lodRenderer;
    private final WorldBakeManager worldBakeManager;
    private final ClientVisualBake clientVisualBake;
    private final SeedlodPerfLogger perfLogger;
    private final ExecutorService chunkIngestExecutor;
    private final java.util.Set<Long> pendingChunkIngests = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final AtomicLong worldEpoch = new AtomicLong(0L);

    private String lastStorageKey;
    private boolean visualBakeReady = false;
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
                        lodPyramid.clear();
                        lodRenderer.clearWorld();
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
                pendingChunkIngests.clear();
                DirtyChunkRefreshQueue.INSTANCE.clear();
                DirtyChunkRefreshQueue.VANILLA_INSTANCE.clear();
                lodPyramid.clear();
                lodRenderer.clearWorld();
                Path spWorldDir = seedgenManager.getSeedStorage().getSingleplayerWorldDir(mc);
                Path cacheDir = LodRegionStorage.resolveDimensionCacheDir(spWorldDir, cacheWorldKey, dimKey);
                LodRegionStorage newStorage = new LodRegionStorage(cacheDir);
                newStorage.setExpectedContentStamp(
                        LodRegionStorage.combineContentStamp(clientVisualBake.getActiveContentStamp(), worldSeed));
                lodPyramid.setStorage(newStorage);
                SeedgenLodMod.LOGGER.info("LOD disk cache directory: {}", cacheDir);
            }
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

    public void onRenderFog(ViewportEvent.RenderFog event) {
        if (!Config.SPEC.isLoaded() || !Config.SEEDGEN_ENABLED.get() || !Config.PUSH_VANILLA_FOG.get()) {
            return;
        }
        if (event.getMode() == FogRenderer.FogMode.FOG_TERRAIN) {
            if (event.getType() != FogType.NONE || event.getCamera().getFluidInCamera() != FogType.NONE) {
                return;
            }
            float lodDistBlocks = Config.LOD_DISTANCE_CHUNKS.get() * 16.0f;
            float near = lodDistBlocks * 0.75f;
            float far = lodDistBlocks * 1.05f;
            event.setNearPlaneDistance(near);
            event.setFarPlaneDistance(far);
            RenderSystem.setShaderFogStart(near);
            RenderSystem.setShaderFogEnd(far);
            event.setCanceled(true);
        }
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
        if (chunk instanceof LevelChunk lc && !lc.isLightCorrect()) {
            // Re-ingest once client skylight arrives so surface plants/models near border never turn cave-dark
            DirtyChunkRefreshQueue.markVanillaBlockChanged(
                    chunk.getPos().getMinBlockX(), chunk.getPos().getMinBlockZ());
        }
        enqueueChunkIngest(chunk, true);
    }

    public void onClientLogout(ClientPlayerNetworkEvent.LoggingOut event) {
        worldEpoch.incrementAndGet();
        Minecraft mc = Minecraft.getInstance();
        if (CompatFlags.hasAnyRailwayMod()) {
            if (mc.level != null) {
                DirtyChunkRefreshQueue.INSTANCE.drainReady(Long.MAX_VALUE, 2048, (cx, cz) -> {
                    var chunk = mc.level.getChunkSource().getChunkNow(cx, cz);
                    if (chunk != null && !chunk.isEmpty()) {
                        lodPyramid.ingestChunk(chunk, true);
                    }
                });
            }
            RailwayCompat.flushAllServerChunks(mc.getSingleplayerServer());
        }
        if (mc.level != null) {
            DirtyChunkRefreshQueue.VANILLA_INSTANCE.drainReady(Long.MAX_VALUE, 2048, (cx, cz) -> {
                var chunk = mc.level.getChunkSource().getChunkNow(cx, cz);
                if (chunk != null && !chunk.isEmpty()) {
                    lodPyramid.ingestChunk(chunk, true);
                }
            });
        }
        DirtyChunkRefreshQueue.INSTANCE.clear();
        DirtyChunkRefreshQueue.VANILLA_INSTANCE.clear();
        pendingChunkIngests.clear();
        RailwayCompat.clearActivePyramid();
        seedgenManager.resetSession();
        lodPyramid.flushDirtyToDisk();
        lodPyramid.clear();
        lodRenderer.clearWorld();
        lastStorageKey = null;
        worldBakeScheduled = false;
    }

    private void enqueueChunkIngest(ChunkAccess chunk, boolean fromRealClientChunk) {
        long chunkKey = chunk.getPos().toLong();
        if (!pendingChunkIngests.add(chunkKey)) {
            return;
        }
        LodWorldPyramid.ChunkSnapshot snap = LodWorldPyramid.snapshotChunk(chunk, fromRealClientChunk);
        if (snap == null) {
            pendingChunkIngests.remove(chunkKey);
            return;
        }
        long epoch = worldEpoch.get();
        chunkIngestExecutor.execute(() -> {
            try {
                lodPyramid.ingestSnapshotIfEpoch(snap, fromRealClientChunk, () -> worldEpoch.get() == epoch);
            } finally {
                pendingChunkIngests.remove(chunkKey);
            }
        });
    }
}

