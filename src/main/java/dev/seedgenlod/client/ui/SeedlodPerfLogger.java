package dev.seedgenlod.client.ui;

import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.lod.LodWorldPyramid;
import dev.seedgenlod.memory.OffHeapTracker;
import dev.seedgenlod.render.common.LodGpuProfiler;
import dev.seedgenlod.render.common.LodMeshWorker;
import dev.seedgenlod.render.vanilla.LodRenderer;
import dev.seedgenlod.worldgen.scheduling.SeedgenManager;
import net.minecraft.client.Minecraft;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Formats and optionally logs CPU, GPU, GC, worldgen, and meshing throughput metrics
 * into {@code logs/latest.log} so CPU bottlenecks limiting GPU utilization can be diagnosed cleanly.
 */
public final class SeedlodPerfLogger {
    private static final long PERIODIC_INTERVAL_MS = 3000L;

    private volatile boolean periodicLogging = false;
    private long lastLogMs = 0L;
    private long prevGcCount = 0L;
    private long prevGcTimeMs = 0L;
    private volatile String cachedCpuLoadText = "Cores=" + Runtime.getRuntime().availableProcessors();
    private final AtomicBoolean cpuSampleInFlight = new AtomicBoolean(false);

    public boolean isPeriodicLogging() {
        return periodicLogging;
    }

    public synchronized void setPeriodicLogging(boolean enabled) {
        this.periodicLogging = enabled;
        this.lastLogMs = 0L;
        sampleGcDelta();
        if (enabled) {
            scheduleAsyncCpuSample();
        }
    }

    public void tickPeriodicLog(
            Minecraft mc,
            SeedgenManager mgr,
            LodMeshWorker mesher,
            LodRenderer renderer,
            LodWorldPyramid pyramid
    ) {
        if (!periodicLogging || mc.level == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastLogMs < PERIODIC_INTERVAL_MS) {
            return;
        }
        lastLogMs = now;
        scheduleAsyncCpuSample();
        String line = formatSnapshotInternal(mc, mgr, mesher, renderer, pyramid);
        SeedgenLodMod.LOGGER.info("[SeedgenLOD-Perf] {}", line);
    }

    public synchronized String formatSnapshot(
            Minecraft mc,
            SeedgenManager mgr,
            LodMeshWorker mesher,
            LodRenderer renderer,
            LodWorldPyramid pyramid
    ) {
        scheduleAsyncCpuSample();
        return formatSnapshotInternal(mc, mgr, mesher, renderer, pyramid);
    }

