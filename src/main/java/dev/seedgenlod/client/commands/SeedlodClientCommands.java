package dev.seedgenlod.client.commands;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import dev.seedgenlod.Config;
import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.bake.WorldBakeManager;
import dev.seedgenlod.client.ui.SeedlodPerfLogger;
import dev.seedgenlod.compat.iris.IrisCompat;
import dev.seedgenlod.lod.LodRegionStorage;
import dev.seedgenlod.lod.LodSection;
import dev.seedgenlod.lod.LodWorldPyramid;
import dev.seedgenlod.render.common.LodMeshWorker;
import dev.seedgenlod.render.vanilla.LodRenderer;
import dev.seedgenlod.visual.BakedQuadTemplate;
import dev.seedgenlod.visual.BlockPalette;
import dev.seedgenlod.visual.client.ClientVisualBake;
import dev.seedgenlod.worldgen.scheduling.SeedgenManager;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import org.joml.Vector3f;

/**
 * Registers the client-side {@code /seedlod} command tree for runtime toggles,
 * distance/thread tuning, seed overrides, and crosshair section inspection.
 */
public final class SeedlodClientCommands {
    private final SeedgenManager seedgenManager;
    private final LodWorldPyramid lodPyramid;
    private final LodMeshWorker meshWorker;
    private final LodRenderer lodRenderer;
    private final ClientVisualBake clientVisualBake;
    private final SeedlodPerfLogger perfLogger;

    public SeedlodClientCommands(
            SeedgenManager seedgenManager,
            LodWorldPyramid lodPyramid,
            LodMeshWorker meshWorker,
            LodRenderer lodRenderer,
            ClientVisualBake clientVisualBake,
            SeedlodPerfLogger perfLogger
    ) {
        this.seedgenManager = seedgenManager;
        this.lodPyramid = lodPyramid;
        this.meshWorker = meshWorker;
        this.lodRenderer = lodRenderer;
        this.clientVisualBake = clientVisualBake;
        this.perfLogger = perfLogger;
    }

    public void onRegisterClientCommands(RegisterClientCommandsEvent event) {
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
                                    boolean wasEnabled = Config.SEEDGEN_ENABLED.get();
                                    Config.SEEDGEN_ENABLED.set(true);
                                    Config.SPEC.save();
                                    if (!wasEnabled) {
                                        IrisCompat.reloadShadersIfActive();
                                    }
                                    ctx.getSource().sendSuccess(() -> Component.literal("[Seedgen LOD] Enabled."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("off")
                                .executes(ctx -> {
                                    boolean wasEnabled = Config.SEEDGEN_ENABLED.get();
                                    Config.SEEDGEN_ENABLED.set(false);
                                    Config.SPEC.save();
                                    seedgenManager.resetSession();
                                    if (wasEnabled) {
                                        IrisCompat.reloadShadersIfActive();
                                    }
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
                                            Minecraft mc = Minecraft.getInstance();
                                            String key = seedgenManager.getSeedStorage().getCurrentWorldKey(mc);
                                            if (key == null) {
                                                ctx.getSource().sendFailure(Component.literal("[Seedgen LOD] Not connected to a world."));
                                                return 0;
                                            }
                                            seedgenManager.getSeedStorage().clearSeed(key);
                                            resetWorldForSeedChange(mc);
                                            ctx.getSource().sendSuccess(() -> Component.literal("[Seedgen LOD] Cleared stored seed for current server."), false);
                                            return 1;
                                        }))
                                .then(Commands.argument("value", StringArgumentType.greedyString())
                                        .executes(ctx -> {
                                            String raw = StringArgumentType.getString(ctx, "value").trim();
                                            long parsed = parseSeed(raw);
                                            Minecraft mc = Minecraft.getInstance();
                                            String key = seedgenManager.getSeedStorage().getCurrentWorldKey(mc);
                                            if (key == null) {
                                                ctx.getSource().sendFailure(Component.literal("[Seedgen LOD] Not connected to a world."));
                                                return 0;
                                            }
                                            seedgenManager.getSeedStorage().setSeed(key, parsed);
                                            resetWorldForSeedChange(mc);
                                            ctx.getSource().sendSuccess(
                                                    () -> Component.literal("[Seedgen LOD] Stored seed " + parsed + " for " + key),
                                                    false
                                            );
                                            return 1;
                                        })))
                        .then(Commands.literal("perf")
                                .executes(ctx -> {
                                    Minecraft mc = Minecraft.getInstance();
                                    String line = perfLogger.formatSnapshot(
                                            mc, seedgenManager, meshWorker, lodRenderer, lodPyramid);
                                    SeedgenLodMod.LOGGER.info("[SeedgenLOD-Perf] {}", line);
                                    ctx.getSource().sendSuccess(() -> Component.literal("[SeedgenLOD-Perf] " + line), false);
                                    return 1;
                                })
                                .then(Commands.literal("log")
                                        .then(Commands.literal("on")
                                                .executes(ctx -> {
                                                    perfLogger.setPeriodicLogging(true);
                                                    ctx.getSource().sendSuccess(
                                                            () -> Component.literal("[Seedgen LOD] Periodic CPU/GPU logging to latest.log ON (every 3s)."),
                                                            false
                                                    );
                                                    return 1;
                                                }))
                                        .then(Commands.literal("off")
                                                .executes(ctx -> {
                                                    perfLogger.setPeriodicLogging(false);
                                                    ctx.getSource().sendSuccess(
                                                            () -> Component.literal("[Seedgen LOD] Periodic CPU/GPU logging OFF."),
                                                            false
                                                    );
                                                    return 1;
                                                }))))
                        .then(Commands.literal("inspect")
                                .executes(ctx -> {
                                    Minecraft mc = Minecraft.getInstance();
                                    if (mc.level == null || mc.player == null) {
                                        ctx.getSource().sendFailure(Component.literal("[Seedgen LOD] Not in a world."));
                                        return 0;
                                    }
                                    var cam = mc.getEntityRenderDispatcher().camera;
                                    Vec3 eye = cam != null
                                            ? cam.getPosition()
                                            : mc.player.getEyePosition();
                                    Vec3 look;
                                    if (cam != null) {
                                        Vector3f lookVec = cam.getLookVector();
                                        look = new Vec3(lookVec.x(), lookVec.y(), lookVec.z());
                                    } else {
                                        look = mc.player.getViewVector(1.0f);
                                    }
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
                                                        if (LodSection.baseShapeTag((c >>> 24) & 0xFF) == LodSection.TAG_PARTIAL) {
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
                                            partialCount, curveInts / BakedQuadTemplate.INTS_PER_PACKED_MODEL_QUAD, sec != null && sec.hasBlockIds(), sample
                                    );
                                    SeedgenLodMod.LOGGER.info("{}", msg);
                                    ctx.getSource().sendSuccess(() -> Component.literal(msg), false);
                                    return 1;
                                }))
        );
    }

    private void resetWorldForSeedChange(Minecraft mc) {
        seedgenManager.resetSession();
        lodRenderer.clearWorld();
        lodPyramid.clear();
        LodRegionStorage activeStorage = lodPyramid.getStorage();
        if (activeStorage != null) {
            Long effectiveSeed = seedgenManager.getSeedStorage().getEffectiveSeed(mc);
            activeStorage.setExpectedContentStamp(
                    LodRegionStorage.combineContentStamp(clientVisualBake.getActiveContentStamp(), effectiveSeed));
        }
    }

    private static long parseSeed(String raw) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ignored) {
            return raw.hashCode();
        }
    }
}

