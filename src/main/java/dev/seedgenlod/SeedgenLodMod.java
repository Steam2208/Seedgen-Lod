package dev.seedgenlod;

import com.mojang.logging.LogUtils;
import dev.seedgenlod.compat.common.CompatFlags;
import dev.seedgenlod.compat.railways.RailwayCompat;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;

/**
 * Common entrypoint for Seedgen LOD (loads server/common core everywhere; client bootstrap is isolated to Dist.CLIENT).
 */
@Mod(SeedgenLodMod.MODID)
public final class SeedgenLodMod {
    public static final String MODID = "seedgenlod";
    public static final Logger LOGGER = LogUtils.getLogger();

    public SeedgenLodMod(IEventBus modEventBus, ModContainer modContainer, Dist dist) {
        modContainer.registerConfig(ModConfig.Type.SERVER, ServerConfig.SPEC);
        if (CompatFlags.hasAnyRailwayMod()) {
            NeoForge.EVENT_BUS.addListener(this::onServerTick);
            NeoForge.EVENT_BUS.addListener(this::onServerChunkUnload);
            NeoForge.EVENT_BUS.addListener(this::onServerStopping);
        }
        LOGGER.info("Seedgen LOD common entrypoint initialized (dist={})", dist);
    }

    private void onServerTick(ServerTickEvent.Post event) {
        RailwayCompat.drainServerChunks(event.getServer());
    }

    private void onServerChunkUnload(ChunkEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel serverLevel) {
            RailwayCompat.flushUnloadingServerChunk(serverLevel, event.getChunk());
        }
    }

    private void onServerStopping(ServerStoppingEvent event) {
        RailwayCompat.flushAllServerChunks(event.getServer());
    }
}
