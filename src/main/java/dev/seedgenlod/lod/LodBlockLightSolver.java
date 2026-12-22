package dev.seedgenlod.lod;

import it.unimi.dsi.fastutil.ints.IntArrayList;

import java.util.Arrays;

/**
 * Cross-section 3D block-light (0..15) solver over a 3x3x3 section neighborhood.
 * Propagates artificial light smoothly across chunk/section faces, edges, corners,
 * and air-only bridge sections so light never clips on 16x16x16 LOD section boundaries.
 */
public final class LodBlockLightSolver {
    private static final int GRID = 3;
    private static final int SLOTS = GRID * GRID * GRID; // 27
    private static final int CENTER_SLOT = 13; // (dx=0, dy=0, dz=0)

    private static final int[] DX = {1, -1, 0, 0, 0, 0};
    private static final int[] DY = {0, 0, 1, -1, 0, 0};
    private static final int[] DZ = {0, 0, 0, 0, 1, -1};

    private static final class SolverScratch {
        final int[][] colors = new int[SLOTS][LodSection.VOLUME];
        final byte[][] lights = new byte[SLOTS][LodSection.VOLUME];
        final byte[][] initialLights = new byte[SLOTS][LodSection.VOLUME];
        final byte[] mergeLights = new byte[LodSection.VOLUME];
        final long[] unusedUvs = new long[LodSection.VOLUME];
        final LodSection[] sections = new LodSection[SLOTS];
        final boolean[] loaded = new boolean[SLOTS];
        final boolean[] modified = new boolean[SLOTS];
        final boolean[] columnExists = new boolean[SLOTS];
        final IntArrayList queue = new IntArrayList(512);
    }

    private static final ThreadLocal<SolverScratch> SCRATCH = ThreadLocal.withInitial(SolverScratch::new);

    private LodBlockLightSolver() {
    }

    private static int slotIndex(int dsx, int dsy, int dsz) {
        return ((dsy + 1) * 9) + ((dsz + 1) * 3) + (dsx + 1);
    }

    private static boolean isLightBlockingCube(int packedColor) {
        if (packedColor == 0) {
            return false;
        }
        if (packedColor == LodSection.SOLID_INTERIOR_SENTINEL) {
            return true;
        }
        return LodSection.isLightBlockingOpaqueTag((packedColor >>> 24) & 0xFF);
    }

    private static boolean isEmissiveVoxel(int packedColor) {
        return packedColor != 0
                && packedColor != LodSection.SOLID_INTERIOR_SENTINEL
                && LodSection.isEmissiveTag((packedColor >>> 24) & 0xFF);
    }

    /**
     * Propagates block light across all sections in the specified column range (plus one air section
     * above and below when populated/lit) and their 3x3x3 neighbors.
     */
    static int propagateAroundColumn(
            LodWorldPyramid pyramid,
            LodPyramidPropagator propagator,
            int level,
            int sx,
            int sz,
            int minSy,
            int maxSy,
            boolean propagateUp
    ) {
        if (minSy > maxSy) {
            return 0;
        }
        int totalUpdated = 0;
        for (int sy = minSy; sy <= maxSy; sy++) {
            totalUpdated += propagateAroundSection(pyramid, propagator, level, sx, sy, sz, propagateUp);
        }
        return totalUpdated;
    }

