package dev.seedgenlod.render.common;

import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.lod.LodSection;
import dev.seedgenlod.lod.LodWorldPyramid;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntConsumer;

/**
 * Background worker pool that drains dirty LOD sections, runs Greedy Meshing,
 * and queues completed meshes for render-thread GPU upload.
 */
public final class LodMeshWorker {
    private static final int MAX_DIRTY_BATCH = 256;
    private static final int MAX_IN_FLIGHT = 64;
    private static final int MAX_PENDING_UPLOADS = 1024;
    private static final ThreadLocal<long[]> NEIGHBOR_REVS_SCRATCH = ThreadLocal.withInitial(() -> new long[6]);
    private static final ThreadLocal<IntOpenHashSet> DISTINCT_IDS_SCRATCH = ThreadLocal.withInitial(() -> new IntOpenHashSet(32));

    private record ReadyMesh(
            LodGreedyMesher.SectionMeshData mesh,
            long epoch,
            LodSection section,
            long meshRevision
    ) {
    }

    private static final class MeshTask implements Runnable {
        final long key;
        final long epoch;
        final Runnable body;

        MeshTask(long key, long epoch, Runnable body) {
            this.key = key;
            this.epoch = epoch;
            this.body = body;
        }

        @Override
        public void run() {
            body.run();
        }
    }

    private final LodWorldPyramid pyramid;
    private final ConcurrentLinkedQueue<ReadyMesh> readyMeshes = new ConcurrentLinkedQueue<>();
    private final ConcurrentHashMap<Long, Long> inFlightKeyEpochs = new ConcurrentHashMap<>();
    private final Set<Long> pendingAfterInFlight = ConcurrentHashMap.newKeySet();
    private final AtomicInteger inFlight = new AtomicInteger(0);
    private final AtomicLong worldEpoch = new AtomicLong(0L);
    private final AtomicLong droppedStaleMeshes = new AtomicLong(0L);
    private final AtomicInteger activeWorkers = new AtomicInteger(0);
    private final Object quiesceLock = new Object();
    private final Object rateLock = new Object();
    private final AtomicInteger loggedMeshErrors = new AtomicInteger(0);
    private final AtomicInteger windowMeshed = new AtomicInteger(0);
    private final ThreadPoolExecutor executor;
    private final int threadCount;
    private volatile double avgMeshMs = 0.0;
    private long lastRateSampleMs = System.currentTimeMillis();
    private volatile double meshesPerSecond = 0.0;
    @Nullable
    private volatile LodGreedyMesher.ModelQuadProvider modelQuadProvider;
    @Nullable
    private volatile IntConsumer renderThreadModelPreparer;

