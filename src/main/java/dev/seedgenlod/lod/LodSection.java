package dev.seedgenlod.lod;

import dev.seedgenlod.visual.BakedQuadTemplate;

import dev.seedgenlod.memory.OffHeapSlabArena;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import org.lwjgl.system.MemoryUtil;

import javax.annotation.Nullable;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Off-heap SVDAG-backed 16x16x16 voxel section at a given LOD level (0..7).
 * Stores a compact 64-entry root brick table (4x4x4 bricks) in {@link OffHeapSlabArena}:
 * - 0L = empty (AIR) brick (0 leaf bytes)
 * - bit 63 = 1 = untextured uniform brick (e.g. SOLID_INTERIOR_SENTINEL, 0 leaf bytes)
 * - valid slab handle = deduplicated canonical 4x4x4 leaf brick in {@link SvdagBrickPool}
 */
public final class LodSection implements AutoCloseable {
    public static final int SIZE = 16;
    public static final int VOLUME = SIZE * SIZE * SIZE; // 4096
    public static final int BRICKS_PER_AXIS = 4;
    public static final int BRICK_COUNT = 64; // 4 * 4 * 4
    public static final int BRICK_SIZE = 4;
    public static final int BRICK_VOLUME = 64;
    public static final int ROOT_BYTES = BRICK_COUNT * Long.BYTES; // 512 bytes

    public static final int SOLID_INTERIOR_SENTINEL = 0xFE000000;
    public static final int TAG_OPAQUE          = 0xFF;
    public static final int TAG_CAVE_OPAQUE     = 0xFE;
    public static final int TAG_EMISSIVE_OPAQUE = 0xFD;
    public static final int TAG_LAVA            = 0xFC;
    public static final int TAG_FOLIAGE_OPAQUE  = 0xFB;
    public static final int TAG_WATER           = 0xFA;
    public static final int TAG_LOG_OPAQUE      = 0xF9;
    public static final int TAG_CROSS           = 0xD1;
    public static final int TAG_THIN            = 0xD2;
    public static final int TAG_SLAB            = 0xD3;
    public static final int TAG_PARTIAL         = 0xD4;
    public static final int EMISSIVE_PARTIAL_BIT = 0x08;
    public static final int SKY_LIGHT_PACKED_BYTES = VOLUME / 2;
    public static final int BLOCK_LIGHT_PACKED_BYTES = VOLUME / 2;
    public static final int WATER_SUBBOX_MAGIC = 0x80000000;

    /**
     * Encodes an exact coarse-voxel water top height ({@code 1..scaleY-1} world blocks above the voxel floor)
     * into {@code subBoxes} so lakes and rivers at any elevation match exact block height across LOD levels.
     */
    public static int encodeWaterTopSubBox(int localTopBlocks, int scaleY) {
        if (scaleY <= 1 || localTopBlocks <= 0 || localTopBlocks >= scaleY) {
            return 0;
        }
        return WATER_SUBBOX_MAGIC | (localTopBlocks & 0xFF);
    }

    /**
     * Encodes the exact sub-voxel top height for a water surface voxel at coarse block range
     * {@code [vy * scaleY, (vy + 1) * scaleY)}, explicitly tagging full-cell surfaces whose voxel
     * straddles {@code seaLevel} so coarse shaders never clamp a {@code seaLevel + 1} lake down.
     */
    public static int encodeSurfaceWaterTopSubBox(int waterBlockTopY, int vy, int scaleY, int seaLevel) {
        int localTopBlocks = (waterBlockTopY + 1) - vy * scaleY;
        if (scaleY <= 1 || localTopBlocks <= 0 || localTopBlocks > scaleY) {
            return 0;
        }
        if (localTopBlocks < scaleY) {
            return WATER_SUBBOX_MAGIC | (localTopBlocks & 0xFF);
        }
        int voxelBot = vy * scaleY;
        int voxelTop = voxelBot + scaleY;
        if (seaLevel > voxelBot && seaLevel < voxelTop) {
            return WATER_SUBBOX_MAGIC | (scaleY & 0xFF);
        }
        return 0;
    }

    public static boolean isWaterTopSubBox(int subBox) {
        return (subBox & WATER_SUBBOX_MAGIC) != 0;
    }

    public static int decodeWaterTopBlocks(int subBox, int scaleY) {
        if (scaleY <= 1 || !isWaterTopSubBox(subBox)) {
            return scaleY;
        }
        int v = subBox & 0xFF;
        return (v >= 1 && v <= scaleY) ? v : scaleY;
    }

    public static final byte ORIGIN_SEEDGEN = 0;
    public static final byte ORIGIN_GENERATED = 1;
    public static final byte ORIGIN_AUTHORED = 2;

    private static final long UNIFORM_INLINE_BIT = Long.MIN_VALUE; // bit 63

    private static final SvdagBrickPool DEFAULT_POOL = new SvdagBrickPool();
    private static final ThreadLocal<SectionScratch> SCRATCH = ThreadLocal.withInitial(SectionScratch::new);
    private static final AtomicInteger ACTIVE_DENSE_STAGING_COUNT = new AtomicInteger(0);
    private static final int MAX_DENSE_STAGING_SECTIONS = computeMaxDenseStagingSections(Runtime.getRuntime().maxMemory());

    public static int computeMaxDenseStagingSections(long maxHeapBytes) {
        long safeHeap = Math.max(256L * 1024L * 1024L, maxHeapBytes);
        return (int) Math.max(128L, Math.min(2048L, safeHeap / (4L * 1024L * 1024L)));
    }

    public static int getActiveDenseStagingCount() {
        return ACTIVE_DENSE_STAGING_COUNT.get();
    }

    public static boolean canAcceptDenseStaging(int dirtyMeshCount) {
        return canAcceptDenseStaging(dirtyMeshCount, MAX_DENSE_STAGING_SECTIONS);
    }

    public static boolean canAcceptDenseStaging(int dirtyMeshCount, int maxSections) {
        int cap = Math.max(1, maxSections);
        return dirtyMeshCount < cap && ACTIVE_DENSE_STAGING_COUNT.get() < cap;
    }

    public static boolean isSolidOpaqueTag(int tag) {
        return tag >= 0xF0 && tag != TAG_WATER;
    }

    public static boolean isLightBlockingOpaqueTag(int tag) {
        return tag >= 0xF0 && tag != TAG_WATER && tag != TAG_FOLIAGE_OPAQUE;
    }

    public static boolean isTerrainOrWoodOpaqueTag(int tag) {
        return tag == TAG_OPAQUE || tag == TAG_LOG_OPAQUE;
    }

    public static int baseShapeTag(int tag) {
        if ((tag & 0xF0) == 0xD0) {
            return tag & ~EMISSIVE_PARTIAL_BIT;
        }
        return tag;
    }

    public static boolean isEmissiveTag(int tag) {
        return tag == TAG_EMISSIVE_OPAQUE
                || tag == TAG_LAVA
                || ((tag & 0xF0) == 0xD0 && (tag & EMISSIVE_PARTIAL_BIT) != 0);
    }

    public final int lodLevel;
    public final int sx;
    public final int sy;
    public final int sz;

    private final SvdagBrickPool pool;
    private long rootHandle = OffHeapSlabArena.NULL_HANDLE;
    private volatile boolean hasSubBoxes = false;
    private volatile boolean hasBlockIds = false;

    @Nullable
    private volatile DenseStaging denseStaging = null;
    @Nullable
    private volatile int[] curveModelQuads = null;
    @Nullable
    private Map<Long, int[]> curveQuadsBySource = null;
    @Nullable
    private byte[] blockLights = null;
    private byte skyLightUniform = -1; // -1 = unset/legacy, 0..15 = uniform sky light, -2 = packed 4-bit array
    @Nullable
    private byte[] skyLights = null;

    private volatile int nonEmptyCount = 0;
    private final long[] refinedCols = new long[4]; // 256 bits, 1 per (x, z) column
    private volatile int refinedColCount = 0;
    private byte originFlags = ORIGIN_SEEDGEN;
    private long revision = 0L;
    private volatile long contentVersion = 0L;
    private final AtomicLong meshRevision = new AtomicLong(0L);
    private volatile boolean dirtyMesh = true;
    private volatile boolean dirtyDisk = false;
    private volatile boolean closed = false;
    private final AtomicInteger meshInFlight = new AtomicInteger(0);

    public LodSection(int lodLevel, int sx, int sy, int sz) {
        this(DEFAULT_POOL, lodLevel, sx, sy, sz);
    }

    public LodSection(SvdagBrickPool pool, int lodLevel, int sx, int sy, int sz) {
        this.pool = pool;
        this.lodLevel = lodLevel;
        this.sx = sx;
        this.sy = sy;
        this.sz = sz;
    }

