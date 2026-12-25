package dev.seedgenlod.worldgen.scheduling;

import dev.seedgenlod.Config;
import dev.seedgenlod.lod.LodDetailPreset;
import dev.seedgenlod.lod.LodWorldPyramid;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.world.level.ChunkPos;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Generates LOD section column tasks (lodLevel, sx, sz) in expanding rings around the player:
 *   lod0: 0..16 chunks   (scale 1,  1x1 chunks per section)
 *   lod1: 16..40 chunks  (scale 2,  2x2 chunks per section)
 *   lod2: 40..96 chunks  (scale 4,  4x4 chunks per section)
 *   lod3: 96..256 chunks (scale 8,  8x8 chunks per section)
 *   lod4: 256+ chunks    (scale 16, 16x16 chunks per section)
 */
public final class SpiralChunkQueue {
    private static final int RINGS = LodWorldPyramid.MAX_LOD_LEVEL + 1;
    private static final int[] RING_MIN_CHUNKS = {0, 0, 0, 0, 0, 0, 0, 0};
    private static final int[] RING_MAX_CHUNKS = {24, 48, 88, 176, 352, 640, 1024, Integer.MAX_VALUE};

    public static int getRingMinChunks(int ring) {
        return RING_MIN_CHUNKS[ring];
    }

    public static int getRingMaxChunks(int ring) {
        return RING_MAX_CHUNKS[ring];
    }

