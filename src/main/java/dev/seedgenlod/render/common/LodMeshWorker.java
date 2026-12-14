package dev.seedgenlod.render.common;

import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.lod.LodSection;
import dev.seedgenlod.lod.LodWorldPyramid;

import javax.annotation.Nullable;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

/**
 * Background worker pool that drains dirty LOD sections, runs Greedy Meshing,
 * and queues completed meshes for render-thread GPU upload.
 */
public final class LodMeshWorker {
    private static final int MAX_DIRTY_BATCH = 256;
    private static final int MAX_PENDING_UPLOADS = 1024;

    private final LodWorldPyramid pyramid;
    private final ConcurrentLinkedQueue<LodGreedyMesher.SectionMeshData> readyMeshes = new ConcurrentLinkedQueue<>();
    private final Set<Long> inFlightKeys = ConcurrentHashMap.newKeySet();
    private final AtomicInteger inFlight = new AtomicInteger(0);
    private final AtomicInteger loggedMeshErrors = new AtomicInteger(0);
    private final AtomicInteger windowMeshed = new AtomicInteger(0);
    private final ExecutorService executor;
    private final int threadCount;
    private volatile double avgMeshMs = 0.0;
    private volatile long lastRateSampleMs = System.currentTimeMillis();
    private volatile double meshesPerSecond = 0.0;
    @Nullable
    private volatile LodGreedyMesher.ModelQuadProvider modelQuadProvider;
    @Nullable
    private volatile IntConsumer renderThreadModelPreparer;

