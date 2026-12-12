package dev.seedgenlod.lod;

import dev.seedgenlod.visual.BlockVisualResolver;

import dev.seedgenlod.visual.BlockPalette;
import dev.seedgenlod.bake.WorldBakeManager;
import dev.seedgenlod.compat.create.CreateTrackCompat;
import dev.seedgenlod.worldgen.context.RegionWorldGenLevel;
import dev.seedgenlod.worldgen.terrain.SeedTerrainGenerator;
import dev.seedgenlod.worldgen.AutonomousWorldGenEngine;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.core.Holder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

/**
 * Thread-safe multi-level LOD voxel pyramid (levels 0..7, scales 1x..128x blocks per voxel)
 * backed by an off-heap SVDAG {@link SvdagBrickPool} and packed Zstd {@link LodRegionStorage}.
 */
public final class LodWorldPyramid implements AutoCloseable {
    public static final int MAX_LOD_LEVEL = 7; // 0:1x, 1:2x, 2:4x, 3:8x, 4:16x, 5:32x, 6:64x, 7:128x

    private static final double[] SRGB_TO_LINEAR = new double[256];
    static {
        for (int i = 0; i < 256; i++) {
            SRGB_TO_LINEAR[i] = Math.pow(i / 255.0, 2.2);
        }
    }

    private static final ThreadLocal<long[]> UV_VOTE_SCRATCH = ThreadLocal.withInitial(() -> new long[8]);
    private static final ThreadLocal<PyramidWorkScratch> WORK_SCRATCH = ThreadLocal.withInitial(PyramidWorkScratch::new);

    private static final class PyramidWorkScratch {
        final int[] secColors = new int[LodSection.VOLUME];
        final long[] secUvs = new long[LodSection.VOLUME];
        final int[] secSubBoxes = new int[LodSection.VOLUME];
        final int[] secBlockIds = new int[LodSection.VOLUME];
        final BlockState[] stateGrid = new BlockState[LodSection.VOLUME];
        final boolean[] opaqueMask = new boolean[LodSection.VOLUME];
        final int[] caveSolidCover = new int[256];
        final int[] caveSurfaceRoofY = new int[256];
        final boolean[] passedCaveRoof = new boolean[256];

        final int[] childColors = new int[LodSection.VOLUME];
        final long[] childUvs = new long[LodSection.VOLUME];
        final int[] parentColors = new int[LodSection.VOLUME];
        final long[] parentUvs = new long[LodSection.VOLUME];
        final int[] parentSubBoxes = new int[LodSection.VOLUME];
        final int[] parentBlockIds = new int[LodSection.VOLUME];
        final int[] sampledColors = new int[LodSection.VOLUME];
        final long[] sampledUvs = new long[LodSection.VOLUME];

        final LongArrayList[] dirtyBuckets = {
                new LongArrayList(128),
                new LongArrayList(256),
                new LongArrayList(256),
                new LongArrayList(256),
                new LongArrayList(256)
        };
    }

    public record ChunkSnapshot(
            ChunkPos pos,
            int minSectionY,
            LevelChunkSection[] sections,
            CreateTrackCompat.CurvedTrackData curveData
    ) {
    }

    public static double srgbChannelToLinear(int channel) {
        return SRGB_TO_LINEAR[channel & 0xFF];
    }

    public static int linearChannelToSrgb(double linear) {
        if (linear <= 0.0) {
            return 0;
        }
        if (linear >= 1.0) {
            return 255;
        }
        return Math.max(0, Math.min(255, (int) Math.round(Math.pow(linear, 1.0 / 2.2) * 255.0)));
    }

    public static int packLinearAverage(int alphaTag, int count, double linR, double linG, double linB) {
        double inv = 1.0 / Math.max(1, count);
        int r = linearChannelToSrgb(linR * inv);
        int g = linearChannelToSrgb(linG * inv);
        int b = linearChannelToSrgb(linB * inv);
        return ((alphaTag & 0xFF) << 24) | (r << 16) | (g << 8) | b;
    }

    private volatile SvdagBrickPool brickPool;
    private final Object poolLock = new Object();

    private final ConcurrentHashMap<Long, LodSection> sections = new ConcurrentHashMap<>();
    private final Set<Long> dirtyMeshKeys = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<Long, Set<Long>> colPendingMeshKeys = new ConcurrentHashMap<>();
    private final Set<Long> dirtyDiskColumns = ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<Long> dirtyDiskQueue = new ConcurrentLinkedQueue<>();
    private final Set<Long> authoredChunks = ConcurrentHashMap.newKeySet();
    private final Set<Long> generatedSeedChunks = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<Long, List<RegionWorldGenLevel.OverhangBlock>> pendingOverhangs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, List<CreateTrackCompat.TrackVoxel>> pendingTrackVoxels = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Map<Long, Map<Integer, int[]>>> pendingCurveQuads = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Long> pendingGpuEvictions = new ConcurrentLinkedQueue<>();
    private final Object overhangLock = new Object();
    private final ReentrantReadWriteLock lifecycleLock = new ReentrantReadWriteLock();
    private volatile boolean closed = false;

