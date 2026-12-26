package dev.seedgenlod.lod;



import dev.seedgenlod.compat.create.CreateTrackCompat;
import dev.seedgenlod.visual.BlockPalette;
import dev.seedgenlod.worldgen.terrain.SeedTerrainGenerator;
import dev.seedgenlod.worldgen.AutonomousWorldGenEngine;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.core.SectionPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.lighting.LayerLightEventListener;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

/**
 * Thread-safe multi-level LOD voxel pyramid (levels 0..7, scales 1x..128x blocks per voxel)
 * backed by an off-heap SVDAG {@link SvdagBrickPool} and packed Zstd {@link LodRegionStorage}.
 */
public final class LodWorldPyramid implements AutoCloseable {
    public static final int MAX_LOD_LEVEL = 7; // 0:1x, 1:2x, 2:4x, 3:8x, 4:16x, 5:32x, 6:64x, 7:128x

    public record ChunkSnapshot(
            ChunkPos pos,
            int minSectionY,
            LevelChunkSection[] sections,
            CreateTrackCompat.CurvedTrackData curveData,
            @Nullable DataLayer[] skyLightSections,
            @Nullable byte[][][] neighborBorderOpenSky,
            @Nullable DataLayer[] blockLightSections,
            @Nullable long[][][] neighborBorderOpaque
    ) {
        public ChunkSnapshot(
                ChunkPos pos,
                int minSectionY,
                LevelChunkSection[] sections,
                CreateTrackCompat.CurvedTrackData curveData
        ) {
            this(pos, minSectionY, sections, curveData, null, null, null, null);
        }

        public ChunkSnapshot(
                ChunkPos pos,
                int minSectionY,
                LevelChunkSection[] sections,
                CreateTrackCompat.CurvedTrackData curveData,
                @Nullable DataLayer[] skyLightSections
        ) {
            this(pos, minSectionY, sections, curveData, skyLightSections, null, null, null);
        }

        public ChunkSnapshot(
                ChunkPos pos,
                int minSectionY,
                LevelChunkSection[] sections,
                CreateTrackCompat.CurvedTrackData curveData,
                @Nullable DataLayer[] skyLightSections,
                @Nullable byte[][][] neighborBorderOpenSky
        ) {
            this(pos, minSectionY, sections, curveData, skyLightSections, neighborBorderOpenSky, null, null);
        }

        public ChunkSnapshot(
                ChunkPos pos,
                int minSectionY,
                LevelChunkSection[] sections,
                CreateTrackCompat.CurvedTrackData curveData,
                @Nullable DataLayer[] skyLightSections,
                @Nullable byte[][][] neighborBorderOpenSky,
                @Nullable DataLayer[] blockLightSections
        ) {
            this(pos, minSectionY, sections, curveData, skyLightSections, neighborBorderOpenSky, blockLightSections, null);
        }
    }

    public static double srgbChannelToLinear(int channel) {
        return LodVoxelDownsampler.srgbChannelToLinear(channel);
    }

    public static int linearChannelToSrgb(double linear) {
        return LodVoxelDownsampler.linearChannelToSrgb(linear);
    }

    public static int packLinearAverage(int alphaTag, int count, double linR, double linG, double linB) {
        return LodVoxelDownsampler.packLinearAverage(alphaTag, count, linR, linG, linB);
    }

    private volatile SvdagBrickPool brickPool;
    private final Object poolLock = new Object();

    private final ConcurrentHashMap<Long, LodSection> sections = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Long> colSyBounds = new ConcurrentHashMap<>();
    private final Set<Long> dirtyMeshKeys = ConcurrentHashMap.newKeySet();
    @SuppressWarnings("unchecked")
    private final ConcurrentLinkedQueue<Long>[] dirtyShellQueues = new ConcurrentLinkedQueue[] {
            new ConcurrentLinkedQueue<>(),
            new ConcurrentLinkedQueue<>(),
            new ConcurrentLinkedQueue<>(),
            new ConcurrentLinkedQueue<>(),
            new ConcurrentLinkedQueue<>()
    };
    private final ConcurrentHashMap<Long, Set<Long>> colPendingMeshKeys = new ConcurrentHashMap<>();
    private final Set<Long> dirtyDiskColumns = ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<Long> dirtyDiskQueue = new ConcurrentLinkedQueue<>();
    private volatile long lastFallbackDirtyScanMs = 0L;
    private final Set<Long> explicitlyDeletedDiskColumns = ConcurrentHashMap.newKeySet();
    private final Set<Long> authoredChunks = ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<Long> pendingGpuEvictions = new ConcurrentLinkedQueue<>();
    private final LodPyramidPropagator propagator = new LodPyramidPropagator(this);
    private final LodColumnIngestor ingestor = new LodColumnIngestor(this, propagator);
    private final ReentrantReadWriteLock lifecycleLock = new ReentrantReadWriteLock();
    private volatile boolean closed = false;

    private volatile int priorityCenterChunkX = 0;
    private volatile int priorityCenterChunkZ = 0;
    private volatile int dirtyBucketCenterX = 0;
    private volatile int dirtyBucketCenterZ = 0;
    private volatile boolean dirtyBucketsNeedRebucket = false;
    private volatile int seaLevel = 63;
    private static final int DIRTY_FAST_SCAN_THRESHOLD = 1024;
    private static final int DIRTY_REBUCKET_MOVE_CHUNKS = 4;
    private static final ThreadLocal<int[]> BORDER_SLICE_SCRATCH = ThreadLocal.withInitial(() -> new int[256]);
    private final AtomicInteger minWorldY = new AtomicInteger(-64);
    private final AtomicInteger maxWorldY = new AtomicInteger(320);

    @Nullable
    private volatile LodRegionStorage storage;

    public LodWorldPyramid() {
        this(new SvdagBrickPool());
    }

    public LodWorldPyramid(SvdagBrickPool brickPool) {
        this.brickPool = brickPool;
    }

    public SvdagBrickPool getBrickPool() {
        SvdagBrickPool pool = this.brickPool;
        if (pool == null) {
            synchronized (poolLock) {
                pool = this.brickPool;
                if (pool == null) {
                    pool = new SvdagBrickPool();
                    this.brickPool = pool;
                }
            }
        }
        return pool;
    }

    public void setStorage(@Nullable LodRegionStorage storage) {
        LodRegionStorage prev = this.storage;
        this.storage = storage;
        if (prev != null && prev != storage) {
            prev.close();
        }
    }

    public boolean hasColumnInDiskCache(int level, int sx, int sz) {
        LodRegionStorage regionStorage = this.storage;
        return !closed && regionStorage != null && regionStorage.hasColumn(level, sx, sz);
    }

    @Nullable
    public LodRegionStorage getStorage() {
        return storage;
    }

    public void setPriorityCenterChunk(int chunkX, int chunkZ) {
        this.priorityCenterChunkX = chunkX;
        this.priorityCenterChunkZ = chunkZ;
        if (Math.max(Math.abs(chunkX - this.dirtyBucketCenterX), Math.abs(chunkZ - this.dirtyBucketCenterZ))
                >= DIRTY_REBUCKET_MOVE_CHUNKS) {
            this.dirtyBucketsNeedRebucket = true;
        }
    }

    public int getSeaLevel() {
        return seaLevel;
    }

    public void setSeaLevel(int seaLevel) {
        this.seaLevel = seaLevel;
    }

    public int getMinWorldY() {
        return minWorldY.get();
    }

    public int getMaxWorldY() {
        return maxWorldY.get();
    }

    public void requeueDirtyMesh(long key) {
        markSectionMeshDirty(key);
    }

    void markSectionMeshDirty(long secKey) {
        addDirtyMeshKeyInternal(secKey);
        long colKey = packKey(unpackLevel(secKey), unpackSx(secKey), 0, unpackSz(secKey));
        colPendingMeshKeys.computeIfAbsent(colKey, k -> ConcurrentHashMap.newKeySet()).add(secKey);
    }

    private void addDirtyMeshKeyInternal(long secKey) {
        if (dirtyMeshKeys.add(secKey)) {
            int dist = columnAabbDistChunks(secKey, this.priorityCenterChunkX, this.priorityCenterChunkZ);
            dirtyShellQueues[dirtyShellIndex(dist)].offer(secKey);
        }
    }

    private static int dirtyShellIndex(int distChunks) {
        return (distChunks <= 4) ? 0 : ((distChunks <= 12) ? 1 : ((distChunks <= 28) ? 2 : ((distChunks <= 64) ? 3 : 4)));
    }

    @Nullable
    LodSection getInternalSection(long key) {
        return sections.get(key);
    }

    private static long packSyBounds(int minSy, int maxSy) {
        return ((long) minSy << 32) | (maxSy & 0xFFFFFFFFL);
    }

    static int unpackMinSy(long packed) {
        return (int) (packed >> 32);
    }

    static int unpackMaxSy(long packed) {
        return (int) packed;
    }

    @Nullable
    Long getColumnSyBounds(int level, int sx, int sz) {
        return colSyBounds.get(packKey(level, sx, 0, sz));
    }

    private void recordSectionSy(int level, int sx, int sy, int sz) {
        int scaleY = scaleY(level);
        int secMinY = sy * 16 * scaleY;
        int secMaxY = secMinY + 16 * scaleY;
        minWorldY.accumulateAndGet(secMinY, Math::min);
        maxWorldY.accumulateAndGet(secMaxY, Math::max);
        long colKey = packKey(level, sx, 0, sz);
        Long cur = colSyBounds.get(colKey);
        if (cur != null) {
            long v = cur;
            if (sy >= unpackMinSy(v) && sy <= unpackMaxSy(v)) {
                return;
            }
        }
        colSyBounds.compute(colKey, (k, existing) -> {
            if (existing == null) {
                return packSyBounds(sy, sy);
            }
            long v = existing;
            int cMin = unpackMinSy(v);
            int cMax = unpackMaxSy(v);
            if (sy >= cMin && sy <= cMax) {
                return existing;
            }
            return packSyBounds(Math.min(cMin, sy), Math.max(cMax, sy));
        });
    }

    LodSection getOrCreateInternalSection(long key, int level, int sx, int sy, int sz) {
        LodSection sec = sections.computeIfAbsent(key, k -> new LodSection(getBrickPool(), level, sx, sy, sz));
        recordSectionSy(level, sx, sy, sz);
        return sec;
    }

    void addDirtyMeshKeyOnly(long secKey) {
        addDirtyMeshKeyInternal(secKey);
    }

    void addDirtyDiskColumnRaw(long colKey) {
        dirtyDiskColumns.add(colKey);
    }

    boolean isChunkAuthoredInternal(long chunkKey) {
        return authoredChunks.contains(chunkKey);
    }

    void markChunkAuthored(long chunkKey) {
        authoredChunks.add(chunkKey);
    }

    public void markSectionMeshCompleted(long secKey) {
        if (dirtyMeshKeys.contains(secKey)) {
            return;
        }
        long colKey = packKey(unpackLevel(secKey), unpackSx(secKey), 0, unpackSz(secKey));
        Set<Long> set = colPendingMeshKeys.get(colKey);
        if (set != null && set.remove(secKey) && set.isEmpty()) {
            colPendingMeshKeys.remove(colKey, set);
        }
    }