    public static int getRingMaxChunks(int ring, float detailScale) {
        if (ring < 0 || ring >= RINGS) {
            return Integer.MAX_VALUE;
        }
        int base = RING_MAX_CHUNKS[ring];
        if (base == Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        int minChunks = 8 << Math.min(ring, 4);
        return LodDetailPreset.scaleRadiusChunks(base, detailScale, minChunks);
    }

    private static final float VIEW_CONE_SAFETY_CHUNKS = 6.0f; // Always keep 96m 360-deg ring hot for quick 180 turns
    private static final float VIEW_CONE_MIN_COS = 0.10f;        // ~84-deg half-cone ahead (~168-deg active front)

    private final LongOpenHashSet knownTasks = new LongOpenHashSet();
    private final LongOpenHashSet demandQueuedSet = new LongOpenHashSet();
    private final LongOpenHashSet diskPreloadQueuedSet = new LongOpenHashSet();
    private final LongOpenHashSet queuedPendingSet = new LongOpenHashSet();
    private final Deque<Long> demandPending = new ArrayDeque<>();
    private final Deque<Long> diskPreloadPending = new ArrayDeque<>();
    private final Deque<Long> pending = new ArrayDeque<>();
    private final Deque<Long> backPending = new ArrayDeque<>();
    private final Deque<Long> coarsePending = new ArrayDeque<>();
    private int pollMixCounter = 0;

    private int centerChunkX;
    private int centerChunkZ;
    private int radiusChunks;
    private float detailScale = 1.0f;
    private int minAltitudeLod = 0;
    private boolean spyglassPriorityMode = false;
    private boolean viewConeEnabled = true;
    private boolean hasLookDir = false;
    private float lookDirX = 0.0f;
    private float lookDirZ = 1.0f;

    private final int[] ringCenterSx = new int[RINGS];
    private final int[] ringCenterSz = new int[RINGS];
    private final int[] ringOriginChunkX = new int[RINGS];
    private final int[] ringOriginChunkZ = new int[RINGS];
    private final int[] ringMaxSectionRadius = new int[RINGS];
    private final int[] cursorX = new int[RINGS];
    private final int[] cursorZ = new int[RINGS];
    private final int[] dx = new int[RINGS];
    private final int[] dz = new int[RINGS];
    private final int[] spiralSignX = new int[RINGS];
    private final int[] spiralSignZ = new int[RINGS];
    private final int[] segmentLength = new int[RINGS];
    private final int[] segmentPassed = new int[RINGS];
    private final boolean[] ringDone = new boolean[RINGS];
    private int fillMixCounter = 0;
    private int fineCursor = 0;
    private int coarseCursor = 4;
    private boolean initialized = false;

    public synchronized void reset(int centerChunkX, int centerChunkZ, int radiusChunks) {
        this.centerChunkX = centerChunkX;
        this.centerChunkZ = centerChunkZ;
        this.radiusChunks = Math.max(16, radiusChunks);
        this.demandPending.clear();
        this.demandQueuedSet.clear();
        this.diskPreloadPending.clear();
        this.diskPreloadQueuedSet.clear();
        this.queuedPendingSet.clear();
        this.pending.clear();
        this.backPending.clear();
        this.coarsePending.clear();
        this.knownTasks.clear();
        this.fillMixCounter = 0;
        this.fineCursor = 0;
        this.pollMixCounter = 0;
        this.coarseCursor = 4;
        for (int r = 0; r < RINGS; r++) {
            initRing(r, centerChunkX, centerChunkZ);
        }
        this.initialized = true;
    }

    public synchronized void recenterIfMoved(int newCenterX, int newCenterZ, int newRadiusChunks) {
        if (!initialized) {
            reset(newCenterX, newCenterZ, newRadiusChunks);
            return;
        }
        int clampedRadius = Math.max(16, newRadiusChunks);
        if (clampedRadius != radiusChunks) {
            reset(newCenterX, newCenterZ, clampedRadius);
            return;
        }
        int moveDist = Math.max(Math.abs(newCenterX - centerChunkX), Math.abs(newCenterZ - centerChunkZ));
        if (moveDist >= 4) {
            this.centerChunkX = newCenterX;
            this.centerChunkZ = newCenterZ;
            pruneOutOfRangeFinePending(clampedRadius);
            for (int r = 0; r < RINGS; r++) {
                int recenterThreshold = (r <= 1) ? 8 : ((r <= 3) ? 16 : 32);
                int drift = Math.max(Math.abs(newCenterX - ringOriginChunkX[r]), Math.abs(newCenterZ - ringOriginChunkZ[r]));
                if (drift >= recenterThreshold) {
                    initRing(r, newCenterX, newCenterZ);
                    if (r == 4) {
                        enqueueRingPerimeterInto(coarsePending, 4, 0, Math.min(clampedRadius, getRingMaxChunks(4, detailScale)));
                    }
                }
            }
            boolean nSizedMode = Config.SPEC.isLoaded()
                    && (Config.FAST_SURFACE_MODE.get() || Config.USE_AUTONOMOUS_ENGINE.get());
            // Refine approaching rings around player in coarsest-to-finest push order (LOD0 ends up at queue head)
            if (nSizedMode) {
                for (int r = 3; r >= Math.max(1, minAltitudeLod); r--) {
                    enqueueNearRingPerimeter(r, 0, Math.min(clampedRadius, getRingMaxChunks(r, detailScale)));
                }
            }
            if (minAltitudeLod == 0) {
                enqueueNearRingPerimeter(0, 0, Math.min(clampedRadius, getRingMaxChunks(0, detailScale)));
            }
        }
    }

    public synchronized void setDetailScale(float newDetailScale) {
        float clamped = Math.max(0.1f, newDetailScale);
        if (Math.abs(clamped - this.detailScale) < 1e-3f) {
            return;
        }
        float prev = this.detailScale;
        this.detailScale = clamped;
        if (!initialized) {
            return;
        }
        for (int r = 0; r < RINGS; r++) {
            int scale = 1 << r;
            int maxChunksForRing = Math.min(radiusChunks, getRingMaxChunks(r, clamped));
            this.ringMaxSectionRadius[r] = (int) Math.max(1L, ((long) maxChunksForRing + scale - 1L) / scale + 1L);
            if (clamped > prev) {
                this.ringDone[r] = false;
            }
        }
        if (clamped < prev) {
            pruneOutOfRangeFinePending(radiusChunks);
        }
    }

    public synchronized float getDetailScale() {
        return detailScale;
    }

    /**
     * Stage 8.1: Suppresses proactive spiral generation of fine rings below {@code minLod} when flying high.
     * Note that explicit Quadtree/Spyglass demand priorities still bypass this via {@code demandPending}.
     */
    public synchronized void setMinAltitudeLod(int minLod) {
        int clamped = Math.max(0, Math.min(3, minLod));
        if (clamped == this.minAltitudeLod) {
            return;
        }
        this.minAltitudeLod = clamped;
        if (clamped > 0) {
            pruneQueueBelowAltitude(pending, clamped, false);
            pruneQueueBelowAltitude(backPending, clamped, false);
            pruneQueueBelowAltitude(diskPreloadPending, clamped, true);
        }
    }

    public synchronized int getMinAltitudeLod() {
        return minAltitudeLod;
    }

    public synchronized void setSpyglassPriorityMode(boolean active) {
        this.spyglassPriorityMode = active;
    }

    public synchronized void setViewConeEnabled(boolean enabled) {
        if (this.viewConeEnabled == enabled) {
            return;
        }
        this.viewConeEnabled = enabled;
        if (!enabled && !backPending.isEmpty()) {
            while (!backPending.isEmpty()) {
                pending.addLast(backPending.pollFirst());
            }
        } else if (enabled && hasLookDir) {
            repartitionForViewCone();
        }
    }

    public synchronized boolean setLookDirection(float dirX, float dirZ) {
        float lenSq = dirX * dirX + dirZ * dirZ;
        if (lenSq <= 1e-4f) {
            return false;
        }
        float invLen = (float) (1.0 / Math.sqrt(lenSq));
        float nx = dirX * invLen;
        float nz = dirZ * invLen;
        if (hasLookDir && (nx * lookDirX + nz * lookDirZ) > 0.978f) {
            return false; // < ~12 deg yaw change: keep current queue partition
        }
        this.lookDirX = nx;
        this.lookDirZ = nz;
        this.hasLookDir = true;
        if (viewConeEnabled) {
            repartitionForViewCone();
        }
        return true;
    }

    public static boolean isTaskInFrontOrSafetyRing(
            long taskKey,
            int centerChunkX,
            int centerChunkZ,
            float lookDirX,
            float lookDirZ,
            float safetyChunks,
            float minCosAngle
    ) {
        int level = LodWorldPyramid.unpackLevel(taskKey);
        int scale = 1 << level;
        int sx = LodWorldPyramid.unpackSx(taskKey);
        int sz = LodWorldPyramid.unpackSz(taskKey);
        float dx = (sx * scale + scale * 0.5f) - centerChunkX;
        float dz = (sz * scale + scale * 0.5f) - centerChunkZ;
        float distSq = dx * dx + dz * dz;
        float safetyRad = safetyChunks + scale * 0.5f;
        if (distSq <= safetyRad * safetyRad) {
            return true;
        }
        float invDist = (float) (1.0 / Math.sqrt(distSq));
        float cos = (dx * lookDirX + dz * lookDirZ) * invDist;
        return cos >= minCosAngle;
    }

    private void repartitionForViewCone() {
        if (!hasLookDir || !viewConeEnabled) {
            return;
        }
        if (!backPending.isEmpty()) {
            var it = backPending.iterator();
            while (it.hasNext()) {
                long k = it.next();
                if (isTaskInFrontOrSafetyRing(k, centerChunkX, centerChunkZ, lookDirX, lookDirZ,
                        VIEW_CONE_SAFETY_CHUNKS, VIEW_CONE_MIN_COS)) {
                    it.remove();
                    pending.addLast(k);
                }
            }
        }
        if (!pending.isEmpty()) {
            var it = pending.iterator();
            while (it.hasNext()) {
                long k = it.next();
                if (!isTaskInFrontOrSafetyRing(k, centerChunkX, centerChunkZ, lookDirX, lookDirZ,
                        VIEW_CONE_SAFETY_CHUNKS, VIEW_CONE_MIN_COS)) {
                    it.remove();
                    backPending.addLast(k);
                }
            }
        }
    }

    private void enqueueFrontOrBack(long taskKey, boolean toFrontHead) {
        queuedPendingSet.add(taskKey);
        if (hasLookDir && viewConeEnabled && !isTaskInFrontOrSafetyRing(
                taskKey, centerChunkX, centerChunkZ, lookDirX, lookDirZ, VIEW_CONE_SAFETY_CHUNKS, VIEW_CONE_MIN_COS)) {
            if (toFrontHead) {
                backPending.addFirst(taskKey);
            } else {
                backPending.addLast(taskKey);
            }
        } else {
            if (toFrontHead) {
                pending.addFirst(taskKey);
            } else {
                pending.addLast(taskKey);
            }
        }
    }

    private void pruneQueueBelowAltitude(Deque<Long> q, int minAlt, boolean removePreloadSet) {
        if (q.isEmpty()) {
            return;
        }
        var it = q.iterator();
        while (it.hasNext()) {
            long taskKey = it.next();
            if (LodWorldPyramid.unpackLevel(taskKey) < minAlt) {
                it.remove();
                if (removePreloadSet) {
                    diskPreloadQueuedSet.remove(taskKey);
                } else {
                    queuedPendingSet.remove(taskKey);
                }
                knownTasks.remove(taskKey);
            }
        }
    }

    private void pruneOutOfRangeFinePending(int clampedRadius) {
        pruneOutOfRangeInQueue(pending, clampedRadius, queuedPendingSet);
        pruneOutOfRangeInQueue(backPending, clampedRadius, queuedPendingSet);
        pruneOutOfRangeInQueue(coarsePending, clampedRadius, queuedPendingSet);
        pruneOutOfRangeInQueue(diskPreloadPending, clampedRadius, diskPreloadQueuedSet);
        pruneOutOfRangeInQueue(demandPending, clampedRadius, demandQueuedSet);
    }

    private void pruneOutOfRangeInQueue(Deque<Long> q, int clampedRadius, @javax.annotation.Nullable LongOpenHashSet auxSet) {
        if (q.isEmpty()) {
            return;
        }
        var it = q.iterator();
        while (it.hasNext()) {
            long taskKey = it.next();
            int level = LodWorldPyramid.unpackLevel(taskKey);
            int scale = 1 << level;
            int sx = LodWorldPyramid.unpackSx(taskKey);
            int sz = LodWorldPyramid.unpackSz(taskKey);
            int chX = sx * scale + (scale >> 1);
            int chZ = sz * scale + (scale >> 1);
            int dist = Math.max(Math.abs(chX - centerChunkX), Math.abs(chZ - centerChunkZ));
            int maxC = Math.min(clampedRadius, getRingMaxChunks(level, detailScale));
            int tolerance = Math.max(8, scale);
            if (dist > maxC + tolerance) {
                it.remove();
                if (auxSet != null) {
                    auxSet.remove(taskKey);
                }
                knownTasks.remove(taskKey);
            }
        }
    }

    private void enqueueNearRingPerimeter(int ring, int minC, int maxC) {
        enqueueRingPerimeterInto(pending, ring, minC, maxC);
    }

    private void enqueueRingPerimeterInto(Deque<Long> targetQueue, int ring, int minC, int maxC) {
        int scale = 1 << ring;
        int cSx = Math.floorDiv(centerChunkX, scale);
        int cSz = Math.floorDiv(centerChunkZ, scale);
        int rSec = Math.max(1, (maxC + scale - 1) / scale);
        for (int r = rSec; r >= 0; r--) {
            for (int dz = -r; dz <= r; dz++) {
                for (int dx = -r; dx <= r; dx++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) {
                        continue;
                    }
                    int sx = cSx + dx;
                    int sz = cSz + dz;
                    int centerChX = sx * scale + (scale >> 1);
                    int centerChZ = sz * scale + (scale >> 1);
                    int dist = Math.max(Math.abs(centerChX - centerChunkX), Math.abs(centerChZ - centerChunkZ));
                    if (dist >= minC && dist <= maxC) {
                        long taskKey = LodWorldPyramid.packKey(ring, sx, 0, sz);
                        if (knownTasks.add(taskKey)) {
                            if (targetQueue == pending) {
                                enqueueFrontOrBack(taskKey, true);
                            } else {
                                queuedPendingSet.add(taskKey);
                                targetQueue.addFirst(taskKey);
                            }
                        }
                    }
                }
            }
        }
    }

