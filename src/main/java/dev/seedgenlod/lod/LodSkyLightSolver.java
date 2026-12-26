package dev.seedgenlod.lod;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;

import java.util.Arrays;

/**
 * Vanilla-compatible 0..15 sky light solver for LOD voxel columns.
 * Propagates full skylight straight down through open air, attenuates by 1 per voxel
 * through leaves and water, blocks completely at solid stone/wood/ground, and runs
 * a 6-neighbor 3D BFS for soft under-canopy and cave-mouth light bleed.
 */
public final class LodSkyLightSolver {
    private static final int[] DX = {1, -1, 0, 0, 0, 0};
    private static final int[] DY = {0, 0, 1, -1, 0, 0};
    private static final int[] DZ = {0, 0, 0, 0, 1, -1};

    private static final int MAX_RETAINED_QUEUE_CAPACITY = 8192;

    private static final class SolverScratch {
        final int[] colSky = new int[256];
        IntArrayList queue = new IntArrayList(256);

        void finishCall() {
            queue.clear();
            if (queue.elements().length > MAX_RETAINED_QUEUE_CAPACITY) {
                queue = new IntArrayList(256);
            }
        }
    }

    private static final ThreadLocal<SolverScratch> SCRATCH = ThreadLocal.withInitial(SolverScratch::new);

    private LodSkyLightSolver() {
    }

    /**
     * Returns vertical/pass-through light attenuation for a packed LOD voxel color:
     * 0 for air/cross/partial, 1 for leaves and water, 15 for full opaque solids.
     */
    public static int getColorLightAttenuation(int packedColor) {
        if (packedColor == 0) {
            return 0;
        }
        if (packedColor == LodSection.SOLID_INTERIOR_SENTINEL) {
            return 15;
        }
        int tag = (packedColor >>> 24) & 0xFF;
        if (tag == LodSection.TAG_FOLIAGE_OPAQUE || tag == LodSection.TAG_WATER) {
            return 1;
        }
        if (LodSection.isSolidOpaqueTag(tag)) {
            return 15;
        }
        return 0;
    }

