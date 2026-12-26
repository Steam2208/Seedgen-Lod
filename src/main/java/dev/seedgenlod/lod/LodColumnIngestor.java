package dev.seedgenlod.lod;

import dev.seedgenlod.Config;
import dev.seedgenlod.bake.NoiseGraphCompiler;
import dev.seedgenlod.bake.WorldBakeManager;
import dev.seedgenlod.compat.create.CreateTrackCompat;
import dev.seedgenlod.visual.BlockPalette;
import dev.seedgenlod.visual.BlockVisualResolver;
import dev.seedgenlod.worldgen.AutonomousWorldGenEngine;
import dev.seedgenlod.worldgen.context.RegionWorldGenLevel;
import dev.seedgenlod.worldgen.terrain.SeedTerrainGenerator;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Handles thread-safe ingestion of real chunks, snapshots, fast surface columns,
 * and autonomous coarse/fine LOD columns into {@link LodWorldPyramid}, including
 * cross-chunk overhang, curved track quad, and pending overlay application.
 */
final class LodColumnIngestor {
    private final LodWorldPyramid pyramid;
    private final LodPyramidPropagator propagator;

    private static final int MAX_RETAINED_OVERHANG_CHUNKS = 4096;
    private static final int MAX_PENDING_OVERHANG_CHUNKS = 4096;
    private static final int MAX_PENDING_CURVE_CHUNKS = 2048;

    private static final class IngestScratch {
        final int[] airGapAfterRoof = new int[256];
        final boolean[] passedFloatingGap = new boolean[256];
        final int[] postGapStoneCount = new int[256];
        final boolean[] fiSeenUpper = new boolean[256];
        final boolean[] fiDone = new boolean[256];
        final int[] fiUpperBotY = new int[256];
        final int[] fiAirRun = new int[256];
        final int[] fiGapMaxSky = new int[256];
        final boolean[] aboveBottomOpaque = new boolean[256];
        final boolean[] belowTopOpaque = new boolean[256];
    }

    private static final ThreadLocal<IngestScratch> INGEST_SCRATCH = ThreadLocal.withInitial(IngestScratch::new);