    public synchronized void forget(long taskKey) {
        knownTasks.remove(taskKey);
    }

    public synchronized void forgetAll(it.unimi.dsi.fastutil.longs.LongCollection keys) {
        knownTasks.removeAll(keys);
    }

    /**
     * Re-queues a missing near-player column at the head of the queue even if it was previously marked known,
     * provided it is not already sitting in the pending queue.
     */
    public synchronized boolean forceEnqueuePriority(long taskKey) {
        if (!initialized) {
            return false;
        }
        if (demandQueuedSet.contains(taskKey)
                || diskPreloadQueuedSet.contains(taskKey)
                || queuedPendingSet.contains(taskKey)) {
            return false;
        }
        int level = LodWorldPyramid.unpackLevel(taskKey);
        Deque<Long> targetQueue = (level >= 4) ? coarsePending : pending;
        knownTasks.add(taskKey);
        queuedPendingSet.add(taskKey);
        targetQueue.addFirst(taskKey);
        return true;
    }

    public synchronized void markCompleted(long chunkKey) {
        // Real client chunk at lod0
        int cx = ChunkPos.getX(chunkKey);
        int cz = ChunkPos.getZ(chunkKey);
        knownTasks.add(LodWorldPyramid.packKey(0, cx, 0, cz));
    }

