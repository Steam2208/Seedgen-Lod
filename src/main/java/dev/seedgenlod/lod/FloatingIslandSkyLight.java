package dev.seedgenlod.lod;

import net.minecraft.world.level.ChunkPos;

import javax.annotation.Nullable;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Tracks client-loaded chunk columns containing open-air floating islands (upper non-leaf solid
 * terrain separated by a vertical air gap from lower ground) whose air gap connects to daylight.
 * Allows Sodium/vanilla sky-light queries to keep open-air surface beneath floating islands lit
 * with natural sky ambient instead of pitch-black cave darkness, while leaving real enclosed caves
 * and underground rooms untouched.
 */
public final class FloatingIslandSkyLight {
    public static final int MIN_FLOATING_GAP_BLOCKS = 12;
    public static final int OPEN_SKY_CONFIRM_LIGHT = 10;
    private static final int FLOOR_MARGIN_BELOW = 2;
    private static final int NO_GAP = Short.MIN_VALUE;
    private static final int MAX_CACHED_CHUNKS = 8192;

    private static final int[][] DIRS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    private static final ConcurrentHashMap<Long, ChunkGapData> CHUNKS = new ConcurrentHashMap<>();
    private static volatile Consumer<ChunkGapData> dirtyChunkListener;

    private FloatingIslandSkyLight() {
    }

    public static final class ChunkGapData {
        public final int chunkX;
        public final int chunkZ;
        public final short[] floorY;
        public final short[] ceilingY;
        public final int minFloorY;
        public final int maxFloorY;
        public final int minGapY;
        public final int maxGapY;
        public volatile boolean confirmedOpenAir;