    private final Set<Long> generatedSeedChunks = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<Long, List<RegionWorldGenLevel.OverhangBlock>> pendingOverhangs = new ConcurrentHashMap<>();
    private final Map<Long, List<RegionWorldGenLevel.OverhangBlock>> retainedOverhangs = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, List<RegionWorldGenLevel.OverhangBlock>> eldest) {
            return size() > MAX_RETAINED_OVERHANG_CHUNKS;
        }
    };
    private final ConcurrentHashMap<Long, List<CreateTrackCompat.TrackVoxel>> pendingTrackVoxels = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Map<Long, Map<Integer, int[]>>> pendingCurveQuads = new ConcurrentHashMap<>();
    private final Object overhangLock = new Object();
    private volatile int observedMinSectionY = Integer.MIN_VALUE;

    LodColumnIngestor(LodWorldPyramid pyramid, LodPyramidPropagator propagator) {
        this.pyramid = pyramid;
        this.propagator = propagator;
    }

    private void recordMinSectionY(int minSectionY) {
        int prev = this.observedMinSectionY;
        if (prev == Integer.MIN_VALUE || minSectionY < prev) {
            this.observedMinSectionY = minSectionY;
        }
    }

    private int resolveMinSectionY() {
        int observed = this.observedMinSectionY;
        return observed != Integer.MIN_VALUE ? observed : -2048;
    }

    void onChunkEvicted(long chunkKey) {
        generatedSeedChunks.remove(chunkKey);
        synchronized (overhangLock) {
            retainedOverhangs.remove(chunkKey);
        }
    }

    void removePendingOverhangs(long chunkKey) {
        pendingOverhangs.remove(chunkKey);
        synchronized (overhangLock) {
            retainedOverhangs.remove(chunkKey);
        }
    }

    void clearPending() {
        generatedSeedChunks.clear();
        pendingOverhangs.clear();
        synchronized (overhangLock) {
            retainedOverhangs.clear();
        }
        pendingTrackVoxels.clear();
        pendingCurveQuads.clear();
        observedMinSectionY = Integer.MIN_VALUE;
    }

    void applyPendingOnLoadedChunk(int sx, int sz) {
        long centerKey = ChunkPos.asLong(sx, sz);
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
    }

    /** Computes quantized top voxel Y for direct LOD column ingestion while keeping oceans below sea surface. */
    private static int directColumnTopVoxelY(int h, int scaleY, boolean hasWaterSea, int seaLevel, int worldSeaVoxelY) {
        int topV = scaleY == 1 ? h : (Math.floorDiv((h + 1) + (scaleY >> 1), scaleY) - 1);
        if (scaleY > 1 && hasWaterSea && h < seaLevel && topV >= worldSeaVoxelY) {
            return worldSeaVoxelY - 1;
        }
        return topV;
    }

    void ingestDirectLodColumnLocked(SeedTerrainGenerator.FastLodSectionColumn col) {
        int level = col.lodLevel();
        int scaleXZ = LodWorldPyramid.scaleXZ(level);
        int scaleY = LodWorldPyramid.scaleY(level);
        int sectionSpanXZ = 16 * scaleXZ;

        if (level == 0 && pyramid.isChunkAuthoredInternal(ChunkPos.asLong(col.sx(), col.sz()))) {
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
        LodPyramidScratch ws = LodPyramidScratch.get();
        int[] bufC = ws.secColors;
        long[] bufUv = ws.secUvs;
        int[] bufSub = ws.secSubBoxes;
        int directWaterSub = (scaleY > 1 && col.hasWaterSea())
                ? LodSection.encodeSurfaceWaterTopSubBox(col.seaLevel() - 1, worldSeaVoxelY, scaleY, col.seaLevel())
                : 0;

        for (int sy = minSy; sy <= maxSy; sy++) {
            final int secY = sy;
            int secMinVoxelY = secY * 16;
            long key = LodWorldPyramid.packKey(level, col.sx(), secY, col.sz());
            LodSection lodSec = pyramid.getOrCreateInternalSection(key, level, col.sx(), secY, col.sz());

            Arrays.fill(bufC, 0);
            Arrays.fill(bufUv, 0L);
            if (directWaterSub != 0) {
                Arrays.fill(bufSub, 0);
            }
            boolean anyVoxel = false;
            boolean anySub = false;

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
                            int sb = 0;
                            if (ly > topVoxelY) {
                                c = waterColor;
                                uv = waterUv;
                                if (directWaterSub != 0 && ly == seaVoxelY) {
                                    sb = directWaterSub;
                                    anySub = true;
                                }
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
                            if (directWaterSub != 0) {
                                bufSub[i00] = sb;
                                bufSub[i10] = sb;
                                bufSub[i01] = sb;
                                bufSub[i11] = sb;
                            }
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
                    lodSec.fillFromArray(bufC, bufUv, anySub ? bufSub : null, null);
                    lodSec.collapseInterior();
                }
                pyramid.markSectionMeshDirty(key);
            }
            pyramid.markDirtyDiskColumn(LodWorldPyramid.packKey(level, col.sx(), 0, col.sz()));
        }
    }

    void ingestFastSurfaceLocked(SeedTerrainGenerator.FastSurfaceChunk fast) {
        long chunkKey = ChunkPos.asLong(fast.chunkX(), fast.chunkZ());
        if (pyramid.isChunkAuthoredInternal(chunkKey)) {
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
        LodPyramidScratch ws = LodPyramidScratch.get();
        int[] bufC = ws.secColors;
        long[] bufUv = ws.secUvs;

        int minPopulatedSy = Integer.MAX_VALUE;
        for (int sy = minSy; sy <= maxSy; sy++) {
            final int secY = sy;
            int secMinY = secY * 16;
            int secMaxY = secMinY + 15;
            long key0 = LodWorldPyramid.packKey(0, fast.chunkX(), secY, fast.chunkZ());
            LodSection lod0 = pyramid.getOrCreateInternalSection(key0, 0, fast.chunkX(), secY, fast.chunkZ());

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
                if (sy < minPopulatedSy) {
                    minPopulatedSy = sy;
                }
                synchronized (lod0) {
                    lod0.fillFromArray(bufC, bufUv);
                    lod0.collapseInterior();
                }
                pyramid.markSectionMeshDirty(key0);
                pyramid.markDirtyDiskColumn(LodWorldPyramid.packKey(0, fast.chunkX(), 0, fast.chunkZ()));
                propagator.propagateUpward(0, fast.chunkX(), sy, fast.chunkZ(), lod0);
            }
        }
        if (minPopulatedSy != Integer.MAX_VALUE) {
            propagator.clearStaleParentSkyQuadrants(fast.chunkX(), fast.chunkZ(), minPopulatedSy);
        }
    }

    void ingestAutonomousColumnLocked(AutonomousWorldGenEngine.GeneratedLodColumn col) {
        int level = col.lodLevel();
        long centerKey = ChunkPos.asLong(col.sx(), col.sz());
        if (level == 0 && pyramid.isChunkAuthoredInternal(centerKey)) {
            pendingOverhangs.remove(centerKey);
            return;
        }
        int maxPopulatedSy = Integer.MIN_VALUE;
        int minTouchedSy = Integer.MAX_VALUE;
        int maxTouchedSy = Integer.MIN_VALUE;
        for (AutonomousWorldGenEngine.GeneratedSectionData secData : col.sections()) {
            long key = LodWorldPyramid.packKey(level, col.sx(), secData.sy(), col.sz());
            LodSection sec = pyramid.getOrCreateInternalSection(key, level, col.sx(), secData.sy(), col.sz());
            boolean wasNonEmpty;
            boolean changed;
            boolean unchangedContent = false;
            synchronized (sec) {
                wasNonEmpty = !sec.isEmpty();
                if (level == 0) {
                    if (wasNonEmpty
                            && sec.matchesVoxels(secData.colors(), secData.uvs(), secData.subBoxes(), secData.blockIds())
                            && sec.matchesBlockLights(secData.blockLights())
                            && sec.matchesSkyLightGrid(secData.skyLights())) {
                        changed = false;
                        unchangedContent = true;
                    } else {
                        boolean keepDense = LodSection.canAcceptDenseStaging(pyramid.getDirtyMeshCount());
                        sec.fillFromArrayDeferred(secData.colors(), secData.uvs(), secData.subBoxes(), secData.blockIds(), true);
                        sec.collapseInterior();
                        if (!keepDense) {
                            sec.commitDenseToSvdag();
                        }
                        sec.setBlockLightGrid(secData.blockLights());
                        sec.setSkyLightGrid(secData.skyLights());
                        sec.setOriginFlags(LodSection.ORIGIN_SEEDGEN);
                        changed = true;
                    }
                } else {
                    changed = sec.fillCoarseColumns(secData.colors(), secData.uvs(), secData.subBoxes());
                    if (secData.skyLights() != null && sec.getRefinedColCount() == 0) {
                        sec.setSkyLightGrid(secData.skyLights());
                    }
                }
            }
            int sy = secData.sy();
            if (changed) {
                if (sy < minTouchedSy) minTouchedSy = sy;
                if (sy > maxTouchedSy) maxTouchedSy = sy;
                if (!sec.isEmpty() || wasNonEmpty) {
                    pyramid.markSectionMeshDirty(key);
                }
                pyramid.markNeighborMeshesDirty(level, col.sx(), sy, col.sz());
                if (!col.surfaceOnlyPass()) {
                    pyramid.markDirtyDiskColumn(LodWorldPyramid.packKey(level, col.sx(), 0, col.sz()));
                }
            } else if (unchangedContent && !col.surfaceOnlyPass()) {
                // Pass 1 skips disk/upward propagation, so pass 2 still ensures promotion even when voxels matched.
                pyramid.markDirtyDiskColumn(LodWorldPyramid.packKey(level, col.sx(), 0, col.sz()));
            }
            if (level == 0) {
                if (!sec.isEmpty() && sy > maxPopulatedSy) {
                    maxPopulatedSy = sy;
                }
                if (!col.surfaceOnlyPass() && (!sec.isEmpty() || wasNonEmpty || sec.hasBlockLights())) {
                    propagator.propagateUpward(0, col.sx(), sy, col.sz(), sec);
                }
            } else if (changed && (!sec.isEmpty() || wasNonEmpty || sec.hasBlockLights())) {
                propagator.propagateCoarseUpward(level, col.sx(), sy, col.sz(), sec);
            }
        }
        if (level == 0) {
            if (minTouchedSy <= maxTouchedSy) {
                pyramid.propagateBlockLightForColumn(0, col.sx(), col.sz(), minTouchedSy, maxTouchedSy, !col.surfaceOnlyPass());
            }
            if (!col.surfaceOnlyPass() && maxPopulatedSy != Integer.MIN_VALUE) {
                propagator.clearStaleParentSkyQuadrants(col.sx(), col.sz(), maxPopulatedSy);
            }
            recordAndApplyOverhangs(col.sx(), col.sz(), col.neighborOverhangs());
        }
    }

    void recordAndApplyOverhangs(
            int chunkX,
            int chunkZ,
            Map<Long, List<RegionWorldGenLevel.OverhangBlock>> neighborOverhangs
    ) {
        long centerKey = ChunkPos.asLong(chunkX, chunkZ);
        List<RegionWorldGenLevel.OverhangBlock> waitingForCenter;
        List<CreateTrackCompat.TrackVoxel> waitingTracks;
        Map<Long, Map<Integer, int[]>> waitingCurves;
        List<Map.Entry<Long, List<RegionWorldGenLevel.OverhangBlock>>> readyNeighbors = new ArrayList<>();
        synchronized (overhangLock) {
            generatedSeedChunks.add(centerKey);
            waitingForCenter = pendingOverhangs.remove(centerKey);
            List<RegionWorldGenLevel.OverhangBlock> retained = retainedOverhangs.get(centerKey);
            if (retained != null && !retained.isEmpty()) {
                List<RegionWorldGenLevel.OverhangBlock> combined = new ArrayList<>(
                        retained.size() + (waitingForCenter != null ? waitingForCenter.size() : 0));
                combined.addAll(retained);
                if (waitingForCenter != null) {
                    combined.addAll(waitingForCenter);
                    retained.addAll(waitingForCenter);
                }
                waitingForCenter = combined;
            } else if (waitingForCenter != null && !waitingForCenter.isEmpty()) {
                retainedOverhangs.put(centerKey, new ArrayList<>(waitingForCenter));
            }
            waitingTracks = pendingTrackVoxels.remove(centerKey);
            waitingCurves = pendingCurveQuads.remove(centerKey);

            for (Map.Entry<Long, List<RegionWorldGenLevel.OverhangBlock>> entry : neighborOverhangs.entrySet()) {
                long neighborKey = entry.getKey();
                List<RegionWorldGenLevel.OverhangBlock> blocks = entry.getValue();
                if (blocks == null || blocks.isEmpty() || pyramid.isChunkAuthoredInternal(neighborKey)) {
                    continue;
                }
                if (generatedSeedChunks.contains(neighborKey)) {
                    retainedOverhangs.compute(neighborKey, (k, existing) -> {
                        List<RegionWorldGenLevel.OverhangBlock> merged = existing != null ? existing : new ArrayList<>(blocks.size());
                        merged.addAll(blocks);
                        return merged;
                    });
                    readyNeighbors.add(entry);
                } else {
                    if (pendingOverhangs.size() >= MAX_PENDING_OVERHANG_CHUNKS && !pendingOverhangs.containsKey(neighborKey)) {
                        var evictIt = pendingOverhangs.keySet().iterator();
                        if (evictIt.hasNext()) {
                            evictIt.next();
                            evictIt.remove();
                        }
                    }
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
        if (pyramid.isChunkAuthoredInternal(ChunkPos.asLong(chunkX, chunkZ))) {
            return;
        }
        int minSy = resolveMinSectionY();
        Map<Integer, List<RegionWorldGenLevel.OverhangBlock>> bySectionY = new HashMap<>();
        for (RegionWorldGenLevel.OverhangBlock block : blocks) {
            int sy = Math.floorDiv(block.y(), 16);
            if (sy < minSy) {
                continue;
            }
            bySectionY.computeIfAbsent(sy, k -> new ArrayList<>()).add(block);
        }

        BlockPalette pal = WorldBakeManager.getOrBakePalette();
        for (Map.Entry<Integer, List<RegionWorldGenLevel.OverhangBlock>> entry : bySectionY.entrySet()) {
            int sy = entry.getKey();
            long key0 = LodWorldPyramid.packKey(0, chunkX, sy, chunkZ);
            LodSection lod0 = pyramid.getOrCreateInternalSection(key0, 0, chunkX, sy, chunkZ);
            long[] caveCoverMask = pyramid.computeCaveCoveredColumnMask(0, chunkX, sy, chunkZ);
            boolean changed = false;
            boolean anyEmissive = false;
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
                            && LodSection.isTerrainOrWoodOpaqueTag((color >>> 24) & 0xFF)) {
                        color = (LodSection.TAG_CAVE_OPAQUE << 24) | (color & 0x00FFFFFF);
                    }
                    if (LodSection.isEmissiveTag((color >>> 24) & 0xFF) || block.state().getLightEmission() > 0) {
                        anyEmissive = true;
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
                if (lod0.hasSkyLights()) {
                    recomputeSectionColumnSkyLight(chunkX, chunkZ);
                }
                pyramid.markSectionMeshDirty(key0);
                pyramid.markNeighborMeshesDirty(0, chunkX, sy, chunkZ);
                pyramid.markDirtyDiskColumn(LodWorldPyramid.packKey(0, chunkX, 0, chunkZ));
                boolean propagateUp = !Config.SPEC.isLoaded() || !Config.FAST_SURFACE_MODE.get();
                if (propagateUp) {
                    propagator.propagateUpward(0, chunkX, sy, chunkZ, lod0);
                }
                if (anyEmissive) {
                    pyramid.propagateBlockLightForSection(0, chunkX, sy, chunkZ, propagateUp);
                }
            }
        }
    }

    boolean clearOutOfRangeSections(
            int chunkX,
            int chunkZ,
            int minSectionY,
            int maxSectionY,
            long lod0ColKey,
            boolean fromRealClientChunk
    ) {
        if (maxSectionY < minSectionY) {
            return false;
        }
        Long bounds = pyramid.getColumnSyBounds(0, chunkX, chunkZ);
        if (bounds == null) {
            return false;
        }
        int colMinSy = LodWorldPyramid.unpackMinSy(bounds);
        int colMaxSy = LodWorldPyramid.unpackMaxSy(bounds);
        boolean clearedAny = false;
        for (int sy = colMinSy; sy <= colMaxSy; sy++) {
            if (sy >= minSectionY && sy <= maxSectionY) {
                continue;
            }
            long staleKey = LodWorldPyramid.packKey(0, chunkX, sy, chunkZ);
            if (clearSectionOnIngest(staleKey, chunkX, sy, chunkZ, lod0ColKey, fromRealClientChunk)) {
                clearedAny = true;
            }
        }
        return clearedAny;
    }

    private boolean clearSectionOnIngest(
            long key0,
            int chunkX,
            int sy,
            int chunkZ,
            long lod0ColKey,
            boolean fromRealClientChunk
    ) {
        LodSection existing = pyramid.getInternalSection(key0);
        if (existing == null || (existing.isEmpty() && !existing.hasBlockLights())) {
            return false;
        }
        synchronized (existing) {
            existing.clear();
            if (fromRealClientChunk) {
                existing.setOriginFlags(LodSection.ORIGIN_AUTHORED);
                existing.incrementRevision();
            }
        }
        markChangedAndPropagate(key0, chunkX, sy, chunkZ, lod0ColKey, fromRealClientChunk, existing);
        return true;
    }

    private boolean applyAirBlockLightOnIngest(
            long key0,
            int chunkX,
            int sy,
            int chunkZ,
            long lod0ColKey,
            boolean fromRealClientChunk,
            byte[] blockLights
    ) {
        LodSection existing = pyramid.getInternalSection(key0);
        if (existing != null && existing.isEmpty() && existing.matchesBlockLights(blockLights)) {
            return false;
        }
        boolean hadGeometry = existing != null && !existing.isEmpty();
        LodSection lod0 = existing != null ? existing
                : pyramid.getOrCreateInternalSection(key0, 0, chunkX, sy, chunkZ);
        synchronized (lod0) {
            if (!lod0.isEmpty()) {
                lod0.clearVoxels();
            }
            lod0.setBlockLightGrid(blockLights);
            lod0.setSkyLightGrid(null);
            if (fromRealClientChunk) {
                lod0.setOriginFlags(LodSection.ORIGIN_AUTHORED);
                lod0.incrementRevision();
            } else {
                lod0.setOriginFlags(LodSection.ORIGIN_SEEDGEN);
            }
        }
        if (hadGeometry) {
            pyramid.markSectionMeshDirty(key0);
        }
        pyramid.markNeighborMeshesDirty(0, chunkX, sy, chunkZ);
        pyramid.markDirtyDiskColumn(lod0ColKey);
        if (fromRealClientChunk || !Config.SPEC.isLoaded() || !Config.FAST_SURFACE_MODE.get()) {
            propagator.propagateUpward(0, chunkX, sy, chunkZ, lod0);
        }
        return true;
    }

    boolean applyPopulatedSectionOnIngest(
            long key0,
            int chunkX,
            int sy,
            int chunkZ,
            long lod0ColKey,
            boolean fromRealClientChunk,
            int[] colors,
            long[] uvs,
            @Nullable int[] subBoxes,
            @Nullable int[] blockIds
    ) {
        return applyPopulatedSectionOnIngest(
                key0, chunkX, sy, chunkZ, lod0ColKey, fromRealClientChunk,
                colors, uvs, subBoxes, blockIds, null
        );
    }

    boolean applyPopulatedSectionOnIngest(
            long key0,
            int chunkX,
            int sy,
            int chunkZ,
            long lod0ColKey,
            boolean fromRealClientChunk,
            int[] colors,
            long[] uvs,
            @Nullable int[] subBoxes,
            @Nullable int[] blockIds,
            @Nullable byte[] blockLights
    ) {
        return applyPopulatedSectionOnIngest(
                key0, chunkX, sy, chunkZ, lod0ColKey, fromRealClientChunk,
                colors, uvs, subBoxes, blockIds, blockLights, null
        );
    }

    boolean applyPopulatedSectionOnIngest(
            long key0,
            int chunkX,
            int sy,
            int chunkZ,
            long lod0ColKey,
            boolean fromRealClientChunk,
            int[] colors,
            long[] uvs,
            @Nullable int[] subBoxes,
            @Nullable int[] blockIds,
            @Nullable byte[] blockLights,
            @Nullable byte[] skyLights
    ) {
        return applyPopulatedSectionOnIngest(
                key0, chunkX, sy, chunkZ, lod0ColKey, fromRealClientChunk,
                colors, uvs, subBoxes, blockIds, blockLights, skyLights, false
        );
    }

    private boolean applyPopulatedSectionOnIngest(
            long key0,
            int chunkX,
            int sy,
            int chunkZ,
            long lod0ColKey,
            boolean fromRealClientChunk,
            int[] colors,
            long[] uvs,
            @Nullable int[] subBoxes,
            @Nullable int[] blockIds,
            @Nullable byte[] blockLights,
            @Nullable byte[] skyLights,
            boolean preserveExistingSkyLight
    ) {
        LodSection existing = pyramid.getInternalSection(key0);
        if (fromRealClientChunk && existing != null
                && existing.matchesVoxels(colors, uvs, subBoxes, blockIds)
                && existing.matchesBlockLights(blockLights)
                && (preserveExistingSkyLight || existing.matchesSkyLightGrid(skyLights))) {
            return false;
        }
        LodSection lod0 = existing != null ? existing
                : pyramid.getOrCreateInternalSection(key0, 0, chunkX, sy, chunkZ);
        synchronized (lod0) {
            lod0.fillFromArray(colors, uvs, subBoxes, blockIds);
            lod0.setBlockLightGrid(blockLights);
            if (!preserveExistingSkyLight) {
                lod0.setSkyLightGrid(skyLights);
            }
            if (fromRealClientChunk) {
                lod0.setOriginFlags(LodSection.ORIGIN_AUTHORED);
                lod0.incrementRevision();
            } else {
                lod0.setOriginFlags(LodSection.ORIGIN_SEEDGEN);
            }
        }
        markChangedAndPropagate(key0, chunkX, sy, chunkZ, lod0ColKey, fromRealClientChunk, lod0);
        return true;
    }

    private boolean anySectionMissingSkyLight(int chunkX, int chunkZ, int minSectionY, int sectionCount) {
        for (int i = 0; i < sectionCount; i++) {
            LodSection sec = pyramid.getInternalSection(LodWorldPyramid.packKey(0, chunkX, minSectionY + i, chunkZ));
            if (sec != null && !sec.isEmpty() && !sec.hasSkyLights()) {
                return true;
            }
        }
        return false;
    }

    private void recomputeSectionColumnSkyLight(int chunkX, int chunkZ) {
        Long bounds = pyramid.getColumnSyBounds(0, chunkX, chunkZ);
        if (bounds == null) {
            return;
        }
        int minSy = LodWorldPyramid.unpackMinSy(bounds);
        int maxSy = LodWorldPyramid.unpackMaxSy(bounds);
        Int2ObjectOpenHashMap<int[]> colorSections = new Int2ObjectOpenHashMap<>(Math.max(4, maxSy - minSy + 1));
        LodPyramidScratch ws = LodPyramidScratch.get();
        for (int sy = minSy; sy <= maxSy; sy++) {
            LodSection sec = pyramid.getInternalSection(LodWorldPyramid.packKey(0, chunkX, sy, chunkZ));
            if (sec == null || sec.isEmpty()) {
                continue;
            }
            int[] secC = new int[LodSection.VOLUME];
            synchronized (sec) {
                sec.extractToScratch(secC, ws.childUvs, null, null);
            }
            colorSections.put(sy, secC);
        }
        if (colorSections.isEmpty()) {
            return;
        }
        Int2ObjectOpenHashMap<byte[]> solved = LodSkyLightSolver.solveColumnSkyLight(colorSections, minSy, maxSy);
        long lod0ColKey = LodWorldPyramid.packKey(0, chunkX, 0, chunkZ);
        boolean anyUpdated = false;
        for (Int2ObjectOpenHashMap.Entry<byte[]> entry : solved.int2ObjectEntrySet()) {
            int sy = entry.getIntKey();
            long key0 = LodWorldPyramid.packKey(0, chunkX, sy, chunkZ);
            LodSection sec = pyramid.getInternalSection(key0);
            if (sec != null && !sec.isEmpty()) {
                byte[] newSky = entry.getValue();
                boolean skyChanged;
                synchronized (sec) {
                    skyChanged = !sec.matchesSkyLightGrid(newSky);
                    if (skyChanged) {
                        sec.setSkyLightGrid(newSky);
                    }
                }
                if (skyChanged) {
                    pyramid.markSectionMeshDirty(key0);
                    pyramid.markNeighborMeshesDirty(0, chunkX, sy, chunkZ);
                    anyUpdated = true;
                    if (!Config.SPEC.isLoaded() || !Config.FAST_SURFACE_MODE.get()) {
                        propagator.propagateUpward(0, chunkX, sy, chunkZ, sec);
                    }
                }
            }
        }
        if (anyUpdated) {
            pyramid.markDirtyDiskColumn(lod0ColKey);
        }
    }

    private void markChangedAndPropagate(
            long key0,
            int chunkX,
            int sy,
            int chunkZ,
            long lod0ColKey,
            boolean fromRealClientChunk,
            LodSection section
    ) {
        pyramid.markSectionMeshDirty(key0);
        pyramid.markNeighborMeshesDirty(0, chunkX, sy, chunkZ);
        pyramid.markDirtyDiskColumn(lod0ColKey);
        if (fromRealClientChunk || !Config.SPEC.isLoaded() || !Config.FAST_SURFACE_MODE.get()) {
            propagator.propagateUpward(0, chunkX, sy, chunkZ, section);
        }
    }

    void ingestSectionsInternal(
            ChunkPos pos,
            int minSectionY,
            LevelChunkSection[] chunkSections,
            CreateTrackCompat.CurvedTrackData curveData,
            boolean fromRealClientChunk
    ) {
        ingestSectionsInternal(pos, minSectionY, chunkSections, curveData, fromRealClientChunk, null);
    }

    void ingestSectionsInternal(
            ChunkPos pos,
            int minSectionY,
            LevelChunkSection[] chunkSections,
            CreateTrackCompat.CurvedTrackData curveData,
            boolean fromRealClientChunk,
            @Nullable DataLayer[] skyLightSections
    ) {
        ingestSectionsInternal(pos, minSectionY, chunkSections, curveData, fromRealClientChunk, skyLightSections, null);
    }

    void ingestSectionsInternal(
            ChunkPos pos,
            int minSectionY,
            LevelChunkSection[] chunkSections,
            CreateTrackCompat.CurvedTrackData curveData,
            boolean fromRealClientChunk,
            @Nullable DataLayer[] skyLightSections,
            @Nullable byte[][][] neighborBorderOpenSky
    ) {
        ingestSectionsInternal(
                pos, minSectionY, chunkSections, curveData, fromRealClientChunk,
                skyLightSections, neighborBorderOpenSky, null
        );
    }

    void ingestSectionsInternal(
            ChunkPos pos,
            int minSectionY,
            LevelChunkSection[] chunkSections,
            CreateTrackCompat.CurvedTrackData curveData,
            boolean fromRealClientChunk,
            @Nullable DataLayer[] skyLightSections,
            @Nullable byte[][][] neighborBorderOpenSky,
            @Nullable DataLayer[] blockLightSections
    ) {
        ingestSectionsInternal(
                pos, minSectionY, chunkSections, curveData, fromRealClientChunk,
                skyLightSections, neighborBorderOpenSky, blockLightSections, null
        );
    }

    void ingestSectionsInternal(
            ChunkPos pos,
            int minSectionY,
            LevelChunkSection[] chunkSections,
            CreateTrackCompat.CurvedTrackData curveData,
            boolean fromRealClientChunk,
            @Nullable DataLayer[] skyLightSections,
            @Nullable byte[][][] neighborBorderOpenSky,
            @Nullable DataLayer[] blockLightSections,
            @Nullable long[][][] neighborBorderOpaque
    ) {
        long chunkKey = pos.toLong();
        if (!fromRealClientChunk && pyramid.isChunkAuthoredInternal(chunkKey)) {
            // Do not overwrite real player-explored/built chunks with seedgen data
            return;
        }
        boolean anyVisibleInChunk = pyramid.isChunkAuthoredInternal(chunkKey);
        boolean anySectionChanged = false;

        int baseWorldX = pos.getMinBlockX();
        int baseWorldZ = pos.getMinBlockZ();

        LodPyramidScratch ws = LodPyramidScratch.get();
        int[] buffer = ws.secColors;
        long[] uvBuffer = ws.secUvs;
        int[] subBoxBuffer = ws.secSubBoxes;
        int[] blockIdBuffer = ws.secBlockIds;
        byte[] blockLightBuffer = ws.secBlockLights;
        byte[] skyLightBuffer = ws.secSkyLights;
        BlockState[] stateGrid = ws.stateGrid;
        boolean[] opaqueMask = ws.opaqueMask;
        int[] caveSolidCover = ws.caveSolidCover;
        int[] caveSurfaceRoofY = ws.caveSurfaceRoofY;
        boolean[] passedCaveRoof = ws.passedCaveRoof;
        Arrays.fill(caveSolidCover, 0);
        Arrays.fill(caveSurfaceRoofY, Integer.MIN_VALUE);
        Arrays.fill(passedCaveRoof, false);
        IngestScratch is = INGEST_SCRATCH.get();
        int[] airGapAfterRoof = is.airGapAfterRoof;
        boolean[] passedFloatingGap = is.passedFloatingGap;
        int[] postGapStoneCount = is.postGapStoneCount;
        Arrays.fill(airGapAfterRoof, 0);
        Arrays.fill(passedFloatingGap, false);
        Arrays.fill(postGapStoneCount, 0);
        boolean trackFloatingSkyLight = fromRealClientChunk && skyLightSections != null;
        boolean[] fiSeenUpper = trackFloatingSkyLight ? is.fiSeenUpper : null;
        boolean[] fiDone = trackFloatingSkyLight ? is.fiDone : null;
        int[] fiUpperBotY = trackFloatingSkyLight ? is.fiUpperBotY : null;
        int[] fiAirRun = trackFloatingSkyLight ? is.fiAirRun : null;
        int[] fiGapMaxSky = trackFloatingSkyLight ? is.fiGapMaxSky : null;
        if (trackFloatingSkyLight) {
            Arrays.fill(fiSeenUpper, false);
            Arrays.fill(fiDone, false);
            Arrays.fill(fiUpperBotY, 0);
            Arrays.fill(fiAirRun, 0);
            Arrays.fill(fiGapMaxSky, 0);
        }
        short[] fiFloorY = null;
        short[] fiCeilingY = null;
        int fiMinFloorY = Integer.MAX_VALUE;
        int fiMaxFloorY = Integer.MIN_VALUE;
        int fiMinGapY = Integer.MAX_VALUE;
        int fiMaxGapY = Integer.MIN_VALUE;
        boolean fiHasDirectDaylight = false;
        boolean[] aboveBottomOpaque = is.aboveBottomOpaque;
        boolean[] belowTopOpaque = is.belowTopOpaque;
        Arrays.fill(aboveBottomOpaque, false);
        Arrays.fill(belowTopOpaque, false);
        long lod0ColKey = LodWorldPyramid.packKey(0, pos.x, 0, pos.z);
        BlockPalette palette = WorldBakeManager.getOrBakePalette();
        recordMinSectionY(minSectionY);
        int minTouchedSy = Integer.MAX_VALUE;
        int maxTouchedSy = Integer.MIN_VALUE;

        if (chunkSections.length > 0 && clearOutOfRangeSections(
                pos.x, pos.z, minSectionY, minSectionY + chunkSections.length - 1, lod0ColKey, fromRealClientChunk)) {
            anySectionChanged = true;
        }

        for (int i = chunkSections.length - 1; i >= 0; i--) {
            LevelChunkSection chunkSection = chunkSections[i];
            int sy = minSectionY + i;
            if (!fromRealClientChunk && sy < minSectionY) {
                continue;
            }
            long key0 = LodWorldPyramid.packKey(0, pos.x, sy, pos.z);

            if (chunkSection == null || chunkSection.hasOnlyAir()) {
                Arrays.fill(aboveBottomOpaque, false);
                for (int col = 0; col < 256; col++) {
                    if (caveSolidCover[col] >= 2) {
                        passedCaveRoof[col] = true;
                        airGapAfterRoof[col] += 16;
                        if (airGapAfterRoof[col] >= 16) {
                            passedFloatingGap[col] = true;
                            postGapStoneCount[col] = 0;
                        }
                    }
                }
                if (trackFloatingSkyLight) {
                    DataLayer airSkyLight = i < skyLightSections.length ? skyLightSections[i] : null;
                    for (int col = 0; col < 256; col++) {
                        if (fiSeenUpper[col] && !fiDone[col]) {
                            fiAirRun[col] += 16;
                            if (airSkyLight != null) {
                                int lxAir = col & 15;
                                int lzAir = col >>> 4;
                                int sTop = airSkyLight.get(lxAir, 15, lzAir);
                                int sMid = airSkyLight.get(lxAir, 8, lzAir);
                                int sBot = airSkyLight.get(lxAir, 0, lzAir);
                                int sMax = Math.max(sTop, Math.max(sMid, sBot));
                                if (sMax > fiGapMaxSky[col]) {
                                    fiGapMaxSky[col] = sMax;
                                }
                            }
                        }
                    }
                }
                DataLayer airBlockLight = (blockLightSections != null && i < blockLightSections.length)
                        ? blockLightSections[i] : null;
                boolean anyAirBl = false;
                if (airBlockLight != null) {
                    for (int y = 0; y < 16; y++) {
                        int yOff = y << 8;
                        for (int z = 0; z < 16; z++) {
                            int zOff = yOff | (z << 4);
                            for (int x = 0; x < 16; x++) {
                                int bl = airBlockLight.get(x, y, z);
                                blockLightBuffer[zOff | x] = (byte) bl;
                                if (bl > 0) anyAirBl = true;
                            }
                        }
                    }
                }
                if (anyAirBl) {
                    if (applyAirBlockLightOnIngest(key0, pos.x, sy, pos.z, lod0ColKey, fromRealClientChunk, blockLightBuffer)) {
                        if (sy < minTouchedSy) minTouchedSy = sy;
                        if (sy > maxTouchedSy) maxTouchedSy = sy;
                        anySectionChanged = true;
                    }
                } else if (clearSectionOnIngest(key0, pos.x, sy, pos.z, lod0ColKey, fromRealClientChunk)) {
                    anySectionChanged = true;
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
                        opaqueMask[idx] = !state.isAir()
                                && !state.is(BlockTags.LEAVES)
                                && state.canOcclude()
                                && BlockPalette.isFullBlockGeometry(state);
                    }
                }
            }

            // Sample top face (y=15) of section immediately below so buried bottom faces cull cleanly;
            // bottom-most world section (i == 0) is occluded from below (world floor).
            if (i == 0) {
                Arrays.fill(belowTopOpaque, true);
            } else {
                LevelChunkSection belowSec = chunkSections[i - 1];
                if (belowSec == null || belowSec.hasOnlyAir()) {
                    Arrays.fill(belowTopOpaque, false);
                } else {
                    for (int z = 0; z < 16; z++) {
                        int row = z << 4;
                        for (int x = 0; x < 16; x++) {
                            BlockState bs = belowSec.getBlockState(x, 15, z);
                            belowTopOpaque[row | x] = !bs.isAir()
                                    && !bs.is(BlockTags.LEAVES)
                                    && bs.canOcclude()
                                    && BlockPalette.isFullBlockGeometry(bs);
                        }
                    }
                }
            }

            long[] nOpaquePosX = (neighborBorderOpaque != null && neighborBorderOpaque[0] != null && i < neighborBorderOpaque[0].length)
                    ? neighborBorderOpaque[0][i] : null;
            long[] nOpaqueNegX = (neighborBorderOpaque != null && neighborBorderOpaque[1] != null && i < neighborBorderOpaque[1].length)
                    ? neighborBorderOpaque[1][i] : null;
            long[] nOpaquePosZ = (neighborBorderOpaque != null && neighborBorderOpaque[2] != null && i < neighborBorderOpaque[2].length)
                    ? neighborBorderOpaque[2][i] : null;
            long[] nOpaqueNegZ = (neighborBorderOpaque != null && neighborBorderOpaque[3] != null && i < neighborBorderOpaque[3].length)
                    ? neighborBorderOpaque[3][i] : null;

            // Pass 2 (top-to-bottom): cull buried underground solid rock (including section/chunk borders)
            // so only exposed surface shells, cliffs, and cave walls are stored in the LOD pyramid.
            boolean anyVisible = false;
            boolean anySentinel = false;
            boolean anyModel = false;
            boolean anyBlockLight = false;
            DataLayer curBlockLight = (blockLightSections != null && i < blockLightSections.length)
                    ? blockLightSections[i] : null;
            DataLayer curSkyLight = (skyLightSections != null && i < skyLightSections.length)
                    ? skyLightSections[i] : null;
            int baseWorldY = sy << 4;
            for (int y = 15; y >= 0; y--) {
                int yOffset = y << 8;
                int wy = baseWorldY + y;
                int yRow = y << 4;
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
                            if (passedFloatingGap[col]) {
                                if (isOpenGroundOrWoodBlock(state)) {
                                    postGapStoneCount[col] = 0;
                                } else if (++postGapStoneCount[col] >= 2) {
                                    passedFloatingGap[col] = false;
                                    airGapAfterRoof[col] = 0;
                                }
                            } else {
                                airGapAfterRoof[col] = 0;
                            }
                        } else if (caveSolidCover[col] >= 2) {
                            passedCaveRoof[col] = true;
                            airGapAfterRoof[col]++;
                            if (airGapAfterRoof[col] >= 16) {
                                passedFloatingGap[col] = true;
                                postGapStoneCount[col] = 0;
                            }
                        }
                        if (trackFloatingSkyLight && !fiDone[col]) {
                            boolean fiSolid = opaqueMask[idx] && !state.is(BlockTags.LOGS);
                            if (!fiSeenUpper[col]) {
                                if (fiSolid) {
                                    fiSeenUpper[col] = true;
                                    fiUpperBotY[col] = wy;
                                }
                            } else if (!fiSolid) {
                                fiAirRun[col]++;
                                if (curSkyLight != null) {
                                    int slVal = curSkyLight.get(x, y, z);
                                    if (slVal > fiGapMaxSky[col]) {
                                        fiGapMaxSky[col] = slVal;
                                    }
                                }
                            } else {
                                if (fiAirRun[col] >= FloatingIslandSkyLight.MIN_FLOATING_GAP_BLOCKS) {
                                    if (fiFloorY == null) {
                                        fiFloorY = FloatingIslandSkyLight.newSentinelColumnArray();
                                        fiCeilingY = FloatingIslandSkyLight.newSentinelColumnArray();
                                    }
                                    fiFloorY[col] = (short) wy;
                                    fiCeilingY[col] = (short) fiUpperBotY[col];
                                    if (wy < fiMinFloorY) fiMinFloorY = wy;
                                    if (wy > fiMaxFloorY) fiMaxFloorY = wy;
                                    if (wy + 1 < fiMinGapY) fiMinGapY = wy + 1;
                                    if (fiUpperBotY[col] - 1 > fiMaxGapY) fiMaxGapY = fiUpperBotY[col] - 1;
                                    if (fiGapMaxSky[col] >= FloatingIslandSkyLight.OPEN_SKY_CONFIRM_LIGHT) {
                                        fiHasDirectDaylight = true;
                                    }
                                    fiDone[col] = true;
                                } else {
                                    fiUpperBotY[col] = wy;
                                    fiAirRun[col] = 0;
                                    fiGapMaxSky[col] = 0;
                                }
                            }
                        }
                        int emit = state.getLightEmission();
                        int cellBl = (curBlockLight != null && !opaqueMask[idx])
                                ? curBlockLight.get(x, y, z) : 0;
                        if (emit > cellBl) {
                            cellBl = emit;
                        }
                        if (curSkyLight != null) {
                            skyLightBuffer[idx] = opaqueMask[idx] ? 0 : (byte) curSkyLight.get(x, y, z);
                        }
                        if (state.isAir()
                                || (!curveData.tiltedPositions().isEmpty()
                                        && curveData.tiltedPositions().contains(
                                                BlockPos.asLong(baseWorldX + x, wy, wz)))) {
                            buffer[idx] = 0;
                            uvBuffer[idx] = 0L;
                            subBoxBuffer[idx] = 0;
                            blockIdBuffer[idx] = 0;
                            blockLightBuffer[idx] = (byte) cellBl;
                            if (cellBl > 0) anyBlockLight = true;
                            continue;
                        }
                        if (opaqueMask[idx] && emit == 0) {
                            boolean occUp = (y < 15) ? opaqueMask[idx + 256] : aboveBottomOpaque[col];
                            boolean occDown = (y > 0) ? opaqueMask[idx - 256] : belowTopOpaque[col];
                            if (occUp && occDown) {
                                boolean deepUnderground = caveSurfaceRoofY[col] != Integer.MIN_VALUE
                                        && wy < caveSurfaceRoofY[col] - NoiseGraphCompiler.SURFACE_SHELL_DEPTH;
                                boolean occPosX = (x < 15) ? opaqueMask[idx + 1]
                                        : (nOpaquePosX != null ? isBorderBitSet(nOpaquePosX, yRow | z) : deepUnderground);
                                boolean occNegX = (x > 0) ? opaqueMask[idx - 1]
                                        : (nOpaqueNegX != null ? isBorderBitSet(nOpaqueNegX, yRow | z) : deepUnderground);
                                boolean occPosZ = (z < 15) ? opaqueMask[idx + 16]
                                        : (nOpaquePosZ != null ? isBorderBitSet(nOpaquePosZ, yRow | x) : deepUnderground);
                                boolean occNegZ = (z > 0) ? opaqueMask[idx - 16]
                                        : (nOpaqueNegZ != null ? isBorderBitSet(nOpaqueNegZ, yRow | x) : deepUnderground);
                                if (occPosX && occNegX && occPosZ && occNegZ) {
                                    // Always preserve buried rock as SOLID_INTERIOR_SENTINEL (never 0) even in
                                    // 100%-solid sections: uniform 4x4x4 bricks use 0 leaf bytes in SVDAG and
                                    // emit 0 boundary quads, while preventing LOD0->LOD1 downsampling from
                                    // punching 8x8x8 checkerboard holes through steep mountains.
                                    buffer[idx] = LodSection.SOLID_INTERIOR_SENTINEL;
                                    uvBuffer[idx] = 0L;
                                    subBoxBuffer[idx] = 0;
                                    blockIdBuffer[idx] = 0;
                                    blockLightBuffer[idx] = 0;
                                    anySentinel = true;
                                    continue;
                                }
                            }
                        }
                        Holder<Biome> biomeHolder = chunkSection.getNoiseBiome(x >> 2, y >> 2, z >> 2);
                        Biome biome = biomeHolder != null ? biomeHolder.value() : null;
                        long atlasUv = BlockVisualResolver.resolveAtlasUv(state);
                        int color = BlockVisualResolver.resolveColor(state, biome, baseWorldX + x, wz, atlasUv != 0L);
                        boolean belowNonOccluding = (y > 0)
                                ? !opaqueMask[idx - 256]
                                : (i <= 0 || chunkSections[i - 1] == null || chunkSections[i - 1].hasOnlyAir()
                                        || !chunkSections[i - 1].getBlockState(x, 15, z).canOcclude());
                        if (color != 0 && LodSection.isTerrainOrWoodOpaqueTag((color >>> 24) & 0xFF)) {
                            int vanillaAdjSky = sampleMaxAdjacentSkyLight(
                                    i, x, y, z, idx, opaqueMask, chunkSections, skyLightSections, neighborBorderOpenSky
                            );
                            boolean isDarkCave;
                            if (vanillaAdjSky >= 0) {
                                // Real vanilla skylight (including cross-chunk open borders):
                                // top open-sky column surface can never be enclosed in a cave even if light races.
                                boolean openSkyColumnTop = opaqueMask[idx]
                                        && caveSurfaceRoofY[col] == wy
                                        && caveSolidCover[col] <= 1;
                                isDarkCave = !openSkyColumnTop && vanillaAdjSky <= 1;
                            } else {
                                boolean onChunkBorder = (x == 0 || x == 15 || z == 0 || z == 15);
                                isDarkCave = !(skyLightSections != null && onChunkBorder)
                                        && LodVoxelDownsampler.isUndergroundCaveVoxel(
                                                x, y, z, wy, idx, col, belowNonOccluding,
                                                opaqueMask, caveSolidCover, caveSurfaceRoofY, passedCaveRoof);
                            }
                            if (isDarkCave && !(passedFloatingGap[col] && isOpenGroundOrWoodBlock(state))) {
                                color = (LodSection.TAG_CAVE_OPAQUE << 24) | (color & 0x00FFFFFF);
                            }
                        }
                        if (color != 0 && blockLightSections != null && opaqueMask[idx]
                                && !LodSection.isEmissiveTag((color >>> 24) & 0xFF)) {
                            int adjBl = sampleMaxAdjacentSkyLight(
                                    i, x, y, z, idx, opaqueMask, chunkSections, blockLightSections, null);
                            if (adjBl > cellBl) {
                                cellBl = adjBl;
                            }
                        }
                        blockLightBuffer[idx] = (byte) Math.max(0, Math.min(15, cellBl));
                        if (cellBl > 0) anyBlockLight = true;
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

            // Save this section's bottom slice (y=0) as aboveBottomOpaque for the next lower section (i - 1)
            System.arraycopy(opaqueMask, 0, aboveBottomOpaque, 0, 256);

            if (!anyVisible && !anySentinel) {
                if (anyBlockLight) {
                    if (applyAirBlockLightOnIngest(key0, pos.x, sy, pos.z, lod0ColKey, fromRealClientChunk, blockLightBuffer)) {
                        if (sy < minTouchedSy) minTouchedSy = sy;
                        if (sy > maxTouchedSy) maxTouchedSy = sy;
                        anySectionChanged = true;
                    }
                } else if (clearSectionOnIngest(key0, pos.x, sy, pos.z, lod0ColKey, fromRealClientChunk)) {
                    anySectionChanged = true;
                }
                continue;
            }

            anyVisibleInChunk = true;
            boolean preserveExistingSky = fromRealClientChunk && skyLightSections == null;
            if (applyPopulatedSectionOnIngest(
                    key0, pos.x, sy, pos.z, lod0ColKey, fromRealClientChunk,
                    buffer, uvBuffer, subBoxBuffer, anyModel ? blockIdBuffer : null,
                    anyBlockLight ? blockLightBuffer : null,
                    curSkyLight != null ? skyLightBuffer : null,
                    preserveExistingSky)) {
                if (sy < minTouchedSy) minTouchedSy = sy;
                if (sy > maxTouchedSy) maxTouchedSy = sy;
                anySectionChanged = true;
            }
        }
        if (trackFloatingSkyLight) {
            FloatingIslandSkyLight.recordChunkGap(
                    pos.x, pos.z, fiFloorY, fiCeilingY,
                    fiMinFloorY, fiMaxFloorY, fiMinGapY, fiMaxGapY, fiHasDirectDaylight);
            if (anySectionChanged) {
                FloatingIslandSkyLight.ChunkGapData confirmedGap =
                        FloatingIslandSkyLight.getConfirmedChunkGap(pos.x, pos.z);
                if (confirmedGap != null) {
                    FloatingIslandSkyLight.applyToPyramidChunk(pyramid, confirmedGap);
                }
            }
        }
        if (anyVisibleInChunk && skyLightSections == null
                && (anySectionChanged || anySectionMissingSkyLight(pos.x, pos.z, minSectionY, chunkSections.length))) {
            recomputeSectionColumnSkyLight(pos.x, pos.z);
        }
        if (minTouchedSy <= maxTouchedSy) {
            boolean propagateUp = fromRealClientChunk || !Config.SPEC.isLoaded() || !Config.FAST_SURFACE_MODE.get();
            pyramid.propagateBlockLightForColumn(0, pos.x, pos.z, minTouchedSy, maxTouchedSy, propagateUp);
        }
        if (anySectionChanged && (fromRealClientChunk || !Config.SPEC.isLoaded() || !Config.FAST_SURFACE_MODE.get())) {
            int maxPopulatedSy = Integer.MIN_VALUE;
            for (int secIdx = 0; secIdx < chunkSections.length; secIdx++) {
                int sy = minSectionY + secIdx;
                LodSection s = pyramid.getInternalSection(LodWorldPyramid.packKey(0, pos.x, sy, pos.z));
                if (s != null && !s.isEmpty() && sy > maxPopulatedSy) {
                    maxPopulatedSy = sy;
                }
            }
            if (maxPopulatedSy != Integer.MIN_VALUE) {
                propagator.clearStaleParentSkyQuadrants(pos.x, pos.z, maxPopulatedSy);
            }
        }
        if (fromRealClientChunk && anyVisibleInChunk) {
            pyramid.markChunkAuthored(chunkKey);
        }
        if (fromRealClientChunk && anyVisibleInChunk && !curveData.sectionQuads().isEmpty()) {
            Map<Long, int[]> curveMap = curveData.sectionQuads();
            if (!curveMap.isEmpty()) {
                Map<Long, Map<Integer, int[]>> byChunk = new HashMap<>();
                for (Map.Entry<Long, int[]> entry : curveMap.entrySet()) {
                    long secKey = entry.getKey();
                    int tx = LodWorldPyramid.unpackSx(secKey);
                    int sy = LodWorldPyramid.unpackSy(secKey);
                    int tz = LodWorldPyramid.unpackSz(secKey);
                    long tChunkKey = ChunkPos.asLong(tx, tz);
                    byChunk.computeIfAbsent(tChunkKey, k -> new HashMap<>()).put(sy, entry.getValue());
                }
                List<Map.Entry<Long, Map<Integer, int[]>>> readyCurves = new ArrayList<>();
                Map<Long, Map<Integer, int[]>> waitingForSelf;
                synchronized (overhangLock) {
                    for (Map.Entry<Long, Map<Integer, int[]>> entry : byChunk.entrySet()) {
                        long targetKey = entry.getKey();
                        int tx = ChunkPos.getX(targetKey);
                        int tz = ChunkPos.getZ(targetKey);
                        if ((tx == pos.x && tz == pos.z)
                                || pyramid.isChunkAuthoredInternal(targetKey)
                                || generatedSeedChunks.contains(targetKey)) {
                            readyCurves.add(entry);
                        } else {
                            if (pendingCurveQuads.size() >= MAX_PENDING_CURVE_CHUNKS
                                    && !pendingCurveQuads.containsKey(targetKey)) {
                                var evictIt = pendingCurveQuads.keySet().iterator();
                                if (evictIt.hasNext()) {
                                    evictIt.next();
                                    evictIt.remove();
                                }
                            }
                            pendingCurveQuads.compute(targetKey, (k, existing) -> {
                                Map<Long, Map<Integer, int[]>> bySrc = existing != null ? new HashMap<>(existing) : new HashMap<>();
                                bySrc.put(chunkKey, entry.getValue());
                                return bySrc;
                            });
                        }
                    }
                    waitingForSelf = pendingCurveQuads.remove(chunkKey);
                }
                for (Map.Entry<Long, Map<Integer, int[]>> entry : readyCurves) {
                    long targetKey = entry.getKey();
                    applyCurveQuadsToChunk(ChunkPos.getX(targetKey), ChunkPos.getZ(targetKey), chunkKey, entry.getValue());
                }
                applyPendingCurves(pos.x, pos.z, waitingForSelf);
            }
        }
    }

    private static boolean isBorderBitSet(long[] bits, int bitIdx) {
        return (bits[bitIdx >>> 6] & (1L << (bitIdx & 63))) != 0L;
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
        long colKey = LodWorldPyramid.packKey(0, chunkX, 0, chunkZ);
        for (Map.Entry<Integer, int[]> entry : bySy.entrySet()) {
            int sy = entry.getKey();
            long key0 = LodWorldPyramid.packKey(0, chunkX, sy, chunkZ);
            LodSection lod0 = pyramid.getOrCreateInternalSection(key0, 0, chunkX, sy, chunkZ);
            boolean changed;
            synchronized (lod0) {
                changed = lod0.setCurveModelQuadsForSource(sourceChunkKey, entry.getValue());
            }
            if (changed) {
                pyramid.markSectionMeshDirty(key0);
                pyramid.markNeighborMeshesDirty(0, chunkX, sy, chunkZ);
                pyramid.markDirtyDiskColumn(colKey);
            }
        }
    }

    private void applyTrackVoxelsToChunk(int chunkX, int chunkZ, List<CreateTrackCompat.TrackVoxel> trackVoxels) {
        int minSy = resolveMinSectionY();
        Map<Integer, List<CreateTrackCompat.TrackVoxel>> bySy = new HashMap<>();
        for (CreateTrackCompat.TrackVoxel tv : trackVoxels) {
            int sy = Math.floorDiv(tv.y(), 16);
            if (sy < minSy) {
                continue;
            }
            bySy.computeIfAbsent(sy, k -> new ArrayList<>()).add(tv);
        }
        long colKey = LodWorldPyramid.packKey(0, chunkX, 0, chunkZ);
        for (Map.Entry<Integer, List<CreateTrackCompat.TrackVoxel>> entry : bySy.entrySet()) {
            int sy = entry.getKey();
            long key0 = LodWorldPyramid.packKey(0, chunkX, sy, chunkZ);
            LodSection lod0 = pyramid.getOrCreateInternalSection(key0, 0, chunkX, sy, chunkZ);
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
                pyramid.markSectionMeshDirty(key0);
                pyramid.markNeighborMeshesDirty(0, chunkX, sy, chunkZ);
                pyramid.markDirtyDiskColumn(colKey);
                if (!Config.SPEC.isLoaded() || !Config.FAST_SURFACE_MODE.get()) {
                    propagator.propagateUpward(0, chunkX, sy, chunkZ, lod0);
                }
            }
        }
    }

    private static boolean isOpenGroundOrWoodBlock(BlockState state) {
        return state.is(BlockTags.DIRT)
                || state.is(BlockTags.LOGS)
                || state.is(BlockTags.SAND)
                || state.is(BlockTags.SNOW)
                || state.is(BlockTags.TERRACOTTA);
    }

    /**
     * Reads vanilla SKY light (0..15) in non-occluding air blocks directly adjacent to (x, y, z).
     * Returns -1 when no vanilla light data is available or no in-chunk non-occluding neighbor exists.
     */
    static int sampleMaxAdjacentSkyLight(
            int sectionIdx,
            int x,
            int y,
            int z,
            int idx,
            boolean[] opaqueMask,
            LevelChunkSection[] chunkSections,
            @Nullable DataLayer[] skyLightSections
    ) {
        return sampleMaxAdjacentSkyLight(
                sectionIdx, x, y, z, idx, opaqueMask, chunkSections, skyLightSections, null
        );
    }

    /**
     * Reads vanilla SKY light (0..15) in non-occluding air blocks directly adjacent to (x, y, z),
     * including open neighbors across chunk borders when captured.
     * Returns -1 when no vanilla light data is available or no non-occluding neighbor exists.
     */
    static int sampleMaxAdjacentSkyLight(
            int sectionIdx,
            int x,
            int y,
            int z,
            int idx,
            boolean[] opaqueMask,
            LevelChunkSection[] chunkSections,
            @Nullable DataLayer[] skyLightSections,
            @Nullable byte[][][] neighborBorderOpenSky
    ) {
        int maxSky = -1;
        if (skyLightSections != null && sectionIdx >= 0 && sectionIdx < skyLightSections.length) {
            DataLayer curSky = skyLightSections[sectionIdx];
            if (curSky != null) {
                if (x > 0 && !opaqueMask[idx - 1]) maxSky = Math.max(maxSky, curSky.get(x - 1, y, z));
                if (x < 15 && !opaqueMask[idx + 1]) maxSky = Math.max(maxSky, curSky.get(x + 1, y, z));
                if (z > 0 && !opaqueMask[idx - 16]) maxSky = Math.max(maxSky, curSky.get(x, y, z - 1));
                if (z < 15 && !opaqueMask[idx + 16]) maxSky = Math.max(maxSky, curSky.get(x, y, z + 1));
                if (y > 0 && !opaqueMask[idx - 256]) maxSky = Math.max(maxSky, curSky.get(x, y - 1, z));
                if (y < 15 && !opaqueMask[idx + 256]) maxSky = Math.max(maxSky, curSky.get(x, y + 1, z));
            }
            if (y == 15 && sectionIdx + 1 < skyLightSections.length) {
                DataLayer aboveSky = skyLightSections[sectionIdx + 1];
                LevelChunkSection aboveSec = chunkSections[sectionIdx + 1];
                boolean aboveOpen = aboveSec == null || aboveSec.hasOnlyAir() || !aboveSec.getBlockState(x, 0, z).canOcclude();
                if (aboveOpen && aboveSky != null) {
                    maxSky = Math.max(maxSky, aboveSky.get(x, 0, z));
                }
            }
            if (y == 0 && sectionIdx - 1 >= 0) {
                DataLayer belowSky = skyLightSections[sectionIdx - 1];
                LevelChunkSection belowSec = chunkSections[sectionIdx - 1];
                boolean belowOpen = belowSec == null || belowSec.hasOnlyAir() || !belowSec.getBlockState(x, 15, z).canOcclude();
                if (belowOpen && belowSky != null) {
                    maxSky = Math.max(maxSky, belowSky.get(x, 15, z));
                }
            }
        }
        if (neighborBorderOpenSky != null && sectionIdx >= 0) {
            int yRow = y << 4;
            if (x == 15 && neighborBorderOpenSky[0] != null && sectionIdx < neighborBorderOpenSky[0].length) {
                byte[] slice = neighborBorderOpenSky[0][sectionIdx];
                if (slice != null && slice[yRow | z] >= 0) maxSky = Math.max(maxSky, slice[yRow | z]);
            }
            if (x == 0 && neighborBorderOpenSky[1] != null && sectionIdx < neighborBorderOpenSky[1].length) {
                byte[] slice = neighborBorderOpenSky[1][sectionIdx];
                if (slice != null && slice[yRow | z] >= 0) maxSky = Math.max(maxSky, slice[yRow | z]);
            }
            if (z == 15 && neighborBorderOpenSky[2] != null && sectionIdx < neighborBorderOpenSky[2].length) {
                byte[] slice = neighborBorderOpenSky[2][sectionIdx];
                if (slice != null && slice[yRow | x] >= 0) maxSky = Math.max(maxSky, slice[yRow | x]);
            }
            if (z == 0 && neighborBorderOpenSky[3] != null && sectionIdx < neighborBorderOpenSky[3].length) {
                byte[] slice = neighborBorderOpenSky[3][sectionIdx];
                if (slice != null && slice[yRow | x] >= 0) maxSky = Math.max(maxSky, slice[yRow | x]);
            }
        }
        return maxSky;
    }
}