    public static SvdagBrickPool getDefaultPool() {
        return DEFAULT_POOL;
    }

    public static int index(int x, int y, int z) {
        return (y << 8) | (z << 4) | x;
    }

    private static int brickIndex(int x, int y, int z) {
        return ((y >> 2) << 4) | ((z >> 2) << 2) | (x >> 2);
    }

    private static int localIndex(int x, int y, int z) {
        return ((y & 3) << 4) | ((z & 3) << 2) | (x & 3);
    }

    private static boolean isUniformInline(long ref) {
        return (ref & UNIFORM_INLINE_BIT) != 0L;
    }

    private static long encodeUniformInline(int color) {
        return UNIFORM_INLINE_BIT | (color & 0xFFFFFFFFL);
    }

    private static int decodeUniformInlineColor(long ref) {
        return (int) ref;
    }

    public synchronized int get(int x, int y, int z) {
        if (denseStaging != null) {
            return denseStaging.colors[index(x, y, z)];
        }
        if (rootHandle == OffHeapSlabArena.NULL_HANDLE) {
            return 0;
        }
        long rootAddr = pool.getArena().addressOf(rootHandle);
        if (rootAddr == 0L) {
            return 0;
        }
        long ref = MemoryUtil.memGetLong(rootAddr + ((long) brickIndex(x, y, z) << 3));
        if (ref == 0L) {
            return 0;
        }
        if (isUniformInline(ref)) {
            return decodeUniformInlineColor(ref);
        }
        return pool.readVoxelColor(ref, localIndex(x, y, z));
    }

    public int getColorAtIndex(int idx) {
        return get(idx & 15, (idx >>> 8) & 15, (idx >>> 4) & 15);
    }

    public synchronized long getAtlasUv(int x, int y, int z) {
        if (denseStaging != null) {
            return denseStaging.uvs[index(x, y, z)];
        }
        if (rootHandle == OffHeapSlabArena.NULL_HANDLE) {
            return 0L;
        }
        long rootAddr = pool.getArena().addressOf(rootHandle);
        if (rootAddr == 0L) {
            return 0L;
        }
        long ref = MemoryUtil.memGetLong(rootAddr + ((long) brickIndex(x, y, z) << 3));
        if (ref == 0L || isUniformInline(ref)) {
            return 0L;
        }
        return pool.readVoxelUv(ref, localIndex(x, y, z));
    }

    public long getAtlasUvAtIndex(int idx) {
        return getAtlasUv(idx & 15, (idx >>> 8) & 15, (idx >>> 4) & 15);
    }

    public synchronized int getSubBox(int x, int y, int z) {
        if (!hasSubBoxes) {
            return 0;
        }
        if (denseStaging != null) {
            int[] sb = denseStaging.subBoxes;
            return sb != null ? sb[index(x, y, z)] : 0;
        }
        if (rootHandle == OffHeapSlabArena.NULL_HANDLE) {
            return 0;
        }
        long rootAddr = pool.getArena().addressOf(rootHandle);
        if (rootAddr == 0L) {
            return 0;
        }
        long ref = MemoryUtil.memGetLong(rootAddr + ((long) brickIndex(x, y, z) << 3));
        if (ref == 0L || isUniformInline(ref)) {
            return 0;
        }
        return pool.readVoxelSubBox(ref, localIndex(x, y, z));
    }

    public int getSubBoxAtIndex(int idx) {
        return getSubBox(idx & 15, (idx >>> 8) & 15, (idx >>> 4) & 15);
    }

    public synchronized int getBlockId(int x, int y, int z) {
        if (!hasBlockIds) {
            return 0;
        }
        if (denseStaging != null) {
            int[] bids = denseStaging.blockIds;
            return bids != null ? bids[index(x, y, z)] : 0;
        }
        if (rootHandle == OffHeapSlabArena.NULL_HANDLE) {
            return 0;
        }
        long rootAddr = pool.getArena().addressOf(rootHandle);
        if (rootAddr == 0L) {
            return 0;
        }
        long ref = MemoryUtil.memGetLong(rootAddr + ((long) brickIndex(x, y, z) << 3));
        if (ref == 0L || isUniformInline(ref)) {
            return 0;
        }
        return pool.readVoxelBlockId(ref, localIndex(x, y, z));
    }

    public int getBlockIdAtIndex(int idx) {
        return getBlockId(idx & 15, (idx >>> 8) & 15, (idx >>> 4) & 15);
    }

    public boolean hasSubBoxes() {
        return hasSubBoxes;
    }

    public boolean hasBlockIds() {
        return hasBlockIds;
    }

    public synchronized int[] getDistinctBlockIds() {
        if (!hasBlockIds) {
            return new int[0];
        }
        IntOpenHashSet set = new IntOpenHashSet();
        collectDistinctBlockIds(set);
        return set.isEmpty() ? new int[0] : set.toIntArray();
    }

    /**
     * Collects all non-zero block IDs in this section into {@code out} (cleared first)
     * without allocating a temporary set or array. Callers must invoke external callbacks
     * only after releasing the section monitor.
     */
    public synchronized void collectDistinctBlockIds(IntOpenHashSet out) {
        out.clear();
        if (!hasBlockIds) {
            return;
        }
        if (denseStaging != null) {
            int[] bids = denseStaging.blockIds;
            if (bids == null) {
                return;
            }
            for (int id : bids) {
                if (id != 0) {
                    out.add(id);
                }
            }
            return;
        }
        if (rootHandle == OffHeapSlabArena.NULL_HANDLE) {
            return;
        }
        long rootAddr = pool.getArena().addressOf(rootHandle);
        if (rootAddr == 0L) {
            return;
        }
        for (int b = 0; b < BRICK_COUNT; b++) {
            long ref = MemoryUtil.memGetLong(rootAddr + ((long) b << 3));
            if (OffHeapSlabArena.isValidHandle(ref)) {
                pool.collectDistinctBlockIds(ref, out);
            }
        }
    }

    /**
     * Returns highest local Y (0..15) in column (lx, lz) holding a non-air terrain voxel (excluding water/crosses),
     * skipping completely empty 4x4x4 bricks in O(1), or -1 if empty.
     */
    public synchronized int findColumnTopSolidY(int lx, int lz) {
        if (denseStaging != null) {
            int[] cols = denseStaging.colors;
            int base = ((lz & 15) << 4) | (lx & 15);
            for (int y = SIZE - 1; y >= 0; y--) {
                int c = cols[(y << 8) | base];
                int tag = (c >>> 24) & 0xFF;
                if (c != 0 && tag != TAG_CROSS && tag != TAG_WATER && tag != TAG_FOLIAGE_OPAQUE) {
                    return y;
                }
            }
            return -1;
        }
        if (rootHandle == OffHeapSlabArena.NULL_HANDLE) {
            return -1;
        }
        long rootAddr = pool.getArena().addressOf(rootHandle);
        if (rootAddr == 0L) {
            return -1;
        }
        int bx = lx >> 2;
        int bz = lz >> 2;
        int lbx = lx & 3;
        int lbz = lz & 3;
        for (int by = 3; by >= 0; by--) {
            long ref = MemoryUtil.memGetLong(rootAddr + ((long) ((by << 4) | (bz << 2) | bx) << 3));
            if (ref == 0L) {
                continue;
            }
            if (isUniformInline(ref)) {
                int c = decodeUniformInlineColor(ref);
                int tag = (c >>> 24) & 0xFF;
                if (c != 0 && tag != TAG_CROSS && tag != TAG_WATER && tag != TAG_FOLIAGE_OPAQUE) {
                    return (by << 2) | 3;
                }
                continue;
            }
            for (int lby = 3; lby >= 0; lby--) {
                int c = pool.readVoxelColor(ref, (lby << 4) | (lbz << 2) | lbx);
                int tag = (c >>> 24) & 0xFF;
                if (c != 0 && tag != TAG_CROSS && tag != TAG_WATER && tag != TAG_FOLIAGE_OPAQUE) {
                    return (by << 2) | lby;
                }
            }
        }
        return -1;
    }

    @Nullable
    public int[] getCurveModelQuads() {
        return curveModelQuads;
    }

    public boolean hasCurveModelQuads() {
        int[] quads = this.curveModelQuads;
        return quads != null && quads.length >= BakedQuadTemplate.INTS_PER_PACKED_MODEL_QUAD;
    }

    public synchronized boolean setCurveModelQuads(@Nullable int[] quads) {
        this.curveQuadsBySource = null;
        if (Arrays.equals(this.curveModelQuads, quads)) {
            return false;
        }
        this.curveModelQuads = quads;
        markMeshChangedLocked();
        this.dirtyDisk = true;
        return true;
    }