        ChunkGapData(
                int chunkX,
                int chunkZ,
                short[] floorY,
                short[] ceilingY,
                int minFloorY,
                int maxFloorY,
                int minGapY,
                int maxGapY,
                boolean confirmedOpenAir
        ) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.floorY = floorY;
            this.ceilingY = ceilingY;
            this.minFloorY = minFloorY;
            this.maxFloorY = maxFloorY;
            this.minGapY = minGapY;
            this.maxGapY = maxGapY;
            this.confirmedOpenAir = confirmedOpenAir;
        }
    }

    public static void setDirtyChunkListener(@Nullable Consumer<ChunkGapData> listener) {
        dirtyChunkListener = listener;
    }

    public static void clear() {
        CHUNKS.clear();
    }

    public static boolean isEmpty() {
        return CHUNKS.isEmpty();
    }

    @Nullable
    public static ChunkGapData getConfirmedChunkGap(int chunkX, int chunkZ) {
        ChunkGapData data = CHUNKS.get(ChunkPos.asLong(chunkX, chunkZ));
        return (data != null && data.confirmedOpenAir) ? data : null;
    }

    /**
     * Strips baked {@link LodSection#TAG_CAVE_OPAQUE} tags and lifts sky light to 15 inside
     * the confirmed open-air gap of every LOD0 section belonging to {@code gap}, marking
     * modified sections (and their neighbors) mesh-dirty so no baked shadow ring remains
     * on LOD terrain with or without shaders.
     */
    public static void applyToPyramidChunk(LodWorldPyramid pyramid, ChunkGapData gap) {
        if (!gap.confirmedOpenAir || gap.minGapY > gap.maxGapY) {
            return;
        }
        int minSy = (gap.minFloorY - FLOOR_MARGIN_BELOW) >> 4;
        int maxSy = (gap.maxGapY + 1) >> 4;
        long colKey = LodWorldPyramid.packKey(0, gap.chunkX, 0, gap.chunkZ);
        byte[] skyScratch = null;
        for (int sy = minSy; sy <= maxSy; sy++) {
            long secKey = LodWorldPyramid.packKey(0, gap.chunkX, sy, gap.chunkZ);
            LodSection sec = pyramid.getInternalSection(secKey);
            if (sec == null) {
                continue;
            }
            int baseY = sy << 4;
            boolean colorChanged = false;
            boolean skyChanged = false;
            synchronized (sec) {
                boolean hasSky = sec.hasSkyLights();
                if (hasSky) {
                    if (skyScratch == null) {
                        skyScratch = new byte[LodSection.VOLUME];
                    }
                    sec.extractSkyLightsToScratch(skyScratch);
                }
                for (int lz = 0; lz < 16; lz++) {
                    int colRow = lz << 4;
                    for (int lx = 0; lx < 16; lx++) {
                        int col = colRow | lx;
                        int floor = gap.floorY[col];
                        int ceiling = (floor != NO_GAP) ? gap.ceilingY[col] : Integer.MIN_VALUE;
                        // For exposed vertical crater walls right beside a deeper clearing column,
                        // compute the lowest adjacent clearing floor so steep rim faces never stay TAG_CAVE_OPAQUE.
                        int adjMinFloor = floor;
                        for (int[] d : DIRS) {
                            int nx = lx + d[0];
                            int nz = lz + d[1];
                            if (nx >= 0 && nx < 16 && nz >= 0 && nz < 16) {
                                int nFloor = gap.floorY[(nz << 4) | nx];
                                if (nFloor != NO_GAP && (adjMinFloor == NO_GAP || nFloor < adjMinFloor)) {
                                    adjMinFloor = nFloor;
                                }
                            }
                        }
                        if (adjMinFloor == NO_GAP) {
                            continue;
                        }
                        int wallCeiling = ceiling != Integer.MIN_VALUE ? ceiling : gap.maxGapY + 1;
                        int loY = Math.max(baseY, adjMinFloor - FLOOR_MARGIN_BELOW);
                        int hiY = Math.min(baseY + 15, wallCeiling - 1);
                        if (loY > hiY) {
                            continue;
                        }
                        for (int wy = loY; wy <= hiY; wy++) {
                            int ly = wy & 15;
                            int c = sec.get(lx, ly, lz);
                            boolean inOwnGap = (floor != NO_GAP && wy >= floor - FLOOR_MARGIN_BELOW && wy < ceiling);
                            if (c != 0 && c != LodSection.SOLID_INTERIOR_SENTINEL
                                    && ((c >>> 24) & 0xFF) == LodSection.TAG_CAVE_OPAQUE) {
                                boolean strip = inOwnGap;
                                if (!strip) {
                                    for (int[] d : DIRS) {
                                        int nx = lx + d[0];
                                        int nz = lz + d[1];
                                        if (nx >= 0 && nx < 16 && nz >= 0 && nz < 16) {
                                            int nCol = (nz << 4) | nx;
                                            int nFloor = gap.floorY[nCol];
                                            if (nFloor != NO_GAP && wy >= nFloor - FLOOR_MARGIN_BELOW && wy < gap.ceilingY[nCol]
                                                    && sec.get(nx, ly, nz) == 0) {
                                                strip = true;
                                                break;
                                            }
                                        }
                                    }
                                }
                                if (strip) {
                                    int fixed = (LodSection.TAG_OPAQUE << 24) | (c & 0x00FFFFFF);
                                    sec.set(lx, ly, lz, fixed,
                                            sec.getAtlasUv(lx, ly, lz),
                                            sec.getSubBox(lx, ly, lz),
                                            sec.getBlockId(lx, ly, lz));
                                    colorChanged = true;
                                }
                            }
                            if (hasSky && inOwnGap) {
                                int idx = LodSection.index(lx, ly, lz);
                                boolean lightBlocking = c != 0 && LodSection.isLightBlockingOpaqueTag((c >>> 24) & 0xFF);
                                if (!lightBlocking && (skyScratch[idx] & 0xFF) < 15) {
                                    skyScratch[idx] = 15;
                                    skyChanged = true;
                                }
                            }
                        }
                    }
                }
                if (skyChanged) {
                    sec.setSkyLightGrid(skyScratch);
                }
            }
            if (colorChanged || skyChanged) {
                pyramid.markSectionMeshDirty(secKey);
                pyramid.markNeighborMeshesDirty(0, gap.chunkX, sy, gap.chunkZ);
                pyramid.markDirtyDiskColumn(colKey);
                pyramid.propagateSectionUpward(0, gap.chunkX, sy, gap.chunkZ, sec);
            }
        }
    }

    /**
     * Lifts vanilla sky light to open-air daylight (15) when {@code (worldX, worldY, worldZ)} lies
     * in the open-air space between a confirmed floating island ceiling and its lower ground floor.
     */
    public static int liftSkyLight(int worldX, int worldY, int worldZ, int currentSkyLight) {
        if (currentSkyLight >= 15 || CHUNKS.isEmpty()) {
            return currentSkyLight;
        }
        ChunkGapData data = CHUNKS.get(ChunkPos.asLong(worldX >> 4, worldZ >> 4));
        if (data == null || !data.confirmedOpenAir) {
            return currentSkyLight;
        }
        int col = ((worldZ & 15) << 4) | (worldX & 15);
        int floor = data.floorY[col];
        if (floor == NO_GAP) {
            return currentSkyLight;
        }
        int ceiling = data.ceilingY[col];
        if (worldY >= floor - FLOOR_MARGIN_BELOW && worldY < ceiling) {
            return 15;
        }
        return currentSkyLight;
    }

    /**
     * Registers or removes scanned floating-island gap data for a chunk and propagates open-air
     * confirmation across contiguous floating-island chunks of arbitrary width without lighting
     * enclosed underground caverns.
     */
    public static void recordChunkGap(
            int chunkX,
            int chunkZ,
            @Nullable short[] floorY,
            @Nullable short[] ceilingY,
            int minFloorY,
            int maxFloorY,
            int minGapY,
            int maxGapY,
            boolean hasDirectDaylightInGap
    ) {
        long key = ChunkPos.asLong(chunkX, chunkZ);
        if (floorY == null || ceilingY == null || minGapY > maxGapY) {
            CHUNKS.remove(key);
            return;
        }
        if (CHUNKS.size() >= MAX_CACHED_CHUNKS && !CHUNKS.containsKey(key)) {
            return;
        }
        boolean confirmed = hasDirectDaylightInGap || hasConfirmedNeighborWithOverlap(chunkX, chunkZ, minGapY, maxGapY);
        ChunkGapData prev = CHUNKS.get(key);
        boolean wasConfirmed = prev != null && prev.confirmedOpenAir;
        ChunkGapData data = new ChunkGapData(
                chunkX, chunkZ, floorY, ceilingY, minFloorY, maxFloorY, minGapY, maxGapY, confirmed);
        CHUNKS.put(key, data);

        if (confirmed && !wasConfirmed) {
            notifyAndPropagate(data);
        }
    }

    private static boolean hasConfirmedNeighborWithOverlap(int cx, int cz, int minGapY, int maxGapY) {
        for (int[] d : DIRS) {
            ChunkGapData n = CHUNKS.get(ChunkPos.asLong(cx + d[0], cz + d[1]));
            if (n != null && n.confirmedOpenAir && gapsOverlap(minGapY, maxGapY, n.minGapY, n.maxGapY)) {
                return true;
            }
        }
        return false;
    }

    private static boolean gapsOverlap(int minA, int maxA, int minB, int maxB) {
        return minA <= maxB && minB <= maxA;
    }

    private static void notifyAndPropagate(ChunkGapData seed) {
        Consumer<ChunkGapData> listener = dirtyChunkListener;
        List<ChunkGapData> newlyConfirmed = new ArrayList<>();
        newlyConfirmed.add(seed);

        ArrayDeque<ChunkGapData> queue = new ArrayDeque<>();
        queue.add(seed);
        while (!queue.isEmpty()) {
            ChunkGapData cur = queue.poll();
            for (int[] d : DIRS) {
                ChunkGapData n = CHUNKS.get(ChunkPos.asLong(cur.chunkX + d[0], cur.chunkZ + d[1]));
                if (n != null && !n.confirmedOpenAir && gapsOverlap(cur.minGapY, cur.maxGapY, n.minGapY, n.maxGapY)) {
                    n.confirmedOpenAir = true;
                    newlyConfirmed.add(n);
                    queue.add(n);
                }
            }
        }

        if (listener != null) {
            for (ChunkGapData c : newlyConfirmed) {
                listener.accept(c);
            }
        }
    }

    /**
     * Helper to build an uninitialized column array filled with the {@code NO_GAP} sentinel.
     */
    public static short[] newSentinelColumnArray() {
        short[] arr = new short[256];
        Arrays.fill(arr, (short) NO_GAP);
        return arr;
    }

    public static boolean hasGap(short floorValue) {
        return floorValue != NO_GAP;
    }

    /**
     * Scans a real client chunk's pre-computed solid/terrain flags and sky-light values for
     * vertical air gaps separating upper terrain (floating islands) from lower ground.
     *
     * @param terrainSolidMask  length = sectionCount * 4096, true for full non-leaf/non-log solid terrain blocks
     * @param skyLightValues    length = sectionCount * 4096, vanilla sky light (0..15) per voxel, or -1 if unavailable
     */
    public static void scanAndRecordChunk(
            int chunkX,
            int chunkZ,
            int minSectionY,
            int sectionCount,
            boolean[] terrainSolidMask,
            byte[] skyLightValues
    ) {
        if (sectionCount < 2) {
            recordChunkGap(chunkX, chunkZ, null, null, 0, 0, 1, 0, false);
            return;
        }
        short[] floorY = null;
        short[] ceilingY = null;
        int minFloorY = Integer.MAX_VALUE;
        int maxFloorY = Integer.MIN_VALUE;
        int minGapY = Integer.MAX_VALUE;
        int maxGapY = Integer.MIN_VALUE;
        boolean hasDirectDaylight = false;

        int maxWorldY = ((minSectionY + sectionCount) << 4) - 1;
        int minWorldY = minSectionY << 4;

        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                int col = (lz << 4) | lx;
                boolean seenUpperSolid = false;
                int upperBotY = Integer.MIN_VALUE;
                int airRun = 0;
                int gapMaxSky = 0;

                for (int wy = maxWorldY; wy >= minWorldY; wy--) {
                    int secIdx = (wy >> 4) - minSectionY;
                    int idx = (secIdx << 12) | ((wy & 15) << 8) | (lz << 4) | lx;
                    boolean solid = terrainSolidMask[idx];
                    if (!seenUpperSolid) {
                        if (solid) {
                            seenUpperSolid = true;
                            upperBotY = wy;
                        }
                    } else if (!solid) {
                        airRun++;
                        int sl = skyLightValues[idx] & 0xFF;
                        if (sl <= 15 && sl > gapMaxSky) {
                            gapMaxSky = sl;
                        }
                    } else {
                        if (airRun >= MIN_FLOATING_GAP_BLOCKS) {
                            if (floorY == null) {
                                floorY = newSentinelColumnArray();
                                ceilingY = newSentinelColumnArray();
                            }
                            floorY[col] = (short) wy;
                            ceilingY[col] = (short) upperBotY;
                            if (wy < minFloorY) minFloorY = wy;
                            if (wy > maxFloorY) maxFloorY = wy;
                            if (wy + 1 < minGapY) minGapY = wy + 1;
                            if (upperBotY - 1 > maxGapY) maxGapY = upperBotY - 1;
                            if (gapMaxSky >= OPEN_SKY_CONFIRM_LIGHT) {
                                hasDirectDaylight = true;
                            }
                            break;
                        }
                        upperBotY = wy;
                        airRun = 0;
                        gapMaxSky = 0;
                    }
                }
            }
        }

        if (floorY == null) {
            recordChunkGap(chunkX, chunkZ, null, null, 0, 0, 1, 0, false);
        } else {
            recordChunkGap(chunkX, chunkZ, floorY, ceilingY, minFloorY, maxFloorY, minGapY, maxGapY, hasDirectDaylight);
        }
    }
}