    /**
     * Runs a 3D cross-section block-light BFS over the 3x3x3 section cube centered at (level, sx, sy, sz).
     * Persists propagated block light into affected {@link LodSection} instances (including air-only
     * bridge sections in existing columns), marks meshes and disk columns dirty, and optionally
     * propagates changes upward to parent LOD levels.
     */
    static int propagateAroundSection(
            LodWorldPyramid pyramid,
            LodPyramidPropagator propagator,
            int level,
            int sx,
            int sy,
            int sz,
            boolean propagateUp
    ) {
        int step = Math.min(8, 1 << Math.min(3, level));

        SolverScratch scratch = SCRATCH.get();
        Arrays.fill(scratch.sections, null);
        Arrays.fill(scratch.loaded, false);
        Arrays.fill(scratch.modified, false);
        Arrays.fill(scratch.columnExists, false);
        scratch.queue.clear();

        boolean anyExistingLights = false;
        for (int dsz = -1; dsz <= 1; dsz++) {
            int tz = sz + dsz;
            for (int dsx = -1; dsx <= 1; dsx++) {
                int tx = sx + dsx;
                boolean colExists = pyramid.getColumnSyBounds(level, tx, tz) != null;
                for (int dsy = -1; dsy <= 1; dsy++) {
                    int ty = sy + dsy;
                    int slot = slotIndex(dsx, dsy, dsz);
                    scratch.columnExists[slot] = colExists;
                    LodSection sec = pyramid.getInternalSection(LodWorldPyramid.packKey(level, tx, ty, tz));
                    scratch.sections[slot] = sec;
                    if (sec != null && sec.hasBlockLights()) {
                        anyExistingLights = true;
                    }
                }
            }
        }

        LodSection centerSec = scratch.sections[CENTER_SLOT];
        if (!anyExistingLights) {
            if (centerSec == null || centerSec.isEmpty()) {
                return 0;
            }
            ensureSlotLoaded(scratch, CENTER_SLOT);
            boolean centerHasEmissive = false;
            int[] cColors = scratch.colors[CENTER_SLOT];
            for (int i = 0; i < LodSection.VOLUME; i++) {
                if (isEmissiveVoxel(cColors[i])) {
                    centerHasEmissive = true;
                    break;
                }
            }
            if (!centerHasEmissive) {
                return 0;
            }
        }

        // Load center and any neighbor that already holds blockLights, and seed emissives
        if (centerSec != null) {
            ensureSlotLoaded(scratch, CENTER_SLOT);
        }
        for (int slot = 0; slot < SLOTS; slot++) {
            LodSection sec = scratch.sections[slot];
            if (sec != null && sec.hasBlockLights()) {
                ensureSlotLoaded(scratch, slot);
            }
        }

        for (int slot = 0; slot < SLOTS; slot++) {
            if (!scratch.loaded[slot]) {
                continue;
            }
            int[] cols = scratch.colors[slot];
            byte[] bl = scratch.lights[slot];
            for (int idx = 0; idx < LodSection.VOLUME; idx++) {
                if (isEmissiveVoxel(cols[idx]) && (bl[idx] & 0xFF) < 15) {
                    bl[idx] = 15;
                    scratch.modified[slot] = true;
                }
            }
        }

        // Seed only active wavefront voxels that can improve at least one 6-neighbor across the 3x3x3 cube
        for (int slot = 0; slot < SLOTS; slot++) {
            if (!scratch.loaded[slot]) {
                continue;
            }
            int dsx = (slot % 3) - 1;
            int dsz = ((slot / 3) % 3) - 1;
            int dsy = (slot / 9) - 1;
            int[] cols = scratch.colors[slot];
            byte[] bl = scratch.lights[slot];
            for (int idx = 0; idx < LodSection.VOLUME; idx++) {
                int curL = bl[idx] & 0xFF;
                if (curL <= step) {
                    continue;
                }
                int c = cols[idx];
                if (isLightBlockingCube(c) && !isEmissiveVoxel(c)) {
                    continue;
                }
                if (canImproveAnyNeighbor(scratch, slot, dsx, dsy, dsz, idx, curL - step)) {
                    scratch.queue.add((slot << 12) | idx);
                }
            }
        }

        if (scratch.queue.isEmpty()) {
            return commitModifiedSlots(scratch, pyramid, propagator, level, sx, sy, sz, propagateUp);
        }

        // 3D 6-neighbor BFS across the 48x48x48 neighborhood
        int head = 0;
        while (head < scratch.queue.size()) {
            int packed = scratch.queue.getInt(head++);
            int slot = packed >>> 12;
            int idx = packed & 0xFFF;
            int curL = scratch.lights[slot][idx] & 0xFF;
            if (curL <= step) {
                continue;
            }
            int nextL = curL - step;

            int dsx = (slot % 3) - 1;
            int dsz = ((slot / 3) % 3) - 1;
            int dsy = (slot / 9) - 1;
            int lx = idx & 0xF;
            int lz = (idx >>> 4) & 0xF;
            int ly = (idx >>> 8) & 0xF;

            for (int d = 0; d < 6; d++) {
                int nx = lx + DX[d];
                int ny = ly + DY[d];
                int nz = lz + DZ[d];
                int ndsx = dsx;
                int ndsy = dsy;
                int ndsz = dsz;
                if (nx < 0) {
                    ndsx--;
                    nx = 15;
                } else if (nx > 15) {
                    ndsx++;
                    nx = 0;
                }
                if (ny < 0) {
                    ndsy--;
                    ny = 15;
                } else if (ny > 15) {
                    ndsy++;
                    ny = 0;
                }
                if (nz < 0) {
                    ndsz--;
                    nz = 15;
                } else if (nz > 15) {
                    ndsz++;
                    nz = 0;
                }
                if (ndsx < -1 || ndsx > 1 || ndsy < -1 || ndsy > 1 || ndsz < -1 || ndsz > 1) {
                    continue;
                }
                int nSlot = slotIndex(ndsx, ndsy, ndsz);
                if (scratch.sections[nSlot] == null && !scratch.columnExists[nSlot]) {
                    continue;
                }
                if (!scratch.loaded[nSlot]) {
                    ensureSlotLoaded(scratch, nSlot);
                }
                int nIdx = LodSection.index(nx, ny, nz);
                if (isLightBlockingCube(scratch.colors[nSlot][nIdx])) {
                    continue;
                }
                byte[] nBl = scratch.lights[nSlot];
                if ((nBl[nIdx] & 0xFF) < nextL) {
                    nBl[nIdx] = (byte) nextL;
                    scratch.modified[nSlot] = true;
                    if (nextL > step) {
                        scratch.queue.add((nSlot << 12) | nIdx);
                    }
                }
            }
        }

        return commitModifiedSlots(scratch, pyramid, propagator, level, sx, sy, sz, propagateUp);
    }

