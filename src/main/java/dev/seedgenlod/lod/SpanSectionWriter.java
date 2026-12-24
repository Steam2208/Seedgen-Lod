package dev.seedgenlod.lod;

import javax.annotation.Nullable;
import java.util.Arrays;
import java.util.Map;

/**
 * Writes culled vertical spans from a {@link ColumnSpanBuffer} into {@link LodSection}s
 * with a bounded LRU-like slot cache ({@value #MAX_HELD} open sections) to avoid repeated
 * {@code ConcurrentHashMap} lookups on consecutive writes.
 *
 * <p>Buried solid voxels fully enclosed on all 6 sides by {@link ColumnSpanBuffer#FLAG_SOLID}
 * are skipped while preserving cave walls, floors, ceilings, underground lakes, arches,
 * floating islands, and conservative section-border faces.
 */
public final class SpanSectionWriter {
    public static final int MAX_HELD = 64;

    public static final int FACE_DOWN = 1;
    public static final int FACE_UP = 2;
    public static final int FACE_WEST = 4;
    public static final int FACE_EAST = 8;
    public static final int FACE_NORTH = 16;
    public static final int FACE_SOUTH = 32;

    private static final int GRID_MAX = ColumnSpanBuffer.GRID_SIZE - 1; // 15

    private final long[] heldKeys = new long[MAX_HELD];
    private final LodSection[] heldSections = new LodSection[MAX_HELD];
    private final int[] heldLastUse = new int[MAX_HELD];
    private final boolean[] heldModified = new boolean[MAX_HELD];
    private int heldCount = 0;
    private int accessClock = 0;
    private int lastSlot = -1;
    private long lastKey = 0L;
    @Nullable
    private LodWorldPyramid heldPyramid = null;

    @FunctionalInterface
    private interface VoxelSink {
        void put(int lx, int ly, int lz, int sy, int color, long uv);
    }

    /**
     * Computes the 6-bit exposed face mask for a voxel at {@code (lx, y, lz)} inside {@code buf}.
     *
     * <p>Section border faces ({@code lx == 0 || lx == 15 || lz == 0 || lz == 15}) are
     * conservatively treated as exposed so boundaries never drop cliffs, cave walls, or island rims.
     * Solid voxels return {@code 0} only when enclosed on all 6 faces by {@link ColumnSpanBuffer#FLAG_SOLID}.
     * Water/lava voxels are hidden against {@code FLAG_SOLID | same fluid}.
     */
    public int computeExposedFaceMask(ColumnSpanBuffer buf, int lx, int lz, int y, byte flags) {
        return computeExposedFaceMaskStatic(buf, lx, lz, y, flags);
    }

    private static int computeExposedFaceMaskStatic(ColumnSpanBuffer buf, int lx, int lz, int y, byte flags) {
        if (flags == 0) {
            return 0;
        }
        int occludingMask;
        if ((flags & ColumnSpanBuffer.FLAG_SOLID) != 0) {
            occludingMask = ColumnSpanBuffer.FLAG_SOLID;
        } else {
            occludingMask = ColumnSpanBuffer.FLAG_SOLID;
            if ((flags & ColumnSpanBuffer.FLAG_WATER) != 0) {
                occludingMask |= ColumnSpanBuffer.FLAG_WATER;
            }
            if ((flags & ColumnSpanBuffer.FLAG_LAVA) != 0) {
                occludingMask |= ColumnSpanBuffer.FLAG_LAVA;
            }
        }
        return computeExposedFaceMaskInternal(buf, lx, lz, y, occludingMask);
    }