    public boolean hasPendingColumnMesh(long colKey) {
        Set<Long> set = colPendingMeshKeys.get(colKey);
        return set != null && !set.isEmpty();
    }

    private boolean isSectionMeshInFlight(long colKey, long secKey, LodSection sec) {
        if (sec.isMeshInFlight()) {
            return true;
        }
        Set<Long> pending = colPendingMeshKeys.get(colKey);
        return pending != null && pending.contains(secKey) && !dirtyMeshKeys.contains(secKey);
    }

    private boolean isColumnReadyForEviction(long colKey, List<LodSection> colSections, boolean checkMesh) {
        int level = unpackLevel(colKey);
        int colSx = unpackSx(colKey);
        int colSz = unpackSz(colKey);
        Long bounds = colSyBounds.get(colKey);
        if (bounds != null) {
            int minSy = unpackMinSy(bounds);
            int maxSy = unpackMaxSy(bounds);
            int presentCount = 0;
            for (int sy = minSy; sy <= maxSy; sy++) {
                long secKey = packKey(level, colSx, sy, colSz);
                LodSection current = sections.get(secKey);
                if (current == null) {
                    continue;
                }
                presentCount++;
                if (current.isDirtyDisk()) {
                    return false;
                }
                if (checkMesh && (current.isDirtyMesh() || isSectionMeshInFlight(colKey, secKey, current))) {
                    return false;
                }
            }
            if (presentCount != colSections.size()) {
                return false;
            }
        }
        for (LodSection sec : colSections) {
            long secKey = packKey(sec.lodLevel, sec.sx, sec.sy, sec.sz);
            if (sections.get(secKey) != sec || sec.isDirtyDisk()) {
                return false;
            }
            if (checkMesh && (sec.isDirtyMesh() || isSectionMeshInFlight(colKey, secKey, sec))) {
                return false;
            }
        }
        return true;
    }

    private boolean evictColumnSectionsAtomically(long colKey, List<LodSection> colSections, boolean removeDirtyMeshKeys) {
        int level = unpackLevel(colKey);
        int colSx = unpackSx(colKey);
        int colSz = unpackSz(colKey);
        boolean allRemoved = true;
        for (LodSection sec : colSections) {
            long secKey = packKey(sec.lodLevel, sec.sx, sec.sy, sec.sz);
            if (removeDirtyMeshKeys) {
                dirtyMeshKeys.remove(secKey);
            }
            if (sections.remove(secKey, sec)) {
                sec.close();
                pendingGpuEvictions.add(secKey);
                dirtyMeshKeys.remove(secKey);
                Set<Long> pending = colPendingMeshKeys.get(colKey);
                if (pending != null && pending.remove(secKey) && pending.isEmpty()) {
                    colPendingMeshKeys.remove(colKey, pending);
                }
            } else {
                allRemoved = false;
            }
        }
        dirtyDiskColumns.remove(colKey);
        Long remainingBounds = colSyBounds.compute(colKey, (k, existing) -> {
            if (existing == null) {
                return null;
            }
            int minSy = unpackMinSy(existing);
            int maxSy = unpackMaxSy(existing);
            int newMin = Integer.MAX_VALUE;
            int newMax = Integer.MIN_VALUE;
            for (int sy = minSy; sy <= maxSy; sy++) {
                if (sections.containsKey(packKey(level, colSx, sy, colSz))) {
                    if (sy < newMin) newMin = sy;
                    if (sy > newMax) newMax = sy;
                }
            }
            return newMin <= newMax ? packSyBounds(newMin, newMax) : null;
        });
        return allRemoved && remainingBounds == null;
    }

    void markDirtyDiskColumn(long colKey) {
        if (dirtyDiskColumns.add(colKey)) {
            dirtyDiskQueue.offer(colKey);
        }
    }

    void markExplicitlyDeletedDiskColumn(long colKey) {
        explicitlyDeletedDiskColumns.add(colKey);
        markDirtyDiskColumn(colKey);
    }

    public static int scaleXZ(int lodLevel) {
        return 1 << lodLevel;
    }

    public static int scaleY(int lodLevel) {
        return 1 << Math.max(0, Math.min(MAX_LOD_LEVEL, lodLevel));
    }

    public static long packKey(int level, int sx, int sy, int sz) {
        long l = (level & 0xFL) << 60;
        long y = ((long) sy & 0xFFFL) << 48;
        long x = ((long) sx & 0xFFFFFFL) << 24;
        long z = ((long) sz & 0xFFFFFFL);
        return l | y | x | z;
    }

    void markNeighborMeshesDirty(int level, int sx, int sy, int sz) {
        long[] neighborKeys = {
                packKey(level, sx + 1, sy, sz),
                packKey(level, sx - 1, sy, sz),
                packKey(level, sx, sy + 1, sz),
                packKey(level, sx, sy - 1, sz),
                packKey(level, sx, sy, sz + 1),
                packKey(level, sx, sy, sz - 1)
        };
        for (long nk : neighborKeys) {
            if (sections.containsKey(nk)) {
                markSectionMeshDirty(nk);
            }
        }
    }

    int propagateBlockLightForColumn(int level, int sx, int sz, int minSy, int maxSy, boolean propagateUp) {
        return LodBlockLightSolver.propagateAroundColumn(this, propagator, level, sx, sz, minSy, maxSy, propagateUp);
    }

    int propagateBlockLightForSection(int level, int sx, int sy, int sz, boolean propagateUp) {
        return LodBlockLightSolver.propagateAroundSection(this, propagator, level, sx, sy, sz, propagateUp);
    }

    public static int unpackLevel(long key) {
        return (int) ((key >>> 60) & 0xFL);
    }

    public static int unpackSy(long key) {
        int raw = (int) ((key >>> 48) & 0xFFFL);
        return (raw << 20) >> 20; // sign-extend 12 bits
    }

    public static int unpackSx(long key) {
        int raw = (int) ((key >>> 24) & 0xFFFFFFL);
        return (raw << 8) >> 8; // sign-extend 24 bits
    }

    public static int unpackSz(long key) {
        int raw = (int) (key & 0xFFFFFFL);
        return (raw << 8) >> 8; // sign-extend 24 bits
    }