    public synchronized boolean setCurveModelQuadsForSource(long sourceKey, @Nullable int[] quads) {
        if (quads == null || quads.length == 0) {
            if (curveQuadsBySource == null || curveQuadsBySource.remove(sourceKey) == null) {
                return false;
            }
        } else {
            if (curveQuadsBySource == null) {
                curveQuadsBySource = new HashMap<>(2);
            }
            int[] prev = curveQuadsBySource.get(sourceKey);
            if (Arrays.equals(prev, quads)) {
                return false;
            }
            curveQuadsBySource.put(sourceKey, quads);
        }
        int totalInts = 0;
        for (int[] arr : curveQuadsBySource.values()) {
            totalInts += arr.length;
        }
        int[] merged = totalInts == 0 ? null : new int[totalInts];
        if (merged != null) {
            int pos = 0;
            for (int[] arr : curveQuadsBySource.values()) {
                System.arraycopy(arr, 0, merged, pos, arr.length);
                pos += arr.length;
            }
        }
        if (Arrays.equals(this.curveModelQuads, merged)) {
            return false;
        }
        this.curveModelQuads = merged;
        markMeshChangedLocked();
        this.dirtyDisk = true;
        return true;
    }

    public void set(int x, int y, int z, int argb, long atlasUv) {
        set(x, y, z, argb, atlasUv, 0, 0);
    }

    public void set(int x, int y, int z, int argb, long atlasUv, int subBox) {
        set(x, y, z, argb, atlasUv, subBox, 0);
    }

    public synchronized void set(int x, int y, int z, int argb, long atlasUv, int subBox, int blockId) {
        if (closed || pool.isClosed()) {
            return;
        }
        if (denseStaging != null) {
            int idx = index(x, y, z);
            int prevColor = denseStaging.colors[idx];
            long prevUv = denseStaging.uvs[idx];
            int prevSub = denseStaging.subBoxes != null ? denseStaging.subBoxes[idx] : 0;
            int prevBlock = denseStaging.blockIds != null ? denseStaging.blockIds[idx] : 0;
            if (argb == 0) {
                if (prevColor == 0) {
                    return;
                }
                denseStaging.colors[idx] = 0;
                denseStaging.uvs[idx] = 0L;
                if (denseStaging.subBoxes != null) denseStaging.subBoxes[idx] = 0;
                if (denseStaging.blockIds != null) denseStaging.blockIds[idx] = 0;
                nonEmptyCount = Math.max(0, nonEmptyCount - 1);
            } else {
                if (prevColor == argb && prevUv == atlasUv && prevSub == subBox && prevBlock == blockId) {
                    return;
                }
                if (prevColor == 0) {
                    nonEmptyCount++;
                }
                denseStaging.colors[idx] = argb;
                denseStaging.uvs[idx] = atlasUv;
                if (subBox != 0) {
                    if (denseStaging.subBoxes == null) {
                        denseStaging.subBoxes = new int[VOLUME];
                    }
                    denseStaging.subBoxes[idx] = subBox;
                    hasSubBoxes = true;
                } else if (denseStaging.subBoxes != null) {
                    denseStaging.subBoxes[idx] = 0;
                }
                if (blockId != 0) {
                    if (denseStaging.blockIds == null) {
                        denseStaging.blockIds = new int[VOLUME];
                    }
                    denseStaging.blockIds[idx] = blockId;
                    hasBlockIds = true;
                } else if (denseStaging.blockIds != null) {
                    denseStaging.blockIds[idx] = 0;
                }
            }
            if (nonEmptyCount <= 0) {
                setDenseStagingLocked(null);
                hasSubBoxes = false;
                hasBlockIds = false;
            }
            contentVersion++;
            markMeshChangedLocked();
            dirtyDisk = true;
            return;
        }
        int bIdx = brickIndex(x, y, z);
        int lIdx = localIndex(x, y, z);

        if (rootHandle == OffHeapSlabArena.NULL_HANDLE) {
            if (argb == 0) {
                return;
            }
            allocateRootLocked();
        }

        long rootAddr = activeRootAddressLocked();
        if (rootAddr == 0L) {
            return;
        }
        long oldRef = MemoryUtil.memGetLong(rootAddr + ((long) bIdx << 3));

        SectionScratch s = SCRATCH.get();
        unpackSingleBrick(oldRef, s.brickColors, s.brickUvs, s.brickSubBoxes, s.brickBlockIds);

        int prevColor = s.brickColors[lIdx];
        long prevUv = s.brickUvs[lIdx];
        int prevSub = s.brickSubBoxes[lIdx];
        int prevBlock = s.brickBlockIds[lIdx];

        if (argb == 0) {
            if (prevColor == 0) {
                return;
            }
            s.brickColors[lIdx] = 0;
            s.brickUvs[lIdx] = 0L;
            s.brickSubBoxes[lIdx] = 0;
            s.brickBlockIds[lIdx] = 0;
            nonEmptyCount = Math.max(0, nonEmptyCount - 1);
        } else {
            if (prevColor == argb && prevUv == atlasUv && prevSub == subBox && prevBlock == blockId) {
                return;
            }
            if (prevColor == 0) {
                nonEmptyCount++;
            }
            s.brickColors[lIdx] = argb;
            s.brickUvs[lIdx] = atlasUv;
            s.brickSubBoxes[lIdx] = subBox;
            s.brickBlockIds[lIdx] = blockId;
            if (subBox != 0) hasSubBoxes = true;
            if (blockId != 0) hasBlockIds = true;
        }

        if (nonEmptyCount <= 0) {
            releaseAllNativeLocked();
            hasSubBoxes = false;
            hasBlockIds = false;
            contentVersion++;
            markMeshChangedLocked();
            dirtyDisk = true;
            return;
        }

        long newRef = encodeBrick(s.brickColors, s.brickUvs, s.brickSubBoxes, s.brickBlockIds);
        MemoryUtil.memPutLong(rootAddr + ((long) bIdx << 3), newRef);
        if (OffHeapSlabArena.isValidHandle(oldRef)) {
            pool.release(oldRef);
        }
        contentVersion++;
        markMeshChangedLocked();
        dirtyDisk = true;
    }

    public void fillFromArray(int[] srcColors, long[] srcUvs) {
        fillFromArray(srcColors, srcUvs, null, null);
    }

    public void fillFromArray(int[] srcColors, long[] srcUvs, @Nullable int[] srcSubBoxes) {
        fillFromArray(srcColors, srcUvs, srcSubBoxes, null);
    }

    public synchronized void fillFromArray(
            int[] srcColors,
            long[] srcUvs,
            @Nullable int[] srcSubBoxes,
            @Nullable int[] srcBlockIds
    ) {
        fillFromArrayInternal(srcColors, srcUvs, srcSubBoxes, srcBlockIds, true);
    }