    private static boolean canImproveAnyNeighbor(
            SolverScratch scratch,
            int slot,
            int dsx,
            int dsy,
            int dsz,
            int idx,
            int nextL
    ) {
        int lx = idx & 0xF;
        int lz = (idx >>> 4) & 0xF;
        int ly = (idx >>> 8) & 0xF;

        for (int d = 0; d < 6; d++) {
            int nx = lx + DX[d];
            int ny = ly + DY[d];
            int nz = lz + DZ[d];
            int ndsx = dsx;
            int ndsy = dsy;
            int ndsz = dsz;
            if (nx < 0) {
                ndsx--;
                nx = 15;
            } else if (nx > 15) {
                ndsx++;
                nx = 0;
            }
            if (ny < 0) {
                ndsy--;
                ny = 15;
            } else if (ny > 15) {
                ndsy++;
                ny = 0;
            }
            if (nz < 0) {
                ndsz--;
                nz = 15;
            } else if (nz > 15) {
                ndsz++;
                nz = 0;
            }
            if (ndsx < -1 || ndsx > 1 || ndsy < -1 || ndsy > 1 || ndsz < -1 || ndsz > 1) {
                continue;
            }
            int nSlot = slotIndex(ndsx, ndsy, ndsz);
            if (scratch.sections[nSlot] == null && !scratch.columnExists[nSlot]) {
                continue;
            }
            if (!scratch.loaded[nSlot]) {
                ensureSlotLoaded(scratch, nSlot);
            }
            int nIdx = LodSection.index(nx, ny, nz);
            if (!isLightBlockingCube(scratch.colors[nSlot][nIdx])
                    && (scratch.lights[nSlot][nIdx] & 0xFF) < nextL) {
                return true;
            }
        }
        return false;
    }