    private synchronized String formatSnapshotInternal(
            Minecraft mc,
            SeedgenManager mgr,
            LodMeshWorker mesher,
            LodRenderer renderer,
            LodWorldPyramid pyramid
    ) {
        LodGpuProfiler prof = renderer.getGpuProfiler();
        double frameMs = prof.getSmoothedFrameMs();
        double seedCpuMs = prof.getCpuPhaseMs(LodGpuProfiler.CpuPhase.TOTAL)
                + prof.getCpuPhaseMs(LodGpuProfiler.CpuPhase.SHADOW)
                + prof.getCpuPhaseMs(LodGpuProfiler.CpuPhase.DH_SHADOW)
                + prof.getCpuPhaseMs(LodGpuProfiler.CpuPhase.TRANSLUCENT);
        double otherCpuMs = frameMs > 0.0 ? Math.max(0.0, frameMs - seedCpuMs) : 0.0;

        String cpuLoadStr = cachedCpuLoadText;
        long[] gcDelta = sampleGcDelta();
        Runtime rt = Runtime.getRuntime();
        long heapUsedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
        long heapMaxMb = rt.maxMemory() / (1024L * 1024L);

        int visSec = prof.getVisibleSections();
        int hizOcc = prof.getHizOccludedSections();
        double hizPct = (visSec + hizOcc) > 0 ? (100.0 * hizOcc / (visSec + hizOcc)) : 0.0;

        return String.format(
                Locale.ROOT,
                "FPS=%d Frame=%.1fms (SeedCPU=%.2fms [Up=%.2f Cut=%.2f Cull=%.2f Sh=%.2f DhSh=%.2f Draw=%.2f H2O=%.2f] OtherCPU=%.1fms) | "
                        + "GPU=%.2fms [Cull=%.2f HiZ=%.2f Exp=%.2f Opaq=%.2f Cross=%.2f H2O=%.2f DhSh=%.2f Clip=%.2f] Pipe=%s Vis=%dk HiZ=-%.0f%% | "
                        + "Gen=%.1fch/s inFlight=%d/%dth q=%d upgQ=%d (L0=%.1fms Up2=%.1fms Coarse=%.1fms) | "
                        + "Mesh=%.1f/s inFlight=%d/%dth ready=%d dirty=%d stale=%d %.2fms | %s Heap=%d/%dMB offHeap=%.0fMB GC=+%d(+%dms) Sec=%d",
                mc.getFps(),
                frameMs,
                seedCpuMs,
                prof.getCpuPhaseMs(LodGpuProfiler.CpuPhase.UPLOAD),
                prof.getCpuPhaseMs(LodGpuProfiler.CpuPhase.CUT),
                prof.getCpuPhaseMs(LodGpuProfiler.CpuPhase.CULL),
                prof.getCpuPhaseMs(LodGpuProfiler.CpuPhase.SHADOW),
                prof.getCpuPhaseMs(LodGpuProfiler.CpuPhase.DH_SHADOW),
                prof.getCpuPhaseMs(LodGpuProfiler.CpuPhase.DRAW),
                prof.getCpuPhaseMs(LodGpuProfiler.CpuPhase.TRANSLUCENT),
                otherCpuMs,
                prof.getTotalGpuMs(),
                prof.getPassMs(LodGpuProfiler.Pass.CULL),
                prof.getPassMs(LodGpuProfiler.Pass.HIZ),
                prof.getPassMs(LodGpuProfiler.Pass.EXPAND),
                prof.getPassMs(LodGpuProfiler.Pass.OPAQUE),
                prof.getPassMs(LodGpuProfiler.Pass.CROSS),
                prof.getPassMs(LodGpuProfiler.Pass.WATER),
                prof.getPassMs(LodGpuProfiler.Pass.DH_SHADOW),
                prof.getPassMs(LodGpuProfiler.Pass.CLIPMAP),
                renderer.getActivePipelineMode(),
                prof.getVisibleQuads() / 1000,
                hizPct,
                mgr.getChunksPerSecond(),
                mgr.getInFlightCount(),
                mgr.getConfiguredThreads(),
                mgr.getPrimaryQueueSize(),
                mgr.getDetailUpgradeQueueSize(),
                mgr.getAvgLod0Pass1Ms(),
                mgr.getAvgLod0UpgradeMs(),
                mgr.getAvgCoarseMs(),
                mesher.getMeshesPerSecond(),
                mesher.getInFlightCount(),
                mesher.getThreadCount(),
                mesher.getReadyMeshCount(),
                pyramid.getDirtyMeshCount(),
                mesher.getDroppedStaleMeshes(),
                mesher.getAvgMeshMs(),
                cpuLoadStr,
                heapUsedMb,
                heapMaxMb,
                OffHeapTracker.getAllocatedMb(),
                gcDelta[0],
                gcDelta[1],
                pyramid.getSectionCount()
        );
    }

    private void scheduleAsyncCpuSample() {
        if (!cpuSampleInFlight.compareAndSet(false, true)) {
            return;
        }
        CompletableFuture.runAsync(() -> {
            try {
                cachedCpuLoadText = sampleCpuLoadText();
            } finally {
                cpuSampleInFlight.set(false);
            }
        });
    }

    private String sampleCpuLoadText() {
        OperatingSystemMXBean osBean = ManagementFactory.getOperatingSystemMXBean();
        if (osBean instanceof com.sun.management.OperatingSystemMXBean sunOs) {
            double proc = sunOs.getProcessCpuLoad();
            double sys = sunOs.getCpuLoad();
            String pStr = proc >= 0.0 ? String.format(Locale.ROOT, "%.0f%%", proc * 100.0) : "n/a";
            String sStr = sys >= 0.0 ? String.format(Locale.ROOT, "%.0f%%", sys * 100.0) : "n/a";
            String text = "ProcCPU=" + pStr + " SysCPU=" + sStr + " (" + osBean.getAvailableProcessors() + "c)";
            cachedCpuLoadText = text;
            return text;
        }
        return "Cores=" + osBean.getAvailableProcessors();
    }

    private long[] sampleGcDelta() {
        long count = 0L;
        long timeMs = 0L;
        List<GarbageCollectorMXBean> gcs = ManagementFactory.getGarbageCollectorMXBeans();
        for (int i = 0; i < gcs.size(); i++) {
            GarbageCollectorMXBean gc = gcs.get(i);
            long c = gc.getCollectionCount();
            long t = gc.getCollectionTime();
            if (c > 0) count += c;
            if (t > 0) timeMs += t;
        }
        long dc = Math.max(0L, count - prevGcCount);
        long dt = Math.max(0L, timeMs - prevGcTimeMs);
        prevGcCount = count;
        prevGcTimeMs = timeMs;
        return new long[]{dc, dt};
    }
}