    public LodMeshWorker(LodWorldPyramid pyramid) {
        this.pyramid = pyramid;
        int cores = Runtime.getRuntime().availableProcessors();
        int threads = Math.max(1, Math.min(3, Math.max(1, cores / 6)));
        this.threadCount = threads;
        AtomicInteger id = new AtomicInteger(1);
        this.executor = (ThreadPoolExecutor) Executors.newFixedThreadPool(threads, r -> {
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
        if (executor.isShutdown()) {
            return;
        }
        long curEpoch = worldEpoch.get();
        if (readyMeshes.size() >= MAX_PENDING_UPLOADS) {
            readyMeshes.removeIf(m -> m.epoch() != curEpoch || pyramid.getSection(
                    LodWorldPyramid.packKey(m.mesh().lodLevel(), m.mesh().sx(), m.mesh().sy(), m.mesh().sz())) == null);
        }
        int inFlightNow = inFlight.get();
        if (readyMeshes.size() >= MAX_PENDING_UPLOADS || inFlightNow >= MAX_IN_FLIGHT) {
            return;
        }
        int drainBudget = Math.min(MAX_DIRTY_BATCH, MAX_IN_FLIGHT - inFlightNow);
        Set<Long> dirtyKeys = pyramid.drainDirtyMeshKeys(drainBudget);
        if (dirtyKeys.isEmpty()) {
            return;
        }
        for (long key : dirtyKeys) {
            if (inFlight.get() >= MAX_IN_FLIGHT) {
                pyramid.requeueDirtyMesh(key);
                continue;
            }
            long taskEpoch = worldEpoch.get();
            if (inFlightKeyEpochs.putIfAbsent(key, taskEpoch) != null) {
                // Defer requeue until current in-flight job finishes so dirty keys never ping-pong
                pendingAfterInFlight.add(key);
                if (!inFlightKeyEpochs.containsKey(key) && pendingAfterInFlight.remove(key)) {
                    pyramid.requeueDirtyMesh(key);
                }
                continue;
            }
            LodSection section = pyramid.getSection(key);
            if (section == null) {
                inFlightKeyEpochs.remove(key, taskEpoch);
                pendingAfterInFlight.remove(key);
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
                IntOpenHashSet distinctScratch = DISTINCT_IDS_SCRATCH.get();
                synchronized (section) {
                    section.collectDistinctBlockIds(distinctScratch);
                }
                if (!distinctScratch.isEmpty()) {
                    distinctScratch.forEach(preparer);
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
            MeshTask task = new MeshTask(key, taskEpoch, () -> {
                activeWorkers.incrementAndGet();
                section.beginMesh();
                for (LodSection neighbor : neighbors) {
                    if (neighbor != null) {
                        neighbor.beginMesh();
                    }
                }
                try {
                    if (taskEpoch != worldEpoch.get() || section.isClosed()) {
                        return;
                    }
                    long capturedRev = section.captureRevisionAndClearDirtyMesh();
                    long[] capturedNeighborRevs = captureNeighborRevisions(neighbors, NEIGHBOR_REVS_SCRATCH.get());
                    long t0 = System.nanoTime();
                    boolean sectionEmpty = section.isEmpty();
                    long[] caveCoveredMask = sectionEmpty ? null : pyramid.computeCaveCoveredColumnMask(
                            section.lodLevel, section.sx, section.sy, section.sz);
                    long neighborBorderCaveMask = sectionEmpty ? 0L : pyramid.computeNeighborBorderCaveMask(
                            section.lodLevel, section.sx, section.sy, section.sz);
                    byte[] topSkyLightBorder = (!sectionEmpty
                            && (neighbors[LodGreedyMesher.FACE_POS_Y] == null
                                    || neighbors[LodGreedyMesher.FACE_POS_Y].isEmpty()))
                            ? pyramid.computeTopSkyLightBorder(section.lodLevel, section.sx, section.sy, section.sz)
                            : null;
                    LodGreedyMesher.SectionMeshData mesh = LodGreedyMesher.mesh(
                            section, neighbors, quadProvider, caveCoveredMask, neighborBorderCaveMask, topSkyLightBorder);
                    if (taskEpoch != worldEpoch.get() || section.isClosed()) {
                        return;
                    }
                    if (section.getMeshRevision() != capturedRev
                            || haveNeighborsChanged(neighbors, capturedNeighborRevs)) {
                        droppedStaleMeshes.incrementAndGet();
                        section.restoreDirtyMesh();
                        pyramid.requeueDirtyMesh(key);
                        return;
                    }
                    section.commitDenseToSvdag();
                    boolean staleAtPublish = false;
                    synchronized (quiesceLock) {
                        if (taskEpoch != worldEpoch.get() || section.isClosed()) {
                            return;
                        }
                        if (section.getMeshRevision() != capturedRev
                                || haveNeighborsChanged(neighbors, capturedNeighborRevs)) {
                            staleAtPublish = true;
                        } else {
                            readyMeshes.add(new ReadyMesh(mesh, taskEpoch, section, capturedRev));
                        }
                    }
                    if (staleAtPublish) {
                        droppedStaleMeshes.incrementAndGet();
                        section.restoreDirtyMesh();
                        pyramid.requeueDirtyMesh(key);
                        return;
                    }
                    double meshMs = (System.nanoTime() - t0) / 1_000_000.0;
                    double prev = avgMeshMs;
                    avgMeshMs = (prev == 0.0) ? meshMs : (prev * 0.90 + meshMs * 0.10);
                    windowMeshed.incrementAndGet();
                } catch (Throwable e) {
                    if (taskEpoch == worldEpoch.get()) {
                        if (loggedMeshErrors.incrementAndGet() <= 10) {
                            SeedgenLodMod.LOGGER.warn("Greedy meshing failed for section ({}, {}, {}, {})",
                                    section.lodLevel, section.sx, section.sy, section.sz, e);
                        }
                        pyramid.requeueDirtyMesh(key);
                    }
                } finally {
                    inFlightKeyEpochs.remove(key, taskEpoch);
                    if (pendingAfterInFlight.remove(key)
                            && taskEpoch == worldEpoch.get()
                            && !section.isClosed()) {
                        pyramid.requeueDirtyMesh(key);
                    }
                    for (LodSection neighbor : neighbors) {
                        if (neighbor != null) {
                            neighbor.endMesh();
                        }
                    }
                    section.endMesh();
                    inFlight.updateAndGet(cur -> Math.max(0, cur - 1));
                    if (activeWorkers.decrementAndGet() == 0) {
                        synchronized (quiesceLock) {
                            quiesceLock.notifyAll();
                        }
                    }
                }
            });
            try {
                executor.execute(task);
            } catch (RejectedExecutionException e) {
                inFlightKeyEpochs.remove(key, taskEpoch);
                inFlight.updateAndGet(cur -> Math.max(0, cur - 1));
            }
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
        long curEpoch = worldEpoch.get();
        while (uploaded < maxPerFrame) {
            if (uploaded >= 4 && (System.nanoTime() - startNs) >= budgetNs) {
                break;
            }
            ReadyMesh entry = readyMeshes.poll();
            if (entry == null) {
                break;
            }
            if (entry.epoch() != curEpoch) {
                continue;
            }
            LodGreedyMesher.SectionMeshData mesh = entry.mesh();
            long secKey = LodWorldPyramid.packKey(mesh.lodLevel(), mesh.sx(), mesh.sy(), mesh.sz());
            LodSection current = pyramid.getSection(secKey);
            if (current == null) {
                pyramid.markSectionMeshCompleted(secKey);
                continue;
            }
            if (current != entry.section() || current.isClosed()
                    || current.getMeshRevision() != entry.meshRevision()) {
                droppedStaleMeshes.incrementAndGet();
                if (!current.isClosed()) {
                    current.restoreDirtyMesh();
                    pyramid.requeueDirtyMesh(secKey);
                } else {
                    pyramid.markSectionMeshCompleted(secKey);
                }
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

    public int getActiveWorkerCount() {
        return activeWorkers.get();
    }

    public long getWorldEpoch() {
        return worldEpoch.get();
    }

    public long getDroppedStaleMeshes() {
        return droppedStaleMeshes.get();
    }

    private static long[] captureNeighborRevisions(LodSection[] neighbors, long[] revs) {
        for (int i = 0; i < neighbors.length; i++) {
            LodSection n = neighbors[i];
            revs[i] = n != null ? n.getMeshRevision() : Long.MIN_VALUE;
        }
        return revs;
    }

    private static boolean haveNeighborsChanged(LodSection[] neighbors, long[] capturedRevs) {
        for (int i = 0; i < neighbors.length; i++) {
            LodSection n = neighbors[i];
            if (n != null && (n.isClosed() || n.getMeshRevision() != capturedRevs[i])) {
                return true;
            }
        }
        return false;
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
        synchronized (rateLock) {
            long dt = now - lastRateSampleMs;
            if (dt >= 1000L) {
                int count = windowMeshed.getAndSet(0);
                meshesPerSecond = (count * 1000.0) / dt;
                lastRateSampleMs = now;
            }
            return meshesPerSecond;
        }
    }

    public void clearQueue() {
        synchronized (quiesceLock) {
            worldEpoch.incrementAndGet();
            readyMeshes.clear();
            pendingAfterInFlight.clear();
        }
        List<Runnable> dropped = new ArrayList<>();
        executor.getQueue().drainTo(dropped);
        for (Runnable r : dropped) {
            if (r instanceof MeshTask mt) {
                inFlightKeyEpochs.remove(mt.key, mt.epoch);
                inFlight.updateAndGet(cur -> Math.max(0, cur - 1));
            }
        }
    }

    public boolean clearQueueAndQuiesce(long timeoutMs) {
        clearQueue();
        long deadlineNs = System.nanoTime() + Math.max(0L, timeoutMs) * 1_000_000L;
        boolean interrupted = false;
        synchronized (quiesceLock) {
            while (activeWorkers.get() > 0) {
                long remainingNs = deadlineNs - System.nanoTime();
                if (remainingNs <= 0L) {
                    break;
                }
                long waitMs = remainingNs / 1_000_000L;
                int waitNanos = (int) (remainingNs % 1_000_000L);
                try {
                    quiesceLock.wait(waitMs, waitNanos);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            readyMeshes.clear();
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        return activeWorkers.get() == 0;
    }

    public void shutdown() {
        clearQueue();
        executor.shutdownNow();
    }
}