    private static void ensureSlotLoaded(SolverScratch scratch, int slot) {
        if (scratch.loaded[slot]) {
            return;
        }
        scratch.loaded[slot] = true;
        LodSection sec = scratch.sections[slot];
        int[] cols = scratch.colors[slot];
        byte[] bl = scratch.lights[slot];
        byte[] initBl = scratch.initialLights[slot];
        if (sec == null || sec.isClosed()) {
            Arrays.fill(cols, 0);
            Arrays.fill(bl, (byte) 0);
            Arrays.fill(initBl, (byte) 0);
            return;
        }
        synchronized (sec) {
            if (sec.isClosed()) {
                Arrays.fill(cols, 0);
                Arrays.fill(bl, (byte) 0);
                Arrays.fill(initBl, (byte) 0);
                return;
            }
            if (sec.isEmpty()) {
                Arrays.fill(cols, 0);
            } else {
                sec.extractToScratch(cols, scratch.unusedUvs, null, null);
            }
            if (sec.hasBlockLights()) {
                sec.extractBlockLightsToScratch(bl);
            } else {
                Arrays.fill(bl, (byte) 0);
            }
        }
        System.arraycopy(bl, 0, initBl, 0, LodSection.VOLUME);
    }

    private static int commitModifiedSlots(
            SolverScratch scratch,
            LodWorldPyramid pyramid,
            LodPyramidPropagator propagator,
            int level,
            int sx,
            int sy,
            int sz,
            boolean propagateUp
    ) {
        int updated = 0;
        byte[] mergeBuf = scratch.mergeLights;
        for (int slot = 0; slot < SLOTS; slot++) {
            if (!scratch.modified[slot]) {
                continue;
            }
            int dsx = (slot % 3) - 1;
            int dsz = ((slot / 3) % 3) - 1;
            int dsy = (slot / 9) - 1;
            int tx = sx + dsx;
            int ty = sy + dsy;
            int tz = sz + dsz;
            long key = LodWorldPyramid.packKey(level, tx, ty, tz);
            LodSection sec = scratch.sections[slot];
            if (sec == null) {
                if (!scratch.columnExists[slot]) {
                    continue;
                }
                sec = pyramid.getOrCreateInternalSection(key, level, tx, ty, tz);
            } else if (sec.isClosed() || pyramid.getInternalSection(key) != sec) {
                continue;
            }
            byte[] computed = scratch.lights[slot];
            byte[] initial = scratch.initialLights[slot];
            boolean changed;
            synchronized (sec) {
                if (sec.isClosed() || pyramid.getInternalSection(key) != sec) {
                    continue;
                }
                if (sec.hasBlockLights()) {
                    sec.extractBlockLightsToScratch(mergeBuf);
                } else {
                    Arrays.fill(mergeBuf, (byte) 0);
                }
                // Monotonic delta merge: apply only improvements from this BFS pass so concurrent
                // overlapping 3x3x3 solves from adjacent chunks never clobber each other's light.
                for (int i = 0; i < LodSection.VOLUME; i++) {
                    int comp = computed[i] & 0xFF;
                    int init = initial[i] & 0xFF;
                    if (comp > init && comp > (mergeBuf[i] & 0xFF)) {
                        mergeBuf[i] = (byte) comp;
                    }
                }
                changed = sec.updateBlockLightGrid(mergeBuf);
            }
            if (changed && !sec.isClosed()) {
                updated++;
                if (!sec.isEmpty()) {
                    pyramid.markSectionMeshDirty(key);
                }
                pyramid.markNeighborMeshesDirty(level, tx, ty, tz);
                pyramid.markDirtyDiskColumn(LodWorldPyramid.packKey(level, tx, 0, tz));
                if (propagateUp && level < LodWorldPyramid.MAX_LOD_LEVEL && !sec.isClosed()) {
                    propagator.propagateUpward(level, tx, ty, tz, sec);
                }
            }
        }
        return updated;
    }
}