    private void fillFromArrayInternal(
            int[] srcColors,
            long[] srcUvs,
            @Nullable int[] srcSubBoxes,
            @Nullable int[] srcBlockIds,
            boolean markChanged
    ) {
        if (closed || pool.isClosed()) {
            return;
        }
        int totalNonEmpty = 0;
        boolean anySub = false;
        boolean anyBid = false;
        for (int i = 0; i < VOLUME; i++) {
            int c = srcColors[i];
            if (c != 0) {
                totalNonEmpty++;
                if (srcSubBoxes != null && srcSubBoxes[i] != 0) anySub = true;
                if (srcBlockIds != null && srcBlockIds[i] != 0) anyBid = true;
            }
        }

        if (totalNonEmpty == 0) {
            setDenseStagingLocked(null);
            releaseAllNativeLocked();
            nonEmptyCount = 0;
            hasSubBoxes = false;
            hasBlockIds = false;
            contentVersion++;
            if (markChanged) {
                markMeshChangedLocked();
                dirtyDisk = true;
            }
            return;
        }

        SectionScratch s = SCRATCH.get();
        int[] bColors = s.brickColors;
        long[] bUvs = s.brickUvs;
        int[] bSubs = anySub ? s.brickSubBoxes : null;
        int[] bBids = anyBid ? s.brickBlockIds : null;
        long[] newRefs = s.newBrickRefs;
        int built = 0;
        boolean ok = false;
        long rootAddr = 0L;
        try {
            for (int by = 0; by < BRICKS_PER_AXIS; by++) {
                int wy0 = by << 2;
                for (int bz = 0; bz < BRICKS_PER_AXIS; bz++) {
                    int wz0 = bz << 2;
                    for (int bx = 0; bx < BRICKS_PER_AXIS; bx++) {
                        int wx0 = bx << 2;
                        int bIdx = (by << 4) | (bz << 2) | bx;
                        int p = 0;
                        for (int ly = 0; ly < BRICK_SIZE; ly++) {
                            int rowBase = ((wy0 + ly) << 8) | wx0;
                            for (int lz = 0; lz < BRICK_SIZE; lz++) {
                                int secRow = rowBase | ((wz0 + lz) << 4);
                                for (int lx = 0; lx < BRICK_SIZE; lx++) {
                                    int idx = secRow | lx;
                                    int c = srcColors[idx];
                                    bColors[p] = c;
                                    bUvs[p] = c != 0 ? srcUvs[idx] : 0L;
                                    if (bSubs != null) bSubs[p] = c != 0 ? srcSubBoxes[idx] : 0;
                                    if (bBids != null) bBids[p] = c != 0 ? srcBlockIds[idx] : 0;
                                    p++;
                                }
                            }
                        }
                        newRefs[bIdx] = encodeBrick(bColors, bUvs, bSubs, bBids);
                        built++;
                    }
                }
            }
            if (rootHandle == OffHeapSlabArena.NULL_HANDLE) {
                allocateRootLocked();
            }
            rootAddr = activeRootAddressLocked();
            if (rootAddr != 0L) {
                ok = true;
            }
        } finally {
            if (!ok) {
                for (int i = 0; i < built; i++) {
                    long ref = newRefs[i];
                    if (OffHeapSlabArena.isValidHandle(ref)) {
                        pool.release(ref);
                    }
                }
            }
        }
        if (rootAddr == 0L) {
            return;
        }
        for (int bIdx = 0; bIdx < BRICK_COUNT; bIdx++) {
            long oldRef = MemoryUtil.memGetLong(rootAddr + ((long) bIdx << 3));
            MemoryUtil.memPutLong(rootAddr + ((long) bIdx << 3), newRefs[bIdx]);
            if (OffHeapSlabArena.isValidHandle(oldRef)) {
                pool.release(oldRef);
            }
        }

        setDenseStagingLocked(null);
        this.nonEmptyCount = totalNonEmpty;
        this.hasSubBoxes = anySub;
        this.hasBlockIds = anyBid;
        this.contentVersion++;
        if (markChanged) {
            markMeshChangedLocked();
            this.dirtyDisk = true;
        }
    }

    /**
     * Stages dense section voxel arrays in memory, deferring SVDAG brick packing until meshing or eviction.
     * Speeds up LOD0 initial generation + propagation + greedy meshing by skipping immediate pack/unpack churn.
     */
    public void fillFromArrayDeferred(int[] srcColors, long[] srcUvs) {
        fillFromArrayDeferred(srcColors, srcUvs, null, null, false);
    }

    public synchronized void fillFromArrayDeferred(
            int[] srcColors,
            long[] srcUvs,
            @Nullable int[] srcSubBoxes,
            @Nullable int[] srcBlockIds,
            boolean takeOwnership
    ) {
        if (closed || pool.isClosed()) {
            return;
        }
        int totalNonEmpty = 0;
        boolean anySub = false;
        boolean anyBid = false;
        for (int i = 0; i < VOLUME; i++) {
            int c = srcColors[i];
            if (c != 0) {
                totalNonEmpty++;
                if (srcSubBoxes != null && srcSubBoxes[i] != 0) anySub = true;
                if (srcBlockIds != null && srcBlockIds[i] != 0) anyBid = true;
            } else if (takeOwnership) {
                srcUvs[i] = 0L;
                if (srcSubBoxes != null) srcSubBoxes[i] = 0;
                if (srcBlockIds != null) srcBlockIds[i] = 0;
            }
        }

        releaseAllNativeLocked();
        if (totalNonEmpty == 0) {
            setDenseStagingLocked(null);
            this.nonEmptyCount = 0;
            this.hasSubBoxes = false;
            this.hasBlockIds = false;
            this.contentVersion++;
            markMeshChangedLocked();
            this.dirtyDisk = true;
            return;
        }

        int[] dstColors = takeOwnership ? srcColors : srcColors.clone();
        long[] dstUvs = takeOwnership ? srcUvs : srcUvs.clone();
        int[] dstSubs = anySub ? (takeOwnership ? srcSubBoxes : srcSubBoxes.clone()) : null;
        int[] dstBids = anyBid ? (takeOwnership ? srcBlockIds : srcBlockIds.clone()) : null;
        if (!takeOwnership) {
            for (int i = 0; i < VOLUME; i++) {
                if (dstColors[i] == 0) {
                    dstUvs[i] = 0L;
                    if (dstSubs != null) dstSubs[i] = 0;
                    if (dstBids != null) dstBids[i] = 0;
                }
            }
        }

        setDenseStagingLocked(new DenseStaging(dstColors, dstUvs, dstSubs, dstBids));
        this.nonEmptyCount = totalNonEmpty;
        this.hasSubBoxes = anySub;
        this.hasBlockIds = anyBid;
        this.contentVersion++;
        markMeshChangedLocked();
        this.dirtyDisk = true;
    }

    public boolean hasDenseStaging() {
        return denseStaging != null;
    }

    /**
     * Compresses staged dense voxel arrays into off-heap deduplicated SVDAG bricks and frees dense buffers.
     */
    public synchronized boolean commitDenseToSvdag() {
        DenseStaging staged = this.denseStaging;
        if (staged == null) {
            return false;
        }
        if (closed || pool.isClosed()) {
            setDenseStagingLocked(null);
            return false;
        }
        setDenseStagingLocked(null);
        fillFromArrayInternal(staged.colors, staged.uvs, staged.subBoxes, staged.blockIds, false);
        return true;
    }