    private static int computeExposedFaceMaskInternal(
            ColumnSpanBuffer buf,
            int lx,
            int lz,
            int y,
            int occludingMask
    ) {
        int mask = 0;

        if (y == Integer.MIN_VALUE || (buf.getFlagsAt(lx, lz, y - 1) & occludingMask) == 0) {
            mask |= FACE_DOWN;
        }
        if (y == Integer.MAX_VALUE || (buf.getFlagsAt(lx, lz, y + 1) & occludingMask) == 0) {
            mask |= FACE_UP;
        }
        if (lx == 0 || (buf.getFlagsAt(lx - 1, lz, y) & occludingMask) == 0) {
            mask |= FACE_WEST;
        }
        if (lx == GRID_MAX || (buf.getFlagsAt(lx + 1, lz, y) & occludingMask) == 0) {
            mask |= FACE_EAST;
        }
        if (lz == 0 || (buf.getFlagsAt(lx, lz - 1, y) & occludingMask) == 0) {
            mask |= FACE_NORTH;
        }
        if (lz == GRID_MAX || (buf.getFlagsAt(lx, lz + 1, y) & occludingMask) == 0) {
            mask |= FACE_SOUTH;
        }

        return mask;
    }

    /**
     * Writes all exposed voxels from {@code buf} into {@code pyramid} at {@code (lodLevel, sx, *, sz)},
     * mapping world block Y to voxel Y via {@code Math.floorDiv(y, LodWorldPyramid.scaleY(lodLevel))}.
     *
     * <p>Modified sections are marked mesh-dirty and disk-dirty in {@code pyramid} while keeping
     * up to {@value #MAX_HELD} section handles warm in the cache until {@link #flush()}.
     *
     * @return number of exposed voxel writes issued
     */
    public int writeBuffer(LodWorldPyramid pyramid, int lodLevel, int sx, int sz, ColumnSpanBuffer buf) {
        if (pyramid == null || buf == null || buf.getTotalSpans() == 0) {
            return 0;
        }
        if (heldPyramid != pyramid) {
            flush();
            heldPyramid = pyramid;
        }
        int scaleY = LodWorldPyramid.scaleY(lodLevel);
        int written = writeBufferWithSink(buf, scaleY, (lx, ly, lz, sy, color, uv) -> {
            LodSection sec = acquireCachedSection(pyramid, lodLevel, sx, sy, sz);
            sec.set(lx, ly, lz, color, uv);
            if (lastSlot >= 0) {
                heldModified[lastSlot] = true;
            }
        });
        markModifiedSectionsDirty();
        return written;
    }

    /**
     * Pure map-sink helper for writing exposed voxels without a full {@link LodWorldPyramid}.
     * Sections are keyed by section Y coordinate ({@code sy = Math.floorDiv(vy, LodSection.SIZE)}).
     *
     * @return number of exposed voxel writes issued
     */
    public static int writeBufferToMap(
            ColumnSpanBuffer buf,
            int scaleY,
            Map<Integer, LodSection> outSections,
            int lodLevel,
            int sx,
            int sz
    ) {
        if (buf == null || outSections == null || buf.getTotalSpans() == 0) {
            return 0;
        }
        if (scaleY <= 0) {
            throw new IllegalArgumentException("scaleY must be > 0, got " + scaleY);
        }
        return writeBufferWithSink(buf, scaleY, (lx, ly, lz, sy, color, uv) -> {
            LodSection sec = outSections.computeIfAbsent(sy, k -> new LodSection(lodLevel, sx, k, sz));
            sec.set(lx, ly, lz, color, uv);
        });
    }

    private static int writeBufferWithSink(ColumnSpanBuffer buf, int scaleY, VoxelSink sink) {
        int written = 0;
        for (int lz = 0; lz < ColumnSpanBuffer.GRID_SIZE; lz++) {
            for (int lx = 0; lx < ColumnSpanBuffer.GRID_SIZE; lx++) {
                int count = buf.getSpanCount(lx, lz);
                if (count == 0) {
                    continue;
                }
                int off = buf.getSpanOffset(lx, lz);
                int end = off + count;
                for (int i = off; i < end; i++) {
                    int color = buf.colorAt(i);
                    if (color == 0) {
                        continue;
                    }
                    byte flags = buf.flagsAt(i);
                    if (flags == 0) {
                        continue;
                    }
                    long uv = buf.uvAt(i);
                    int lo = buf.bottomAt(i);
                    int hi = buf.topExclAt(i);
                    int prevVy = 0;
                    boolean hasPrevVy = false;

                    for (int y = lo; y < hi; y++) {
                        int vy = (scaleY == 1) ? y : Math.floorDiv(y, scaleY);
                        if (hasPrevVy && vy == prevVy) {
                            continue;
                        }
                        if (computeExposedFaceMaskStatic(buf, lx, lz, y, flags) == 0) {
                            continue;
                        }
                        int sy = vy >> 4;
                        int ly = vy & 15;
                        sink.put(lx, ly, lz, sy, color, uv);
                        prevVy = vy;
                        hasPrevVy = true;
                        written++;
                    }
                }
            }
        }
        return written;
    }

