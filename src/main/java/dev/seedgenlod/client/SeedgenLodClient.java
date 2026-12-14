package dev.seedgenlod.client;

import dev.seedgenlod.Config;
import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.bake.WorldBakeManager;
import dev.seedgenlod.client.commands.SeedlodClientCommands;
import dev.seedgenlod.client.events.ClientLifecycleHandler;
import dev.seedgenlod.client.ui.DiagnosticOverlayRenderer;
import dev.seedgenlod.client.ui.SeedgenConfigScreen;
import dev.seedgenlod.client.ui.SeedlodPerfLogger;
import dev.seedgenlod.lod.LodWorldPyramid;
import dev.seedgenlod.render.common.LodMeshWorker;
import dev.seedgenlod.render.vanilla.LodRenderer;
import dev.seedgenlod.visual.client.ClientVisualBake;
import dev.seedgenlod.worldgen.scheduling.SeedgenManager;
import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.common.NeoForge;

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

    public SeedgenLodClient(IEventBus modEventBus, ModContainer modContainer) {
        instance = this;
        modContainer.registerConfig(ModConfig.Type.CLIENT, Config.SPEC);
        modContainer.registerExtensionPoint(
                IConfigScreenFactory.class,
                (container, parent) -> new SeedgenConfigScreen(parent)
        );

        this.worldBakeManager = new WorldBakeManager(Minecraft.getInstance().gameDirectory.toPath());
        this.clientVisualBake = new ClientVisualBake(worldBakeManager.getCacheStorage());

        this.lodPyramid = new LodWorldPyramid();
        this.meshWorker = new LodMeshWorker(lodPyramid);
        this.meshWorker.setModelQuadSupport(
                clientVisualBake::getModelQuads,
                clientVisualBake::ensureModelQuadsOnRenderThread
        );
        this.lodRenderer = new LodRenderer(meshWorker);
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

        SeedlodPerfLogger perfLogger = new SeedlodPerfLogger();
        ClientLifecycleHandler lifecycle = new ClientLifecycleHandler(
                seedgenManager, lodPyramid, meshWorker, lodRenderer, worldBakeManager, clientVisualBake, perfLogger);
        DiagnosticOverlayRenderer overlayRenderer = new DiagnosticOverlayRenderer(
                seedgenManager, lodPyramid, lodRenderer);
        SeedlodClientCommands commands = new SeedlodClientCommands(
                seedgenManager, lodPyramid, meshWorker, lodRenderer, clientVisualBake, perfLogger);

        modEventBus.addListener(lifecycle::onRegisterClientReloadListeners);
        NeoForge.EVENT_BUS.addListener(commands::onRegisterClientCommands);
        NeoForge.EVENT_BUS.addListener(lifecycle::onClientTick);
        NeoForge.EVENT_BUS.addListener(lifecycle::onClientLogout);
        NeoForge.EVENT_BUS.addListener(lifecycle::onChunkLoad);
        NeoForge.EVENT_BUS.addListener(lifecycle::onRenderLevelStage);
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, lifecycle::onRenderFog);
        NeoForge.EVENT_BUS.addListener(overlayRenderer::onRenderGui);
        NeoForge.EVENT_BUS.addListener(overlayRenderer::onDebugText);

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
}