    /**
     * Checks whether incoming dense section voxel buffers match this section's current voxels byte-for-byte,
     * allowing real-chunk reloads and unchanged seedgen sections to skip SVDAG re-packing, meshing, and LOD1..7 propagation.
     */
    public synchronized boolean matchesVoxels(
            int[] srcColors,
            long[] srcUvs,
            @Nullable int[] srcSubBoxes,
            @Nullable int[] srcBlockIds
    ) {
        if (closed || nonEmptyCount == 0 || (denseStaging == null && rootHandle == OffHeapSlabArena.NULL_HANDLE)) {
            return false;
        }
        int[] curColors;
        long[] curUvs;
        int[] curSubBoxes;
        int[] curBlockIds;
        if (denseStaging != null) {
            curColors = denseStaging.colors;
            curUvs = denseStaging.uvs;
            curSubBoxes = denseStaging.subBoxes;
            curBlockIds = denseStaging.blockIds;
        } else {
            SectionScratch s = SCRATCH.get();
            Arrays.fill(s.secUvs, 0L);
            if (hasSubBoxes) Arrays.fill(s.secSubBoxes, 0);
            if (hasBlockIds) Arrays.fill(s.secBlockIds, 0);
            extractToScratchLocked(
                    s.secColors, s.secUvs,
                    hasSubBoxes ? s.secSubBoxes : null,
                    hasBlockIds ? s.secBlockIds : null
            );
            curColors = s.secColors;
            curUvs = s.secUvs;
            curSubBoxes = hasSubBoxes ? s.secSubBoxes : null;
            curBlockIds = hasBlockIds ? s.secBlockIds : null;
        }
        for (int i = 0; i < VOLUME; i++) {
            int c = srcColors[i];
            if (curColors[i] != c) {
                return false;
            }
            if (c != 0) {
                if (curUvs[i] != srcUvs[i]) {
                    return false;
                }
                int expectedSb = srcSubBoxes != null ? srcSubBoxes[i] : 0;
                int curSb = curSubBoxes != null ? curSubBoxes[i] : 0;
                if (curSb != expectedSb) {
                    return false;
                }
                int expectedBid = srcBlockIds != null ? srcBlockIds[i] : 0;
                int curBid = curBlockIds != null ? curBlockIds[i] : 0;
                if (curBid != expectedBid) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Interior Rock Collapsing: replaces buried opaque voxels strictly inside (1..14)^3
     * surrounded on all 6 faces by opaque voxels with {@link #SOLID_INTERIOR_SENTINEL},
     * allowing hidden core 4x4x4 bricks to collapse into zero-byte uniform SVDAG nodes.
     */
    public synchronized boolean collapseInterior() {
        if (nonEmptyCount < 343 || (denseStaging == null && rootHandle == OffHeapSlabArena.NULL_HANDLE)) { // min 7x7x7 needed for inner cube
            return false;
        }
        SectionScratch s = SCRATCH.get();
        int[] colors;
        long[] uvs;
        int[] subBoxes;
        int[] blockIds;
        if (denseStaging != null) {
            colors = denseStaging.colors;
            uvs = denseStaging.uvs;
            subBoxes = denseStaging.subBoxes;
            blockIds = denseStaging.blockIds;
        } else {
            Arrays.fill(s.secUvs, 0L);
            if (hasSubBoxes) Arrays.fill(s.secSubBoxes, 0);
            if (hasBlockIds) Arrays.fill(s.secBlockIds, 0);
            extractToScratchLocked(
                    s.secColors, s.secUvs,
                    hasSubBoxes ? s.secSubBoxes : null,
                    hasBlockIds ? s.secBlockIds : null
            );
            colors = s.secColors;
            uvs = s.secUvs;
            subBoxes = hasSubBoxes ? s.secSubBoxes : null;
            blockIds = hasBlockIds ? s.secBlockIds : null;
        }

        boolean[] opaque = s.opaqueMask;
        for (int i = 0; i < VOLUME; i++) {
            int c = colors[i];
            opaque[i] = c != 0 && (c == SOLID_INTERIOR_SENTINEL || isSolidOpaqueTag((c >>> 24) & 0xFF));
        }

        boolean changed = false;
        for (int y = 1; y < SIZE - 1; y++) {
            int yOff = y << 8;
            for (int z = 1; z < SIZE - 1; z++) {
                int zOff = yOff | (z << 4);
                for (int x = 1; x < SIZE - 1; x++) {
                    int idx = zOff | x;
                    if (colors[idx] != SOLID_INTERIOR_SENTINEL
                            && opaque[idx]
                            && opaque[idx + 1] && opaque[idx - 1]
                            && opaque[idx + 16] && opaque[idx - 16]
                            && opaque[idx + 256] && opaque[idx - 256]) {
                        colors[idx] = SOLID_INTERIOR_SENTINEL;
                        uvs[idx] = 0L;
                        if (subBoxes != null) subBoxes[idx] = 0;
                        if (blockIds != null) blockIds[idx] = 0;
                        changed = true;
                    }
                }
            }
        }
        if (changed && denseStaging == null) {
            fillFromArrayInternal(colors, uvs, subBoxes, blockIds, false);
        }
        return changed;
    }

    private void setDenseStagingLocked(@Nullable DenseStaging next) {
        DenseStaging prev = this.denseStaging;
        if (prev == next) {
            return;
        }
        this.denseStaging = next;
        if (prev == null) {
            ACTIVE_DENSE_STAGING_COUNT.incrementAndGet();
        } else if (next == null) {
            ACTIVE_DENSE_STAGING_COUNT.updateAndGet(c -> Math.max(0, c - 1));
        }
    }

    public synchronized boolean isColumnRefined(int x, int z) {
        int bit = ((z & 15) << 4) | (x & 15);
        return (refinedCols[bit >>> 6] & (1L << (bit & 63))) != 0L;
    }

    public synchronized void markColumnRefined(int x, int z) {
        int bit = ((z & 15) << 4) | (x & 15);
        int word = bit >>> 6;
        long mask = 1L << (bit & 63);
        if ((refinedCols[word] & mask) == 0L) {
            refinedCols[word] |= mask;
            refinedColCount++;
            dirtyDisk = true;
        }
    }

    public synchronized boolean isChildBoxRefined(int cx, int cz) {
        return isColumnRefined(cx, cz)
                || isColumnRefined(cx + 1, cz)
                || isColumnRefined(cx, cz + 1)
                || isColumnRefined(cx + 1, cz + 1);
    }

    /**
     * Checks in O(1) brick-table reads whether an 8x8 quadrant (octX, octZ in {0, 8})
     * contains either refined column markers or any non-empty SVDAG bricks.
     */
    public synchronized boolean hasQuadrantContent(int octX, int octZ) {
        if (isColumnRefined(octX + 1, octZ + 1) || isColumnRefined(octX + 6, octZ + 6)) {
            return true;
        }
        if (denseStaging != null) {
            int[] cols = denseStaging.colors;
            for (int y = 0; y < SIZE; y++) {
                int yOff = y << 8;
                for (int dz = 0; dz < 8; dz++) {
                    int row = yOff | ((octZ + dz) << 4) | octX;
                    for (int dx = 0; dx < 8; dx++) {
                        if (cols[row + dx] != 0) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }
        if (rootHandle == OffHeapSlabArena.NULL_HANDLE) {
            return false;
        }
        long rootAddr = pool.getArena().addressOf(rootHandle);
        if (rootAddr == 0L) {
            return false;
        }
        int bx0 = (octX >> 2) & 2;
        int bz0 = (octZ >> 2) & 2;
        for (int by = 0; by < 4; by++) {
            int base = (by << 4) | (bz0 << 2) | bx0;
            if (MemoryUtil.memGetLong(rootAddr + ((long) base << 3)) != 0L
                    || MemoryUtil.memGetLong(rootAddr + ((long) (base + 1) << 3)) != 0L
                    || MemoryUtil.memGetLong(rootAddr + ((long) (base + 4) << 3)) != 0L
                    || MemoryUtil.memGetLong(rootAddr + ((long) (base + 5) << 3)) != 0L) {
                return true;
            }
        }
        return false;
    }

    public int getRefinedColCount() {
        return refinedColCount;
    }

    /**
     * Fills coarse section data ONLY into columns not yet refined from a finer LOD child,
     * preventing partial child propagation from leaving empty 1-chunk sky strips.
     */
    public synchronized boolean fillCoarseColumns(int[] srcColors, long[] srcUvs) {
        return fillCoarseColumns(srcColors, srcUvs, null);
    }

    /**
     * Fills coarse section data ONLY into columns not yet refined from a finer LOD child,
     * preventing partial child propagation from leaving empty 1-chunk sky strips while
     * preserving sub-voxel water top heights across all coarse LOD levels.
     */
    public synchronized boolean fillCoarseColumns(
            int[] srcColors,
            long[] srcUvs,
            @Nullable int[] srcSubBoxes
    ) {
        if (closed || pool.isClosed()) {
            return false;
        }
        if (refinedColCount >= 256) {
            return false;
        }
        if (refinedColCount == 0) {
            if (!isEmpty() && matchesVoxels(srcColors, srcUvs, srcSubBoxes, null)) {
                return false;
            }
            fillFromArray(srcColors, srcUvs, srcSubBoxes, null);
            return true;
        }
        boolean srcHasSub = false;
        if (srcSubBoxes != null) {
            for (int i = 0; i < VOLUME; i++) {
                if (srcSubBoxes[i] != 0) {
                    srcHasSub = true;
                    break;
                }
            }
        }
        boolean trackSub = hasSubBoxes || srcHasSub;
        SectionScratch s = SCRATCH.get();
        Arrays.fill(s.secUvs, 0L);
        if (trackSub) Arrays.fill(s.secSubBoxes, 0);
        if (hasBlockIds) Arrays.fill(s.secBlockIds, 0);
        extractToScratchLocked(
                s.secColors, s.secUvs,
                hasSubBoxes ? s.secSubBoxes : null,
                hasBlockIds ? s.secBlockIds : null
        );

        boolean anyChanged = false;
        for (int z = 0; z < SIZE; z++) {
            for (int x = 0; x < SIZE; x++) {
                if (isColumnRefined(x, z)) {
                    continue;
                }
                for (int y = 0; y < SIZE; y++) {
                    int idx = index(x, y, z);
                    int argb = srcColors[idx];
                    long uv = argb != 0 ? srcUvs[idx] : 0L;
                    int sb = (argb != 0 && srcSubBoxes != null) ? srcSubBoxes[idx] : 0;
                    if (s.secColors[idx] != argb || s.secUvs[idx] != uv
                            || (trackSub && s.secSubBoxes[idx] != sb)
                            || (hasBlockIds && s.secBlockIds[idx] != 0)) {
                        s.secColors[idx] = argb;
                        s.secUvs[idx] = uv;
                        if (trackSub) s.secSubBoxes[idx] = sb;
                        if (hasBlockIds) s.secBlockIds[idx] = 0;
                        anyChanged = true;
                    }
                }
            }
        }
        if (anyChanged) {
            fillFromArray(
                    s.secColors, s.secUvs,
                    trackSub ? s.secSubBoxes : null,
                    hasBlockIds ? s.secBlockIds : null
            );
        }
        return anyChanged;
    }

    /**
     * Fast bulk decode of this off-heap SVDAG section into caller scratch arrays (4096 elements).
     */
    public synchronized void extractToScratch(
            int[] outColors,
            long[] outUvs,
            @Nullable int[] outSubBoxes,
            @Nullable int[] outBlockIds
    ) {
        extractToScratchLocked(outColors, outUvs, outSubBoxes, outBlockIds);
    }

    /**
     * Extracts a single 16x16 boundary face slice (only visits the 16 bricks touching that face).
     * Face index matches LodGreedyMesher: 0:+X(x=0), 1:-X(x=15), 2:+Y(y=0), 3:-Y(y=15), 4:+Z(z=0), 5:-Z(z=15).
     */
    public synchronized boolean hasBlockLights() {
        return blockLights != null;
    }

    public synchronized int getBlockLight(int x, int y, int z) {
        byte[] bl = this.blockLights;
        return bl != null ? (bl[index(x, y, z)] & 0xFF) : 0;
    }

    public synchronized void setBlockLightGrid(@Nullable byte[] src) {
        updateBlockLightGrid(src);
    }

    public synchronized boolean updateBlockLightGrid(@Nullable byte[] src) {
        boolean any = false;
        if (src != null) {
            for (int i = 0; i < VOLUME; i++) {
                if ((src[i] & 0xFF) > 0) {
                    any = true;
                    break;
                }
            }
        }
        if (!any) {
            if (this.blockLights != null) {
                this.blockLights = null;
                this.contentVersion++;
                markMeshChangedLocked();
                this.dirtyDisk = true;
                return true;
            }
            return false;
        }
        if (this.blockLights != null && Arrays.equals(this.blockLights, src)) {
            return false;
        }
        if (this.blockLights == null) {
            this.blockLights = new byte[VOLUME];
        }
        System.arraycopy(src, 0, this.blockLights, 0, VOLUME);
        this.contentVersion++;
        markMeshChangedLocked();
        this.dirtyDisk = true;
        return true;
    }

    @Nullable
    public synchronized byte[] copyPackedBlockLights() {
        byte[] bl = this.blockLights;
        if (bl == null) {
            return null;
        }
        byte[] packed = new byte[BLOCK_LIGHT_PACKED_BYTES];
        for (int i = 0; i < VOLUME; i += 2) {
            int lo = Math.max(0, Math.min(15, bl[i] & 0xFF));
            int hi = Math.max(0, Math.min(15, bl[i + 1] & 0xFF));
            packed[i >>> 1] = (byte) (lo | (hi << 4));
        }
        return packed;
    }

    public synchronized void setPackedBlockLightState(@Nullable byte[] packed2048) {
        if (packed2048 == null || packed2048.length != BLOCK_LIGHT_PACKED_BYTES) {
            if (this.blockLights != null) {
                this.blockLights = null;
                markMeshChangedLocked();
            }
            return;
        }
        byte[] unpacked = new byte[VOLUME];
        boolean any = false;
        for (int i = 0; i < VOLUME; i += 2) {
            int b = packed2048[i >>> 1] & 0xFF;
            int lo = b & 0xF;
            int hi = (b >>> 4) & 0xF;
            unpacked[i] = (byte) lo;
            unpacked[i + 1] = (byte) hi;
            if ((lo | hi) != 0) {
                any = true;
            }
        }
        if (!any) {
            if (this.blockLights != null) {
                this.blockLights = null;
                markMeshChangedLocked();
            }
            return;
        }
        if (this.blockLights == null || !Arrays.equals(this.blockLights, unpacked)) {
            this.blockLights = unpacked;
            markMeshChangedLocked();
        }
    }

    public synchronized boolean matchesBlockLights(@Nullable byte[] src) {
        if (this.blockLights == null) {
            if (src == null) return true;
            for (int i = 0; i < VOLUME; i++) {
                if ((src[i] & 0xFF) > 0) return false;
            }
            return true;
        }
        if (src == null) {
            return false;
        }
        return Arrays.equals(this.blockLights, src);
    }

    public synchronized void extractBlockLightsToScratch(byte[] outBlockLights) {
        if (this.blockLights != null) {
            System.arraycopy(this.blockLights, 0, outBlockLights, 0, VOLUME);
        } else {
            Arrays.fill(outBlockLights, (byte) 0);
        }
    }

    public synchronized void extractBlockLightBoundarySlice(int face, byte[] outPlane256) {
        byte[] bl = this.blockLights;
        if (bl == null) {
            Arrays.fill(outPlane256, (byte) 0);
            return;
        }
        int fixed = (face == 0 || face == 2 || face == 4) ? 0 : 15;
        for (int v = 0; v < SIZE; v++) {
            int rowBase = v * SIZE;
            for (int u = 0; u < SIZE; u++) {
                int x = switch (face) {
                    case 0, 1 -> fixed;
                    default -> u;
                };
                int y = switch (face) {
                    case 2, 3 -> fixed;
                    default -> v;
                };
                int z = switch (face) {
                    case 0, 1 -> u;
                    case 2, 3 -> v;
                    default -> fixed;
                };
                outPlane256[rowBase + u] = bl[index(x, y, z)];
            }
        }
    }

    public synchronized boolean hasSkyLights() {
        return skyLightUniform != -1;
    }

    public synchronized int getSkyLightMode() {
        return skyLightUniform;
    }

    @Nullable
    public synchronized byte[] copyPackedSkyLights() {
        return skyLights != null ? skyLights.clone() : null;
    }

    public synchronized int getSkyLight(int x, int y, int z) {
        if (skyLightUniform == -1) {
            return -1;
        }
        if (skyLightUniform >= 0) {
            return skyLightUniform & 0xF;
        }
        byte[] sl = this.skyLights;
        if (sl == null) {
            return 0;
        }
        int idx = index(x, y, z);
        int b = sl[idx >>> 1] & 0xFF;
        return (idx & 1) == 0 ? (b & 0xF) : ((b >>> 4) & 0xF);
    }

    public synchronized void setSkyLightGrid(@Nullable byte[] unpacked4096) {
        if (unpacked4096 == null) {
            if (this.skyLightUniform != -1 || this.skyLights != null) {
                this.skyLightUniform = -1;
                this.skyLights = null;
                this.contentVersion++;
                markMeshChangedLocked();
                this.dirtyDisk = true;
            }
            return;
        }
        int first = Math.max(0, Math.min(15, unpacked4096[0] & 0xFF));
        boolean uniform = true;
        for (int i = 1; i < VOLUME; i++) {
            int v = Math.max(0, Math.min(15, unpacked4096[i] & 0xFF));
            if (v != first) {
                uniform = false;
                break;
            }
        }
        if (uniform) {
            if (this.skyLightUniform != (byte) first || this.skyLights != null) {
                this.skyLightUniform = (byte) first;
                this.skyLights = null;
                this.contentVersion++;
                markMeshChangedLocked();
                this.dirtyDisk = true;
            }
            return;
        }
        byte[] packed = new byte[SKY_LIGHT_PACKED_BYTES];
        for (int i = 0; i < VOLUME; i += 2) {
            int lo = Math.max(0, Math.min(15, unpacked4096[i] & 0xFF));
            int hi = Math.max(0, Math.min(15, unpacked4096[i + 1] & 0xFF));
            packed[i >>> 1] = (byte) (lo | (hi << 4));
        }
        if (this.skyLightUniform != -2 || this.skyLights == null || !Arrays.equals(this.skyLights, packed)) {
            this.skyLightUniform = -2;
            this.skyLights = packed;
            this.contentVersion++;
            markMeshChangedLocked();
            this.dirtyDisk = true;
        }
    }

    public synchronized void setPackedSkyLightState(int mode, @Nullable byte[] packed2048) {
        if (mode >= 0 && mode <= 15) {
            if (this.skyLightUniform != (byte) mode || this.skyLights != null) {
                this.skyLightUniform = (byte) mode;
                this.skyLights = null;
                markMeshChangedLocked();
            }
        } else if (mode == -2 && packed2048 != null && packed2048.length == SKY_LIGHT_PACKED_BYTES) {
            if (this.skyLightUniform != -2 || this.skyLights == null || !Arrays.equals(this.skyLights, packed2048)) {
                this.skyLightUniform = -2;
                this.skyLights = packed2048.clone();
                markMeshChangedLocked();
            }
        } else if (this.skyLightUniform != -1 || this.skyLights != null) {
            this.skyLightUniform = -1;
            this.skyLights = null;
            markMeshChangedLocked();
        }
    }

    public synchronized boolean matchesSkyLightGrid(@Nullable byte[] unpacked4096) {
        if (unpacked4096 == null) {
            return this.skyLightUniform == -1;
        }
        if (this.skyLightUniform == -1) {
            return false;
        }
        if (this.skyLightUniform >= 0) {
            int u = this.skyLightUniform & 0xF;
            for (int i = 0; i < VOLUME; i++) {
                if (Math.max(0, Math.min(15, unpacked4096[i] & 0xFF)) != u) {
                    return false;
                }
            }
            return true;
        }
        byte[] sl = this.skyLights;
        if (sl == null) {
            return false;
        }
        for (int i = 0; i < VOLUME; i += 2) {
            int b = sl[i >>> 1] & 0xFF;
            int lo = Math.max(0, Math.min(15, unpacked4096[i] & 0xFF));
            int hi = Math.max(0, Math.min(15, unpacked4096[i + 1] & 0xFF));
            if ((b & 0xF) != lo || ((b >>> 4) & 0xF) != hi) {
                return false;
            }
        }
        return true;
    }

    public synchronized void extractSkyLightsToScratch(byte[] outSkyLights) {
        if (this.skyLightUniform == -1) {
            Arrays.fill(outSkyLights, (byte) 0);
            return;
        }
        if (this.skyLightUniform >= 0) {
            Arrays.fill(outSkyLights, (byte) (this.skyLightUniform & 0xF));
            return;
        }
        byte[] sl = this.skyLights;
        if (sl == null) {
            Arrays.fill(outSkyLights, (byte) 0);
            return;
        }
        for (int i = 0; i < VOLUME; i += 2) {
            int b = sl[i >>> 1] & 0xFF;
            outSkyLights[i] = (byte) (b & 0xF);
            outSkyLights[i + 1] = (byte) ((b >>> 4) & 0xF);
        }
    }

    public synchronized void extractSkyLightBoundarySlice(int face, byte[] outPlane256) {
        if (this.skyLightUniform == -1) {
            Arrays.fill(outPlane256, (byte) 0);
            return;
        }
        if (this.skyLightUniform >= 0) {
            Arrays.fill(outPlane256, (byte) (this.skyLightUniform & 0xF));
            return;
        }
        byte[] sl = this.skyLights;
        if (sl == null) {
            Arrays.fill(outPlane256, (byte) 0);
            return;
        }
        int fixed = (face == 0 || face == 2 || face == 4) ? 0 : 15;
        for (int v = 0; v < SIZE; v++) {
            int rowBase = v * SIZE;
            for (int u = 0; u < SIZE; u++) {
                int x = switch (face) {
                    case 0, 1 -> fixed;
                    default -> u;
                };
                int y = switch (face) {
                    case 2, 3 -> fixed;
                    default -> v;
                };
                int z = switch (face) {
                    case 0, 1 -> u;
                    case 2, 3 -> v;
                    default -> fixed;
                };
                int idx = index(x, y, z);
                int b = sl[idx >>> 1] & 0xFF;
                outPlane256[rowBase + u] = (byte) ((idx & 1) == 0 ? (b & 0xF) : ((b >>> 4) & 0xF));
            }
        }
    }

    public synchronized void extractBoundarySlice(int face, int[] outPlane256) {
        int[] stagedColors = denseStaging != null ? denseStaging.colors : null;
        long rootAddr = 0L;
        if (stagedColors == null) {
            if (rootHandle == OffHeapSlabArena.NULL_HANDLE) {
                Arrays.fill(outPlane256, 0);
                return;
            }
            rootAddr = pool.getArena().addressOf(rootHandle);
            if (rootAddr == 0L) {
                Arrays.fill(outPlane256, 0);
                return;
            }
        }
        int fixed = (face == 0 || face == 2 || face == 4) ? 0 : 15;
        for (int v = 0; v < SIZE; v++) {
            int rowBase = v * SIZE;
            for (int u = 0; u < SIZE; u++) {
                int x = switch (face) {
                    case 0, 1 -> fixed;
                    case 2, 3, 4, 5 -> u;
                    default -> u;
                };
                int y = switch (face) {
                    case 0, 1, 4, 5 -> v;
                    case 2, 3 -> fixed;
                    default -> v;
                };
                int z = switch (face) {
                    case 0, 1 -> u;
                    case 2, 3 -> v;
                    case 4, 5 -> fixed;
                    default -> 0;
                };
                if (stagedColors != null) {
                    outPlane256[rowBase + u] = stagedColors[index(x, y, z)];
                } else {
                    long ref = MemoryUtil.memGetLong(rootAddr + ((long) brickIndex(x, y, z) << 3));
                    int val;
                    if (ref == 0L) {
                        val = 0;
                    } else if (isUniformInline(ref)) {
                        val = decodeUniformInlineColor(ref);
                    } else {
                        val = pool.readVoxelColor(ref, localIndex(x, y, z));
                    }
                    outPlane256[rowBase + u] = val;
                }
            }
        }
    }

    public synchronized void clearVoxels() {
        setDenseStagingLocked(null);
        releaseAllNativeLocked();
        Arrays.fill(refinedCols, 0L);
        refinedColCount = 0;
        hasSubBoxes = false;
        hasBlockIds = false;
        curveModelQuads = null;
        curveQuadsBySource = null;
        nonEmptyCount = 0;
        contentVersion++;
        markMeshChangedLocked();
        dirtyDisk = true;
    }

    public synchronized void clear() {
        boolean hadLights = blockLights != null || skyLightUniform != -1 || skyLights != null;
        clearVoxels();
        blockLights = null;
        skyLightUniform = -1;
        skyLights = null;
        if (hadLights) {
            markMeshChangedLocked();
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        contentVersion++;
        meshRevision.incrementAndGet();
        setDenseStagingLocked(null);
        blockLights = null;
        skyLightUniform = -1;
        skyLights = null;
        releaseAllNativeLocked();
        nonEmptyCount = 0;
        hasSubBoxes = false;
        hasBlockIds = false;
    }

    public synchronized int[] exportColorsForDisk() {
        int[] out = new int[VOLUME];
        if (denseStaging == null && rootHandle == OffHeapSlabArena.NULL_HANDLE) {
            return out;
        }
        SectionScratch s = SCRATCH.get();
        extractToScratchLocked(out, s.secUvs, null, null);
        return out;
    }

    public synchronized long[] exportUvsForDisk() {
        long[] out = new long[VOLUME];
        if (denseStaging == null && rootHandle == OffHeapSlabArena.NULL_HANDLE) {
            return out;
        }
        SectionScratch s = SCRATCH.get();
        extractToScratchLocked(s.secColors, out, null, null);
        return out;
    }

    @Nullable
    public synchronized int[] exportSubBoxesForDisk() {
        if (!hasSubBoxes || (denseStaging == null && rootHandle == OffHeapSlabArena.NULL_HANDLE)) {
            return null;
        }
        int[] out = new int[VOLUME];
        SectionScratch s = SCRATCH.get();
        extractToScratchLocked(s.secColors, s.secUvs, out, null);
        return out;
    }

    @Nullable
    public synchronized int[] exportBlockIdsForDisk() {
        if (!hasBlockIds || (denseStaging == null && rootHandle == OffHeapSlabArena.NULL_HANDLE)) {
            return null;
        }
        int[] out = new int[VOLUME];
        SectionScratch s = SCRATCH.get();
        extractToScratchLocked(s.secColors, s.secUvs, null, out);
        return out;
    }

    public synchronized byte getOriginFlags() {
        return originFlags;
    }

    public synchronized void setOriginFlags(byte originFlags) {
        this.originFlags = originFlags;
    }

    public synchronized long getRevision() {
        return revision;
    }

    public synchronized void setRevision(long revision) {
        this.revision = revision;
    }

    public synchronized long incrementRevision() {
        return ++this.revision;
    }

    public long getContentVersion() {
        return contentVersion;
    }

    /**
     * Monotonic in-memory revision token bumped whenever mesh-affecting state changes
     * (voxels, curve quads, light grids, clear, close, or explicit {@link #markDirtyMesh()}).
     * Never serialized to disk; distinct from disk-cache {@link #getRevision()}.
     */
    public long getMeshRevision() {
        return meshRevision.get();
    }

    private void markMeshChangedLocked() {
        this.dirtyMesh = true;
        this.meshRevision.incrementAndGet();
    }

    public boolean isEmpty() {
        return nonEmptyCount <= 0 && !hasCurveModelQuads();
    }

    public int getNonEmptyCount() {
        return nonEmptyCount;
    }

    public boolean isDirtyMesh() {
        return dirtyMesh;
    }

    public synchronized void clearDirtyMesh() {
        this.dirtyMesh = false;
    }

    /**
     * Atomically captures the current {@link #getMeshRevision()} and clears {@code dirtyMesh}.
     */
    public synchronized long captureRevisionAndClearDirtyMesh() {
        long rev = this.meshRevision.get();
        this.dirtyMesh = false;
        return rev;
    }

    /**
     * Clears {@code dirtyMesh} only if {@link #getMeshRevision()} still equals {@code expectedMeshRevision}.
     *
     * @return {@code true} if {@code dirtyMesh} was cleared, {@code false} if a newer revision arrived first
     */
    public synchronized boolean clearDirtyMeshIfUnchanged(long expectedMeshRevision) {
        if (this.meshRevision.get() != expectedMeshRevision) {
            return false;
        }
        this.dirtyMesh = false;
        return true;
    }

    /**
     * Marks {@code dirtyMesh = true} without bumping {@link #getMeshRevision()},
     * used when requeuing a stale-dropped mesh so neighbor revision checks cannot ping-pong.
     */
    public synchronized void restoreDirtyMesh() {
        this.dirtyMesh = true;
    }

    public synchronized void markDirtyMesh() {
        markMeshChangedLocked();
    }

    public boolean isDirtyDisk() {
        return dirtyDisk;
    }

    public void clearDirtyDisk() {
        this.dirtyDisk = false;
    }

    public void markDirtyDisk() {
        this.dirtyDisk = true;
    }

    public boolean isClosed() {
        return closed;
    }

    public void beginMesh() {
        meshInFlight.incrementAndGet();
    }

    public void endMesh() {
        meshInFlight.updateAndGet(c -> Math.max(0, c - 1));
    }

    public boolean isMeshInFlight() {
        return meshInFlight.get() > 0;
    }

    private long activeRootAddressLocked() {
        if (closed || pool.isClosed() || rootHandle == OffHeapSlabArena.NULL_HANDLE) {
            return 0L;
        }
        return pool.getArena().addressOf(rootHandle);
    }

    private void allocateRootLocked() {
        if (closed || pool.isClosed()) {
            return;
        }
        rootHandle = pool.getArena().alloc(ROOT_BYTES);
        long addr = pool.getArena().addressOf(rootHandle);
        if (addr == 0L) {
            rootHandle = OffHeapSlabArena.NULL_HANDLE;
            return;
        }
        MemoryUtil.memSet(addr, 0, ROOT_BYTES);
    }

    private void releaseAllNativeLocked() {
        if (rootHandle == OffHeapSlabArena.NULL_HANDLE) {
            return;
        }
        if (pool.isClosed()) {
            rootHandle = OffHeapSlabArena.NULL_HANDLE;
            return;
        }
        long rootAddr = pool.getArena().addressOf(rootHandle);
        if (rootAddr != 0L) {
            for (int b = 0; b < BRICK_COUNT; b++) {
                long ref = MemoryUtil.memGetLong(rootAddr + ((long) b << 3));
                if (OffHeapSlabArena.isValidHandle(ref)) {
                    pool.release(ref);
                }
            }
        }
        pool.getArena().free(rootHandle);
        rootHandle = OffHeapSlabArena.NULL_HANDLE;
    }

    private void unpackSingleBrick(
            long ref,
            int[] outColors,
            long[] outUvs,
            @Nullable int[] outSubBoxes,
            @Nullable int[] outBlockIds
    ) {
        if (ref == 0L) {
            Arrays.fill(outColors, 0);
            Arrays.fill(outUvs, 0L);
            if (outSubBoxes != null) Arrays.fill(outSubBoxes, 0);
            if (outBlockIds != null) Arrays.fill(outBlockIds, 0);
            return;
        }
        if (isUniformInline(ref)) {
            Arrays.fill(outColors, decodeUniformInlineColor(ref));
            Arrays.fill(outUvs, 0L);
            if (outSubBoxes != null) Arrays.fill(outSubBoxes, 0);
            if (outBlockIds != null) Arrays.fill(outBlockIds, 0);
            return;
        }
        pool.unpackBrick64(ref, outColors, outUvs, outSubBoxes, outBlockIds);
    }

    private long encodeBrick(
            int[] bColors,
            long[] bUvs,
            @Nullable int[] bSubs,
            @Nullable int[] bBids
    ) {
        int c0 = bColors[0];
        long uv0 = c0 != 0 ? bUvs[0] : 0L;
        int sb0 = (c0 != 0 && bSubs != null) ? bSubs[0] : 0;
        int bid0 = (c0 != 0 && bBids != null) ? bBids[0] : 0;

        boolean uniform = true;
        for (int i = 1; i < BRICK_VOLUME; i++) {
            int ci = bColors[i];
            if (ci != c0) {
                uniform = false;
                break;
            }
            if (ci != 0) {
                long uvi = bUvs[i];
                int sbi = bSubs != null ? bSubs[i] : 0;
                int bidi = bBids != null ? bBids[i] : 0;
                if (uvi != uv0 || sbi != sb0 || bidi != bid0) {
                    uniform = false;
                    break;
                }
            }
        }
        if (uniform) {
            if (c0 == 0) {
                return 0L;
            }
            if (uv0 == 0L && sb0 == 0 && bid0 == 0) {
                return encodeUniformInline(c0);
            }
        }
        return pool.acquire(bColors, bUvs, bSubs, bBids);
    }

    private void extractToScratchLocked(
            int[] outColors,
            long[] outUvs,
            @Nullable int[] outSubBoxes,
            @Nullable int[] outBlockIds
    ) {
        if (denseStaging != null) {
            System.arraycopy(denseStaging.colors, 0, outColors, 0, VOLUME);
            System.arraycopy(denseStaging.uvs, 0, outUvs, 0, VOLUME);
            if (outSubBoxes != null) {
                if (denseStaging.subBoxes != null) {
                    System.arraycopy(denseStaging.subBoxes, 0, outSubBoxes, 0, VOLUME);
                } else {
                    Arrays.fill(outSubBoxes, 0);
                }
            }
            if (outBlockIds != null) {
                if (denseStaging.blockIds != null) {
                    System.arraycopy(denseStaging.blockIds, 0, outBlockIds, 0, VOLUME);
                } else {
                    Arrays.fill(outBlockIds, 0);
                }
            }
            return;
        }
        Arrays.fill(outColors, 0);
        if (rootHandle == OffHeapSlabArena.NULL_HANDLE) {
            return;
        }
        long rootAddr = pool.getArena().addressOf(rootHandle);
        if (rootAddr == 0L) {
            return;
        }

        for (int by = 0; by < BRICKS_PER_AXIS; by++) {
            int wy0 = by << 2;
            for (int bz = 0; bz < BRICKS_PER_AXIS; bz++) {
                int wz0 = bz << 2;
                for (int bx = 0; bx < BRICKS_PER_AXIS; bx++) {
                    int wx0 = bx << 2;
                    int bIdx = (by << 4) | (bz << 2) | bx;
                    long ref = MemoryUtil.memGetLong(rootAddr + ((long) bIdx << 3));
                    if (ref == 0L) {
                        continue;
                    }
                    if (isUniformInline(ref)) {
                        int c = decodeUniformInlineColor(ref);
                        for (int ly = 0; ly < BRICK_SIZE; ly++) {
                            int yBase = ((wy0 + ly) << 8) | wx0;
                            for (int lz = 0; lz < BRICK_SIZE; lz++) {
                                int row = yBase | ((wz0 + lz) << 4);
                                for (int lx = 0; lx < BRICK_SIZE; lx++) {
                                    int dst = row | lx;
                                    outColors[dst] = c;
                                    outUvs[dst] = 0L;
                                    if (outSubBoxes != null) outSubBoxes[dst] = 0;
                                    if (outBlockIds != null) outBlockIds[dst] = 0;
                                }
                            }
                        }
                    } else {
                        pool.unpackBrickIntoSectionScratch(ref, wx0, wy0, wz0, outColors, outUvs, outSubBoxes, outBlockIds);
                    }
                }
            }
        }
    }

    private static final class DenseStaging {
        final int[] colors;
        final long[] uvs;
        @Nullable
        int[] subBoxes;
        @Nullable
        int[] blockIds;

        DenseStaging(int[] colors, long[] uvs, @Nullable int[] subBoxes, @Nullable int[] blockIds) {
            this.colors = colors;
            this.uvs = uvs;
            this.subBoxes = subBoxes;
            this.blockIds = blockIds;
        }
    }

    private static final class SectionScratch {
        final int[] brickColors = new int[BRICK_VOLUME];
        final long[] brickUvs = new long[BRICK_VOLUME];
        final int[] brickSubBoxes = new int[BRICK_VOLUME];
        final int[] brickBlockIds = new int[BRICK_VOLUME];
        final long[] newBrickRefs = new long[BRICK_COUNT];

        final int[] secColors = new int[VOLUME];
        final long[] secUvs = new long[VOLUME];
        final int[] secSubBoxes = new int[VOLUME];
        final int[] secBlockIds = new int[VOLUME];
        final boolean[] opaqueMask = new boolean[VOLUME];
    }
}