    /**
     * Directly ingests a coarse-ring LOD column (lodLevel 0..4) without creating lod0 or propagating.
     */
    public void ingestDirectLodColumn(SeedTerrainGenerator.FastLodSectionColumn col) {
        lifecycleLock.readLock().lock();
        try {
            if (closed) return;
            this.seaLevel = col.seaLevel();
            ingestor.ingestDirectLodColumnLocked(col);
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    /**
     * Ingests a fast 4x4 surface-only chunk into LOD level 0 (only surface sections, no deep caves)
     * and propagates upward.
     */
    public void ingestFastSurface(SeedTerrainGenerator.FastSurfaceChunk fast) {
        lifecycleLock.readLock().lock();
        try {
            if (closed) return;
            this.seaLevel = fast.seaLevel();
            ingestor.ingestFastSurfaceLocked(fast);
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    /**
     * Ingests a pre-built section column produced by AutonomousWorldGenEngine (N=1..16).
     * High-detail N=1 sections propagate upward; coarse sections never overwrite real or N=1-refined data.
     */
    public void ingestAutonomousColumn(AutonomousWorldGenEngine.GeneratedLodColumn col) {
        lifecycleLock.readLock().lock();
        try {
            if (closed) return;
            ingestor.ingestAutonomousColumnLocked(col);
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    /**
     * Ingests a generated Seedgen chunk result along with overhanging blocks (leaves, branches, snow)
     * that spilled into neighboring chunks, patching existing chunks immediately and queuing pending ones.
     */
    public void ingestChunkResult(SeedTerrainGenerator.GeneratedChunkResult result) {
        lifecycleLock.readLock().lock();
        try {
            if (closed) return;
            ChunkPos pos = result.centerChunk().getPos();
            long centerKey = pos.toLong();
            if (authoredChunks.contains(centerKey)) {
                ingestor.removePendingOverhangs(centerKey);
                return;
            }

            ingestor.ingestSectionsInternal(pos, result.centerChunk().getMinSection(),
                    result.centerChunk().getSections(), CreateTrackCompat.CurvedTrackData.EMPTY, false);
            ingestor.recordAndApplyOverhangs(pos.x, pos.z, result.neighborOverhangs());
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    /**
     * Captures a fast, thread-safe snapshot of a client chunk on the main thread (~30-50 us)
     * so full voxelization and LOD0..7 pyramid propagation can execute off-thread with zero FPS spikes.
     * Note: client chunks in MC 1.21.1 keep {@code isLightCorrect() == false}; gating light capture
     * on {@code isLightCorrect()} avoids ingesting uninitialized/all-zero upper {@link DataLayer}s
     * (which turn sunlit terrain black on unload) and lets {@code LodColumnIngestor} solve open-sky light cleanly.
     */
    @Nullable
    public static ChunkSnapshot snapshotChunk(ChunkAccess chunk, boolean fromRealClientChunk) {
        if (chunk == null || (fromRealClientChunk
                && chunk instanceof net.minecraft.world.level.chunk.LevelChunk lc && lc.isEmpty())) {
            return null;
        }
        LevelChunkSection[] src = chunk.getSections();
        LevelChunkSection[] copied = new LevelChunkSection[src.length];
        for (int i = 0; i < src.length; i++) {
            LevelChunkSection cs = src[i];
            if (cs != null && !cs.hasOnlyAir()) {
                copied[i] = new LevelChunkSection(cs.getStates().copy(), cs.getBiomes());
            }
        }
        CreateTrackCompat.CurvedTrackData curveData = CreateTrackCompat.CurvedTrackData.EMPTY;
        DataLayer[] skyLightSections = null;
        byte[][][] neighborBorderOpenSky = null;
        DataLayer[] blockLightSections = null;
        long[][][] neighborBorderOpaque = null;
        if (fromRealClientChunk && chunk instanceof net.minecraft.world.level.chunk.LevelChunk levelChunk) {
            curveData = CreateTrackCompat.extractCurvedTrackData(levelChunk);
            neighborBorderOpaque = captureNeighborBorderOpaque(levelChunk, copied);
            if (levelChunk.isLightCorrect()) {
                skyLightSections = captureLightSections(levelChunk, src.length, LightLayer.SKY);
                neighborBorderOpenSky = captureNeighborBorderOpenSky(levelChunk, copied);
                blockLightSections = captureLightSections(levelChunk, src.length, LightLayer.BLOCK);
            }
        }
        return new ChunkSnapshot(
                chunk.getPos(), chunk.getMinSection(), copied, curveData,
                skyLightSections, neighborBorderOpenSky, blockLightSections, neighborBorderOpaque
        );
    }

    @Nullable
    private static long[][][] captureNeighborBorderOpaque(
            net.minecraft.world.level.chunk.LevelChunk levelChunk,
            LevelChunkSection[] centerSections
    ) {
        var level = levelChunk.getLevel();
        if (level == null) {
            return null;
        }
        ChunkPos pos = levelChunk.getPos();
        int sectionCount = centerSections.length;
        int[] dxs = {1, -1, 0, 0};
        int[] dzs = {0, 0, 1, -1};
        long[][][] result = new long[4][][];
        boolean anyDir = false;
        for (int dir = 0; dir < 4; dir++) {
            ChunkAccess nChunk = level.getChunkSource().getChunkNow(pos.x + dxs[dir], pos.z + dzs[dir]);
            if (nChunk == null || (nChunk instanceof net.minecraft.world.level.chunk.LevelChunk nlc && nlc.isEmpty())) {
                continue;
            }
            LevelChunkSection[] nSecs = nChunk.getSections();
            long[][] dirSlices = new long[sectionCount][];
            int nFixed = (dir == 0 || dir == 2) ? 0 : 15;
            for (int i = 0; i < sectionCount; i++) {
                if (centerSections[i] == null) {
                    continue;
                }
                long[] bits = new long[4];
                LevelChunkSection nSec = (i < nSecs.length) ? nSecs[i] : null;
                if (nSec != null && !nSec.hasOnlyAir()) {
                    for (int y = 0; y < 16; y++) {
                        int yRow = y << 4;
                        for (int u = 0; u < 16; u++) {
                            int nx = (dir < 2) ? nFixed : u;
                            int nz = (dir < 2) ? u : nFixed;
                            BlockState ns = nSec.getBlockState(nx, y, nz);
                            if (!ns.isAir() && !ns.is(BlockTags.LEAVES)
                                    && ns.canOcclude() && BlockPalette.isFullBlockGeometry(ns)) {
                                int bit = yRow | u;
                                bits[bit >>> 6] |= (1L << (bit & 63));
                            }
                        }
                    }
                }
                dirSlices[i] = bits;
            }
            result[dir] = dirSlices;
            anyDir = true;
        }
        return anyDir ? result : null;
    }

    @Nullable
    private static byte[][][] captureNeighborBorderOpenSky(
            net.minecraft.world.level.chunk.LevelChunk levelChunk,
            LevelChunkSection[] centerSections
    ) {
        var level = levelChunk.getLevel();
        if (level == null || level.getLightEngine() == null) {
            return null;
        }
        LayerLightEventListener skyListener = level.getLightEngine().getLayerListener(LightLayer.SKY);
        if (skyListener == null) {
            return null;
        }
        ChunkPos pos = levelChunk.getPos();
        int minSy = levelChunk.getMinSection();
        int sectionCount = centerSections.length;
        int[] dxs = {1, -1, 0, 0};
        int[] dzs = {0, 0, 1, -1};
        byte[][][] result = new byte[4][][];
        boolean anyDir = false;
        for (int dir = 0; dir < 4; dir++) {
            int nCx = pos.x + dxs[dir];
            int nCz = pos.z + dzs[dir];
            ChunkAccess nChunk = level.getChunkSource().getChunkNow(nCx, nCz);
            if (nChunk == null) {
                continue;
            }
            LevelChunkSection[] nSecs = nChunk.getSections();
            byte[][] dirSlices = new byte[sectionCount][];
            boolean anySlice = false;
            int nFixed = (dir == 0 || dir == 2) ? 0 : 15;
            for (int i = 0; i < sectionCount; i++) {
                if (centerSections[i] == null) {
                    continue;
                }
                DataLayer nSky = skyListener.getDataLayerData(SectionPos.of(nCx, minSy + i, nCz));
                if (nSky == null) {
                    continue;
                }
                LevelChunkSection nSec = (i < nSecs.length) ? nSecs[i] : null;
                boolean nSecEmpty = (nSec == null || nSec.hasOnlyAir());
                byte[] slice = new byte[256];
                for (int y = 0; y < 16; y++) {
                    int yRow = y << 4;
                    for (int u = 0; u < 16; u++) {
                        int nx = (dir < 2) ? nFixed : u;
                        int nz = (dir < 2) ? u : nFixed;
                        boolean open = nSecEmpty || !nSec.getBlockState(nx, y, nz).canOcclude();
                        slice[yRow | u] = open ? (byte) Math.max(0, Math.min(15, nSky.get(nx, y, nz))) : (byte) -1;
                    }
                }
                dirSlices[i] = slice;
                anySlice = true;
            }
            if (anySlice) {
                result[dir] = dirSlices;
                anyDir = true;
            }
        }
        return anyDir ? result : null;
    }

    @Nullable
    private static DataLayer[] captureLightSections(
            net.minecraft.world.level.chunk.LevelChunk levelChunk,
            int sectionCount,
            LightLayer layer
    ) {
        var level = levelChunk.getLevel();
        if (level == null || level.getLightEngine() == null) {
            return null;
        }
        LayerLightEventListener listener = level.getLightEngine().getLayerListener(layer);
        if (listener == null) {
            return null;
        }
        DataLayer[] layers = new DataLayer[sectionCount];
        boolean any = false;
        ChunkPos pos = levelChunk.getPos();
        int minSy = levelChunk.getMinSection();
        for (int i = 0; i < sectionCount; i++) {
            DataLayer dl = listener.getDataLayerData(SectionPos.of(pos, minSy + i));
            if (dl != null) {
                layers[i] = dl.copy();
                any = true;
            }
        }
        return any ? layers : null;
    }

    public void ingestSnapshot(ChunkSnapshot snapshot, boolean fromRealClientChunk) {
        if (snapshot == null) {
            return;
        }
        lifecycleLock.readLock().lock();
        try {
            if (closed) return;
            ingestor.ingestSectionsInternal(
                    snapshot.pos(), snapshot.minSectionY(), snapshot.sections(),
                    snapshot.curveData(), fromRealClientChunk,
                    snapshot.skyLightSections(), snapshot.neighborBorderOpenSky(), snapshot.blockLightSections(),
                    snapshot.neighborBorderOpaque()
            );
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    public boolean ingestSnapshotIfEpoch(
            @Nullable ChunkSnapshot snapshot,
            boolean fromRealClientChunk,
            BooleanSupplier isStillValid
    ) {
        if (snapshot == null || !isStillValid.getAsBoolean()) {
            return false;
        }
        lifecycleLock.readLock().lock();
        try {
            if (closed || !isStillValid.getAsBoolean()) {
                return false;
            }
            ingestor.ingestSectionsInternal(
                    snapshot.pos(), snapshot.minSectionY(), snapshot.sections(),
                    snapshot.curveData(), fromRealClientChunk,
                    snapshot.skyLightSections(), snapshot.neighborBorderOpenSky(), snapshot.blockLightSections(),
                    snapshot.neighborBorderOpaque()
            );
            return true;
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    /**
     * Ingests a Minecraft ChunkAccess (ProtoChunk from Seedgen or LevelChunk from client)
     * into LOD level 0 and propagates 2x2x2 downsampling up the pyramid.
     */
    public void ingestChunk(ChunkAccess chunk, boolean fromRealClientChunk) {
        if (chunk == null || (fromRealClientChunk
                && chunk instanceof net.minecraft.world.level.chunk.LevelChunk lc && lc.isEmpty())) {
            return;
        }
        lifecycleLock.readLock().lock();
        try {
            if (closed) return;
            CreateTrackCompat.CurvedTrackData curveData = CreateTrackCompat.CurvedTrackData.EMPTY;
            DataLayer[] skyLightSections = null;
            byte[][][] neighborBorderOpenSky = null;
            DataLayer[] blockLightSections = null;
            long[][][] neighborBorderOpaque = null;
            if (fromRealClientChunk && chunk instanceof net.minecraft.world.level.chunk.LevelChunk levelChunk) {
                if (levelChunk.getLevel() != null) {
                    this.seaLevel = levelChunk.getLevel().getSeaLevel();
                }
                curveData = CreateTrackCompat.extractCurvedTrackData(levelChunk);
                neighborBorderOpaque = captureNeighborBorderOpaque(levelChunk, chunk.getSections());
                if (levelChunk.isLightCorrect()) {
                    skyLightSections = captureLightSections(levelChunk, chunk.getSections().length, LightLayer.SKY);
                    neighborBorderOpenSky = captureNeighborBorderOpenSky(levelChunk, chunk.getSections());
                    blockLightSections = captureLightSections(levelChunk, chunk.getSections().length, LightLayer.BLOCK);
                }
            }
            ingestor.ingestSectionsInternal(
                    chunk.getPos(), chunk.getMinSection(), chunk.getSections(),
                    curveData, fromRealClientChunk, skyLightSections, neighborBorderOpenSky, blockLightSections,
                    neighborBorderOpaque
            );
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    // Delegators preserved for existing unit tests invoking private methods via reflection
    private void propagateUpward(int childLevel, int childSx, int childSy, int childSz, LodSection childSection) {
        propagator.propagateUpward(childLevel, childSx, childSy, childSz, childSection);
    }

    void propagateSectionUpward(int childLevel, int childSx, int childSy, int childSz, LodSection childSection) {
        propagator.propagateUpward(childLevel, childSx, childSy, childSz, childSection);
    }

    private static int downsampleBoxArray(int[] childColors, int bx, int by, int bz, int dyCount) {
        return LodVoxelDownsampler.downsampleBoxArray(childColors, bx, by, bz, dyCount);
    }

    @Nullable
    public LodSection getSection(int level, int sx, int sy, int sz) {
        return sections.get(packKey(level, sx, sy, sz));
    }

    public LodSection getOrCreateSection(int level, int sx, int sy, int sz) {
        LodSection sec = sections.computeIfAbsent(packKey(level, sx, sy, sz), k -> new LodSection(getBrickPool(), level, sx, sy, sz));
        recordSectionSy(level, sx, sy, sz);
        return sec;
    }

    /**
     * Raycasts along the camera look vector through active LOD rings to identify the section under crosshair.
     */
    @Nullable
    public RaycastTarget raycastTarget(
            double camX, double camY, double camZ,
            double dirX, double dirY, double dirZ,
            double minDistBlocks, double maxDistBlocks
    ) {
        return raycastTarget(camX, camY, camZ, dirX, dirY, dirZ, minDistBlocks, maxDistBlocks, 1.0f);
    }

    @Nullable
    public RaycastTarget raycastTarget(
            double camX, double camY, double camZ,
            double dirX, double dirY, double dirZ,
            double minDistBlocks, double maxDistBlocks,
            float detailScale
    ) {
        lifecycleLock.readLock().lock();
        try {
            if (closed) {
                return null;
            }
            double len = Math.sqrt(dirX * dirX + dirY * dirY + dirZ * dirZ);
            if (len < 1e-6) {
                return null;
            }
            double invLen = 1.0 / len;
            double dx = dirX * invLen;
            double dy = dirY * invLen;
            double dz = dirZ * invLen;
            double scale = Math.max(0.1, detailScale);
            int minY = minWorldY.get();
            int maxY = maxWorldY.get();

            double t = Math.max(0.0, minDistBlocks);
            while (t <= maxDistBlocks) {
                double wx = camX + dx * t;
                double wy = camY + dy * t;
                double wz = camZ + dz * t;
                if (wy < minY || wy > maxY) {
                    t += 16.0;
                    continue;
                }
                double cheb = Math.max(Math.abs(wx - camX), Math.abs(wz - camZ));
                int level;
                if (cheb < 256.0 * scale) level = 0;
                else if (cheb < 640.0 * scale) level = 1;
                else if (cheb < 1408.0 * scale) level = 2;
                else if (cheb < 3072.0 * scale) level = 3;
                else if (cheb < 6656.0 * scale) level = 4;
                else if (cheb < 14336.0 * scale) level = 5;
                else if (cheb < 30720.0 * scale) level = 6;
                else level = 7;

                int sXZ = scaleXZ(level);
                int sY = scaleY(level);
                int vx = Math.floorDiv((int) Math.floor(wx), sXZ);
                int vy = Math.floorDiv((int) Math.floor(wy), sY);
                int vz = Math.floorDiv((int) Math.floor(wz), sXZ);
                int sx = Math.floorDiv(vx, 16);
                int sy = Math.floorDiv(vy, 16);
                int sz = Math.floorDiv(vz, 16);

                LodSection sec = sections.get(packKey(level, sx, sy, sz));
                if (sec != null && !sec.isEmpty()) {
                    int c = sec.get(vx & 15, vy & 15, vz & 15);
                    if (c != 0) {
                        return new RaycastTarget(level, sXZ, sx, sy, sz, t);
                    }
                }
                t += Math.max(1.0, sXZ * 0.75);
            }
            return null;
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    public record RaycastTarget(int lodLevel, int stepN, int sx, int sy, int sz, double distanceBlocks) {
    }

    @Nullable
    public LodSection getSection(long packedKey) {
        return sections.get(packedKey);
    }

    public Set<Long> drainDirtyMeshKeys(int maxCount) {
        if (dirtyMeshKeys.isEmpty() || maxCount <= 0) {
            if (dirtyMeshKeys.isEmpty()) {
                clearDirtyShellQueues();
            }
            return Set.of();
        }
        int centerX = this.priorityCenterChunkX;
        int centerZ = this.priorityCenterChunkZ;
        LodPyramidScratch ws = LodPyramidScratch.get();
        LongArrayList[] buckets = ws.dirtyBuckets;
        for (int i = 0; i < buckets.length; i++) {
            buckets[i].clear();
        }

        // Small dirty sets or center moves rebuild shell queues once; steady-state large backlogs drain in O(batch)
        if (dirtyBucketsNeedRebucket || dirtyMeshKeys.size() <= DIRTY_FAST_SCAN_THRESHOLD) {
            return drainDirtyMeshKeysExact(maxCount, centerX, centerZ, buckets, dirtyBucketsNeedRebucket);
        }

        Set<Long> drained = new java.util.LinkedHashSet<>(Math.min(maxCount, 64));
        int candidateCap = Math.max(maxCount * 4, DIRTY_FAST_SCAN_THRESHOLD);
        for (int b = 0; b < dirtyShellQueues.length && drained.size() < maxCount; b++) {
            ConcurrentLinkedQueue<Long> q = dirtyShellQueues[b];
            LongArrayList list = buckets[b];
            int need = maxCount - drained.size();
            Long boxed;
            while (list.size() < candidateCap && (boxed = q.poll()) != null) {
                long k = boxed;
                if (dirtyMeshKeys.contains(k)) {
                    list.add(k);
                }
            }
            if (list.isEmpty()) {
                continue;
            }
            if (list.size() > 1 && list.size() > need) {
                sortDirtyBucket(list, centerX, centerZ);
            }
            int i = 0;
            for (; i < list.size() && drained.size() < maxCount; i++) {
                long k = list.getLong(i);
                if (dirtyMeshKeys.remove(k)) {
                    drained.add(k);
                }
            }
            for (; i < list.size(); i++) {
                long k = list.getLong(i);
                if (dirtyMeshKeys.contains(k)) {
                    q.offer(k);
                }
            }
        }
        if (drained.isEmpty() && !dirtyMeshKeys.isEmpty()) {
            return drainDirtyMeshKeysExact(maxCount, centerX, centerZ, buckets, true);
        }
        return drained;
    }

    private Set<Long> drainDirtyMeshKeysExact(
            int maxCount,
            int centerX,
            int centerZ,
            LongArrayList[] buckets,
            boolean rebuildShellQueues
    ) {
        if (rebuildShellQueues) {
            clearDirtyShellQueues();
            this.dirtyBucketCenterX = centerX;
            this.dirtyBucketCenterZ = centerZ;
            this.dirtyBucketsNeedRebucket = false;
        }
        for (Long boxed : dirtyMeshKeys) {
            long k = boxed;
            int dist = columnAabbDistChunks(k, centerX, centerZ);
            buckets[dirtyShellIndex(dist)].add(k);
        }

        Set<Long> drained = new java.util.LinkedHashSet<>(Math.min(maxCount, 64));
        for (int b = 0; b < buckets.length; b++) {
            LongArrayList list = buckets[b];
            if (list.isEmpty()) {
                continue;
            }
            int need = maxCount - drained.size();
            if (need > 0 && list.size() > 1 && (list.size() <= DIRTY_FAST_SCAN_THRESHOLD || list.size() > need)) {
                sortDirtyBucket(list, centerX, centerZ);
            }
            int i = 0;
            for (; i < list.size() && drained.size() < maxCount; i++) {
                long k = list.getLong(i);
                if (dirtyMeshKeys.remove(k)) {
                    drained.add(k);
                }
            }
            if (rebuildShellQueues) {
                ConcurrentLinkedQueue<Long> q = dirtyShellQueues[b];
                for (; i < list.size(); i++) {
                    long k = list.getLong(i);
                    if (dirtyMeshKeys.contains(k)) {
                        q.offer(k);
                    }
                }
            }
            if (!rebuildShellQueues && drained.size() >= maxCount) {
                break;
            }
        }
        return drained;
    }

    private void clearDirtyShellQueues() {
        for (int i = 0; i < dirtyShellQueues.length; i++) {
            dirtyShellQueues[i].clear();
        }
    }

    private static void sortDirtyBucket(LongArrayList list, int centerX, int centerZ) {
        list.sort((a, c) -> {
            int la = unpackLevel(a);
            int lc = unpackLevel(c);
            int da = columnAabbDistChunks(a, centerX, centerZ);
            int dc = columnAabbDistChunks(c, centerX, centerZ);
            int cmp = Integer.compare(da >> 2, dc >> 2);
            if (cmp != 0) return cmp;
            // Within the same shell, prioritize covering coarse parents (LOD7->4) before fine LOD0 flood
            cmp = Integer.compare((la >= 3 && da <= 16) ? -la : la, (lc >= 3 && dc <= 16) ? -lc : lc);
            if (cmp != 0) return cmp;
            cmp = Integer.compare(da, dc);
            if (cmp != 0) return cmp;
            cmp = Integer.compare(la, lc);
            if (cmp != 0) return cmp;
            cmp = Integer.compare(unpackSx(a), unpackSx(c));
            if (cmp != 0) return cmp;
            cmp = Integer.compare(unpackSz(a), unpackSz(c));
            return cmp != 0 ? cmp : Integer.compare(unpackSy(a), unpackSy(c));
        });
    }

    private static int columnAabbDistChunks(long packedKey, int refChunkX, int refChunkZ) {
        int scale = 1 << unpackLevel(packedKey);
        int minChX = unpackSx(packedKey) * scale;
        int minChZ = unpackSz(packedKey) * scale;
        int dx = (refChunkX < minChX) ? (minChX - refChunkX)
                : ((refChunkX >= minChX + scale) ? (refChunkX - (minChX + scale - 1)) : 0);
        int dz = (refChunkZ < minChZ) ? (minChZ - refChunkZ)
                : ((refChunkZ >= minChZ + scale) ? (refChunkZ - (minChZ + scale - 1)) : 0);
        return Math.max(dx, dz);
    }

    public int getSectionCount() {
        return sections.size();
    }

    public int getDirtyMeshCount() {
        return dirtyMeshKeys.size();
    }

    public int getDirtyDiskCount() {
        return dirtyDiskColumns.size();
    }

    /**
     * Converts up to {@code maxToCommit} off-budget {@code DenseStaging} LOD0 sections into compact
     * off-heap SVDAG bricks so Java heap arrays are never retained into Old Gen during mesher backlogs.
     */
    public int commitExcessDenseStaging(int maxToCommit) {
        if (closed || maxToCommit <= 0) {
            return 0;
        }
        int committed = 0;
        for (LodSection sec : sections.values()) {
            if (committed >= maxToCommit) {
                break;
            }
            if (sec.hasDenseStaging() && !sec.isClosed() && sec.commitDenseToSvdag()) {
                committed++;
            }
        }
        return committed;
    }

    /**
     * Tries to load a previously cached LOD column from LZ4 disk storage.
     * Returns true if found and loaded into RAM + queued for meshing.
     */
    public boolean tryLoadColumnFromDisk(int lodLevel, int sx, int sz) {
        lifecycleLock.readLock().lock();
        try {
            if (closed) {
                return false;
            }
            LodRegionStorage regionStorage = this.storage;
            if (regionStorage == null || !regionStorage.hasColumn(lodLevel, sx, sz)) {
                return false;
            }
            LodRegionStorage.LoadedColumn loadedCol = regionStorage.loadColumnWithMeta(lodLevel, sx, sz, getBrickPool());
            if (loadedCol == null || loadedCol.sections().isEmpty()) {
                return false;
            }
            List<LodSection> loaded = loadedCol.sections();
            List<LodSection> activeSections = new ArrayList<>(loaded.size());
            int loadedMinSy = Integer.MAX_VALUE;
            int loadedMaxSy = Integer.MIN_VALUE;
            for (LodSection sec : loaded) {
                sec.clearDirtyDisk();
                if (sec.sy < loadedMinSy) loadedMinSy = sec.sy;
                if (sec.sy > loadedMaxSy) loadedMaxSy = sec.sy;
                long key = packKey(sec.lodLevel, sec.sx, sec.sy, sec.sz);
                LodSection existing = sections.putIfAbsent(key, sec);
                if (existing != null) {
                    if (sec.lodLevel > 0) {
                        int[] diskColors;
                        long[] diskUvs;
                        int[] diskSubBoxes;
                        boolean diskHasSky;
                        boolean diskHasBlockLight;
                        byte[] diskSky = null;
                        byte[] diskBlockLight = null;
                        synchronized (sec) {
                            diskColors = sec.exportColorsForDisk();
                            diskUvs = sec.exportUvsForDisk();
                            diskSubBoxes = sec.exportSubBoxesForDisk();
                            diskHasSky = sec.hasSkyLights();
                            if (diskHasSky) {
                                diskSky = new byte[LodSection.VOLUME];
                                sec.extractSkyLightsToScratch(diskSky);
                            }
                            diskHasBlockLight = sec.hasBlockLights();
                            if (diskHasBlockLight) {
                                diskBlockLight = new byte[LodSection.VOLUME];
                                sec.extractBlockLightsToScratch(diskBlockLight);
                            }
                        }
                        boolean changed;
                        synchronized (existing) {
                            boolean prevDirtyDisk = existing.isDirtyDisk();
                            changed = existing.fillCoarseColumns(diskColors, diskUvs, diskSubBoxes);
                            if (existing.getRefinedColCount() < 256) {
                                if (diskHasSky && diskSky != null) {
                                    if (existing.getRefinedColCount() == 0 && !existing.hasSkyLights()) {
                                        existing.setSkyLightGrid(diskSky);
                                        changed = true;
                                    } else {
                                        byte[] mergedSky = new byte[LodSection.VOLUME];
                                        if (existing.hasSkyLights()) {
                                            existing.extractSkyLightsToScratch(mergedSky);
                                        } else {
                                            Arrays.fill(mergedSky, (byte) 15);
                                        }
                                        boolean skyChanged = false;
                                        for (int z = 0; z < LodSection.SIZE; z++) {
                                            for (int x = 0; x < LodSection.SIZE; x++) {
                                                if (existing.isColumnRefined(x, z)) {
                                                    continue;
                                                }
                                                for (int y = 0; y < LodSection.SIZE; y++) {
                                                    int idx = LodSection.index(x, y, z);
                                                    if (mergedSky[idx] != diskSky[idx]) {
                                                        mergedSky[idx] = diskSky[idx];
                                                        skyChanged = true;
                                                    }
                                                }
                                            }
                                        }
                                        if (skyChanged) {
                                            existing.setSkyLightGrid(mergedSky);
                                            changed = true;
                                        }
                                    }
                                }
                                if (diskHasBlockLight && diskBlockLight != null) {
                                    if (existing.getRefinedColCount() == 0 && !existing.hasBlockLights()) {
                                        if (existing.updateBlockLightGrid(diskBlockLight)) {
                                            changed = true;
                                        }
                                    } else {
                                        byte[] mergedBl = new byte[LodSection.VOLUME];
                                        if (existing.hasBlockLights()) {
                                            existing.extractBlockLightsToScratch(mergedBl);
                                        }
                                        boolean blChanged = false;
                                        for (int z = 0; z < LodSection.SIZE; z++) {
                                            for (int x = 0; x < LodSection.SIZE; x++) {
                                                if (existing.isColumnRefined(x, z)) {
                                                    continue;
                                                }
                                                for (int y = 0; y < LodSection.SIZE; y++) {
                                                    int idx = LodSection.index(x, y, z);
                                                    if (mergedBl[idx] != diskBlockLight[idx]) {
                                                        mergedBl[idx] = diskBlockLight[idx];
                                                        blChanged = true;
                                                    }
                                                }
                                            }
                                        }
                                        if (blChanged && existing.updateBlockLightGrid(mergedBl)) {
                                            changed = true;
                                        }
                                    }
                                }
                            }
                            if (!prevDirtyDisk && changed) {
                                existing.clearDirtyDisk();
                            }
                        }
                        if (changed) {
                            markSectionMeshDirty(key);
                            markNeighborMeshesDirty(sec.lodLevel, sec.sx, sec.sy, sec.sz);
                        }
                    }
                    activeSections.add(existing);
                    sec.close();
                    continue;
                }
                activeSections.add(sec);
                recordSectionSy(sec.lodLevel, sec.sx, sec.sy, sec.sz);
                if (!sec.isEmpty()) {
                    markSectionMeshDirty(key);
                }
                markNeighborMeshesDirty(sec.lodLevel, sec.sx, sec.sy, sec.sz);
            }
            if (loadedMinSy <= loadedMaxSy) {
                boolean propagateUp = (lodLevel == 0);
                propagateBlockLightForColumn(lodLevel, sx, sz, loadedMinSy, loadedMaxSy, propagateUp);
            }
            if (lodLevel == 0) {
                long centerKey = ChunkPos.asLong(sx, sz);
                if (loadedCol.originFlags() == LodSection.ORIGIN_AUTHORED) {
                    authoredChunks.add(centerKey);
                }
                int psx = Math.floorDiv(sx, 2);
                int psz = Math.floorDiv(sz, 2);
                if (!hasRefinedQuadrant(1, psx, psz, sx, sz)) {
                    for (LodSection sec : activeSections) {
                        if (!sec.isEmpty() || sec.hasBlockLights()) {
                            propagator.propagateUpward(0, sx, sec.sy, sz, sec);
                        }
                    }
                }
                ingestor.applyPendingOnLoadedChunk(sx, sz);
            } else if (lodLevel < MAX_LOD_LEVEL) {
                int pLevel = lodLevel + 1;
                int psx = Math.floorDiv(sx, 2);
                int psz = Math.floorDiv(sz, 2);
                if (!hasQuadrantContent(pLevel, psx, psz, sx, sz)) {
                    for (LodSection sec : activeSections) {
                        if (!sec.isEmpty() || sec.hasBlockLights()) {
                            propagator.propagateCoarseUpward(lodLevel, sx, sec.sy, sz, sec);
                        }
                    }
                }
            }
            return true;
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    /**
     * Flushes up to maxColumns dirty columns to LZ4 disk storage.
     */
    public void flushDirtyBatch(int maxColumns) {
        flushColumns(maxColumns);
    }

    /**
     * Evicts clean (already saved) lod0 sections far from the player to keep RAM low.
     * Keeps authoredChunks intact so previously carved/explored chunks never revert to raw seedgen.
     */
    public it.unimi.dsi.fastutil.longs.LongOpenHashSet evictDistantLod0(int playerChunkX, int playerChunkZ, int keepRadiusChunks) {
        return evictDistantFineLods(playerChunkX, playerChunkZ, keepRadiusChunks);
    }

    /**
     * Evicts clean (already saved) fine LOD columns (LOD0..LOD3) atomically beyond their dynamic ring radius
     * from both CPU RAM and queues them for GPU VRAM reclamation, leaving outer coarse LODs intact.
     */
    public it.unimi.dsi.fastutil.longs.LongOpenHashSet evictDistantFineLods(int playerChunkX, int playerChunkZ, int lod0KeepChunks) {
        return evictDistantFineLods(playerChunkX, playerChunkZ, lod0KeepChunks, false);
    }

    /**
     * Evicts clean (already saved) fine LOD columns (LOD0..LOD3) atomically beyond their dynamic ring radius
     * from both CPU RAM and queues them for GPU VRAM reclamation, leaving outer coarse LODs intact.
     */
    public it.unimi.dsi.fastutil.longs.LongOpenHashSet evictDistantFineLods(
            int playerChunkX, int playerChunkZ, int lod0KeepChunks, boolean requireCleanParent) {
        return evictDistantFineLods(playerChunkX, playerChunkZ, lod0KeepChunks, requireCleanParent, null);
    }

    /**
     * Evicts clean (already saved) fine LOD columns (LOD0..LOD3) atomically beyond their dynamic ring radius
     * from both CPU RAM and queues them for GPU VRAM reclamation, leaving outer coarse LODs intact.
     * When {@code isParentGpuReady} is supplied, fine children are never evicted until their covering
     * parent column is confirmed uploaded and ready in {@code LodGpuArena}.
     */
    public it.unimi.dsi.fastutil.longs.LongOpenHashSet evictDistantFineLods(
            int playerChunkX,
            int playerChunkZ,
            int lod0KeepChunks,
            boolean requireCleanParent,
            @Nullable java.util.function.LongPredicate isParentGpuReady) {
        return evictDistantFineLods(
                playerChunkX, playerChunkZ, lod0KeepChunks, requireCleanParent, isParentGpuReady,
                0.0, 96.0, 0, 0, 0);
    }

    /**
     * Stage 8 overload: shrinks fine LOD keep radii beneath high-altitude cameras while pinning
     * any active Spyglass/Zoom focus hotspot against premature eviction.
     */
    public it.unimi.dsi.fastutil.longs.LongOpenHashSet evictDistantFineLods(
            int playerChunkX,
            int playerChunkZ,
            int lod0KeepChunks,
            boolean requireCleanParent,
            @Nullable java.util.function.LongPredicate isParentGpuReady,
            double altitudeAboveGround,
            double altitudeThreshold,
            int focusChunkX,
            int focusChunkZ,
            int focusKeepChunks) {
        return evictDistantFineLods(
                playerChunkX, playerChunkZ, lod0KeepChunks, requireCleanParent, isParentGpuReady,
                altitudeAboveGround, altitudeThreshold, focusChunkX, focusChunkZ, focusKeepChunks, 1.0f);
    }

    public it.unimi.dsi.fastutil.longs.LongOpenHashSet evictDistantFineLods(
            int playerChunkX,
            int playerChunkZ,
            int lod0KeepChunks,
            boolean requireCleanParent,
            @Nullable java.util.function.LongPredicate isParentGpuReady,
            double altitudeAboveGround,
            double altitudeThreshold,
            int focusChunkX,
            int focusChunkZ,
            int focusKeepChunks,
            float detailScale) {
        lifecycleLock.readLock().lock();
        try {
            if (closed) {
                return new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
            }
            return evictDistantFineLodsLocked(
                    playerChunkX, playerChunkZ, lod0KeepChunks, requireCleanParent, isParentGpuReady,
                    altitudeAboveGround, altitudeThreshold, focusChunkX, focusChunkZ, focusKeepChunks, detailScale);
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    public static int[] computeFineKeepRadii(
            int lod0KeepChunks,
            double altitudeAboveGround,
            double altitudeThreshold,
            float detailScale
    ) {
        float safeDetailScale = Math.max(0.1f, detailScale);
        int baseKeep0 = LodDetailPreset.scaleRadiusChunks(36, safeDetailScale, 12);
        int keep0 = Math.max(lod0KeepChunks, baseKeep0);
        int keep1 = Math.max(keep0 + 16, LodDetailPreset.scaleRadiusChunks(60, safeDetailScale, 24));
        int keep2 = Math.max(keep1 + 24, LodDetailPreset.scaleRadiusChunks(112, safeDetailScale, 48));
        int keep3 = Math.max(keep2 + 32, LodDetailPreset.scaleRadiusChunks(192, safeDetailScale, 80));
        if (altitudeAboveGround > altitudeThreshold) {
            double excess = altitudeAboveGround - altitudeThreshold;
            double shrink = 1.0 / (1.0 + excess / 140.0);
            keep0 = Math.max(6, (int) Math.round(keep0 * shrink));
            keep1 = Math.max(16, (int) Math.round(keep1 * Math.max(0.28, shrink)));
        }
        return new int[]{keep0, keep1, keep2, keep3};
    }

    private it.unimi.dsi.fastutil.longs.LongOpenHashSet evictDistantFineLodsLocked(
            int playerChunkX,
            int playerChunkZ,
            int lod0KeepChunks,
            boolean requireCleanParent,
            @Nullable java.util.function.LongPredicate isParentGpuReady,
            double altitudeAboveGround,
            double altitudeThreshold,
            int focusChunkX,
            int focusChunkZ,
            int focusKeepChunks,
            float detailScale) {
        it.unimi.dsi.fastutil.longs.LongOpenHashSet evictedColumns = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        int[] keepRadiusByLevel = computeFineKeepRadii(
                lod0KeepChunks, altitudeAboveGround, altitudeThreshold, detailScale);
        Map<Long, List<LodSection>> candidateCols = new HashMap<>();
        it.unimi.dsi.fastutil.longs.LongOpenHashSet blockedCols = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();

        for (LodSection sec : sections.values()) {
            if (sec.lodLevel > 3) {
                continue;
            }
            long colKey = packKey(sec.lodLevel, sec.sx, 0, sec.sz);
            if (blockedCols.contains(colKey)) {
                continue;
            }
            int scale = 1 << sec.lodLevel;
            int centerChunkX = sec.sx * scale + (scale >> 1);
            int centerChunkZ = sec.sz * scale + (scale >> 1);
            int dist = Math.max(Math.abs(centerChunkX - playerChunkX), Math.abs(centerChunkZ - playerChunkZ));
            int pinExtra = (sec.lodLevel == 0) ? 5 : ((sec.lodLevel == 1) ? 9 : 14);
            boolean pinnedFocus = focusKeepChunks > 0 && sec.lodLevel <= 2
                    && Math.max(Math.abs(centerChunkX - focusChunkX), Math.abs(centerChunkZ - focusChunkZ))
                            <= (focusKeepChunks + pinExtra + scale);
            long secKey = packKey(sec.lodLevel, sec.sx, sec.sy, sec.sz);
            if (pinnedFocus || dist <= keepRadiusByLevel[sec.lodLevel]
                    || sec.isDirtyDisk() || sec.isDirtyMesh()
                    || isSectionMeshInFlight(colKey, secKey, sec)) {
                blockedCols.add(colKey);
                candidateCols.remove(colKey);
                continue;
            }
            candidateCols.computeIfAbsent(colKey, k -> new ArrayList<>(8)).add(sec);
        }

        for (Map.Entry<Long, List<LodSection>> entry : candidateCols.entrySet()) {
            long colKey = entry.getKey();
            if (blockedCols.contains(colKey)) {
                continue;
            }
            List<LodSection> colSections = entry.getValue();
            if (!isColumnReadyForEviction(colKey, colSections, true)) {
                continue;
            }
            boolean hasAnyNonEmpty = false;
            for (LodSection sec : colSections) {
                if (!sec.isEmpty()) {
                    hasAnyNonEmpty = true;
                    break;
                }
            }
            int level = unpackLevel(colKey);
            int colSx = unpackSx(colKey);
            int colSz = unpackSz(colKey);
            int pLevel = level + 1;
            int psx = Math.floorDiv(colSx, 2);
            int psz = Math.floorDiv(colSz, 2);
            if (hasAnyNonEmpty) {
                boolean parentCovered = (level == 0)
                        ? hasRefinedQuadrant(pLevel, psx, psz, colSx, colSz)
                        : hasQuadrantContent(pLevel, psx, psz, colSx, colSz);
                if (!parentCovered) {
                    // Ensure this child's exact quadrant exists in coarse parent before reclaiming fine LOD0..3 RAM/VRAM
                    for (LodSection sec : colSections) {
                        if (!sec.isEmpty()) {
                            if (level == 0) {
                                propagator.propagateUpward(0, colSx, sec.sy, colSz, sec);
                            } else {
                                propagator.propagateCoarseUpward(level, colSx, sec.sy, colSz, sec);
                            }
                        }
                    }
                    if (requireCleanParent) {
                        continue;
                    }
                } else if (requireCleanParent && hasAnyDirtyMeshSection(pLevel, psx, psz)) {
                    // Wait for updated parent mesh to be drained/meshed before evicting child from GPU
                    continue;
                }
                if (isParentGpuReady != null && !isParentGpuReady.test(packKey(pLevel, psx, 0, psz))) {
                    // Stage 6.4: never evict fine children until coarse parent is confirmed GPU-ready
                    continue;
                }
            }
            if (!isColumnReadyForEviction(colKey, colSections, true)) {
                continue;
            }
            if (evictColumnSectionsAtomically(colKey, colSections, false)) {
                evictedColumns.add(colKey);
                if (level == 0) {
                    long chunkKey = ChunkPos.asLong(colSx, colSz);
                    ingestor.onChunkEvicted(chunkKey);
                    // Allow evicted real chunks to be regenerated by Seedgen if player returns later
                    authoredChunks.remove(chunkKey);
                }
            }
        }
        return evictedColumns;
    }

    /**
     * Evicts any clean (flushed to disk) columns across ALL LOD levels (LOD0..LOD7) whose closest chunk
     * edge lies strictly beyond {@code maxRenderChunks + max(16, scale)}. Prevents unbounded RAM/VRAM
     * and {@code SpiralChunkQueue.knownTasks} growth during 500+ chunk journeys.
     */
    public it.unimi.dsi.fastutil.longs.LongOpenHashSet evictBeyondRenderDistance(
            int playerChunkX,
            int playerChunkZ,
            int maxRenderChunks
    ) {
        lifecycleLock.readLock().lock();
        try {
            if (closed || maxRenderChunks <= 0) {
                return new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
            }
            it.unimi.dsi.fastutil.longs.LongOpenHashSet evictedColumns = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
            Map<Long, List<LodSection>> candidateCols = new HashMap<>();
            it.unimi.dsi.fastutil.longs.LongOpenHashSet blockedCols = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();

            for (LodSection sec : sections.values()) {
                long colKey = packKey(sec.lodLevel, sec.sx, 0, sec.sz);
                if (blockedCols.contains(colKey)) {
                    continue;
                }
                int scale = 1 << sec.lodLevel;
                int minChX = sec.sx * scale;
                int maxChX = minChX + scale - 1;
                int minChZ = sec.sz * scale;
                int maxChZ = minChZ + scale - 1;
                int dx = (playerChunkX < minChX) ? (minChX - playerChunkX) : ((playerChunkX > maxChX) ? (playerChunkX - maxChX) : 0);
                int dz = (playerChunkZ < minChZ) ? (minChZ - playerChunkZ) : ((playerChunkZ > maxChZ) ? (playerChunkZ - maxChZ) : 0);
                int dist = Math.max(dx, dz);
                int evictThreshold = maxRenderChunks + Math.max(24, scale);
                long secKey = packKey(sec.lodLevel, sec.sx, sec.sy, sec.sz);
                if (dist <= evictThreshold || sec.isDirtyDisk() || isSectionMeshInFlight(colKey, secKey, sec)) {
                    blockedCols.add(colKey);
                    candidateCols.remove(colKey);
                    continue;
                }
                candidateCols.computeIfAbsent(colKey, k -> new ArrayList<>(8)).add(sec);
            }

            for (Map.Entry<Long, List<LodSection>> entry : candidateCols.entrySet()) {
                long colKey = entry.getKey();
                if (blockedCols.contains(colKey)) {
                    continue;
                }
                List<LodSection> colSections = entry.getValue();
                if (!isColumnReadyForEviction(colKey, colSections, false)) {
                    continue;
                }
                boolean anyInFlight = false;
                for (LodSection sec : colSections) {
                    long secKey = packKey(sec.lodLevel, sec.sx, sec.sy, sec.sz);
                    if (isSectionMeshInFlight(colKey, secKey, sec)) {
                        anyInFlight = true;
                        break;
                    }
                }
                if (anyInFlight) {
                    continue;
                }
                if (evictColumnSectionsAtomically(colKey, colSections, true)) {
                    evictedColumns.add(colKey);
                    if (unpackLevel(colKey) == 0) {
                        long chunkKey = ChunkPos.asLong(unpackSx(colKey), unpackSz(colKey));
                        ingestor.onChunkEvicted(chunkKey);
                        authoredChunks.remove(chunkKey);
                    }
                }
            }
            return evictedColumns;
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    @Nullable
    public int[] sampleColumnSurfaceYRange(int level, int sx, int sz) {
        long packed = sampleColumnSurfaceYRangePacked(level, sx, sz);
        if (packed == Long.MIN_VALUE) {
            return null;
        }
        return new int[]{(int) (packed >> 32), (int) packed};
    }

    public long sampleColumnSurfaceYRangePacked(int level, int sx, int sz) {
        Long bounds = colSyBounds.get(packKey(level, sx, 0, sz));
        if (bounds == null) {
            return Long.MIN_VALUE;
        }
        int scaleY = scaleY(level);
        int secBlocksY = 16 * scaleY;
        int minSy = unpackMinSy(bounds);
        int maxSy = unpackMaxSy(bounds);
        int foundMin = Integer.MAX_VALUE;
        int foundMax = Integer.MIN_VALUE;
        for (int sy = minSy; sy <= maxSy; sy++) {
            LodSection sec = sections.get(packKey(level, sx, sy, sz));
            if (sec != null && !sec.isEmpty()) {
                int y0 = sy * secBlocksY;
                int y1 = y0 + secBlocksY;
                if (y0 < foundMin) foundMin = y0;
                if (y1 > foundMax) foundMax = y1;
            }
        }
        if (foundMin > foundMax) {
            return Long.MIN_VALUE;
        }
        return ((long) foundMin << 32) | (foundMax & 0xFFFFFFFFL);
    }

    /**
     * Fast lock-free top solid terrain Y lookup across LOD levels [minLevel..maxLevel] for heightfield shadow clipmaps.
     * Returns {@code Float.NEGATIVE_INFINITY} when no column covers {@code (wx, wz)}.
     */
    public float sampleTopHeightAtWorldXZ(int minLevel, int maxLevel, int wx, int wz) {
        lifecycleLock.readLock().lock();
        try {
            if (closed) {
                return Float.NEGATIVE_INFINITY;
            }
            for (int level = minLevel; level <= maxLevel; level++) {
                int sXZ = scaleXZ(level);
                int sY = scaleY(level);
                int spanXZ = 16 * sXZ;
                int sx = Math.floorDiv(wx, spanXZ);
                int sz = Math.floorDiv(wz, spanXZ);
                Long bounds = colSyBounds.get(packKey(level, sx, 0, sz));
                if (bounds == null) {
                    continue;
                }
                int lx = Math.floorDiv(Math.floorMod(wx, spanXZ), sXZ);
                int lz = Math.floorDiv(Math.floorMod(wz, spanXZ), sXZ);
                int minSy = unpackMinSy(bounds);
                int maxSy = unpackMaxSy(bounds);
                for (int sy = maxSy; sy >= minSy; sy--) {
                    LodSection sec = sections.get(packKey(level, sx, sy, sz));
                    if (sec == null || sec.isEmpty()) {
                        continue;
                    }
                    int ly = sec.findColumnTopSolidY(lx, lz);
                    if (ly >= 0) {
                        return (sy * 16 + ly + 1) * (float) sY;
                    }
                }
            }
            return Float.NEGATIVE_INFINITY;
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    /**
     * Bulk heightmap extraction for a single column (level, sx, sz) decoding each section at most once
     * into caller scratch instead of scanning per pixel. Returns true if at least 1 cell was populated.
     */
    public boolean extractColumnHeightmap256(int level, int sx, int sz, float[] out256) {
        Arrays.fill(out256, Float.NEGATIVE_INFINITY);
        lifecycleLock.readLock().lock();
        try {
            if (closed) {
                return false;
            }
            Long bounds = colSyBounds.get(packKey(level, sx, 0, sz));
            if (bounds == null) {
                return false;
            }
            int sY = scaleY(level);
            int minSy = unpackMinSy(bounds);
            int maxSy = unpackMaxSy(bounds);
            LodPyramidScratch ws = LodPyramidScratch.get();
            int[] colors = ws.secColors;
            long[] uvs = ws.secUvs;
            int remaining = 256;

            for (int sy = maxSy; sy >= minSy && remaining > 0; sy--) {
                LodSection sec = sections.get(packKey(level, sx, sy, sz));
                if (sec == null || sec.isEmpty()) {
                    continue;
                }
                synchronized (sec) {
                    sec.extractToScratch(colors, uvs, null, null);
                }
                int baseVoxelY = sy * 16;
                for (int lz = 0; lz < 16; lz++) {
                    int colOff = lz << 4;
                    for (int lx = 0; lx < 16; lx++) {
                        int colIdx = colOff | lx;
                        if (out256[colIdx] != Float.NEGATIVE_INFINITY) {
                            continue;
                        }
                        for (int ly = 15; ly >= 0; ly--) {
                            int c = colors[LodSection.index(lx, ly, lz)];
                            if (c == 0) {
                                continue;
                            }
                            if (c == LodSection.SOLID_INTERIOR_SENTINEL) {
                                out256[colIdx] = (baseVoxelY + ly + 1) * (float) sY;
                                remaining--;
                                break;
                            }
                            int tag = (c >>> 24) & 0xFF;
                            if (tag != LodSection.TAG_CROSS && tag != LodSection.TAG_WATER && tag != LodSection.TAG_FOLIAGE_OPAQUE) {
                                out256[colIdx] = (baseVoxelY + ly + 1) * (float) sY;
                                remaining--;
                                break;
                            }
                        }
                    }
                }
            }
            return remaining < 256;
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    private boolean hasRefinedQuadrant(int parentLevel, int psx, int psz, int childSx, int childSz) {
        Long bounds = colSyBounds.get(packKey(parentLevel, psx, 0, psz));
        if (bounds == null) {
            return false;
        }
        int octX = Math.floorMod(childSx, 2) * 8;
        int octZ = Math.floorMod(childSz, 2) * 8;
        int minSy = unpackMinSy(bounds);
        int maxSy = unpackMaxSy(bounds);
        for (int sy = minSy; sy <= maxSy; sy++) {
            LodSection sec = sections.get(packKey(parentLevel, psx, sy, psz));
            if (sec == null || sec.isEmpty()) {
                continue;
            }
            // Check 4 sample columns across this 8x8 quadrant for prior refinement
            if (sec.isColumnRefined(octX + 1, octZ + 1) || sec.isColumnRefined(octX + 6, octZ + 6)) {
                return true;
            }
        }
        return false;
    }

    public boolean hasQuadrantContent(int parentLevel, int psx, int psz, int childSx, int childSz) {
        Long bounds = colSyBounds.get(packKey(parentLevel, psx, 0, psz));
        if (bounds == null) {
            return false;
        }
        int octX = Math.floorMod(childSx, 2) * 8;
        int octZ = Math.floorMod(childSz, 2) * 8;
        int minSy = unpackMinSy(bounds);
        int maxSy = unpackMaxSy(bounds);
        for (int sy = minSy; sy <= maxSy; sy++) {
            LodSection sec = sections.get(packKey(parentLevel, psx, sy, psz));
            if (sec != null && !sec.isEmpty() && sec.hasQuadrantContent(octX, octZ)) {
                return true;
            }
        }
        return false;
    }

    public boolean hasAllFourQuadrantsContent(int level, int sx, int sz) {
        if (level == 0) {
            return hasAnyNonEmptySection(0, sx, sz);
        }
        Long bounds = colSyBounds.get(packKey(level, sx, 0, sz));
        if (bounds == null) {
            return false;
        }
        int quadMask = 0;
        int minSy = unpackMinSy(bounds);
        int maxSy = unpackMaxSy(bounds);
        for (int sy = minSy; sy <= maxSy && quadMask != 0xF; sy++) {
            LodSection sec = sections.get(packKey(level, sx, sy, sz));
            if (sec == null || sec.isEmpty()) {
                continue;
            }
            if ((quadMask & 1) == 0 && sec.hasQuadrantContent(0, 0)) quadMask |= 1;
            if ((quadMask & 2) == 0 && sec.hasQuadrantContent(8, 0)) quadMask |= 2;
            if ((quadMask & 4) == 0 && sec.hasQuadrantContent(0, 8)) quadMask |= 4;
            if ((quadMask & 8) == 0 && sec.hasQuadrantContent(8, 8)) quadMask |= 8;
        }
        return quadMask == 0xF;
    }

    private boolean hasAnyDirtyMeshSection(int level, int sx, int sz) {
        Long bounds = colSyBounds.get(packKey(level, sx, 0, sz));
        if (bounds == null) {
            return false;
        }
        int minSy = unpackMinSy(bounds);
        int maxSy = unpackMaxSy(bounds);
        for (int sy = minSy; sy <= maxSy; sy++) {
            LodSection sec = sections.get(packKey(level, sx, sy, sz));
            if (sec != null && sec.isDirtyMesh()) {
                return true;
            }
        }
        return false;
    }

    public int drainGpuEvictions(int maxCount, LongConsumer consumer) {
        int count = 0;
        while (count < maxCount) {
            Long key = pendingGpuEvictions.poll();
            if (key == null) {
                break;
            }
            consumer.accept(key);
            count++;
        }
        return count;
    }

    /**
     * Flushes all dirty columns to LZ4-compressed column storage on disk.
     */
    public void flushDirtyToDisk() {
        flushColumns(Integer.MAX_VALUE);
    }

    private void flushColumns(int maxColumns) {
        lifecycleLock.readLock().lock();
        try {
            if (closed) {
                return;
            }
            LodRegionStorage regionStorage = this.storage;
            if (regionStorage == null) {
                return;
            }
            java.util.LinkedHashSet<Long> colKeys = new java.util.LinkedHashSet<>();
            while (colKeys.size() < maxColumns) {
                Long queued = dirtyDiskQueue.poll();
                if (queued == null) {
                    break;
                }
                if (dirtyDiskColumns.remove(queued)) {
                    colKeys.add(queued);
                }
            }
            if (colKeys.size() < maxColumns) {
                for (Long colKey : dirtyDiskColumns) {
                    if (colKeys.size() >= maxColumns) {
                        break;
                    }
                    if (dirtyDiskColumns.remove(colKey)) {
                        colKeys.add(colKey);
                    }
                }
            }
            long nowMs = System.currentTimeMillis();
            if (maxColumns == Integer.MAX_VALUE
                    || (colKeys.isEmpty() && (nowMs - lastFallbackDirtyScanMs) >= 30_000L)) {
                lastFallbackDirtyScanMs = nowMs;
                for (LodSection section : sections.values()) {
                    if (section.isDirtyDisk()) {
                        long colKey = packKey(section.lodLevel, section.sx, 0, section.sz);
                        dirtyDiskColumns.remove(colKey);
                        colKeys.add(colKey);
                        if (colKeys.size() >= maxColumns) {
                            break;
                        }
                    }
                }
            }
            for (Long colKey : colKeys) {
                int level = unpackLevel(colKey);
                int sx = unpackSx(colKey);
                int sz = unpackSz(colKey);
                List<LodSection> colSections = new ArrayList<>();
                boolean columnPresentInRam = false;
                Long bounds = colSyBounds.get(colKey);
                if (bounds != null) {
                    int minSy = unpackMinSy(bounds);
                    int maxSy = unpackMaxSy(bounds);
                    for (int sy = minSy; sy <= maxSy; sy++) {
                        LodSection sec = sections.get(packKey(level, sx, sy, sz));
                        if (sec == null) {
                            continue;
                        }
                        columnPresentInRam = true;
                        if (sec.isEmpty() && !sec.hasBlockLights()) {
                            sec.clearDirtyDisk();
                        } else {
                            sec.commitDenseToSvdag();
                            colSections.add(sec);
                        }
                    }
                }
                if (!colSections.isEmpty()) {
                    explicitlyDeletedDiskColumns.remove(colKey);
                    regionStorage.saveColumnDeferred(level, sx, sz, colSections);
                } else if (columnPresentInRam || explicitlyDeletedDiskColumns.remove(colKey)) {
                    regionStorage.deleteColumnDeferred(level, sx, sz);
                }
            }
            regionStorage.flushPendingTocs();
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    public boolean hasAnyNonEmptySection(int level, int sx, int sz) {
        Long bounds = colSyBounds.get(packKey(level, sx, 0, sz));
        if (bounds == null) {
            return false;
        }
        int minSy = unpackMinSy(bounds);
        int maxSy = unpackMaxSy(bounds);
        for (int sy = minSy; sy <= maxSy; sy++) {
            LodSection sec = sections.get(packKey(level, sx, sy, sz));
            if (sec != null && !sec.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Scans a Chebyshev square around (centerSx, centerSz) at the given LOD level for columns that have zero
     * non-empty sections in RAM (e.g., due to async chunk timing, failed tasks, or partial eviction races).
     */
    public List<Long> findMissingNearColumns(int level, int centerSx, int centerSz, int radiusSections, int maxResults) {
        List<Long> missing = new ArrayList<>();
        for (int r = 0; r <= radiusSections && missing.size() < maxResults; r++) {
            for (int dz = -r; dz <= r && missing.size() < maxResults; dz++) {
                for (int dx = -r; dx <= r && missing.size() < maxResults; dx++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) {
                        continue;
                    }
                    int sx = centerSx + dx;
                    int sz = centerSz + dz;
                    boolean covered = (level == 0)
                            ? hasAnyNonEmptySection(0, sx, sz)
                            : hasAllFourQuadrantsContent(level, sx, sz);
                    if (!covered) {
                        missing.add(packKey(level, sx, 0, sz));
                    }
                }
            }
        }
        return missing;
    }

    /**
     * Scans near-player rings from coarsest ({@code maxLod}) to finest ({@code minLod}) and returns packed column keys
     * that are not yet completely filled in RAM and already exist in the {@code .sreg} disk cache.
     * Never invokes procedural generation.
     */
    public List<Long> findSavedNearColumnsForPreload(
            int centerChunkX,
            int centerChunkZ,
            int minLod,
            int maxLod,
            int maxRadiusChunks,
            int maxResults
    ) {
        LodRegionStorage regionStorage = this.storage;
        if (regionStorage == null || closed || maxResults <= 0) {
            return List.of();
        }
        int clampedMin = Math.max(0, Math.min(MAX_LOD_LEVEL, minLod));
        int clampedMax = Math.max(clampedMin, Math.min(MAX_LOD_LEVEL, maxLod));
        int[] maxSecRadius = {8, 6, 5, 4};
        List<Long> found = new ArrayList<>(Math.min(maxResults, 256));
        lifecycleLock.readLock().lock();
        try {
            if (closed) {
                return List.of();
            }
            for (int level = clampedMax; level >= clampedMin && found.size() < maxResults; level--) {
                int scale = 1 << level;
                int centerSx = Math.floorDiv(centerChunkX, scale);
                int centerSz = Math.floorDiv(centerChunkZ, scale);
                int limitByChunks = Math.max(1, maxRadiusChunks / scale);
                int radiusSecs = Math.min(limitByChunks, (level < maxSecRadius.length) ? maxSecRadius[level] : 4);
                for (int r = 0; r <= radiusSecs && found.size() < maxResults; r++) {
                    for (int dz = -r; dz <= r && found.size() < maxResults; dz++) {
                        for (int dx = -r; dx <= r && found.size() < maxResults; dx++) {
                            if (Math.max(Math.abs(dx), Math.abs(dz)) != r) {
                                continue;
                            }
                            int sx = centerSx + dx;
                            int sz = centerSz + dz;
                            boolean alreadyCompleteInRam = (level == 0)
                                    ? hasAnyNonEmptySection(0, sx, sz)
                                    : hasAllFourQuadrantsContent(level, sx, sz);
                            if (!alreadyCompleteInRam && regionStorage.hasColumn(level, sx, sz)) {
                                found.add(packKey(level, sx, 0, sz));
                            }
                        }
                    }
                }
            }
            return found;
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    @Nullable
    public long[] computeCaveCoveredColumnMask(int lodLevel, int sx, int sy, int sz) {
        lifecycleLock.readLock().lock();
        try {
            if (closed) {
                return null;
            }
            Long bounds = colSyBounds.get(packKey(lodLevel, sx, 0, sz));
            if (bounds == null) {
                return null;
            }
            int maxCheckSy = unpackMaxSy(bounds);
            if (sy >= maxCheckSy) {
                return null;
            }
            int minRoofVoxels = computeMinRoofVoxels(lodLevel);
            long[] mask = null;
            LodPyramidScratch ws = LodPyramidScratch.get();
            int[] solidCounts = ws.caveMaskSolidCounts;
            boolean[] sawAirBelow = ws.caveMaskSawAir;
            Arrays.fill(solidCounts, 0);
            int[] scanColors = ws.childColors;
            long[] scanUvs = ws.childUvs;
            LodSection currentSec = sections.get(packKey(lodLevel, sx, sy, sz));
            if (currentSec == null || currentSec.isEmpty()) {
                Arrays.fill(sawAirBelow, true);
            } else {
                synchronized (currentSec) {
                    currentSec.extractToScratch(scanColors, scanUvs, null, null);
                }
                Arrays.fill(sawAirBelow, false);
                int topYOff = 15 << 8;
                for (int col = 0; col < 256; col++) {
                    if (scanColors[topYOff | col] == 0) {
                        sawAirBelow[col] = true;
                    }
                }
            }
            for (int testSy = sy + 1; testSy <= maxCheckSy; testSy++) {
                LodSection above = sections.get(packKey(lodLevel, sx, testSy, sz));
                if (above == null || above.isEmpty()) {
                    Arrays.fill(sawAirBelow, true);
                    continue;
                }
                synchronized (above) {
                    above.extractToScratch(scanColors, scanUvs, null, null);
                }
                for (int y = 0; y < 16; y++) {
                    int yOff = y << 8;
                    for (int col = 0; col < 256; col++) {
                        if (mask != null && (mask[col >>> 6] & (1L << (col & 63))) != 0L) {
                            continue;
                        }
                        int c = scanColors[yOff | col];
                        if (c == 0) {
                            sawAirBelow[col] = true;
                            continue;
                        }
                        int tag = (c >>> 24) & 0xFF;
                        if (c != LodSection.SOLID_INTERIOR_SENTINEL && tag == LodSection.TAG_CAVE_OPAQUE) {
                            if (mask == null) mask = new long[4];
                            mask[col >>> 6] |= (1L << (col & 63));
                        } else if (sawAirBelow[col] && (c == LodSection.SOLID_INTERIOR_SENTINEL || tag == LodSection.TAG_OPAQUE)) {
                            // TAG_FOLIAGE_OPAQUE (tree canopies) intentionally does not trigger cave roof masking.
                            if (++solidCounts[col] >= minRoofVoxels) {
                                if (mask == null) mask = new long[4];
                                mask[col >>> 6] |= (1L << (col & 63));
                            }
                        }
                    }
                }
            }
            return mask;
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    /**
     * When {@code sy + 1} is an empty air gap but higher sections exist in the column, samples the bottom
     * skyLight (0..15) from the lowest section above {@code sy} that carries skyLight data.
     */
    @Nullable
    public byte[] computeTopSkyLightBorder(int lodLevel, int sx, int sy, int sz) {
        lifecycleLock.readLock().lock();
        try {
            if (closed) {
                return null;
            }
            Long bounds = colSyBounds.get(packKey(lodLevel, sx, 0, sz));
            if (bounds == null) {
                return null;
            }
            int maxCheckSy = unpackMaxSy(bounds);
            if (sy + 1 >= maxCheckSy) {
                return null;
            }
            byte[] result = null;
            LodPyramidScratch ws = LodPyramidScratch.get();
            byte[] resolved = ws.skyBorderResolved;
            byte[] bottomSlice = ws.skyBorderSlice;
            Arrays.fill(resolved, (byte) 0);
            for (int testSy = sy + 2; testSy <= maxCheckSy; testSy++) {
                LodSection above = sections.get(packKey(lodLevel, sx, testSy, sz));
                if (above == null || above.isEmpty() || !above.hasSkyLights()) {
                    continue;
                }
                above.extractSkyLightBoundarySlice(2, bottomSlice);
                for (int col = 0; col < 256; col++) {
                    if (resolved[col] != 0) {
                        continue;
                    }
                    int sl = bottomSlice[col] & 0xFF;
                    if (sl < 15) {
                        if (result == null) {
                            result = new byte[256];
                            Arrays.fill(result, (byte) 15);
                        }
                        result[col] = (byte) sl;
                    }
                    resolved[col] = 1;
                }
            }
            return result;
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    private static final int[] BORDER_DIR_DX = {1, -1, 0, 0};
    private static final int[] BORDER_DIR_DZ = {0, 0, 1, -1};

    /**
     * Computes a 64-bit mask over the 4 horizontal section edges (16 border columns each)
     * indicating where the adjacent neighbor column has an overhead cave/solid ceiling above {@code sy}.
     * Layout: bits 0..15 = +X neighbor (0, z); bits 16..31 = -X neighbor (15, z);
     *         bits 32..47 = +Z neighbor (x, 0); bits 48..63 = -Z neighbor (x, 15).
     */
    public long computeNeighborBorderCaveMask(int lodLevel, int sx, int sy, int sz) {
        lifecycleLock.readLock().lock();
        try {
            if (closed) {
                return 0L;
            }
            int minRoofVoxels = computeMinRoofVoxels(lodLevel);
            long borderMask = 0L;
            LodPyramidScratch ws = LodPyramidScratch.get();
            int[] borderSlice = BORDER_SLICE_SCRATCH.get();
            int[] solidCounts = ws.borderSolidCounts;
            boolean[] sawAirBelow = ws.borderSawAir;
            for (int dir = 0; dir < 4; dir++) {
                int nSx = sx + BORDER_DIR_DX[dir];
                int nSz = sz + BORDER_DIR_DZ[dir];
                Long bounds = colSyBounds.get(packKey(lodLevel, nSx, 0, nSz));
                if (bounds == null) {
                    continue;
                }
                int maxCheckSy = unpackMaxSy(bounds);
                if (sy >= maxCheckSy) {
                    continue;
                }
                int dirMask = 0;
                Arrays.fill(solidCounts, 0);
                // Face index matching LodSection.extractBoundarySlice: 0:+X(x=0), 1:-X(x=15), 4:+Z(z=0), 5:-Z(z=15)
                int sliceFace = (dir < 2) ? dir : (dir + 2);
                LodSection curNeighbor = sections.get(packKey(lodLevel, nSx, sy, nSz));
                if (curNeighbor == null || curNeighbor.isEmpty()) {
                    Arrays.fill(sawAirBelow, true);
                } else {
                    curNeighbor.extractBoundarySlice(sliceFace, borderSlice);
                    Arrays.fill(sawAirBelow, false);
                    int topRow = 15 * 16;
                    for (int u = 0; u < 16; u++) {
                        if (borderSlice[topRow + u] == 0) {
                            sawAirBelow[u] = true;
                        }
                    }
                }
                for (int testSy = sy + 1; testSy <= maxCheckSy && dirMask != 0xFFFF; testSy++) {
                    LodSection above = sections.get(packKey(lodLevel, nSx, testSy, nSz));
                    if (above == null || above.isEmpty()) {
                        Arrays.fill(sawAirBelow, true);
                        continue;
                    }
                    above.extractBoundarySlice(sliceFace, borderSlice);
                    for (int y = 0; y < 16; y++) {
                        int yRow = y * 16;
                        for (int u = 0; u < 16; u++) {
                            int bit = 1 << u;
                            if ((dirMask & bit) != 0) {
                                continue;
                            }
                            int c = borderSlice[yRow + u];
                            if (c == 0) {
                                sawAirBelow[u] = true;
                                continue;
                            }
                            int tag = (c >>> 24) & 0xFF;
                            if (c != LodSection.SOLID_INTERIOR_SENTINEL && tag == LodSection.TAG_CAVE_OPAQUE) {
                                dirMask |= bit;
                            } else if (sawAirBelow[u] && (c == LodSection.SOLID_INTERIOR_SENTINEL || tag == LodSection.TAG_OPAQUE)) {
                                if (++solidCounts[u] >= minRoofVoxels) {
                                    dirMask |= bit;
                                }
                            }
                        }
                    }
                }
                borderMask |= ((long) dirMask & 0xFFFFL) << (dir * 16);
            }
            return borderMask;
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    private static int computeMinRoofVoxels(int lodLevel) {
        int sY = scaleY(lodLevel);
        if (sY <= 1) {
            return 4;
        }
        if (sY == 2) {
            return 3;
        }
        return 2;
    }

    // Delegator preserved for existing unit tests invoking isUndergroundCaveVoxel via reflection
    private static boolean isUndergroundCaveVoxel(
            int x, int y, int z, int wy, int idx, int col, boolean belowNonOccluding,
            boolean[] opaqueMask, int[] caveSolidCover, int[] caveSurfaceRoofY, boolean[] passedCaveRoof
    ) {
        return LodVoxelDownsampler.isUndergroundCaveVoxel(
                x, y, z, wy, idx, col, belowNonOccluding,
                opaqueMask, caveSolidCover, caveSurfaceRoofY, passedCaveRoof);
    }

    public boolean isChunkAuthored(int cx, int cz) {
        return authoredChunks.contains(ChunkPos.asLong(cx, cz));
    }

    public boolean clearAuthoredIfEmpty(int cx, int cz) {
        if (!hasAnyNonEmptySection(0, cx, cz)) {
            authoredChunks.remove(ChunkPos.asLong(cx, cz));
            return true;
        }
        return false;
    }

    public void clear() {
        releaseWorldResources(false);
    }

    @Override
    public void close() {
        releaseWorldResources(true);
    }

    private void releaseWorldResources(boolean permanent) {
        lifecycleLock.writeLock().lock();
        try {
            if (permanent) {
                closed = true;
            }
            for (LodSection sec : sections.values()) {
                sec.close();
            }
            sections.clear();
            colSyBounds.clear();
            seaLevel = 63;
            minWorldY.set(-64);
            maxWorldY.set(320);
            dirtyMeshKeys.clear();
            clearDirtyShellQueues();
            dirtyBucketCenterX = priorityCenterChunkX;
            dirtyBucketCenterZ = priorityCenterChunkZ;
            dirtyBucketsNeedRebucket = false;
            colPendingMeshKeys.clear();
            dirtyDiskColumns.clear();
            dirtyDiskQueue.clear();
            explicitlyDeletedDiskColumns.clear();
            authoredChunks.clear();
            ingestor.clearPending();
            pendingGpuEvictions.clear();
            LodRegionStorage curStorage = this.storage;
            this.storage = null;
            if (curStorage != null) {
                curStorage.close();
            }
            synchronized (poolLock) {
                if (brickPool != null) {
                    brickPool.close();
                }
                brickPool = permanent ? null : new SvdagBrickPool();
            }
        } finally {
            lifecycleLock.writeLock().unlock();
        }
    }
}