    private LodSection acquireCachedSection(LodWorldPyramid pyramid, int lodLevel, int sx, int sy, int sz) {
        long secKey = LodWorldPyramid.packKey(lodLevel, sx, sy, sz);
        int slot = lastSlot;
        if (slot >= 0 && lastKey == secKey) {
            LodSection sec = heldSections[slot];
            if (sec != null && !sec.isClosed()) {
                heldLastUse[slot] = ++accessClock;
                return sec;
            }
        }

        for (int i = 0; i < heldCount; i++) {
            if (heldKeys[i] == secKey) {
                LodSection sec = heldSections[i];
                if (sec != null && !sec.isClosed()) {
                    heldLastUse[i] = ++accessClock;
                    lastSlot = i;
                    lastKey = secKey;
                    return sec;
                }
                if (heldModified[i]) {
                    markPyramidDirty(pyramid, heldKeys[i]);
                    heldModified[i] = false;
                }
                LodSection replacement = pyramid.getOrCreateInternalSection(secKey, lodLevel, sx, sy, sz);
                heldSections[i] = replacement;
                heldLastUse[i] = ++accessClock;
                lastSlot = i;
                lastKey = secKey;
                return replacement;
            }
        }

        int targetSlot;
        if (heldCount < MAX_HELD) {
            targetSlot = heldCount++;
        } else {
            targetSlot = findLruSlot();
            if (heldModified[targetSlot]) {
                markPyramidDirty(heldPyramid, heldKeys[targetSlot]);
                heldModified[targetSlot] = false;
            }
        }

        LodSection sec = pyramid.getOrCreateInternalSection(secKey, lodLevel, sx, sy, sz);
        heldKeys[targetSlot] = secKey;
        heldSections[targetSlot] = sec;
        heldLastUse[targetSlot] = ++accessClock;
        heldModified[targetSlot] = false;
        lastSlot = targetSlot;
        lastKey = secKey;
        return sec;
    }

    private int findLruSlot() {
        int lruSlot = 0;
        int now = accessClock;
        int maxAge = now - heldLastUse[0];
        for (int i = 1; i < heldCount; i++) {
            int age = now - heldLastUse[i];
            if (age > maxAge) {
                maxAge = age;
                lruSlot = i;
            }
        }
        return lruSlot;
    }

    private void markModifiedSectionsDirty() {
        LodWorldPyramid pyramid = this.heldPyramid;
        if (pyramid == null) {
            return;
        }
        for (int i = 0; i < heldCount; i++) {
            if (heldModified[i]) {
                markPyramidDirty(pyramid, heldKeys[i]);
                heldModified[i] = false;
            }
        }
    }

    private static void markPyramidDirty(@Nullable LodWorldPyramid pyramid, long secKey) {
        if (pyramid == null) {
            return;
        }
        pyramid.markSectionMeshDirty(secKey);
        long colKey = LodWorldPyramid.packKey(
                LodWorldPyramid.unpackLevel(secKey),
                LodWorldPyramid.unpackSx(secKey),
                0,
                LodWorldPyramid.unpackSz(secKey)
        );
        pyramid.markDirtyDiskColumn(colKey);
    }

    public int getHeldCount() {
        return heldCount;
    }

    /**
     * Marks any touched cached sections dirty in the pyramid and clears all held section references.
     */
    public void flush() {
        markModifiedSectionsDirty();
        Arrays.fill(heldKeys, 0L);
        Arrays.fill(heldSections, null);
        Arrays.fill(heldLastUse, 0);
        Arrays.fill(heldModified, false);
        heldCount = 0;
        lastSlot = -1;
        lastKey = 0L;
        heldPyramid = null;
    }
}