    /**
     * Enqueues a demand-driven tree-cut deficit column ahead of background spirals, deduplicated cleanly.
     */
    public synchronized boolean enqueueDemandPriority(long taskKey) {
        return enqueueDemandPriority(taskKey, 256);
    }

    public synchronized boolean enqueueUndergroundPriority(long taskKey) {
        return enqueueDemandPriority(taskKey, 512);
    }

    public synchronized boolean enqueueDemandPriority(long taskKey, int maxDemandQueueSize) {
        if (!initialized || demandPending.size() >= Math.max(64, maxDemandQueueSize)) {
            return false;
        }
        if (!demandQueuedSet.add(taskKey)) {
            return false;
        }
        knownTasks.add(taskKey);
        demandPending.addLast(taskKey);
        return true;
    }

    /**
     * Enqueues cached {@code .sreg} disk columns so saved near-player LOD0..3 hydrate in parallel with LOD7..4
     * ahead of cold procedural generation, without blocking {@code demandPending} quadtree blockers.
     */
    public synchronized int enqueueDiskPreloadBatch(java.util.List<Long> keys) {
        if (!initialized || keys == null || keys.isEmpty()) {
            return 0;
        }
        int added = 0;
        for (int i = 0; i < keys.size(); i++) {
            long taskKey = keys.get(i);
            int level = LodWorldPyramid.unpackLevel(taskKey);
            if (level < minAltitudeLod) {
                continue;
            }
            if (demandQueuedSet.contains(taskKey) || !diskPreloadQueuedSet.add(taskKey)) {
                continue;
            }
            knownTasks.add(taskKey);
            diskPreloadPending.addLast(taskKey);
            added++;
        }
        return added;
    }

