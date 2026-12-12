package dev.seedgenlod.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import dev.seedgenlod.Config;
import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.bake.BakedCacheStorage;
import dev.seedgenlod.visual.BlockPalette;
import dev.seedgenlod.bake.WorldBakeManager;
import dev.seedgenlod.visual.client.ClientVisualBake;
import dev.seedgenlod.compat.common.CompatFlags;
import dev.seedgenlod.compat.common.DirtyChunkRefreshQueue;
import dev.seedgenlod.compat.railways.RailwayCompat;
import dev.seedgenlod.lod.LodRegionStorage;
import dev.seedgenlod.lod.LodWorldPyramid;
import dev.seedgenlod.memory.OffHeapTracker;
import dev.seedgenlod.render.common.LodMeshWorker;
import dev.seedgenlod.render.vanilla.LodRenderer;
import dev.seedgenlod.worldgen.scheduling.SeedgenManager;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.FogRenderer;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.CustomizeGuiOverlayEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.client.event.RegisterClientReloadListenersEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.event.ViewportEvent;
import net.neoforged.neoforge.client.gui.ConfigurationScreen;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.ChunkEvent;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Client-only runtime bootstrapper for OpenGL LOD rendering, HUD diagnostics, and local Seedgen.
 */
@Mod(value = SeedgenLodMod.MODID, dist = Dist.CLIENT)
public final class SeedgenLodClient {
    private static SeedgenLodClient instance;

    private final SeedgenManager seedgenManager;
    private final LodWorldPyramid lodPyramid;
    private final LodMeshWorker meshWorker;
    private final LodRenderer lodRenderer;
    private final WorldBakeManager worldBakeManager;
    private final ClientVisualBake clientVisualBake;
    private final ExecutorService chunkIngestExecutor;
    private final AtomicLong worldEpoch = new AtomicLong(0L);

    private String lastStorageKey;
    private boolean visualBakeReady = false;
    private boolean worldBakeScheduled = false;
    private long lastTargetSampleMs = 0L;
    private String cachedTargetText = "Sky";

    public SeedgenLodClient(IEventBus modEventBus, ModContainer modContainer) {
        instance = this;
        modContainer.registerConfig(ModConfig.Type.CLIENT, Config.SPEC);
        modContainer.registerExtensionPoint(IConfigScreenFactory.class, ConfigurationScreen::new);

        this.worldBakeManager = new WorldBakeManager(Minecraft.getInstance().gameDirectory.toPath());
        this.clientVisualBake = new ClientVisualBake(worldBakeManager.getCacheStorage());

        this.lodPyramid = new LodWorldPyramid();
        this.meshWorker = new LodMeshWorker(lodPyramid);
        this.meshWorker.setModelQuadSupport(
                clientVisualBake::getModelQuads,
                clientVisualBake::ensureModelQuadsOnRenderThread
        );
        this.lodRenderer = new LodRenderer(meshWorker);
        AtomicInteger ingestThreadId = new AtomicInteger(1);
        this.chunkIngestExecutor = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "SeedgenLOD-Ingest-" + ingestThreadId.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
        this.seedgenManager = new SeedgenManager();
        this.seedgenManager.setLodPyramid(lodPyramid);
        this.seedgenManager.setQuadTree(lodRenderer.getQuadTree());
        this.lodRenderer.setGazeHeightSampler((wx, wz) -> {
            var level = Minecraft.getInstance().level;
            int sea = level != null ? level.getSeaLevel() : 63;
            return this.seedgenManager.sampleSurfaceHeightForFocus(wx, wz, sea);
        });
        this.lodRenderer.setTerrain3dDensitySupplier(this.seedgenManager::has3dDensityTerrain);
        this.seedgenManager.setChunkConsumer(chunk -> lodPyramid.ingestChunk(chunk, false));
        this.seedgenManager.setChunkResultConsumer(lodPyramid::ingestChunkResult);
        this.seedgenManager.setFastLodConsumer(lodPyramid::ingestDirectLodColumn);
        this.seedgenManager.setAutonomousConsumer(lodPyramid::ingestAutonomousColumn);
        this.seedgenManager.setBakeDependencies(worldBakeManager, clientVisualBake::toVisualMapper);

        modEventBus.addListener(this::onRegisterClientReloadListeners);
        NeoForge.EVENT_BUS.addListener(this::onRegisterClientCommands);
        NeoForge.EVENT_BUS.addListener(this::onClientTick);
        NeoForge.EVENT_BUS.addListener(this::onClientLogout);
        NeoForge.EVENT_BUS.addListener(this::onChunkLoad);
        NeoForge.EVENT_BUS.addListener(this::onRenderLevelStage);
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, this::onRenderFog);
        NeoForge.EVENT_BUS.addListener(this::onRenderGui);
        NeoForge.EVENT_BUS.addListener(this::onDebugText);