    /**
     * Computes 0..15 sky light grids for every populated section in {@code sectionColors}.
     * Sections missing from {@code sectionColors} between {@code minSecY} and {@code maxSecY}
     * are treated as open air.
     */
    public static Int2ObjectOpenHashMap<byte[]> solveColumnSkyLight(
            Int2ObjectOpenHashMap<int[]> sectionColors,
            int minSecY,
            int maxSecY
    ) {
        Int2ObjectOpenHashMap<byte[]> skySections = new Int2ObjectOpenHashMap<>(sectionColors.size());
        if (sectionColors.isEmpty() || minSecY > maxSecY) {
            return skySections;
        }

        SolverScratch scratch = SCRATCH.get();
        int[] colSky = scratch.colSky;
        Arrays.fill(colSky, 15);
        IntArrayList queue = scratch.queue;
        queue.clear();

        try {
            for (int secY = maxSecY; secY >= minSecY; secY--) {
                int[] colors = sectionColors.get(secY);
                if (colors == null) {
                    continue;
                }
                byte[] sky = new byte[LodSection.VOLUME];
                for (int y = 15; y >= 0; y--) {
                    int yOff = y << 8;
                    for (int z = 0; z < 16; z++) {
                        int row = yOff | (z << 4);
                        int colRow = z << 4;
                        for (int x = 0; x < 16; x++) {
                            int idx = row | x;
                            int col = colRow | x;
                            int atten = getColorLightAttenuation(colors[idx]);
                            if (atten >= 15) {
                                colSky[col] = 0;
                                sky[idx] = 0;
                            } else if (atten > 0) {
                                int next = Math.max(0, colSky[col] - atten);
                                colSky[col] = next;
                                sky[idx] = (byte) next;
                            } else {
                                sky[idx] = (byte) colSky[col];
                            }
                        }
                    }
                }
                skySections.put(secY, sky);
            }

            for (Int2ObjectOpenHashMap.Entry<byte[]> entry : skySections.int2ObjectEntrySet()) {
                int secY = entry.getIntKey();
                byte[] sky = entry.getValue();
                int[] colors = sectionColors.get(secY);
                if (colors == null) {
                    continue;
                }
                for (int idx = 0; idx < LodSection.VOLUME; idx++) {
                    int s = sky[idx] & 0xFF;
                    if (s <= 1 || getColorLightAttenuation(colors[idx]) >= 15) {
                        continue;
                    }
                    int lx = idx & 0xF;
                    int lz = (idx >> 4) & 0xF;
                    int ly = (idx >> 8) & 0xF;
                    if (needsHorizontalOrVerticalSpread(sectionColors, skySections, secY, lx, ly, lz, s)) {
                        queue.add((secY << 12) | idx);
                    }
                }
            }

            int head = 0;
            while (head < queue.size()) {
                int packed = queue.getInt(head++);
                int secY = packed >> 12;
                int idx = packed & 0xFFF;
                byte[] curSkyArr = skySections.get(secY);
                if (curSkyArr == null) {
                    continue;
                }
                int curSky = curSkyArr[idx] & 0xFF;
                if (curSky <= 1) {
                    continue;
                }
                int lx = idx & 0xF;
                int lz = (idx >> 4) & 0xF;
                int ly = (idx >> 8) & 0xF;

                for (int d = 0; d < 6; d++) {
                    int nx = lx + DX[d];
                    int ny = ly + DY[d];
                    int nz = lz + DZ[d];
                    if (nx < 0 || nx > 15 || nz < 0 || nz > 15) {
                        continue;
                    }
                    int nSecY = secY;
                    if (ny < 0) {
                        nSecY = secY - 1;
                        ny = 15;
                    } else if (ny > 15) {
                        nSecY = secY + 1;
                        ny = 0;
                    }
                    int[] nColors = sectionColors.get(nSecY);
                    byte[] nSkyArr = skySections.get(nSecY);
                    if (nColors == null || nSkyArr == null) {
                        continue;
                    }
                    int nIdx = LodSection.index(nx, ny, nz);
                    int nAtten = getColorLightAttenuation(nColors[nIdx]);
                    if (nAtten >= 15) {
                        continue;
                    }
                    int nextSky = curSky - Math.max(1, nAtten);
                    if (nextSky > (nSkyArr[nIdx] & 0xFF)) {
                        nSkyArr[nIdx] = (byte) nextSky;
                        if (nextSky > 1) {
                            queue.add((nSecY << 12) | nIdx);
                        }
                    }
                }
            }

            return skySections;
        } finally {
            scratch.finishCall();
        }
    }

    private static boolean needsHorizontalOrVerticalSpread(
            Int2ObjectOpenHashMap<int[]> sectionColors,
            Int2ObjectOpenHashMap<byte[]> skySections,
            int secY,
            int lx,
            int ly,
            int lz,
            int curSky
    ) {
        for (int d = 0; d < 6; d++) {
            int nx = lx + DX[d];
            int ny = ly + DY[d];
            int nz = lz + DZ[d];
            if (nx < 0 || nx > 15 || nz < 0 || nz > 15) {
                continue;
            }
            int nSecY = secY;
            if (ny < 0) {
                nSecY = secY - 1;
                ny = 15;
            } else if (ny > 15) {
                nSecY = secY + 1;
                ny = 0;
            }
            int[] nColors = sectionColors.get(nSecY);
            byte[] nSkyArr = skySections.get(nSecY);
            if (nColors == null || nSkyArr == null) {
                continue;
            }
            int nIdx = LodSection.index(nx, ny, nz);
            int nAtten = getColorLightAttenuation(nColors[nIdx]);
            if (nAtten < 15 && curSky - Math.max(1, nAtten) > (nSkyArr[nIdx] & 0xFF)) {
                return true;
            }
        }
        return false;
    }
}