    public synchronized int getDiskPreloadPendingCount() {
        return diskPreloadPending.size();
    }

    public synchronized int pollBatch(long[] outKeys, int maxCount) {
        if (!initialized) {
            return 0;
        }
        int count = 0;
        while (count < maxCount && !demandPending.isEmpty()) {
            long dk = demandPending.pollFirst();
            demandQueuedSet.remove(dk);
            outKeys[count++] = dk;
        }
        if (count >= maxCount || (spyglassPriorityMode && count > 0)) {
            return count;
        }
        fillPendingIfNeeded(maxCount - count);
        int bgBudget = spyglassPriorityMode ? Math.min(maxCount, count + 1) : maxCount;
        while (count < bgBudget && (!diskPreloadPending.isEmpty() || !pending.isEmpty() || !coarsePending.isEmpty() || !backPending.isEmpty())) {
            boolean preferCoarse = ((pollMixCounter++ & 3) == 3) && !coarsePending.isEmpty();
            if (preferCoarse) {
                long ck = coarsePending.pollFirst();
                queuedPendingSet.remove(ck);
                outKeys[count++] = ck;
            } else if (!diskPreloadPending.isEmpty()) {
                long pk = diskPreloadPending.pollFirst();
                diskPreloadQueuedSet.remove(pk);
                outKeys[count++] = pk;
            } else if (!pending.isEmpty()) {
                long fk = pending.pollFirst();
                queuedPendingSet.remove(fk);
                outKeys[count++] = fk;
            } else if (!coarsePending.isEmpty()) {
                long ck = coarsePending.pollFirst();
                queuedPendingSet.remove(ck);
                outKeys[count++] = ck;
            } else {
                // Only build chunks behind camera after all forward view-cone & safety-ring tasks finish
                long bk = backPending.pollFirst();
                queuedPendingSet.remove(bk);
                outKeys[count++] = bk;
            }
        }
        return count;
    }