        SeedgenLodMod.LOGGER.info("Seedgen LOD initialized (client-side)");
    }

    public static SeedgenLodClient getInstance() {
        return instance;
    }

    public SeedgenManager getSeedgenManager() {
        return seedgenManager;
    }

    public LodWorldPyramid getLodPyramid() {
        return lodPyramid;
    }

    private void onRegisterClientReloadListeners(RegisterClientReloadListenersEvent event) {
        event.registerReloadListener((ResourceManagerReloadListener) manager -> {
            clientVisualBake.invalidate();
            visualBakeReady = false;
        });
    }

    private void onClientTick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level != null) {
            Long worldSeed = seedgenManager.getSeedStorage().getEffectiveSeed(mc);
            if (!visualBakeReady) {
                visualBakeReady = true;
                clientVisualBake.bakeOrLoad(mc);
                LodRegionStorage activeStorage = lodPyramid.getStorage();
                if (activeStorage != null) {
                    activeStorage.setExpectedContentStamp(
                            LodRegionStorage.combineContentStamp(clientVisualBake.getActiveContentStamp(), worldSeed));
                }
            }
            if (!worldBakeScheduled && mc.getSingleplayerServer() != null) {
                ServerLevel serverLevel = mc.getSingleplayerServer().getLevel(mc.level.dimension());
                if (serverLevel != null) {
                    worldBakeScheduled = true;
                    ChunkGenerator serverGen = serverLevel.getChunkSource().getGenerator();
                    long seed = serverLevel.getSeed();
                    var registries = mc.getSingleplayerServer().registryAccess();
                    java.util.concurrent.CompletableFuture.runAsync(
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
                DirtyChunkRefreshQueue.INSTANCE.clear();
                DirtyChunkRefreshQueue.VANILLA_INSTANCE.clear();
                lodPyramid.clear();
                lodRenderer.clearWorld();
                java.nio.file.Path spWorldDir = seedgenManager.getSeedStorage().getSingleplayerWorldDir(mc);
                java.nio.file.Path cacheDir = LodRegionStorage.resolveDimensionCacheDir(spWorldDir, cacheWorldKey, dimKey);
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
    }

    private void onRenderLevelStage(RenderLevelStageEvent event) {
        lodRenderer.onRenderLevelStage(event);
    }

    private void onRenderFog(ViewportEvent.RenderFog event) {
        if (!Config.SPEC.isLoaded() || !Config.SEEDGEN_ENABLED.get() || !Config.PUSH_VANILLA_FOG.get()) {
            return;
        }
        if (event.getMode() == FogRenderer.FogMode.FOG_TERRAIN) {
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

    private void onRenderGui(RenderGuiEvent.Post event) {
        if (!Config.SPEC.isLoaded() || !Config.DEBUG_HUD_OVERLAY.get()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null || mc.options.hideGui || mc.getDebugOverlay().showDebugScreen()) {
            return;
        }

        String[] lines = buildDiagnosticLines(mc);
        GuiGraphics gui = event.getGuiGraphics();
        Font font = mc.font;

        int maxWidth = 0;
        for (String line : lines) {
            int w = font.width(line);
            if (w > maxWidth) {
                maxWidth = w;
            }
        }

        int padX = 5;
        int padY = 4;
        int lineH = 10;
        int boxW = maxWidth + padX * 2;
        int boxH = lines.length * lineH + padY * 2 - 2;
        gui.fill(4, 4, 4 + boxW, 4 + boxH, 0x78000000);

        int y = 4 + padY;
        for (int i = 0; i < lines.length; i++) {
            int color = i == 0 ? 0xFFE6FFCC : 0xFFE0E0E0;
            gui.drawString(font, lines[i], 4 + padX, y, color, true);
            y += lineH;
        }
    }

    private void onDebugText(CustomizeGuiOverlayEvent.DebugText event) {
        Minecraft mc = Minecraft.getInstance();
        for (String line : buildDiagnosticLines(mc)) {
            event.getLeft().add("[" + SeedgenLodMod.MODID + "] " + line);
        }
    }

    private String[] buildDiagnosticLines(Minecraft mc) {
        long now = System.currentTimeMillis();
        if (now - lastTargetSampleMs >= 100L) {
            lastTargetSampleMs = now;
            cachedTargetText = sampleTargetText(mc);
        }

        Runtime rt = Runtime.getRuntime();
        long heapUsedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
        long heapMaxMb = rt.maxMemory() / (1024L * 1024L);
        double offHeapMb = OffHeapTracker.getAllocatedMb();
        double vramMb = lodRenderer.getGpuQuadMemoryBytes() / (1024.0 * 1024.0);
        String shareState = Config.SHARE_GENERATION_WITH_SERVER.get() ? "ON" : "OFF";

        String genText = seedgenManager.isWaitingForExternalWorldgen()
                ? String.format("Wait Railways (%s)", RailwayCompat.getScanProgressLabel())
                : String.format("%.1f ch/s (%.2f ms/ch)", seedgenManager.getChunksPerSecond(), seedgenManager.getAverageChunkGenMs());

        var prof = lodRenderer.getGpuProfiler();
        int visSec = prof.getVisibleSections();
        int hizOcc = prof.getHizOccludedSections();
        int inFrustum = visSec + hizOcc;
        double hizPct = inFrustum > 0 ? (100.0 * hizOcc / inFrustum) : 0.0;

        return new String[]{
                String.format(
                        "SeedgenLOD | FPS: %d | Gen: %s | Cache hits: %d | InFlight: %d",
                        mc.getFps(),
                        genText,
                        seedgenManager.getDiskCacheHits(),
                        seedgenManager.getInFlightCount()
                ),
                String.format(
                        "Mem -> OffHeap: %.2f/%.2f MB (%d slab, SVDAG:%d) | VRAM: %.1f MB (%d GPU, %d RAM) | Heap: %d/%d MB",
                        OffHeapTracker.getUsedMb(),
                        offHeapMb,
                        OffHeapTracker.getSlabCount(),
                        OffHeapTracker.getSvdagUniqueBricks(),
                        vramMb,
                        lodRenderer.getGpuSectionCount(),
                        lodPyramid.getSectionCount(),
                        heapUsedMb,
                        heapMaxMb
                ),
                String.format(
                        "GPU %.2fms [Cull:%.2f HiZ:%.2f Exp:%.2f Opaq:%.2f H2O:%.2f] | CPU %.2fms [Up:%.2f Cut:%.2f Draw:%.2f] | Vis:%dk q | HiZ:-%.0f%% (%d)",
                        prof.getTotalGpuMs(),
                        prof.getPassMs(dev.seedgenlod.render.common.LodGpuProfiler.Pass.CULL),
                        prof.getPassMs(dev.seedgenlod.render.common.LodGpuProfiler.Pass.HIZ),
                        prof.getPassMs(dev.seedgenlod.render.common.LodGpuProfiler.Pass.EXPAND),
                        prof.getPassMs(dev.seedgenlod.render.common.LodGpuProfiler.Pass.OPAQUE),
                        prof.getPassMs(dev.seedgenlod.render.common.LodGpuProfiler.Pass.WATER),
                        prof.getCpuPhaseMs(dev.seedgenlod.render.common.LodGpuProfiler.CpuPhase.TOTAL),
                        prof.getCpuPhaseMs(dev.seedgenlod.render.common.LodGpuProfiler.CpuPhase.UPLOAD),
                        prof.getCpuPhaseMs(dev.seedgenlod.render.common.LodGpuProfiler.CpuPhase.CUT),
                        prof.getCpuPhaseMs(dev.seedgenlod.render.common.LodGpuProfiler.CpuPhase.DRAW),
                        prof.getVisibleQuads() / 1000,
                        hizPct,
                        hizOcc
                ),
                String.format(
                        "Target -> %s | TotalGen: %d | ServerShare: %s",
                        cachedTargetText,
                        seedgenManager.getTotalGenerated(),
                        shareState
                )
        };
    }

    private String sampleTargetText(Minecraft mc) {
        if (mc.level == null || mc.player == null) {
            return "N/A";
        }
        if (mc.hitResult != null && mc.hitResult.getType() == HitResult.Type.BLOCK) {
            double dist = mc.hitResult.getLocation().distanceTo(mc.player.getEyePosition());
            return String.format("Vanilla (%.1fm)", dist);
        }
        Vec3 eye = mc.getEntityRenderDispatcher().camera != null
                ? mc.getEntityRenderDispatcher().camera.getPosition()
                : mc.player.getEyePosition();
        Vec3 look = mc.player.getViewVector(1.0f);
        int vanillaDist = mc.options.getEffectiveRenderDistance();
        double minDist = Math.max(0.0, (vanillaDist - 1) * 16.0);
        double maxDist = Config.LOD_DISTANCE_CHUNKS.get() * 16.0;

        LodWorldPyramid.RaycastTarget hit = lodPyramid.raycastTarget(
                eye.x, eye.y, eye.z,
                look.x, look.y, look.z,
                minDist, maxDist
        );
        if (hit == null) {
            return "Sky";
        }
        return String.format("LOD%d (N=%d) sec(%d,%d,%d) @ %.0fm",
                hit.lodLevel(), hit.stepN(), hit.sx(), hit.sy(), hit.sz(), hit.distanceBlocks());
    }

    private void enqueueChunkIngest(net.minecraft.world.level.chunk.ChunkAccess chunk, boolean fromRealClientChunk) {
        LodWorldPyramid.ChunkSnapshot snap = LodWorldPyramid.snapshotChunk(chunk, fromRealClientChunk);
        if (snap == null) {
            return;
        }
        long epoch = worldEpoch.get();
        chunkIngestExecutor.execute(() -> lodPyramid.ingestSnapshotIfEpoch(
                snap, fromRealClientChunk, () -> worldEpoch.get() == epoch));
    }

    private void onChunkLoad(ChunkEvent.Load event) {
        if (!event.getLevel().isClientSide()) {
            return;
        }
        var chunk = event.getChunk();
        if (chunk == null || (chunk instanceof net.minecraft.world.level.chunk.LevelChunk lc && lc.isEmpty())) {
            return;
        }
        seedgenManager.markChunkKnown(chunk.getPos().x, chunk.getPos().z);
        enqueueChunkIngest(chunk, true);
    }

    private void onClientLogout(ClientPlayerNetworkEvent.LoggingOut event) {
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
        RailwayCompat.clearActivePyramid();
        seedgenManager.resetSession();
        lodPyramid.flushDirtyToDisk();
        lodPyramid.clear();
        lodRenderer.clearWorld();
        lastStorageKey = null;
        worldBakeScheduled = false;
    }

    private void onRegisterClientCommands(RegisterClientCommandsEvent event) {
        event.getDispatcher().register(
                Commands.literal("seedlod")
                        .then(Commands.literal("status")
                                .executes(ctx -> {
                                    int distance = Config.LOD_DISTANCE_CHUNKS.get();
                                    boolean enabled = Config.SEEDGEN_ENABLED.get();
                                    Long seed = seedgenManager.getActiveSeed();
                                    long generated = seedgenManager.getTotalGenerated();
                                    double rate = seedgenManager.getChunksPerSecond();
                                    int sections = lodPyramid.getSectionCount();
                                    ctx.getSource().sendSuccess(
                                            () -> Component.literal(String.format(
                                                    "[Seedgen LOD] Enabled: %s | Radius: %d ch | Seed: %s | Gen: %d (%.1f ch/s, %.2f ms/ch) | Sections: %d",
                                                    enabled ? "ON" : "OFF",
                                                    distance,
                                                    seed != null ? seed.toString() : "unset",
                                                    generated,
                                                    rate,
                                                    seedgenManager.getAverageChunkGenMs(),
                                                    sections
                                            )),
                                            false
                                    );
                                    return 1;
                                }))
                        .then(Commands.literal("on")
                                .executes(ctx -> {
                                    Config.SEEDGEN_ENABLED.set(true);
                                    Config.SPEC.save();
                                    ctx.getSource().sendSuccess(() -> Component.literal("[Seedgen LOD] Enabled."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("off")
                                .executes(ctx -> {
                                    Config.SEEDGEN_ENABLED.set(false);
                                    Config.SPEC.save();
                                    seedgenManager.resetSession();
                                    ctx.getSource().sendSuccess(() -> Component.literal("[Seedgen LOD] Disabled."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("hud")
                                .then(Commands.literal("on")
                                        .executes(ctx -> {
                                            Config.DEBUG_HUD_OVERLAY.set(true);
                                            Config.SPEC.save();
                                            ctx.getSource().sendSuccess(() -> Component.literal("[Seedgen LOD] Diagnostic HUD ON."), false);
                                            return 1;
                                        }))
                                .then(Commands.literal("off")
                                        .executes(ctx -> {
                                            Config.DEBUG_HUD_OVERLAY.set(false);
                                            Config.SPEC.save();
                                            ctx.getSource().sendSuccess(() -> Component.literal("[Seedgen LOD] Diagnostic HUD OFF."), false);
                                            return 1;
                                        })))
                        .then(Commands.literal("upload")
                                .then(Commands.literal("on")
                                        .executes(ctx -> {
                                            Config.SHARE_GENERATION_WITH_SERVER.set(true);
                                            Config.SPEC.save();
                                            ctx.getSource().sendSuccess(() -> Component.literal("[Seedgen LOD] Sharing generation with server: ON."), false);
                                            return 1;
                                        }))
                                .then(Commands.literal("off")
                                        .executes(ctx -> {
                                            Config.SHARE_GENERATION_WITH_SERVER.set(false);
                                            Config.SPEC.save();
                                            ctx.getSource().sendSuccess(() -> Component.literal("[Seedgen LOD] Sharing generation with server: OFF."), false);
                                            return 1;
                                        })))
                        .then(Commands.literal("radius")
                                .then(Commands.argument("chunks", IntegerArgumentType.integer(32, 32768))
                                        .executes(ctx -> {
                                            int chunks = IntegerArgumentType.getInteger(ctx, "chunks");
                                            Config.LOD_DISTANCE_CHUNKS.set(chunks);
                                            Config.SPEC.save();
                                            ctx.getSource().sendSuccess(
                                                    () -> Component.literal("[Seedgen LOD] Radius set to " + chunks + " chunks."),
                                                    false
                                            );
                                            return 1;
                                        })))
                        .then(Commands.literal("threads")
                                .then(Commands.argument("count", IntegerArgumentType.integer(0, 64))
                                        .executes(ctx -> {
                                            int count = IntegerArgumentType.getInteger(ctx, "count");
                                            Config.GENERATION_THREADS.set(count);
                                            Config.SPEC.save();
                                            ctx.getSource().sendSuccess(
                                                    () -> Component.literal("[Seedgen LOD] Threads set to " + (count == 0 ? "auto" : count) + "."),
                                                    false
                                            );
                                            return 1;
                                        })))
                        .then(Commands.literal("seed")
                                .then(Commands.literal("clear")
                                        .executes(ctx -> {
                                            String key = seedgenManager.getSeedStorage().getCurrentWorldKey(Minecraft.getInstance());
                                            if (key != null) {
                                                seedgenManager.getSeedStorage().clearSeed(key);
                                                seedgenManager.resetSession();
                                            }
                                            ctx.getSource().sendSuccess(() -> Component.literal("[Seedgen LOD] Cleared stored seed for current server."), false);
                                            return 1;
                                        }))
                                .then(Commands.argument("value", StringArgumentType.greedyString())
                                        .executes(ctx -> {
                                            String raw = StringArgumentType.getString(ctx, "value").trim();
                                            long parsed = parseSeed(raw);
                                            String key = seedgenManager.getSeedStorage().getCurrentWorldKey(Minecraft.getInstance());
                                            if (key == null) {
                                                ctx.getSource().sendFailure(Component.literal("[Seedgen LOD] Not connected to a world."));
                                                return 0;
                                            }
                                            seedgenManager.getSeedStorage().setSeed(key, parsed);
                                            seedgenManager.resetSession();
                                            ctx.getSource().sendSuccess(
                                                    () -> Component.literal("[Seedgen LOD] Stored seed " + parsed + " for " + key),
                                                    false
                                            );
                                            return 1;
                                        })))
                        .then(Commands.literal("inspect")
                                .executes(ctx -> {
                                    Minecraft mc = Minecraft.getInstance();
                                    if (mc.level == null || mc.player == null) {
                                        ctx.getSource().sendFailure(Component.literal("[Seedgen LOD] Not in a world."));
                                        return 0;
                                    }
                                    Vec3 eye = mc.getEntityRenderDispatcher().camera != null
                                            ? mc.getEntityRenderDispatcher().camera.getPosition()
                                            : mc.player.getEyePosition();
                                    Vec3 look = mc.player.getViewVector(1.0f);
                                    LodWorldPyramid.RaycastTarget hit = lodPyramid.raycastTarget(
                                            eye.x, eye.y, eye.z, look.x, look.y, look.z,
                                            0.0, Config.LOD_DISTANCE_CHUNKS.get() * 16.0
                                    );
                                    if (hit == null) {
                                        ctx.getSource().sendFailure(Component.literal("[Seedgen LOD] No LOD section under crosshair."));
                                        return 0;
                                    }
                                    var sec = lodPyramid.getSection(hit.lodLevel(), hit.sx(), hit.sy(), hit.sz());
                                    int partialCount = 0;
                                    StringBuilder sample = new StringBuilder();
                                    if (sec != null) {
                                        BlockPalette pal = WorldBakeManager.getOrBakePalette();
                                        synchronized (sec) {
                                            for (int y = 0; y < 16; y++) {
                                                for (int z = 0; z < 16; z++) {
                                                    for (int x = 0; x < 16; x++) {
                                                        int c = sec.get(x, y, z);
                                                        if (((c >>> 24) & 0xFF) == 0xD4) {
                                                            partialCount++;
                                                            if (partialCount <= 4) {
                                                                int bid = sec.getBlockId(x, y, z);
                                                                int sb = sec.getSubBox(x, y, z);
                                                                var tmpl = clientVisualBake.getModelQuads(bid);
                                                                sample.append(String.format(" [%d,%d,%d id=%d(%s) sb=0x%x tmpl=%s]",
                                                                        x, y, z, bid, pal.toBlockState(bid), sb,
                                                                        tmpl == null ? "null" : ("q" + tmpl.quadCount() + "/skip=" + tmpl.skipPartialSubBox())));
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    int curveInts = (sec != null && sec.getCurveModelQuads() != null) ? sec.getCurveModelQuads().length : 0;
                                    String msg = String.format(
                                            "[Seedgen LOD] sec(%d,%d,%d) L%d @ %.0fm: partials=%d curveQuads=%d hasIds=%s%s",
                                            hit.sx(), hit.sy(), hit.sz(), hit.lodLevel(), hit.distanceBlocks(),
                                            partialCount, curveInts / 24, sec != null && sec.hasBlockIds(), sample
                                    );
                                    SeedgenLodMod.LOGGER.info("{}", msg);
                                    ctx.getSource().sendSuccess(() -> Component.literal(msg), false);
                                    return 1;
                                }))
        );
    }

    private static long parseSeed(String raw) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ignored) {
            return raw.hashCode();
        }
    }
}