    private volatile int priorityCenterChunkX = 0;
    private volatile int priorityCenterChunkZ = 0;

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
    }

    public void requeueDirtyMesh(long key) {
        markSectionMeshDirty(key);
    }

    private void markSectionMeshDirty(long secKey) {
        dirtyMeshKeys.add(secKey);
        long colKey = packKey(unpackLevel(secKey), unpackSx(secKey), 0, unpackSz(secKey));
        colPendingMeshKeys.computeIfAbsent(colKey, k -> ConcurrentHashMap.newKeySet()).add(secKey);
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

    private void markDirtyDiskColumn(long colKey) {
        if (dirtyDiskColumns.add(colKey)) {
            dirtyDiskQueue.offer(colKey);
        }
    }

    public static int scaleXZ(int lodLevel) {
        return 1 << lodLevel;
    }

    public static int scaleY(int lodLevel) {
        return 1 << Math.max(0, Math.min(MAX_LOD_LEVEL, lodLevel));
    }

    /** Computes quantized top voxel Y for direct LOD column ingestion while keeping oceans below sea surface. */
    private static int directColumnTopVoxelY(int h, int scaleY, boolean hasWaterSea, int seaLevel, int worldSeaVoxelY) {
        int topV = scaleY == 1 ? h : (Math.floorDiv((h + 1) + (scaleY >> 1), scaleY) - 1);
        if (scaleY > 1 && hasWaterSea && h < seaLevel && topV >= worldSeaVoxelY) {
            return worldSeaVoxelY - 1;
        }
        return topV;
    }

    public static long packKey(int level, int sx, int sy, int sz) {
        long l = (level & 0xFL) << 60;
        long y = ((long) sy & 0xFFFL) << 48;
        long x = ((long) sx & 0xFFFFFFL) << 24;
        long z = ((long) sz & 0xFFFFFFL);
        return l | y | x | z;
    }

    private void markNeighborMeshesDirty(int level, int sx, int sy, int sz) {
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
            ingestDirectLodColumnLocked(col);
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    private void ingestDirectLodColumnLocked(SeedTerrainGenerator.FastLodSectionColumn col) {
        int level = col.lodLevel();
        int scaleXZ = scaleXZ(level);
        int scaleY = scaleY(level);
        int sectionSpanXZ = 16 * scaleXZ;

        if (level == 0 && authoredChunks.contains(ChunkPos.asLong(col.sx(), col.sz()))) {
            return;
        }

        int minVoxelWorldY = Integer.MAX_VALUE;
        int maxVoxelWorldY = Integer.MIN_VALUE;
        int worldSeaVoxelY = col.hasWaterSea()
                ? (scaleY == 1 ? col.seaLevel() : Math.floorDiv((col.seaLevel() + 1) + (scaleY >> 1), scaleY) - 1)
                : Integer.MIN_VALUE;

        for (int h : col.heights8x8()) {
            int topV = directColumnTopVoxelY(h, scaleY, col.hasWaterSea(), col.seaLevel(), worldSeaVoxelY);
            if (topV < minVoxelWorldY) minVoxelWorldY = topV;
            if (topV > maxVoxelWorldY) maxVoxelWorldY = topV;
        }
        int topMaxVoxelY = col.hasWaterSea() ? Math.max(maxVoxelWorldY, worldSeaVoxelY) : maxVoxelWorldY;
        int bottomMinVoxelY = minVoxelWorldY - 3;

        int minSy = Math.floorDiv(bottomMinVoxelY, 16);
        int maxSy = Math.floorDiv(topMaxVoxelY, 16);

        long waterUv = col.hasWaterSea() ? BlockVisualResolver.resolveAtlasUv(Blocks.WATER.defaultBlockState()) : 0L;
        int baseWx = col.sx() * sectionSpanXZ;
        int baseWz = col.sz() * sectionSpanXZ;
        PyramidWorkScratch ws = WORK_SCRATCH.get();
        int[] bufC = ws.secColors;
        long[] bufUv = ws.secUvs;

        long populatedMask = 0L;
        int minPopulatedSy = Integer.MAX_VALUE;
        for (int sy = minSy; sy <= maxSy; sy++) {
            final int secY = sy;
            int secMinVoxelY = secY * 16;
            long key = packKey(level, col.sx(), secY, col.sz());
            LodSection lodSec = sections.computeIfAbsent(key, k -> new LodSection(getBrickPool(), level, col.sx(), secY, col.sz()));

            Arrays.fill(bufC, 0);
            Arrays.fill(bufUv, 0L);
            boolean anyVoxel = false;

            for (int gz = 0; gz < 8; gz++) {
                for (int gx = 0; gx < 8; gx++) {
                    int idx = (gz << 3) | gx;
                    int h = col.heights8x8()[idx];
                    Biome biome = col.biomes8x8()[idx];
                    int wx = baseWx + (gx * 2 + 1) * scaleXZ;
                    int wz = baseWz + (gz * 2 + 1) * scaleXZ;

                    long topUv = BlockVisualResolver.resolveAtlasUv(col.topBlocks8x8()[idx]);
                    int topColor = BlockVisualResolver.resolveColor(col.topBlocks8x8()[idx], biome, wx, wz, topUv != 0L);

                    long subUv = BlockVisualResolver.resolveAtlasUv(col.subBlocks8x8()[idx]);
                    int subColor = BlockVisualResolver.resolveColor(col.subBlocks8x8()[idx], biome, wx, wz, subUv != 0L);

                    int waterColor = col.hasWaterSea()
                            ? BlockVisualResolver.resolveColor(Blocks.WATER.defaultBlockState(), biome, wx, wz, waterUv != 0L)
                            : 0;

                    int worldTopV = directColumnTopVoxelY(h, scaleY, col.hasWaterSea(), col.seaLevel(), worldSeaVoxelY);
                    int topVoxelY = worldTopV - secMinVoxelY;
                    int seaVoxelY = col.hasWaterSea() ? (worldSeaVoxelY - secMinVoxelY) : topVoxelY;
                    int maxVoxelY = Math.min(15, Math.max(topVoxelY, seaVoxelY));
                    int minVoxelY = Math.max(0, topVoxelY - 3);

                    if (minVoxelY <= maxVoxelY) {
                        int lx0 = gx * 2;
                        int lz0 = gz * 2;
                        for (int ly = minVoxelY; ly <= maxVoxelY; ly++) {
                            int c;
                            long uv;
                            if (ly > topVoxelY) {
                                c = waterColor;
                                uv = waterUv;
                            } else if (ly == topVoxelY) {
                                c = topColor;
                                uv = topUv;
                            } else {
                                c = subColor;
                                uv = subUv;
                            }
                            if (c == 0) continue;

                            int i00 = LodSection.index(lx0, ly, lz0);
                            int i10 = i00 + 1;
                            int i01 = i00 + 16;
                            int i11 = i01 + 1;
                            bufC[i00] = c; bufUv[i00] = uv;
                            bufC[i10] = c; bufUv[i10] = uv;
                            bufC[i01] = c; bufUv[i01] = uv;
                            bufC[i11] = c; bufUv[i11] = uv;
                            anyVoxel = true;
                        }
                    }

                    byte treeH = col.treeHeights8x8()[idx];
                    BlockState leafState = col.treeLeaves8x8()[idx];
                    if (treeH > 0 && leafState != null && level == 0) {
                        long leafUv = BlockVisualResolver.resolveAtlasUv(leafState);
                        int leafColor = BlockVisualResolver.resolveColor(leafState, biome, wx, wz, leafUv != 0L);
                        long logUv = BlockVisualResolver.resolveAtlasUv(Blocks.OAK_LOG.defaultBlockState());
                        int logColor = BlockVisualResolver.resolveColor(Blocks.OAK_LOG.defaultBlockState(), biome, wx, wz, logUv != 0L);
                        if (leafColor != 0 && topVoxelY + 5 < 16) {
                            int lx = gx * 2;
                            int lz = gz * 2;
                            for (int ty = topVoxelY + 1; ty <= topVoxelY + 2; ty++) {
                                if (ty >= 0) {
                                    int ti = LodSection.index(lx, ty, lz);
                                    bufC[ti] = logColor;
                                    bufUv[ti] = logUv;
                                }
                            }
                            for (int ly = topVoxelY + 3; ly <= topVoxelY + 4; ly++) {
                                if (ly >= 0) {
                                    int i00 = LodSection.index(lx, ly, lz);
                                    bufC[i00] = leafColor; bufUv[i00] = leafUv;
                                    bufC[i00 + 1] = leafColor; bufUv[i00 + 1] = leafUv;
                                    bufC[i00 + 16] = leafColor; bufUv[i00 + 16] = leafUv;
                                    bufC[i00 + 17] = leafColor; bufUv[i00 + 17] = leafUv;
                                }
                            }
                            anyVoxel = true;
                        }
                    }
                }
            }

            if (anyVoxel) {
                synchronized (lodSec) {
                    lodSec.fillFromArray(bufC, bufUv);
                    lodSec.collapseInterior();
                }
                dirtyMeshKeys.add(key);
            }
            markDirtyDiskColumn(packKey(level, col.sx(), 0, col.sz()));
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
            ingestFastSurfaceLocked(fast);
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    private void ingestFastSurfaceLocked(SeedTerrainGenerator.FastSurfaceChunk fast) {
        long chunkKey = ChunkPos.asLong(fast.chunkX(), fast.chunkZ());
        if (authoredChunks.contains(chunkKey)) {
            return;
        }

        int minY = Integer.MAX_VALUE;
        int maxY = Integer.MIN_VALUE;
        for (int h : fast.heights4x4()) {
            if (h < minY) minY = h;
            if (h > maxY) maxY = h;
        }
        int topMaxY = fast.hasWaterSea() ? Math.max(maxY, fast.seaLevel()) : maxY;
        int bottomMinY = minY - 4;
        int minSy = Math.floorDiv(bottomMinY, 16);
        int maxSy = Math.floorDiv(topMaxY, 16);

        long waterUv = fast.hasWaterSea() ? BlockVisualResolver.resolveAtlasUv(Blocks.WATER.defaultBlockState()) : 0L;
        int baseWx = fast.chunkX() * 16;
        int baseWz = fast.chunkZ() * 16;
        PyramidWorkScratch ws = WORK_SCRATCH.get();
        int[] bufC = ws.secColors;
        long[] bufUv = ws.secUvs;

        long populatedMask = 0L;
        int minPopulatedSy = Integer.MAX_VALUE;
        for (int sy = minSy; sy <= maxSy; sy++) {
            final int secY = sy;
            int secMinY = secY * 16;
            int secMaxY = secMinY + 15;
            long key0 = packKey(0, fast.chunkX(), secY, fast.chunkZ());
            LodSection lod0 = sections.computeIfAbsent(key0, k -> new LodSection(getBrickPool(), 0, fast.chunkX(), secY, fast.chunkZ()));

            Arrays.fill(bufC, 0);
            Arrays.fill(bufUv, 0L);
            boolean changed = false;

            for (int gz = 0; gz < 4; gz++) {
                for (int gx = 0; gx < 4; gx++) {
                    int idx = (gz << 2) | gx;
                    int h = fast.heights4x4()[idx];
                    Biome biome = fast.biomes4x4()[idx];
                    int wx = baseWx + gx * 4 + 2;
                    int wz = baseWz + gz * 4 + 2;

                    long topUv = BlockVisualResolver.resolveAtlasUv(fast.topBlocks4x4()[idx]);
                    int topColor = BlockVisualResolver.resolveColor(fast.topBlocks4x4()[idx], biome, wx, wz, topUv != 0L);

                    long subUv = BlockVisualResolver.resolveAtlasUv(fast.subBlocks4x4()[idx]);
                    int subColor = BlockVisualResolver.resolveColor(fast.subBlocks4x4()[idx], biome, wx, wz, subUv != 0L);

                    int waterColor = fast.hasWaterSea()
                            ? BlockVisualResolver.resolveColor(Blocks.WATER.defaultBlockState(), biome, wx, wz, waterUv != 0L)
                            : 0;

                    int localMinY = Math.max(secMinY, h - 4);
                    int localMaxY = Math.min(secMaxY, fast.hasWaterSea() ? Math.max(h, fast.seaLevel()) : h);
                    if (localMinY > localMaxY) {
                        continue;
                    }

                    for (int y = localMinY; y <= localMaxY; y++) {
                        int ly = y - secMinY;
                        int c;
                        long uv;
                        if (y > h) {
                            c = waterColor;
                            uv = waterUv;
                        } else if (y == h) {
                            c = topColor;
                            uv = topUv;
                        } else {
                            c = subColor;
                            uv = subUv;
                        }
                        if (c == 0) continue;

                        int yBase = (ly << 8) | (gx << 2);
                        for (int dz = 0; dz < 4; dz++) {
                            int row = yBase | (((gz << 2) + dz) << 4);
                            bufC[row] = c;     bufUv[row] = uv;
                            bufC[row + 1] = c; bufUv[row + 1] = uv;
                            bufC[row + 2] = c; bufUv[row + 2] = uv;
                            bufC[row + 3] = c; bufUv[row + 3] = uv;
                        }
                        changed = true;
                    }
                }
            }

            if (changed) {
                if (sy >= -4 && sy <= 20) {
                    populatedMask |= (1L << (sy + 4));
                    if (sy < minPopulatedSy) minPopulatedSy = sy;
                }
                synchronized (lod0) {
                    lod0.fillFromArray(bufC, bufUv);
                    lod0.collapseInterior();
                }
                markSectionMeshDirty(key0);
                markDirtyDiskColumn(packKey(0, fast.chunkX(), 0, fast.chunkZ()));
                propagateUpward(0, fast.chunkX(), sy, fast.chunkZ(), lod0);
            }
        }
        if (populatedMask != 0L) {
            clearStaleParentSkyQuadrants(fast.chunkX(), fast.chunkZ(), minPopulatedSy, populatedMask);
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
            ingestAutonomousColumnLocked(col);
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    private void ingestAutonomousColumnLocked(AutonomousWorldGenEngine.GeneratedLodColumn col) {
        int level = col.lodLevel();
        long centerKey = ChunkPos.asLong(col.sx(), col.sz());
        if (level == 0 && authoredChunks.contains(centerKey)) {
            pendingOverhangs.remove(centerKey);
            return;
        }
        long populatedMask = 0L;
        int minPopulatedSy = Integer.MAX_VALUE;
        for (AutonomousWorldGenEngine.GeneratedSectionData secData : col.sections()) {
            long key = packKey(level, col.sx(), secData.sy(), col.sz());
            LodSection sec = sections.computeIfAbsent(key, k -> new LodSection(getBrickPool(), level, col.sx(), secData.sy(), col.sz()));
            boolean changed;
            synchronized (sec) {
                if (level == 0) {
                    sec.fillFromArray(secData.colors(), secData.uvs(), secData.subBoxes(), secData.blockIds());
                    sec.collapseInterior();
                    sec.setOriginFlags(LodSection.ORIGIN_SEEDGEN);
                    changed = true;
                } else {
                    changed = sec.fillCoarseColumns(secData.colors(), secData.uvs());
                }
            }
            if (changed) {
                markSectionMeshDirty(key);
                markNeighborMeshesDirty(level, col.sx(), secData.sy(), col.sz());
                markDirtyDiskColumn(packKey(level, col.sx(), 0, col.sz()));
            }
            if (level == 0) {
                int sy = secData.sy();
                if (sy >= -4 && sy <= 20 && !sec.isEmpty()) {
                    populatedMask |= (1L << (sy + 4));
                    if (sy < minPopulatedSy) minPopulatedSy = sy;
                }
                propagateUpward(0, col.sx(), sy, col.sz(), sec);
            } else if (!sec.isEmpty()) {
                propagateCoarseUpward(level, col.sx(), secData.sy(), col.sz(), sec);
            }
        }
        if (level == 0) {
            if (populatedMask != 0L) {
                clearStaleParentSkyQuadrants(col.sx(), col.sz(), minPopulatedSy, populatedMask);
            }
            recordAndApplyOverhangs(col.sx(), col.sz(), col.neighborOverhangs());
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
                pendingOverhangs.remove(centerKey);
                return;
            }

            ingestSectionsInternal(pos, result.centerChunk().getMinSection(),
                    result.centerChunk().getSections(), CreateTrackCompat.CurvedTrackData.EMPTY, false);
            recordAndApplyOverhangs(pos.x, pos.z, result.neighborOverhangs());
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    private void recordAndApplyOverhangs(int chunkX, int chunkZ, Map<Long, List<RegionWorldGenLevel.OverhangBlock>> neighborOverhangs) {
        long centerKey = ChunkPos.asLong(chunkX, chunkZ);
        List<RegionWorldGenLevel.OverhangBlock> waitingForCenter;
        List<CreateTrackCompat.TrackVoxel> waitingTracks;
        Map<Long, Map<Integer, int[]>> waitingCurves;
        List<Map.Entry<Long, List<RegionWorldGenLevel.OverhangBlock>>> readyNeighbors = new ArrayList<>();
        synchronized (overhangLock) {
            generatedSeedChunks.add(centerKey);
            waitingForCenter = pendingOverhangs.remove(centerKey);
            waitingTracks = pendingTrackVoxels.remove(centerKey);
            waitingCurves = pendingCurveQuads.remove(centerKey);

            for (Map.Entry<Long, List<RegionWorldGenLevel.OverhangBlock>> entry : neighborOverhangs.entrySet()) {
                long neighborKey = entry.getKey();
                List<RegionWorldGenLevel.OverhangBlock> blocks = entry.getValue();
                if (blocks == null || blocks.isEmpty() || authoredChunks.contains(neighborKey)) {
                    continue;
                }
                if (generatedSeedChunks.contains(neighborKey)) {
                    readyNeighbors.add(entry);
                } else {
                    pendingOverhangs.compute(neighborKey, (k, existing) -> {
                        List<RegionWorldGenLevel.OverhangBlock> merged = existing != null ? existing : new ArrayList<>(blocks.size());
                        merged.addAll(blocks);
                        return merged;
                    });
                }
            }
        }

        if (waitingForCenter != null && !waitingForCenter.isEmpty()) {
            applyOverhangBlocksToChunk(chunkX, chunkZ, waitingForCenter);
        }
        if (waitingTracks != null && !waitingTracks.isEmpty()) {
            applyTrackVoxelsToChunk(chunkX, chunkZ, waitingTracks);
        }
        applyPendingCurves(chunkX, chunkZ, waitingCurves);
        for (Map.Entry<Long, List<RegionWorldGenLevel.OverhangBlock>> entry : readyNeighbors) {
            long nKey = entry.getKey();
            applyOverhangBlocksToChunk(ChunkPos.getX(nKey), ChunkPos.getZ(nKey), entry.getValue());
        }
    }

    private void applyOverhangBlocksToChunk(int chunkX, int chunkZ, List<RegionWorldGenLevel.OverhangBlock> blocks) {
        if (authoredChunks.contains(ChunkPos.asLong(chunkX, chunkZ))) {
            return;
        }
        Map<Integer, List<RegionWorldGenLevel.OverhangBlock>> bySectionY = new HashMap<>();
        for (RegionWorldGenLevel.OverhangBlock block : blocks) {
            int sy = block.y() >> 4;
            if (sy < -4) {
                continue;
            }
            bySectionY.computeIfAbsent(sy, k -> new ArrayList<>()).add(block);
        }

        BlockPalette pal = WorldBakeManager.getOrBakePalette();
        for (Map.Entry<Integer, List<RegionWorldGenLevel.OverhangBlock>> entry : bySectionY.entrySet()) {
            int sy = entry.getKey();
            long key0 = packKey(0, chunkX, sy, chunkZ);
            LodSection lod0 = sections.computeIfAbsent(key0, k -> new LodSection(getBrickPool(), 0, chunkX, sy, chunkZ));
            long[] caveCoverMask = computeCaveCoveredColumnMask(0, chunkX, sy, chunkZ);
            boolean changed = false;
            synchronized (lod0) {
                for (RegionWorldGenLevel.OverhangBlock block : entry.getValue()) {
                    long atlasUv = BlockVisualResolver.resolveAtlasUv(block.state());
                    int color = BlockVisualResolver.resolveColor(block.state(), block.biome(), block.x(), block.z(), atlasUv != 0L);
                    if (color == 0) {
                        continue;
                    }
                    int lx = block.x() & 15;
                    int ly = block.y() & 15;
                    int lz = block.z() & 15;
                    int col = (lz << 4) | lx;
                    if (caveCoverMask != null
                            && ((caveCoverMask[col >>> 6] & (1L << (col & 63))) != 0L)
                            && ((color >>> 24) & 0xFF) == LodSection.TAG_OPAQUE) {
                        color = (LodSection.TAG_CAVE_OPAQUE << 24) | (color & 0x00FFFFFF);
                    }
                    int subBox = BlockVisualResolver.resolveSubBox(block.state());
                    int bId = BlockPalette.usesCustomModel(block.state()) ? pal.toInternalId(block.state()) : 0;
                    int prev = lod0.get(lx, ly, lz);
                    if (prev != color || lod0.getAtlasUv(lx, ly, lz) != atlasUv
                            || lod0.getSubBox(lx, ly, lz) != subBox
                            || lod0.getBlockId(lx, ly, lz) != bId) {
                        lod0.set(lx, ly, lz, color, atlasUv, subBox, bId);
                        changed = true;
                    }
                }
            }
            if (changed) {
                markSectionMeshDirty(key0);
                markNeighborMeshesDirty(0, chunkX, sy, chunkZ);
                if (!dev.seedgenlod.Config.FAST_SURFACE_MODE.get()) {
                    propagateUpward(0, chunkX, sy, chunkZ, lod0);
                }
            }
        }
    }

    /**
     * Captures a fast, thread-safe snapshot of a client chunk on the main thread (~30-50 us)
     * so full voxelization and LOD0..7 pyramid propagation can execute off-thread with zero FPS spikes.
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
        if (fromRealClientChunk && chunk instanceof net.minecraft.world.level.chunk.LevelChunk levelChunk) {
            curveData = CreateTrackCompat.extractCurvedTrackData(levelChunk);
        }
        return new ChunkSnapshot(chunk.getPos(), chunk.getMinSection(), copied, curveData);
    }

    public void ingestSnapshot(ChunkSnapshot snapshot, boolean fromRealClientChunk) {
        if (snapshot == null) {
            return;
        }
        lifecycleLock.readLock().lock();
        try {
            if (closed) return;
            ingestSectionsInternal(snapshot.pos(), snapshot.minSectionY(), snapshot.sections(), snapshot.curveData(), fromRealClientChunk);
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
            ingestSectionsInternal(snapshot.pos(), snapshot.minSectionY(), snapshot.sections(), snapshot.curveData(), fromRealClientChunk);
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
            if (fromRealClientChunk && chunk instanceof net.minecraft.world.level.chunk.LevelChunk levelChunk) {
                curveData = CreateTrackCompat.extractCurvedTrackData(levelChunk);
            }
            ingestSectionsInternal(chunk.getPos(), chunk.getMinSection(), chunk.getSections(), curveData, fromRealClientChunk);
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    private void ingestSectionsInternal(
            ChunkPos pos,
            int minSectionY,
            LevelChunkSection[] chunkSections,
            CreateTrackCompat.CurvedTrackData curveData,
            boolean fromRealClientChunk
    ) {
        long chunkKey = pos.toLong();
        if (!fromRealClientChunk && authoredChunks.contains(chunkKey)) {
            // Do not overwrite real player-explored/built chunks with seedgen data
            return;
        }
        boolean anyVisibleInChunk = authoredChunks.contains(chunkKey);

        int baseWorldX = pos.getMinBlockX();
        int baseWorldZ = pos.getMinBlockZ();

        PyramidWorkScratch ws = WORK_SCRATCH.get();
        int[] buffer = ws.secColors;
        long[] uvBuffer = ws.secUvs;
        int[] subBoxBuffer = ws.secSubBoxes;
        int[] blockIdBuffer = ws.secBlockIds;
        BlockState[] stateGrid = ws.stateGrid;
        boolean[] opaqueMask = ws.opaqueMask;
        int[] caveSolidCover = ws.caveSolidCover;
        int[] caveSurfaceRoofY = ws.caveSurfaceRoofY;
        boolean[] passedCaveRoof = ws.passedCaveRoof;
        Arrays.fill(caveSolidCover, 0);
        Arrays.fill(caveSurfaceRoofY, Integer.MIN_VALUE);
        Arrays.fill(passedCaveRoof, false);
        long lod0ColKey = packKey(0, pos.x, 0, pos.z);
        BlockPalette palette = WorldBakeManager.getOrBakePalette();

        for (int i = chunkSections.length - 1; i >= 0; i--) {
            LevelChunkSection chunkSection = chunkSections[i];
            int sy = minSectionY + i;
            if (!fromRealClientChunk && sy < -4) {
                continue; // Cover full Overworld depth down to bedrock (-64)
            }
            long key0 = packKey(0, pos.x, sy, pos.z);

            if (chunkSection == null || chunkSection.hasOnlyAir()) {
                for (int col = 0; col < 256; col++) {
                    if (caveSolidCover[col] >= 2) {
                        passedCaveRoof[col] = true;
                    }
                }
                LodSection existing = sections.get(key0);
                if (existing != null && !existing.isEmpty()) {
                    synchronized (existing) {
                        existing.clear();
                        if (fromRealClientChunk) {
                            existing.setOriginFlags(LodSection.ORIGIN_AUTHORED);
                            existing.incrementRevision();
                        }
                    }
                    markSectionMeshDirty(key0);
                    markNeighborMeshesDirty(0, pos.x, sy, pos.z);
                    markDirtyDiskColumn(lod0ColKey);
                    if (fromRealClientChunk || !dev.seedgenlod.Config.FAST_SURFACE_MODE.get()) {
                        propagateUpward(0, pos.x, sy, pos.z, existing);
                    }
                } else if (fromRealClientChunk) {
                    markDirtyDiskColumn(lod0ColKey);
                }
                continue;
            }

            // Pass 1: build solid occlusion mask to skip deep buried interior voxels while preserving outer skin
            for (int y = 0; y < 16; y++) {
                int yOffset = y << 8;
                for (int z = 0; z < 16; z++) {
                    int zOffset = yOffset | (z << 4);
                    for (int x = 0; x < 16; x++) {
                        int idx = zOffset | x;
                        BlockState state = chunkSection.getBlockState(x, y, z);
                        stateGrid[idx] = state;
                        opaqueMask[idx] = !state.isAir() && state.canOcclude() && BlockPalette.isFullBlockGeometry(state);
                    }
                }
            }

            // Pass 2 (top-to-bottom): collapse buried interior blocks and tag underground cave shells
            boolean anyVisible = false;
            boolean anyModel = false;
            int baseWorldY = sy << 4;
            for (int y = 15; y >= 0; y--) {
                int yOffset = y << 8;
                int wy = baseWorldY + y;
                for (int z = 0; z < 16; z++) {
                    int zOffset = yOffset | (z << 4);
                    int wz = baseWorldZ + z;
                    for (int x = 0; x < 16; x++) {
                        int idx = zOffset | x;
                        int col = (z << 4) | x;
                        BlockState state = stateGrid[idx];
                        if (opaqueMask[idx]) {
                            if (caveSurfaceRoofY[col] == Integer.MIN_VALUE) {
                                caveSurfaceRoofY[col] = wy;
                            }
                            caveSolidCover[col]++;
                        } else if (caveSolidCover[col] >= 2) {
                            passedCaveRoof[col] = true;
                        }
                        if (state.isAir()
                                || (!curveData.tiltedPositions().isEmpty()
                                        && curveData.tiltedPositions().contains(
                                                net.minecraft.core.BlockPos.asLong(baseWorldX + x, wy, wz)))) {
                            buffer[idx] = 0;
                            uvBuffer[idx] = 0L;
                            subBoxBuffer[idx] = 0;
                            blockIdBuffer[idx] = 0;
                            continue;
                        }
                        if (x > 0 && x < 15 && y > 0 && y < 15 && z > 0 && z < 15
                                && opaqueMask[idx]
                                && opaqueMask[idx + 1] && opaqueMask[idx - 1]
                                && opaqueMask[idx + 16] && opaqueMask[idx - 16]
                                && opaqueMask[idx + 256] && opaqueMask[idx - 256]) {
                            buffer[idx] = LodSection.SOLID_INTERIOR_SENTINEL;
                            uvBuffer[idx] = 0L;
                            subBoxBuffer[idx] = 0;
                            blockIdBuffer[idx] = 0;
                            continue;
                        }
                        Holder<Biome> biomeHolder = chunkSection.getNoiseBiome(x >> 2, y >> 2, z >> 2);
                        Biome biome = biomeHolder != null ? biomeHolder.value() : null;
                        long atlasUv = BlockVisualResolver.resolveAtlasUv(state);
                        int color = BlockVisualResolver.resolveColor(state, biome, baseWorldX + x, wz, atlasUv != 0L);
                        boolean belowNonOccluding = (y > 0)
                                ? !opaqueMask[idx - 256]
                                : (i <= 0 || chunkSections[i - 1] == null || chunkSections[i - 1].hasOnlyAir()
                                        || !chunkSections[i - 1].getBlockState(x, 15, z).canOcclude());
                        if (color != 0 && ((color >>> 24) & 0xFF) == LodSection.TAG_OPAQUE
                                && isUndergroundCaveVoxel(x, y, z, wy, idx, col, belowNonOccluding, opaqueMask,
                                        caveSolidCover, caveSurfaceRoofY, passedCaveRoof)) {
                            color = (LodSection.TAG_CAVE_OPAQUE << 24) | (color & 0x00FFFFFF);
                        }
                        buffer[idx] = color;
                        uvBuffer[idx] = atlasUv;
                        subBoxBuffer[idx] = color != 0 ? BlockVisualResolver.resolveSubBox(state) : 0;
                        int bId = (color != 0 && BlockPalette.usesCustomModel(state)) ? palette.toInternalId(state) : 0;
                        blockIdBuffer[idx] = bId;
                        if (bId != 0) {
                            anyModel = true;
                        }
                        if (color != 0) {
                            anyVisible = true;
                        }
                    }
                }
            }

            if (!anyVisible) {
                LodSection existing = sections.get(key0);
                if (existing != null && !existing.isEmpty()) {
                    existing.clear();
                    markSectionMeshDirty(key0);
                    markNeighborMeshesDirty(0, pos.x, sy, pos.z);
                    markDirtyDiskColumn(lod0ColKey);
                    if (fromRealClientChunk || !dev.seedgenlod.Config.FAST_SURFACE_MODE.get()) {
                        propagateUpward(0, pos.x, sy, pos.z, existing);
                    }
                } else if (fromRealClientChunk) {
                    markDirtyDiskColumn(lod0ColKey);
                }
                continue;
            }

            LodSection lod0 = sections.computeIfAbsent(key0, k -> new LodSection(getBrickPool(), 0, pos.x, sy, pos.z));
            synchronized (lod0) {
                lod0.fillFromArray(buffer, uvBuffer, subBoxBuffer, anyModel ? blockIdBuffer : null);
                if (fromRealClientChunk) {
                    lod0.setOriginFlags(LodSection.ORIGIN_AUTHORED);
                    lod0.incrementRevision();
                } else {
                    lod0.setOriginFlags(LodSection.ORIGIN_SEEDGEN);
                }
            }
            anyVisibleInChunk = true;
            markSectionMeshDirty(key0);
            markNeighborMeshesDirty(0, pos.x, sy, pos.z);
            markDirtyDiskColumn(lod0ColKey);
            if (fromRealClientChunk || !dev.seedgenlod.Config.FAST_SURFACE_MODE.get()) {
                propagateUpward(0, pos.x, sy, pos.z, lod0);
            }
        }
        if (fromRealClientChunk || !dev.seedgenlod.Config.FAST_SURFACE_MODE.get()) {
            long populatedMask = 0L;
            int minPopulatedSy = Integer.MAX_VALUE;
            for (int secIdx = 0; secIdx < chunkSections.length; secIdx++) {
                int sy = minSectionY + secIdx;
                if (sy >= -4 && sy <= 20) {
                    LodSection s = sections.get(packKey(0, pos.x, sy, pos.z));
                    if (s != null && !s.isEmpty()) {
                        populatedMask |= (1L << (sy + 4));
                        if (sy < minPopulatedSy) minPopulatedSy = sy;
                    }
                }
            }
            if (populatedMask != 0L) {
                clearStaleParentSkyQuadrants(pos.x, pos.z, minPopulatedSy, populatedMask);
            }
        }
        if (fromRealClientChunk && anyVisibleInChunk) {
            authoredChunks.add(chunkKey);
        }
        if (fromRealClientChunk && anyVisibleInChunk && !curveData.sectionQuads().isEmpty()) {
            Map<Long, int[]> curveMap = curveData.sectionQuads();
            if (!curveMap.isEmpty()) {
                Map<Long, Map<Integer, int[]>> byChunk = new HashMap<>();
                for (Map.Entry<Long, int[]> entry : curveMap.entrySet()) {
                    long secKey = entry.getKey();
                    int tx = unpackSx(secKey);
                    int sy = unpackSy(secKey);
                    int tz = unpackSz(secKey);
                    long tChunkKey = ChunkPos.asLong(tx, tz);
                    byChunk.computeIfAbsent(tChunkKey, k -> new HashMap<>()).put(sy, entry.getValue());
                }
                for (Map.Entry<Long, Map<Integer, int[]>> entry : byChunk.entrySet()) {
                    long targetKey = entry.getKey();
                    int tx = ChunkPos.getX(targetKey);
                    int tz = ChunkPos.getZ(targetKey);
                    if ((tx == pos.x && tz == pos.z)
                            || authoredChunks.contains(targetKey)
                            || generatedSeedChunks.contains(targetKey)) {
                        applyCurveQuadsToChunk(tx, tz, chunkKey, entry.getValue());
                    } else {
                        pendingCurveQuads.compute(targetKey, (k, existing) -> {
                            Map<Long, Map<Integer, int[]>> bySrc = existing != null ? new HashMap<>(existing) : new HashMap<>();
                            bySrc.put(chunkKey, entry.getValue());
                            return bySrc;
                        });
                    }
                }
            }
            applyPendingCurves(pos.x, pos.z, pendingCurveQuads.remove(chunkKey));
        }
    }

    private void applyPendingCurves(int chunkX, int chunkZ, @Nullable Map<Long, Map<Integer, int[]>> bySource) {
        if (bySource == null || bySource.isEmpty()) {
            return;
        }
        for (Map.Entry<Long, Map<Integer, int[]>> srcEntry : bySource.entrySet()) {
            applyCurveQuadsToChunk(chunkX, chunkZ, srcEntry.getKey(), srcEntry.getValue());
        }
    }

    private void applyCurveQuadsToChunk(int chunkX, int chunkZ, long sourceChunkKey, Map<Integer, int[]> bySy) {
        long colKey = packKey(0, chunkX, 0, chunkZ);
        for (Map.Entry<Integer, int[]> entry : bySy.entrySet()) {
            int sy = entry.getKey();
            long key0 = packKey(0, chunkX, sy, chunkZ);
            LodSection lod0 = sections.computeIfAbsent(key0, k -> new LodSection(getBrickPool(), 0, chunkX, sy, chunkZ));
            boolean changed;
            synchronized (lod0) {
                changed = lod0.setCurveModelQuadsForSource(sourceChunkKey, entry.getValue());
            }
            if (changed) {
                markSectionMeshDirty(key0);
                markNeighborMeshesDirty(0, chunkX, sy, chunkZ);
                dirtyDiskColumns.add(colKey);
            }
        }
    }

    private void applyTrackVoxelsToChunk(int chunkX, int chunkZ, List<CreateTrackCompat.TrackVoxel> trackVoxels) {
        Map<Integer, List<CreateTrackCompat.TrackVoxel>> bySy = new HashMap<>();
        for (CreateTrackCompat.TrackVoxel tv : trackVoxels) {
            int sy = tv.y() >> 4;
            if (sy < -4) {
                continue;
            }
            bySy.computeIfAbsent(sy, k -> new ArrayList<>()).add(tv);
        }
        long colKey = packKey(0, chunkX, 0, chunkZ);
        for (Map.Entry<Integer, List<CreateTrackCompat.TrackVoxel>> entry : bySy.entrySet()) {
            int sy = entry.getKey();
            long key0 = packKey(0, chunkX, sy, chunkZ);
            LodSection lod0 = sections.computeIfAbsent(key0, k -> new LodSection(getBrickPool(), 0, chunkX, sy, chunkZ));
            boolean changed = false;
            synchronized (lod0) {
                for (CreateTrackCompat.TrackVoxel tv : entry.getValue()) {
                    int lx = tv.x() & 15;
                    int ly = tv.y() & 15;
                    int lz = tv.z() & 15;
                    int prev = lod0.get(lx, ly, lz);
                    if (prev != 0 && LodSection.isSolidOpaqueTag((prev >>> 24) & 0xFF)) {
                        continue; // Never overwrite solid bridge parapets or terrain walls with lateral rail overhang
                    }
                    if (prev != tv.color()
                            || lod0.getAtlasUv(lx, ly, lz) != tv.atlasUv()
                            || lod0.getSubBox(lx, ly, lz) != tv.subBox()) {
                        lod0.set(lx, ly, lz, tv.color(), tv.atlasUv(), tv.subBox());
                        changed = true;
                    }
                }
            }
            if (changed) {
                markSectionMeshDirty(key0);
                markNeighborMeshesDirty(0, chunkX, sy, chunkZ);
                dirtyDiskColumns.add(colKey);
                if (!dev.seedgenlod.Config.FAST_SURFACE_MODE.get()) {
                    propagateUpward(0, chunkX, sy, chunkZ, lod0);
                }
            }
        }
    }

    private static boolean hasAnyAirOnY(LevelChunkSection section, int y) {
        if (section == null || section.hasOnlyAir()) {
            return true;
        }
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                if (!section.getBlockState(x, y, z).canOcclude()) {
                    return true;
                }
            }
        }
        return false;
    }

    private void propagateUpward(int childLevel, int childSx, int childSy, int childSz, LodSection childSection) {
        int currentLevel = childLevel;
        int sx = childSx;
        int sy = childSy;
        int sz = childSz;
        LodSection current = childSection;
        PyramidWorkScratch ws = WORK_SCRATCH.get();
        int[] childColors = ws.childColors;
        long[] childUvs = ws.childUvs;
        int[] pColors = ws.parentColors;
        long[] pUvs = ws.parentUvs;
        int[] pSubs = ws.parentSubBoxes;
        int[] pBids = ws.parentBlockIds;

        while (currentLevel < MAX_LOD_LEVEL) {
            int parentLevel = currentLevel + 1;
            int psx = Math.floorDiv(sx, 2);
            int psz = Math.floorDiv(sz, 2);
            boolean compressY = scaleY(parentLevel) > scaleY(currentLevel);
            int psy = compressY ? Math.floorDiv(sy, 2) : sy;

            int octX = Math.floorMod(sx, 2) * 8;
            int octY = compressY ? Math.floorMod(sy, 2) * 8 : 0;
            int octZ = Math.floorMod(sz, 2) * 8;
            int yCount = compressY ? 8 : 16;
            int dyStep = compressY ? 2 : 1;

            synchronized (current) {
                Arrays.fill(childUvs, 0L);
                current.extractToScratch(childColors, childUvs, null, null);
            }

            long parentKey = packKey(parentLevel, psx, psy, psz);
            LodSection parent = sections.computeIfAbsent(parentKey, k -> new LodSection(getBrickPool(), parentLevel, psx, psy, psz));

            boolean anyChanged = false;
            synchronized (parent) {
                boolean hasSub = parent.hasSubBoxes();
                boolean hasBid = parent.hasBlockIds();
                Arrays.fill(pUvs, 0L);
                if (hasSub) Arrays.fill(pSubs, 0);
                if (hasBid) Arrays.fill(pBids, 0);
                parent.extractToScratch(pColors, pUvs, hasSub ? pSubs : null, hasBid ? pBids : null);

                for (int z = 0; z < 8; z++) {
                    int cz = z * 2;
                    for (int x = 0; x < 8; x++) {
                        int cx = x * 2;
                        boolean colRefined = (currentLevel == 0) || current.isChildBoxRefined(cx, cz);
                        if (!colRefined) {
                            // Never let an ungenerated quadrant of a coarse intermediate section overwrite parent LODs with air
                            continue;
                        }
                        int px = octX + x;
                        int pz = octZ + z;
                        parent.markColumnRefined(px, pz);
                        for (int y = 0; y < yCount; y++) {
                            int cy = y * dyStep;
                            long downsampledUv = downsampleUvBoxArray(childColors, childUvs, cx, cy, cz, dyStep);
                            int downsampled = downsampleBoxArray(childColors, cx, cy, cz, dyStep);
                            int pIdx = LodSection.index(px, octY + y, pz);
                            if (pColors[pIdx] != downsampled || pUvs[pIdx] != downsampledUv
                                    || (hasSub && pSubs[pIdx] != 0) || (hasBid && pBids[pIdx] != 0)) {
                                pColors[pIdx] = downsampled;
                                pUvs[pIdx] = downsampledUv;
                                if (hasSub) pSubs[pIdx] = 0;
                                if (hasBid) pBids[pIdx] = 0;
                                anyChanged = true;
                            }
                        }
                    }
                }
                if (anyChanged) {
                    parent.fillFromArray(pColors, pUvs, hasSub ? pSubs : null, hasBid ? pBids : null);
                }
            }

            if (anyChanged) {
                markSectionMeshDirty(parentKey);
                markNeighborMeshesDirty(parentLevel, psx, psy, psz);
            }
            markDirtyDiskColumn(packKey(parentLevel, psx, 0, psz));
            currentLevel = parentLevel;
            sx = psx;
            sy = psy;
            sz = psz;
            current = parent;
        }
    }

    /**
     * Clears any stale coarse roofs/canopies left behind in existing LOD1..LOD7 parent sections
     * at sky section heights {@code sy > minPopulatedSy} where the authoritative LOD0 chunk is pure air.
     * Never allocates new parent sections when none exist in RAM.
     */
    private void clearStaleParentSkyQuadrants(int chunkSx, int chunkSz, int minPopulatedSy, long populatedMask) {
        if (minPopulatedSy == Integer.MAX_VALUE) {
            return;
        }
        int startSy = Math.max(-4, minPopulatedSy + 1);
        for (int skySy = startSy; skySy <= 20; skySy++) {
            if ((populatedMask & (1L << (skySy + 4))) != 0L) {
                continue;
            }
            clearEmptyChildSliceInParents(chunkSx, skySy, chunkSz);
        }
    }

    private void clearEmptyChildSliceInParents(int childSx, int childSy, int childSz) {
        PyramidWorkScratch ws = WORK_SCRATCH.get();
        int[] pColors = ws.parentColors;
        long[] pUvs = ws.parentUvs;
        int[] pSubs = ws.parentSubBoxes;
        int[] pBids = ws.parentBlockIds;

        // Clear exact LOD0 chunk sky sub-box inside existing LOD1..LOD4 parent sections
        for (int parentLevel = 1; parentLevel <= 4; parentLevel++) {
            int xzSpan = 1 << parentLevel;
            int boxW = 16 >> parentLevel; // 8, 4, 2, 1
            int psx = Math.floorDiv(childSx, xzSpan);
            int psz = Math.floorDiv(childSz, xzSpan);
            int sY = scaleY(parentLevel);
            int psy = Math.floorDiv(childSy, sY);
            long parentKey = packKey(parentLevel, psx, psy, psz);
            LodSection parent = sections.get(parentKey);
            if (parent == null || parent.isEmpty()) {
                continue;
            }
            int px0 = Math.floorMod(childSx, xzSpan) * boxW;
            int pz0 = Math.floorMod(childSz, xzSpan) * boxW;
            int vyCount = 16 / sY;
            int vy0 = Math.floorMod(childSy, sY) * vyCount;

            boolean anyChanged = false;
            synchronized (parent) {
                boolean hasSub = parent.hasSubBoxes();
                boolean hasBid = parent.hasBlockIds();
                Arrays.fill(pUvs, 0L);
                if (hasSub) Arrays.fill(pSubs, 0);
                if (hasBid) Arrays.fill(pBids, 0);
                parent.extractToScratch(pColors, pUvs, hasSub ? pSubs : null, hasBid ? pBids : null);
                for (int z = 0; z < boxW; z++) {
                    int pz = pz0 + z;
                    for (int x = 0; x < boxW; x++) {
                        int px = px0 + x;
                        for (int y = 0; y < vyCount; y++) {
                            int pIdx = LodSection.index(px, vy0 + y, pz);
                            if (pColors[pIdx] != 0 || pUvs[pIdx] != 0L
                                    || (hasSub && pSubs[pIdx] != 0) || (hasBid && pBids[pIdx] != 0)) {
                                pColors[pIdx] = 0;
                                pUvs[pIdx] = 0L;
                                if (hasSub) pSubs[pIdx] = 0;
                                if (hasBid) pBids[pIdx] = 0;
                                anyChanged = true;
                            }
                        }
                    }
                }
                if (anyChanged) {
                    parent.fillFromArray(pColors, pUvs, hasSub ? pSubs : null, hasBid ? pBids : null);
                }
            }
            if (anyChanged) {
                markSectionMeshDirty(parentKey);
                markNeighborMeshesDirty(parentLevel, psx, psy, psz);
                markDirtyDiskColumn(packKey(parentLevel, psx, 0, psz));
            }
        }
    }

    /**
     * Propagates coarse LOD1..LOD6 data upward into unrefined parent voxels up to LOD7 so distant
     * rings behind a fast-moving player always retain valid lower-detail geometry when fine rings evict.
     */
    private void propagateCoarseUpward(int childLevel, int childSx, int childSy, int childSz, LodSection childSection) {
        int currentLevel = childLevel;
        int sx = childSx;
        int sy = childSy;
        int sz = childSz;
        LodSection current = childSection;
        int boxX0 = 0;
        int boxZ0 = 0;
        int boxW = 16;
        PyramidWorkScratch ws = WORK_SCRATCH.get();
        int[] childColors = ws.childColors;
        long[] childUvs = ws.childUvs;
        int[] sampledColors = ws.sampledColors;
        long[] sampledUvs = ws.sampledUvs;
        int[] pColors = ws.parentColors;
        long[] pUvs = ws.parentUvs;
        int[] pSubs = ws.parentSubBoxes;
        int[] pBids = ws.parentBlockIds;

        while (currentLevel < MAX_LOD_LEVEL) {
            int parentLevel = currentLevel + 1;
            int psx = Math.floorDiv(sx, 2);
            int psz = Math.floorDiv(sz, 2);
            boolean compressY = scaleY(parentLevel) > scaleY(currentLevel);
            int psy = compressY ? Math.floorDiv(sy, 2) : sy;

            int octX = Math.floorMod(sx, 2) * 8;
            int octY = compressY ? Math.floorMod(sy, 2) * 8 : 0;
            int octZ = Math.floorMod(sz, 2) * 8;
            int yCount = compressY ? 8 : 16;
            int dyStep = compressY ? 2 : 1;

            int cX0 = boxX0 >> 1;
            int cZ0 = boxZ0 >> 1;
            int cW = Math.max(1, boxW >> 1);
            synchronized (current) {
                Arrays.fill(childUvs, 0L);
                current.extractToScratch(childColors, childUvs, null, null);
            }
            int ptr = 0;
            for (int dz = 0; dz < cW; dz++) {
                int cz = (cZ0 + dz) * 2;
                for (int dx = 0; dx < cW; dx++) {
                    int cx = (cX0 + dx) * 2;
                    for (int y = 0; y < yCount; y++) {
                        int cy = y * dyStep;
                        sampledUvs[ptr] = downsampleUvBoxArray(childColors, childUvs, cx, cy, cz, dyStep);
                        sampledColors[ptr] = downsampleBoxArray(childColors, cx, cy, cz, dyStep);
                        ptr++;
                    }
                }
            }

            long parentKey = packKey(parentLevel, psx, psy, psz);
            LodSection parent = sections.computeIfAbsent(parentKey, k -> new LodSection(getBrickPool(), parentLevel, psx, psy, psz));
            boolean anyChanged = false;
            synchronized (parent) {
                boolean hasSub = parent.hasSubBoxes();
                boolean hasBid = parent.hasBlockIds();
                Arrays.fill(pUvs, 0L);
                if (hasSub) Arrays.fill(pSubs, 0);
                if (hasBid) Arrays.fill(pBids, 0);
                parent.extractToScratch(pColors, pUvs, hasSub ? pSubs : null, hasBid ? pBids : null);

                ptr = 0;
                for (int dz = 0; dz < cW; dz++) {
                    int pz = octZ + cZ0 + dz;
                    for (int dx = 0; dx < cW; dx++) {
                        int px = octX + cX0 + dx;
                        if (parent.isColumnRefined(px, pz)) {
                            ptr += yCount;
                            continue;
                        }
                        for (int y = 0; y < yCount; y++) {
                            int colVal = sampledColors[ptr];
                            long uvVal = sampledUvs[ptr];
                            ptr++;
                            int pIdx = LodSection.index(px, octY + y, pz);
                            if (colVal != 0 || pColors[pIdx] != 0) {
                                if (pColors[pIdx] != colVal || pUvs[pIdx] != uvVal
                                        || (hasSub && pSubs[pIdx] != 0) || (hasBid && pBids[pIdx] != 0)) {
                                    pColors[pIdx] = colVal;
                                    pUvs[pIdx] = uvVal;
                                    if (hasSub) pSubs[pIdx] = 0;
                                    if (hasBid) pBids[pIdx] = 0;
                                    anyChanged = true;
                                }
                            }
                        }
                    }
                }
                if (anyChanged) {
                    parent.fillFromArray(pColors, pUvs, hasSub ? pSubs : null, hasBid ? pBids : null);
                }
            }

            if (anyChanged) {
                markSectionMeshDirty(parentKey);
                markNeighborMeshesDirty(parentLevel, psx, psy, psz);
                markDirtyDiskColumn(packKey(parentLevel, psx, 0, psz));
            }
            boxX0 = octX + cX0;
            boxZ0 = octZ + cZ0;
            boxW = cW;
            currentLevel = parentLevel;
            sx = psx;
            sy = psy;
            sz = psz;
            current = parent;
        }
    }

    /**
     * Array-backed linear-sRGB downsampling over unpacked child section scratch (zero SVDAG locks per voxel).
     */
    private static int downsampleBoxArray(int[] childColors, int bx, int by, int bz, int dyCount) {
        int opaqueRawCount = 0;
        int opaqueWeightSum = 0;
        int caveOpaqueWeightSum = 0;
        int emissiveOpaqueWeightSum = 0;
        int lavaWeightSum = 0;
        double opaqueR = 0.0, opaqueG = 0.0, opaqueB = 0.0;
        int interiorCount = 0;

        int thinCount = 0;
        int thinEmissiveCount = 0;
        double thinR = 0.0, thinG = 0.0, thinB = 0.0;
        int slabCount = 0;
        int slabEmissiveCount = 0;
        double slabR = 0.0, slabG = 0.0, slabB = 0.0;
        int partialCount = 0;
        int partialEmissiveCount = 0;
        double partialR = 0.0, partialG = 0.0, partialB = 0.0;
        int waterCount = 0;
        double waterR = 0.0, waterG = 0.0, waterB = 0.0;

        int transCount = 0;
        int transA = 0;
        double transR = 0.0, transG = 0.0, transB = 0.0;

        for (int dy = 0; dy < dyCount; dy++) {
            int sliceWeight = (dyCount > 1 && dy == dyCount - 1) ? 3 : 1;
            int yBase = ((by + dy) << 8) | bx;
            for (int dz = 0; dz < 2; dz++) {
                int i0 = yBase | ((bz + dz) << 4);
                for (int dx = 0; dx < 2; dx++) {
                    int c = childColors[i0 | dx];
                    if (c == 0) {
                        continue;
                    }
                    if (c == LodSection.SOLID_INTERIOR_SENTINEL) {
                        interiorCount++;
                        continue;
                    }
                    int a = (c >>> 24) & 0xFF;
                    int baseA = LodSection.baseShapeTag(a);
                    if (baseA == LodSection.TAG_CROSS) {
                        continue;
                    }
                    double lr = SRGB_TO_LINEAR[(c >>> 16) & 0xFF];
                    double lg = SRGB_TO_LINEAR[(c >>> 8) & 0xFF];
                    double lb = SRGB_TO_LINEAR[c & 0xFF];
                    if (a == LodSection.TAG_WATER) {
                        waterCount++;
                        waterR += lr;
                        waterG += lg;
                        waterB += lb;
                    } else if (a >= 0xF0) {
                        opaqueRawCount++;
                        opaqueWeightSum += sliceWeight;
                        if (a == LodSection.TAG_CAVE_OPAQUE) {
                            caveOpaqueWeightSum += sliceWeight;
                        } else if (a == LodSection.TAG_LAVA) {
                            lavaWeightSum += sliceWeight;
                        } else if (a == LodSection.TAG_EMISSIVE_OPAQUE) {
                            emissiveOpaqueWeightSum += sliceWeight;
                        }
                        opaqueR += lr * sliceWeight;
                        opaqueG += lg * sliceWeight;
                        opaqueB += lb * sliceWeight;
                    } else if (baseA == LodSection.TAG_SLAB) {
                        slabCount++;
                        if (LodSection.isEmissiveTag(a)) slabEmissiveCount++;
                        slabR += lr;
                        slabG += lg;
                        slabB += lb;
                    } else if (baseA == LodSection.TAG_THIN) {
                        thinCount++;
                        if (LodSection.isEmissiveTag(a)) thinEmissiveCount++;
                        thinR += lr;
                        thinG += lg;
                        thinB += lb;
                    } else if (baseA == LodSection.TAG_PARTIAL) {
                        partialCount++;
                        if (LodSection.isEmissiveTag(a)) partialEmissiveCount++;
                        partialR += lr;
                        partialG += lg;
                        partialB += lb;
                    } else {
                        transCount++;
                        transA += a;
                        transR += lr;
                        transG += lg;
                        transB += lb;
                    }
                }
            }
        }

        int boxVolume = 4 * dyCount;
        int solidTotal = opaqueRawCount + interiorCount;
        if (solidTotal == boxVolume && opaqueRawCount == 0) {
            return LodSection.SOLID_INTERIOR_SENTINEL;
        }
        if (interiorCount > 0 && opaqueRawCount == 0) {
            int haloCaveWeight = 0;
            double haloR = 0.0, haloG = 0.0, haloB = 0.0;
            int hx0 = Math.max(0, bx - 1);
            int hx1 = Math.min(15, bx + 2);
            int hy0 = Math.max(0, by - 1);
            int hy1 = Math.min(15, by + dyCount);
            int hz0 = Math.max(0, bz - 1);
            int hz1 = Math.min(15, bz + 2);
            for (int hy = hy0; hy <= hy1; hy++) {
                int yOff = hy << 8;
                for (int hz = hz0; hz <= hz1; hz++) {
                    int row = yOff | (hz << 4);
                    for (int hx = hx0; hx <= hx1; hx++) {
                        int nc = childColors[row | hx];
                        if (nc != LodSection.SOLID_INTERIOR_SENTINEL
                                && ((nc >>> 24) & 0xFF) == LodSection.TAG_CAVE_OPAQUE) {
                            haloCaveWeight++;
                            haloR += SRGB_TO_LINEAR[(nc >>> 16) & 0xFF];
                            haloG += SRGB_TO_LINEAR[(nc >>> 8) & 0xFF];
                            haloB += SRGB_TO_LINEAR[nc & 0xFF];
                        }
                    }
                }
            }
            if (haloCaveWeight > 0) {
                opaqueWeightSum = haloCaveWeight;
                caveOpaqueWeightSum = haloCaveWeight;
                opaqueR = haloR;
                opaqueG = haloG;
                opaqueB = haloB;
            } else {
                int wideCaveWeight = 0;
                int wideSurfaceWeight = 0;
                double wideR = 0.0, wideG = 0.0, wideB = 0.0;
                int wx0 = Math.max(0, bx - 2);
                int wx1 = Math.min(15, bx + 3);
                int wy0 = Math.max(0, by - 2);
                int wy1 = Math.min(15, by + dyCount + 1);
                int wz0 = Math.max(0, bz - 2);
                int wz1 = Math.min(15, bz + 3);
                for (int hy = wy0; hy <= wy1; hy++) {
                    int yOff = hy << 8;
                    for (int hz = wz0; hz <= wz1; hz++) {
                        int row = yOff | (hz << 4);
                        for (int hx = wx0; hx <= wx1; hx++) {
                            int nc = childColors[row | hx];
                            if (nc == 0 || nc == LodSection.SOLID_INTERIOR_SENTINEL) {
                                continue;
                            }
                            int nTag = (nc >>> 24) & 0xFF;
                            if (nTag == LodSection.TAG_CAVE_OPAQUE) {
                                wideCaveWeight++;
                                wideR += SRGB_TO_LINEAR[(nc >>> 16) & 0xFF];
                                wideG += SRGB_TO_LINEAR[(nc >>> 8) & 0xFF];
                                wideB += SRGB_TO_LINEAR[nc & 0xFF];
                            } else if (nTag == LodSection.TAG_OPAQUE) {
                                wideSurfaceWeight++;
                            }
                        }
                    }
                }
                if (wideCaveWeight > 0 && wideCaveWeight >= wideSurfaceWeight) {
                    opaqueWeightSum = wideCaveWeight;
                    caveOpaqueWeightSum = wideCaveWeight;
                    opaqueR = wideR;
                    opaqueG = wideG;
                    opaqueB = wideB;
                } else {
                    opaqueWeightSum = interiorCount;
                    if (wideSurfaceWeight == 0 && containsAnyCaveOpaque(childColors)) {
                        caveOpaqueWeightSum = interiorCount;
                    }
                    opaqueR = SRGB_TO_LINEAR[0x7D] * interiorCount;
                    opaqueG = SRGB_TO_LINEAR[0x7D] * interiorCount;
                    opaqueB = SRGB_TO_LINEAR[0x7D] * interiorCount;
                }
            }
        }
        if (opaqueWeightSum > 0) {
            int outTag;
            if (lavaWeightSum * 2 >= opaqueWeightSum) {
                outTag = LodSection.TAG_LAVA;
            } else if ((emissiveOpaqueWeightSum + lavaWeightSum) * 2 >= opaqueWeightSum) {
                outTag = LodSection.TAG_EMISSIVE_OPAQUE;
            } else if (caveOpaqueWeightSum * 2 >= opaqueWeightSum) {
                outTag = LodSection.TAG_CAVE_OPAQUE;
            } else {
                outTag = LodSection.TAG_OPAQUE;
            }
            return packLinearAverage(outTag, opaqueWeightSum, opaqueR, opaqueG, opaqueB);
        }
        if (slabCount > 0) {
            int outTag = (slabEmissiveCount * 2 >= slabCount)
                    ? (LodSection.TAG_SLAB | LodSection.EMISSIVE_PARTIAL_BIT) : LodSection.TAG_SLAB;
            return packLinearAverage(outTag, slabCount, slabR, slabG, slabB);
        }
        if (thinCount > 0) {
            int outTag = (thinEmissiveCount * 2 >= thinCount)
                    ? (LodSection.TAG_THIN | LodSection.EMISSIVE_PARTIAL_BIT) : LodSection.TAG_THIN;
            return packLinearAverage(outTag, thinCount, thinR, thinG, thinB);
        }
        if (waterCount > 0) {
            return packLinearAverage(LodSection.TAG_WATER, waterCount, waterR, waterG, waterB);
        }
        if (partialCount >= 2) {
            int outTag = (partialEmissiveCount * 2 >= partialCount)
                    ? LodSection.TAG_EMISSIVE_OPAQUE : LodSection.TAG_OPAQUE;
            return packLinearAverage(outTag, partialCount, partialR, partialG, partialB);
        }
        if (transCount > 0) {
            return packLinearAverage(transA / transCount, transCount, transR, transG, transB);
        }
        return interiorCount >= 2 ? LodSection.SOLID_INTERIOR_SENTINEL : 0;
    }

    private static boolean containsAnyCaveOpaque(int[] childColors) {
        for (int i = 0; i < LodSection.VOLUME; i++) {
            int c = childColors[i];
            if (c != 0 && c != LodSection.SOLID_INTERIOR_SENTINEL
                    && ((c >>> 24) & 0xFF) == LodSection.TAG_CAVE_OPAQUE) {
                return true;
            }
        }
        return false;
    }

    private static long downsampleUvBoxArray(int[] childColors, long[] childUvs, int bx, int by, int bz, int dyCount) {
        long[] candidates = UV_VOTE_SCRATCH.get();
        int opaqueN = 0;
        long fallbackUv = 0L;
        for (int dy = dyCount - 1; dy >= 0; dy--) {
            int yBase = ((by + dy) << 8) | bx;
            for (int dz = 0; dz < 2; dz++) {
                int i0 = yBase | ((bz + dz) << 4);
                for (int dx = 0; dx < 2; dx++) {
                    int idx = i0 | dx;
                    int c = childColors[idx];
                    if (c == 0) {
                        continue;
                    }
                    int a = (c >>> 24) & 0xFF;
                    if (a == LodSection.TAG_CROSS) {
                        continue;
                    }
                    long uv = childUvs[idx];
                    if (uv != 0L) {
                        if (a >= 0xF0) {
                            candidates[opaqueN++] = uv;
                        } else if (fallbackUv == 0L) {
                            fallbackUv = uv;
                        }
                    }
                }
            }
            if (opaqueN > 0) {
                break;
            }
        }
        if (opaqueN == 0) {
            return fallbackUv;
        }
        if (opaqueN == 1) {
            return candidates[0];
        }
        long bestUv = candidates[0];
        int bestVotes = 1;
        for (int i = 0; i < opaqueN; i++) {
            long u = candidates[i];
            int votes = 0;
            for (int j = 0; j < opaqueN; j++) {
                if (candidates[j] == u) {
                    votes++;
                }
            }
            if (votes > bestVotes) {
                bestVotes = votes;
                bestUv = u;
            }
        }
        return bestUv;
    }

    @Nullable
    public LodSection getSection(int level, int sx, int sy, int sz) {
        return sections.get(packKey(level, sx, sy, sz));
    }

    public LodSection getOrCreateSection(int level, int sx, int sy, int sz) {
        return sections.computeIfAbsent(packKey(level, sx, sy, sz), k -> new LodSection(getBrickPool(), level, sx, sy, sz));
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
        double len = Math.sqrt(dirX * dirX + dirY * dirY + dirZ * dirZ);
        if (len < 1e-6) {
            return null;
        }
        double invLen = 1.0 / len;
        double dx = dirX * invLen;
        double dy = dirY * invLen;
        double dz = dirZ * invLen;

        double t = Math.max(0.0, minDistBlocks);
        while (t <= maxDistBlocks) {
            double wx = camX + dx * t;
            double wy = camY + dy * t;
            double wz = camZ + dz * t;
            if (wy < -64.0 || wy > 320.0) {
                t += 16.0;
                continue;
            }
            double cheb = Math.max(Math.abs(wx - camX), Math.abs(wz - camZ));
            int level;
            if (cheb < 256.0) level = 0;
            else if (cheb < 640.0) level = 1;
            else if (cheb < 1408.0) level = 2;
            else if (cheb < 3072.0) level = 3;
            else if (cheb < 6656.0) level = 4;
            else if (cheb < 14336.0) level = 5;
            else if (cheb < 30720.0) level = 6;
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
    }

    public record RaycastTarget(int lodLevel, int stepN, int sx, int sy, int sz, double distanceBlocks) {
    }

    @Nullable
    public LodSection getSection(long packedKey) {
        return sections.get(packedKey);
    }

    public Set<Long> drainDirtyMeshKeys(int maxCount) {
        if (dirtyMeshKeys.isEmpty() || maxCount <= 0) {
            return Set.of();
        }
        int centerX = this.priorityCenterChunkX;
        int centerZ = this.priorityCenterChunkZ;
        PyramidWorkScratch ws = WORK_SCRATCH.get();
        LongArrayList[] buckets = ws.dirtyBuckets;
        for (int i = 0; i < buckets.length; i++) {
            buckets[i].clear();
        }
        // Unboxed O(N) 5-shell radial bucketing: scans without boxing/allocations and only sorts the winning shell(s)
        for (Long boxed : dirtyMeshKeys) {
            long k = boxed;
            int lvl = unpackLevel(k);
            int scale = 1 << lvl;
            int dist = Math.max(
                    Math.abs(unpackSx(k) * scale + (scale >> 1) - centerX),
                    Math.abs(unpackSz(k) * scale + (scale >> 1) - centerZ)
            );
            int b = (dist <= 4) ? 0 : ((dist <= 12) ? 1 : ((dist <= 28) ? 2 : ((dist <= 64) ? 3 : 4)));
            buckets[b].add(k);
        }

        Set<Long> drained = new java.util.LinkedHashSet<>(Math.min(maxCount, 64));
        for (int b = 0; b < buckets.length && drained.size() < maxCount; b++) {
            LongArrayList list = buckets[b];
            if (list.isEmpty()) {
                continue;
            }
            if (list.size() > 1 && (list.size() <= 1024 || drained.size() + list.size() > maxCount)) {
                list.sort((a, c) -> {
                    int la = unpackLevel(a);
                    int lc = unpackLevel(c);
                    int sa = 1 << la;
                    int sc = 1 << lc;
                    int da = Math.max(Math.abs(unpackSx(a) * sa + (sa >> 1) - centerX),
                            Math.abs(unpackSz(a) * sa + (sa >> 1) - centerZ));
                    int dc = Math.max(Math.abs(unpackSx(c) * sc + (sc >> 1) - centerX),
                            Math.abs(unpackSz(c) * sc + (sc >> 1) - centerZ));
                    int cmp = Integer.compare((da >> 2) + (la << 1), (dc >> 2) + (lc << 1));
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
            for (int i = 0; i < list.size() && drained.size() < maxCount; i++) {
                long k = list.getLong(i);
                if (dirtyMeshKeys.remove(k)) {
                    drained.add(k);
                }
            }
        }
        return drained;
    }

    public int getSectionCount() {
        return sections.size();
    }

    public int getDirtyMeshCount() {
        return dirtyMeshKeys.size();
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
            for (LodSection sec : loaded) {
                sec.clearDirtyDisk();
                long key = packKey(sec.lodLevel, sec.sx, sec.sy, sec.sz);
                LodSection existing = sections.putIfAbsent(key, sec);
                if (existing != null) {
                    if (sec.lodLevel > 0) {
                        int[] diskColors;
                        long[] diskUvs;
                        synchronized (sec) {
                            diskColors = sec.exportColorsForDisk();
                            diskUvs = sec.exportUvsForDisk();
                        }
                        boolean changed;
                        synchronized (existing) {
                            boolean prevDirtyDisk = existing.isDirtyDisk();
                            changed = existing.fillCoarseColumns(diskColors, diskUvs);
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
                markSectionMeshDirty(key);
                markNeighborMeshesDirty(sec.lodLevel, sec.sx, sec.sy, sec.sz);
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
                        if (!sec.isEmpty()) {
                            propagateUpward(0, sx, sec.sy, sz, sec);
                        }
                    }
                }
                List<RegionWorldGenLevel.OverhangBlock> waitingForCenter;
                List<CreateTrackCompat.TrackVoxel> waitingTracks;
                Map<Long, Map<Integer, int[]>> waitingCurves;
                synchronized (overhangLock) {
                    generatedSeedChunks.add(centerKey);
                    waitingForCenter = pendingOverhangs.remove(centerKey);
                    waitingTracks = pendingTrackVoxels.remove(centerKey);
                    waitingCurves = pendingCurveQuads.remove(centerKey);
                }
                if (waitingForCenter != null && !waitingForCenter.isEmpty()) {
                    applyOverhangBlocksToChunk(sx, sz, waitingForCenter);
                }
                if (waitingTracks != null && !waitingTracks.isEmpty()) {
                    applyTrackVoxelsToChunk(sx, sz, waitingTracks);
                }
                applyPendingCurves(sx, sz, waitingCurves);
            } else if (lodLevel < MAX_LOD_LEVEL) {
                int pLevel = lodLevel + 1;
                int psx = Math.floorDiv(sx, 2);
                int psz = Math.floorDiv(sz, 2);
                if (!hasQuadrantContent(pLevel, psx, psz, sx, sz)) {
                    for (LodSection sec : activeSections) {
                        if (!sec.isEmpty()) {
                            propagateCoarseUpward(lodLevel, sx, sec.sy, sz, sec);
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
        lifecycleLock.readLock().lock();
        try {
            if (closed) {
                return new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
            }
            return evictDistantFineLodsLocked(
                    playerChunkX, playerChunkZ, lod0KeepChunks, requireCleanParent, isParentGpuReady,
                    altitudeAboveGround, altitudeThreshold, focusChunkX, focusChunkZ, focusKeepChunks);
        } finally {
            lifecycleLock.readLock().unlock();
        }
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
            int focusKeepChunks) {
        it.unimi.dsi.fastutil.longs.LongOpenHashSet evictedColumns = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        int keep0 = Math.max(lod0KeepChunks, 36);
        int keep1 = 60;
        if (altitudeAboveGround > altitudeThreshold) {
            double excess = altitudeAboveGround - altitudeThreshold;
            double shrink = 1.0 / (1.0 + excess / 140.0);
            keep0 = Math.max(6, (int) Math.round(keep0 * shrink));
            keep1 = Math.max(16, (int) Math.round(keep1 * Math.max(0.28, shrink)));
        }
        int[] keepRadiusByLevel = {keep0, keep1, 112, 192};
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
            if (pinnedFocus || dist <= keepRadiusByLevel[sec.lodLevel] || sec.isDirtyDisk() || sec.isDirtyMesh()) {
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
            boolean anyDirty = false;
            boolean hasAnyNonEmpty = false;
            for (LodSection sec : colSections) {
                if (sec.isDirtyDisk() || sec.isDirtyMesh()) {
                    anyDirty = true;
                    break;
                }
                if (!sec.isEmpty()) {
                    hasAnyNonEmpty = true;
                }
            }
            if (anyDirty) {
                continue;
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
                                propagateUpward(0, colSx, sec.sy, colSz, sec);
                            } else {
                                propagateCoarseUpward(level, colSx, sec.sy, colSz, sec);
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
            colPendingMeshKeys.remove(colKey);
            for (LodSection sec : colSections) {
                long secKey = packKey(sec.lodLevel, sec.sx, sec.sy, sec.sz);
                if (sections.remove(secKey, sec)) {
                    sec.close();
                    pendingGpuEvictions.add(secKey);
                }
            }
            evictedColumns.add(colKey);
            if (level == 0) {
                long chunkKey = ChunkPos.asLong(colSx, colSz);
                generatedSeedChunks.remove(chunkKey);
                // Allow evicted real chunks to be regenerated by Seedgen if player returns later
                authoredChunks.remove(chunkKey);
            }
        }
        return evictedColumns;
    }

    @Nullable
    public int[] sampleColumnSurfaceYRange(int level, int sx, int sz) {
        int scaleY = scaleY(level);
        int secBlocksY = 16 * scaleY;
        int minSy = Math.floorDiv(-64, secBlocksY);
        int maxSy = Math.floorDiv(320, secBlocksY);
        int foundMin = Integer.MAX_VALUE;
        int foundMax = Integer.MIN_VALUE;
        long populatedMask = 0L;
        int minPopulatedSy = Integer.MAX_VALUE;
        for (int sy = minSy; sy <= maxSy; sy++) {
            LodSection sec = sections.get(packKey(level, sx, sy, sz));
            if (sec != null && !sec.isEmpty()) {
                int y0 = sy * secBlocksY;
                int y1 = y0 + secBlocksY;
                if (y0 < foundMin) foundMin = y0;
                if (y1 > foundMax) foundMax = y1;
            }
        }
        return (foundMin <= foundMax) ? new int[]{foundMin, foundMax} : null;
    }

    /**
     * Fast lock-free top solid terrain Y lookup across LOD levels [minLevel..maxLevel] for heightfield shadow clipmaps.
     * Returns {@code Float.NEGATIVE_INFINITY} when no column covers {@code (wx, wz)}.
     */
    public float sampleTopHeightAtWorldXZ(int minLevel, int maxLevel, int wx, int wz) {
        for (int level = minLevel; level <= maxLevel; level++) {
            int sXZ = scaleXZ(level);
            int sY = scaleY(level);
            int spanXZ = 16 * sXZ;
            int sx = Math.floorDiv(wx, spanXZ);
            int sz = Math.floorDiv(wz, spanXZ);
            int lx = Math.floorDiv(Math.floorMod(wx, spanXZ), sXZ);
            int lz = Math.floorDiv(Math.floorMod(wz, spanXZ), sXZ);
            int secBlocksY = 16 * sY;
            int minSy = Math.floorDiv(-64, secBlocksY);
            int maxSy = Math.floorDiv(320, secBlocksY);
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
    }

    /**
     * Bulk heightmap extraction for a single column (level, sx, sz) decoding each section at most once
     * into caller scratch instead of scanning per pixel. Returns true if at least 1 cell was populated.
     */
    public boolean extractColumnHeightmap256(int level, int sx, int sz, float[] out256) {
        Arrays.fill(out256, Float.NEGATIVE_INFINITY);
        int sY = scaleY(level);
        int secBlocksY = 16 * sY;
        int minSy = Math.floorDiv(-64, secBlocksY);
        int maxSy = Math.floorDiv(320, secBlocksY);
        PyramidWorkScratch ws = WORK_SCRATCH.get();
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
                    if (out256[colIdx] > -1500.0f) {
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
                        if (tag != LodSection.TAG_CROSS && tag != LodSection.TAG_WATER) {
                            out256[colIdx] = (baseVoxelY + ly + 1) * (float) sY;
                            remaining--;
                            break;
                        }
                    }
                }
            }
        }
        return remaining < 256;
    }

    private boolean hasRefinedQuadrant(int parentLevel, int psx, int psz, int childSx, int childSz) {
        int octX = Math.floorMod(childSx, 2) * 8;
        int octZ = Math.floorMod(childSz, 2) * 8;
        int minSy = -4;
        int maxSy = (parentLevel == 0) ? 20 : 12;
        long populatedMask = 0L;
        int minPopulatedSy = Integer.MAX_VALUE;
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
        int octX = Math.floorMod(childSx, 2) * 8;
        int octZ = Math.floorMod(childSz, 2) * 8;
        int minSy = -4;
        int maxSy = (parentLevel == 0) ? 20 : 12;
        long populatedMask = 0L;
        int minPopulatedSy = Integer.MAX_VALUE;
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
        int quadMask = 0;
        int minSy = -4;
        int maxSy = 12;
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
        int minSy = -4;
        int maxSy = (level == 0) ? 20 : 12;
        long populatedMask = 0L;
        int minPopulatedSy = Integer.MAX_VALUE;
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
        if (colKeys.size() < maxColumns) {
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
            for (int sy = -8; sy <= 32; sy++) {
                LodSection sec = sections.get(packKey(level, sx, sy, sz));
                if (sec == null) {
                    continue;
                }
                if (sec.isEmpty()) {
                    sec.clearDirtyDisk();
                } else {
                    colSections.add(sec);
                }
            }
            if (colSections.isEmpty()) {
                regionStorage.deleteColumn(level, sx, sz);
            } else {
                regionStorage.saveColumn(level, sx, sz, colSections);
            }
        }
    }

    public boolean hasAnyNonEmptySection(int level, int sx, int sz) {
        int minSy = -4;
        int maxSy = (level == 0) ? 20 : 12;
        long populatedMask = 0L;
        int minPopulatedSy = Integer.MAX_VALUE;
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
        if (sy >= 20) {
            return null;
        }
        long[] mask = null;
        int[] solidCounts = null;
        PyramidWorkScratch ws = WORK_SCRATCH.get();
        int[] scanColors = ws.childColors;
        long[] scanUvs = ws.childUvs;
        int maxCheckSy = (lodLevel == 0) ? 20 : 8;
        for (int testSy = sy + 1; testSy <= maxCheckSy; testSy++) {
            LodSection above = sections.get(packKey(lodLevel, sx, testSy, sz));
            if (above == null || above.isEmpty()) {
                continue;
            }
            if (solidCounts == null) {
                solidCounts = new int[256];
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
                        continue;
                    }
                    int tag = (c >>> 24) & 0xFF;
                    if (c != LodSection.SOLID_INTERIOR_SENTINEL && tag == LodSection.TAG_CAVE_OPAQUE) {
                        if (mask == null) mask = new long[4];
                        mask[col >>> 6] |= (1L << (col & 63));
                    } else if (c == LodSection.SOLID_INTERIOR_SENTINEL || tag == LodSection.TAG_OPAQUE) {
                        if (++solidCounts[col] >= 5) {
                            if (mask == null) mask = new long[4];
                            mask[col >>> 6] |= (1L << (col & 63));
                        }
                    }
                }
            }
        }
        return mask;
    }

    private static boolean isUndergroundCaveVoxel(
            int x, int y, int z, int wy, int idx, int col, boolean belowNonOccluding,
            boolean[] opaqueMask, int[] caveSolidCover, int[] caveSurfaceRoofY, boolean[] passedCaveRoof
    ) {
        if (passedCaveRoof[col]) {
            return true;
        }
        int roofY = caveSurfaceRoofY[col];
        if (roofY != Integer.MIN_VALUE && wy <= roofY - 2 && caveSolidCover[col] >= 2) {
            if (belowNonOccluding) {
                return true; // Ceiling underside (including y == 0 section boundaries) above an underground void
            }
            if ((x > 0 && !opaqueMask[idx - 1] && (passedCaveRoof[col - 1] || caveSolidCover[col - 1] >= 2))
                    || (x < 15 && !opaqueMask[idx + 1] && (passedCaveRoof[col + 1] || caveSolidCover[col + 1] >= 2))
                    || (z > 0 && !opaqueMask[idx - 16] && (passedCaveRoof[col - 16] || caveSolidCover[col - 16] >= 2))
                    || (z < 15 && !opaqueMask[idx + 16] && (passedCaveRoof[col + 16] || caveSolidCover[col + 16] >= 2))) {
                return true; // Interior cave wall facing covered cavern air
            }
            if ((x == 0 || x == 15 || z == 0 || z == 15)
                    && ((wy < 64 && caveSolidCover[col] >= 4 && wy <= roofY - 6)
                            || (caveSolidCover[col] >= 10 && wy <= roofY - 12)
                            || (caveSolidCover[col] >= 4 && wy <= roofY - 5
                                    && hasAdjacentPassedCaveRoof(x, z, col, passedCaveRoof)))) {
                return true; // Deep underground border wall beneath solid overburden (lowland & mountain caves)
            }
        }
        return false;
    }

    private static boolean hasAdjacentPassedCaveRoof(int x, int z, int col, boolean[] passedCaveRoof) {
        return (x > 0 && passedCaveRoof[col - 1])
                || (x < 15 && passedCaveRoof[col + 1])
                || (z > 0 && passedCaveRoof[col - 16])
                || (z < 15 && passedCaveRoof[col + 16]);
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
            dirtyMeshKeys.clear();
            colPendingMeshKeys.clear();
            dirtyDiskColumns.clear();
            dirtyDiskQueue.clear();
            authoredChunks.clear();
            generatedSeedChunks.clear();
            pendingOverhangs.clear();
            pendingTrackVoxels.clear();
            pendingCurveQuads.clear();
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