    public synchronized int getKnownCount() {
        return knownTasks.size();
    }

    /**
     * Returns true when highest-priority viewport demand is waiting.
     */
    public synchronized boolean hasDemandPending() {
        return !demandPending.isEmpty();
    }

    /**
     * Returns true when highest-priority viewport demand or saved disk preloads are waiting.
     */
    public synchronized boolean hasDemandOrPreloadWork() {
        return !demandPending.isEmpty() || !diskPreloadPending.isEmpty();
    }

    /**
     * Returns true when primary Pass-1 queues (viewport demand, disk preload, or near surface rings)
     * have work remaining so deferred Pass-2 detail upgrades yield to fast surface completion.
     */
    public synchronized boolean hasImmediateWork() {
        return !demandPending.isEmpty() || !diskPreloadPending.isEmpty() || !pending.isEmpty();
    }

    private void initRing(int ring, int originX, int originZ) {
        if (ring < 0 || ring >= RINGS) {
            return;
        }
        int scale = 1 << ring;
        this.ringOriginChunkX[ring] = originX;
        this.ringOriginChunkZ[ring] = originZ;
        this.ringCenterSx[ring] = Math.floorDiv(originX, scale);
        this.ringCenterSz[ring] = Math.floorDiv(originZ, scale);

        int maxChunksForRing = Math.min(radiusChunks, getRingMaxChunks(ring, detailScale));
        this.ringMaxSectionRadius[ring] = (int) Math.max(1L, ((long) maxChunksForRing + scale - 1L) / scale + 1L);

        this.cursorX[ring] = 0;
        this.cursorZ[ring] = 0;
        this.dx[ring] = 1;
        this.dz[ring] = 0;
        this.spiralSignX[ring] = (scale > 1 && Math.floorMod(originX, scale) < (scale >> 1)) ? -1 : 1;
        this.spiralSignZ[ring] = (scale > 1 && Math.floorMod(originZ, scale) < (scale >> 1)) ? -1 : 1;
        this.segmentLength[ring] = 1;
        this.segmentPassed[ring] = 0;
        this.ringDone[ring] = false;
    }