    public LodMeshWorker(LodWorldPyramid pyramid) {
        this.pyramid = pyramid;
        int threads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2));
        this.threadCount = threads;
        AtomicInteger id = new AtomicInteger(1);
        this.executor = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "SeedgenLOD-Mesher-" + id.getAndIncrement());
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        });
    }

    public void setModelQuadSupport(
            @Nullable LodGreedyMesher.ModelQuadProvider provider,
            @Nullable IntConsumer renderThreadPreparer
    ) {
        this.modelQuadProvider = provider;
        this.renderThreadModelPreparer = renderThreadPreparer;
    }

    public LodWorldPyramid getPyramid() {
        return pyramid;
    }

    public void scheduleDirtySections() {
        scheduleDirtySections(null);
    }

    public void scheduleDirtySections(@Nullable java.util.function.LongConsumer onColumnTouched) {
        if (readyMeshes.size() >= MAX_PENDING_UPLOADS) {
            readyMeshes.removeIf(m -> pyramid.getSection(
                    LodWorldPyramid.packKey(m.lodLevel(), m.sx(), m.sy(), m.sz())) == null);
        }
        if (readyMeshes.size() >= MAX_PENDING_UPLOADS || inFlight.get() >= 64) {
            return;
        }
        Set<Long> dirtyKeys = pyramid.drainDirtyMeshKeys(MAX_DIRTY_BATCH);
        if (dirtyKeys.isEmpty()) {
            return;
        }
        for (long key : dirtyKeys) {
            if (!inFlightKeys.add(key)) {
                // Keep dirty until current in-flight job finishes so updates never drop or race out of order
                pyramid.requeueDirtyMesh(key);
                continue;
            }
            LodSection section = pyramid.getSection(key);
            if (section == null) {
                inFlightKeys.remove(key);
                pyramid.markSectionMeshCompleted(key);
                if (onColumnTouched != null) {
                    onColumnTouched.accept(LodWorldPyramid.packKey(
                            LodWorldPyramid.unpackLevel(key),
                            LodWorldPyramid.unpackSx(key),
                            0,
                            LodWorldPyramid.unpackSz(key)));
                }
                continue;
            }
            IntConsumer preparer = this.renderThreadModelPreparer;
            if (preparer != null && section.lodLevel == 0 && section.hasBlockIds()) {
                int[] distinctIds;
                synchronized (section) {
                    distinctIds = section.getDistinctBlockIds();
                }
                for (int bid : distinctIds) {
                    preparer.accept(bid);
                }
            }
            LodGreedyMesher.ModelQuadProvider quadProvider = this.modelQuadProvider;
            LodSection[] neighbors = new LodSection[] {
                    pyramid.getSection(LodWorldPyramid.packKey(section.lodLevel, section.sx + 1, section.sy, section.sz)),
                    pyramid.getSection(LodWorldPyramid.packKey(section.lodLevel, section.sx - 1, section.sy, section.sz)),
                    pyramid.getSection(LodWorldPyramid.packKey(section.lodLevel, section.sx, section.sy + 1, section.sz)),
                    pyramid.getSection(LodWorldPyramid.packKey(section.lodLevel, section.sx, section.sy - 1, section.sz)),
                    pyramid.getSection(LodWorldPyramid.packKey(section.lodLevel, section.sx, section.sy, section.sz + 1)),
                    pyramid.getSection(LodWorldPyramid.packKey(section.lodLevel, section.sx, section.sy, section.sz - 1))
            };
            inFlight.incrementAndGet();
            executor.execute(() -> {
                try {
                    long t0 = System.nanoTime();
                    section.clearDirtyMesh();
                    long[] caveCoveredMask = pyramid.computeCaveCoveredColumnMask(
                            section.lodLevel, section.sx, section.sy, section.sz);
                    long neighborBorderCaveMask = pyramid.computeNeighborBorderCaveMask(
                            section.lodLevel, section.sx, section.sy, section.sz);
                    byte[] topSkyLightBorder = (neighbors[LodGreedyMesher.FACE_POS_Y] == null
                            || neighbors[LodGreedyMesher.FACE_POS_Y].isEmpty())
                            ? pyramid.computeTopSkyLightBorder(section.lodLevel, section.sx, section.sy, section.sz)
                            : null;
                    LodGreedyMesher.SectionMeshData mesh = LodGreedyMesher.mesh(
                            section, neighbors, quadProvider, caveCoveredMask, neighborBorderCaveMask, topSkyLightBorder);
                    section.commitDenseToSvdag();
                    readyMeshes.add(mesh);
                    double meshMs = (System.nanoTime() - t0) / 1_000_000.0;
                    double prev = avgMeshMs;
                    avgMeshMs = (prev == 0.0) ? meshMs : (prev * 0.90 + meshMs * 0.10);
                    windowMeshed.incrementAndGet();
                } catch (Throwable e) {
                    if (loggedMeshErrors.incrementAndGet() <= 10) {
                        SeedgenLodMod.LOGGER.warn("Greedy meshing failed for section ({}, {}, {}, {})",
                                section.lodLevel, section.sx, section.sy, section.sz, e);
                    }
                    pyramid.requeueDirtyMesh(key);
                } finally {
                    inFlightKeys.remove(key);
                    inFlight.decrementAndGet();
                }
            });
        }
    }

    public int drainReadyMeshes(LodGpuArena arena, int maxPerFrame) {
        return drainReadyMeshesWithinBudget(arena, Long.MAX_VALUE, maxPerFrame);
    }

    public int drainReadyMeshesWithinBudget(LodGpuArena arena, long budgetNs, int maxPerFrame) {
        return drainReadyMeshesWithinBudget(arena, budgetNs, maxPerFrame, null);
    }

    public int drainReadyMeshesWithinBudget(
            LodGpuArena arena,
            long budgetNs,
            int maxPerFrame,
            @javax.annotation.Nullable java.util.function.LongConsumer onColumnTouched
    ) {
        int uploaded = 0;
        long startNs = System.nanoTime();
        while (uploaded < maxPerFrame) {
            if (uploaded >= 32 && (System.nanoTime() - startNs) >= budgetNs) {
                break;
            }
            LodGreedyMesher.SectionMeshData mesh = readyMeshes.poll();
            if (mesh == null) {
                break;
            }
            long secKey = LodWorldPyramid.packKey(mesh.lodLevel(), mesh.sx(), mesh.sy(), mesh.sz());
            if (pyramid.getSection(secKey) == null) {
                pyramid.markSectionMeshCompleted(secKey);
                continue;
            }
            arena.uploadSectionMesh(mesh);
            pyramid.markSectionMeshCompleted(secKey);
            if (onColumnTouched != null) {
                onColumnTouched.accept(LodWorldPyramid.packKey(mesh.lodLevel(), mesh.sx(), 0, mesh.sz()));
            }
            uploaded++;
        }
        return uploaded;
    }

    public int drainGpuEvictions(LodGpuArena arena, int maxPerFrame) {
        return drainGpuEvictions(arena, maxPerFrame, null);
    }

    public int drainGpuEvictions(
            LodGpuArena arena,
            int maxPerFrame,
            @javax.annotation.Nullable java.util.function.LongConsumer onColumnTouched
    ) {
        return pyramid.drainGpuEvictions(maxPerFrame, secKey -> {
            arena.removeSection(secKey);
            if (onColumnTouched != null) {
                onColumnTouched.accept(LodWorldPyramid.packKey(
                        LodWorldPyramid.unpackLevel(secKey),
                        LodWorldPyramid.unpackSx(secKey),
                        0,
                        LodWorldPyramid.unpackSz(secKey)));
            }
        });
    }

    public int getInFlightCount() {
        return inFlight.get();
    }

    public int getReadyMeshCount() {
        return readyMeshes.size();
    }

    public int getThreadCount() {
        return threadCount;
    }

    public double getAvgMeshMs() {
        return avgMeshMs;
    }

    public double getMeshesPerSecond() {
        long now = System.currentTimeMillis();
        long dt = now - lastRateSampleMs;
        if (dt >= 1000L) {
            int count = windowMeshed.getAndSet(0);
            meshesPerSecond = (count * 1000.0) / dt;
            lastRateSampleMs = now;
        }
        return meshesPerSecond;
    }

    public void clearQueue() {
        readyMeshes.clear();
    }

    public void shutdown() {
        readyMeshes.clear();
        executor.shutdownNow();
    }
}

