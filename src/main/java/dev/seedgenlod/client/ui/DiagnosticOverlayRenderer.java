package dev.seedgenlod.client.ui;

import dev.seedgenlod.Config;
import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.compat.railways.RailwayCompat;
import dev.seedgenlod.lod.LodWorldPyramid;
import dev.seedgenlod.memory.OffHeapTracker;
import dev.seedgenlod.render.common.LodGpuProfiler;
import dev.seedgenlod.render.vanilla.LodRenderer;
import dev.seedgenlod.worldgen.scheduling.SeedgenManager;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.CustomizeGuiOverlayEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import org.joml.Vector3f;

/**
 * Renders the Seedgen LOD in-game diagnostic HUD overlay and appends F3 debug overlay lines.
 */
public final class DiagnosticOverlayRenderer {
    private final SeedgenManager seedgenManager;
    private final LodWorldPyramid lodPyramid;
    private final LodRenderer lodRenderer;

    private long lastTargetSampleMs = 0L;
    private String cachedTargetText = "Sky";
    private long lastLinesSampleMs = 0L;
    private String[] cachedDiagnosticLines;

    public DiagnosticOverlayRenderer(
            SeedgenManager seedgenManager,
            LodWorldPyramid lodPyramid,
            LodRenderer lodRenderer
    ) {
        this.seedgenManager = seedgenManager;
        this.lodPyramid = lodPyramid;
        this.lodRenderer = lodRenderer;
    }

    public void onRenderGui(RenderGuiEvent.Post event) {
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

    public void onDebugText(CustomizeGuiOverlayEvent.DebugText event) {
        if (!Config.SPEC.isLoaded() || !Config.DEBUG_F3_OVERLAY.get()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        for (String line : buildDiagnosticLines(mc)) {
            event.getLeft().add("[" + SeedgenLodMod.MODID + "] " + line);
        }
    }

    private String[] buildDiagnosticLines(Minecraft mc) {
        long now = System.currentTimeMillis();
        if (cachedDiagnosticLines != null && (now - lastLinesSampleMs) < 100L) {
            return cachedDiagnosticLines;
        }
        lastLinesSampleMs = now;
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

        cachedDiagnosticLines = new String[]{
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
                        prof.getPassMs(LodGpuProfiler.Pass.CULL),
                        prof.getPassMs(LodGpuProfiler.Pass.HIZ),
                        prof.getPassMs(LodGpuProfiler.Pass.EXPAND),
                        prof.getPassMs(LodGpuProfiler.Pass.OPAQUE),
                        prof.getPassMs(LodGpuProfiler.Pass.WATER),
                        prof.getCpuPhaseMs(LodGpuProfiler.CpuPhase.TOTAL),
                        prof.getCpuPhaseMs(LodGpuProfiler.CpuPhase.UPLOAD),
                        prof.getCpuPhaseMs(LodGpuProfiler.CpuPhase.CUT),
                        prof.getCpuPhaseMs(LodGpuProfiler.CpuPhase.DRAW),
                        prof.getVisibleQuads() / 1000,
                        hizPct,
                        hizOcc
                ),
                String.format(
                        "Target -> %s | TotalGen: %d | ServerShare: %s | VanCov: r=%d cut=%.0fm cov=%d ld=%d loc=%s",
                        cachedTargetText,
                        seedgenManager.getTotalGenerated(),
                        shareState,
                        lodRenderer.getVanillaRadiusChunks(),
                        lodRenderer.getVanillaCutoffBlocks(),
                        lodRenderer.getVanillaCoveredCount(),
                        lodRenderer.getVanillaLoadedCount(),
                        lodRenderer.isVanillaLocalReady()
                )
        };
        return cachedDiagnosticLines;
    }

    private String sampleTargetText(Minecraft mc) {
        if (mc.level == null || mc.player == null) {
            return "N/A";
        }
        if (mc.hitResult != null && mc.hitResult.getType() == HitResult.Type.BLOCK) {
            double dist = mc.hitResult.getLocation().distanceTo(mc.player.getEyePosition());
            return String.format("Vanilla (%.1fm)", dist);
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
}