    private void fillPendingIfNeeded(int targetCount) {
        boolean nSizedMode = Config.SPEC.isLoaded()
                && (Config.FAST_SURFACE_MODE.get() || Config.USE_AUTONOMOUS_ENGINE.get());

        int maxIterations = targetCount * 128 + 4096;
        int iterations = 0;
        while (pending.size() < targetCount && iterations < maxIterations) {
            iterations++;
            int ringToStep;
            if (!nSizedMode) {
                if (ringDone[0]) {
                    break;
                }
                ringToStep = 0;
            } else {
                ringToStep = pickNextFineRing();
                if (ringToStep < 0) {
                    break;
                }
            }

            int maxAllowed = nSizedMode ? ringMaxSectionRadius[ringToStep] : radiusChunks;
            if (Math.abs(cursorX[ringToStep]) > maxAllowed && Math.abs(cursorZ[ringToStep]) > maxAllowed) {
                ringDone[ringToStep] = true;
                continue;
            }

            int scale = 1 << ringToStep;
            int sx = ringCenterSx[ringToStep] + cursorX[ringToStep] * spiralSignX[ringToStep];
            int sz = ringCenterSz[ringToStep] + cursorZ[ringToStep] * spiralSignZ[ringToStep];
            if (!nSizedMode) {
                long taskKey = LodWorldPyramid.packKey(0, sx, 0, sz);
                if (knownTasks.add(taskKey)) {
                    enqueueFrontOrBack(taskKey, false);
                    fillMixCounter++;
                }
            } else {
                int sectionCenterChunkX = sx * scale + (scale >> 1);
                int sectionCenterChunkZ = sz * scale + (scale >> 1);
                int chunkDist = Math.max(
                        Math.abs(sectionCenterChunkX - ringOriginChunkX[ringToStep]),
                        Math.abs(sectionCenterChunkZ - ringOriginChunkZ[ringToStep])
                );
                int minC = RING_MIN_CHUNKS[ringToStep];
                int maxC = Math.min(radiusChunks, getRingMaxChunks(ringToStep, detailScale));
                if (chunkDist >= minC && chunkDist <= maxC) {
                    long taskKey = LodWorldPyramid.packKey(ringToStep, sx, 0, sz);
                    if (knownTasks.add(taskKey)) {
                        enqueueFrontOrBack(taskKey, false);
                        fillMixCounter++;
                    }
                }
            }
            advanceSpiral(ringToStep);
        }

        if (nSizedMode) {
            int coarseTarget = Math.max(16, targetCount / 2);
            int coarseIter = 0;
            while (coarsePending.size() < coarseTarget && coarseIter < maxIterations) {
                coarseIter++;
                int ringToStep = pickNextCoarseRing();
                if (ringToStep < 0) {
                    break;
                }
                int maxAllowed = ringMaxSectionRadius[ringToStep];
                if (Math.abs(cursorX[ringToStep]) > maxAllowed && Math.abs(cursorZ[ringToStep]) > maxAllowed) {
                    ringDone[ringToStep] = true;
                    continue;
                }
                int scale = 1 << ringToStep;
                int sx = ringCenterSx[ringToStep] + cursorX[ringToStep] * spiralSignX[ringToStep];
                int sz = ringCenterSz[ringToStep] + cursorZ[ringToStep] * spiralSignZ[ringToStep];
                int sectionCenterChunkX = sx * scale + (scale >> 1);
                int sectionCenterChunkZ = sz * scale + (scale >> 1);
                int chunkDist = Math.max(
                        Math.abs(sectionCenterChunkX - ringOriginChunkX[ringToStep]),
                        Math.abs(sectionCenterChunkZ - ringOriginChunkZ[ringToStep])
                );
                int minC = RING_MIN_CHUNKS[ringToStep];
                int maxC = Math.min(radiusChunks, getRingMaxChunks(ringToStep, detailScale));
                if (chunkDist >= minC && chunkDist <= maxC) {
                    long taskKey = LodWorldPyramid.packKey(ringToStep, sx, 0, sz);
                    if (knownTasks.add(taskKey)) {
                        queuedPendingSet.add(taskKey);
                        coarsePending.addLast(taskKey);
                    }
                }
                advanceSpiral(ringToStep);
            }
        }
    }

    private static final int[] FINE_RING_PATTERN = {0, 0, 1, 2, 3};

    private int pickNextFineRing() {
        for (int attempt = 0; attempt < FINE_RING_PATTERN.length; attempt++) {
            int r = FINE_RING_PATTERN[(fineCursor + attempt) % FINE_RING_PATTERN.length];
            if (r >= minAltitudeLod && !ringDone[r]) {
                fineCursor = (fineCursor + attempt + 1) % FINE_RING_PATTERN.length;
                return r;
            }
        }
        return -1;
    }

    private int pickNextCoarseRing() {
        int coarseCount = RINGS - 4;
        if (coarseCount <= 0) {
            return -1;
        }
        int start = Math.floorMod(coarseCursor - 4, coarseCount);
        for (int offset = 0; offset < coarseCount; offset++) {
            int r = 4 + ((start + offset) % coarseCount);
            if (!ringDone[r]) {
                coarseCursor = 4 + ((r - 4 + 1) % coarseCount);
                return r;
            }
        }
        return -1;
    }

    private void advanceSpiral(int r) {
        cursorX[r] += dx[r];
        cursorZ[r] += dz[r];
        segmentPassed[r]++;
        if (segmentPassed[r] == segmentLength[r]) {
            segmentPassed[r] = 0;
            int temp = dx[r];
            dx[r] = -dz[r];
            dz[r] = temp;
            if (dz[r] == 0) {
                segmentLength[r]++;
            }
        }
    }

    public synchronized int getPendingCount() {
        return demandPending.size() + diskPreloadPending.size()
                + pending.size() + backPending.size() + coarsePending.size();
    }
}
