package dev.seedgenlod.lod;

import java.util.Arrays;

/**
 * Reusable zero-allocation vertical span buffer covering a 16x16 ({@value #COLUMN_COUNT} columns)
 * grid in section-local coordinates {@code (lx, lz)} ({@code 0..15}).
 *
 * <p>Spans are stored in auto-growing parallel primitive arrays with automatic adjacent-span
 * run-length merging and strict dynamic clamping to {@code [minBuildY, maxBuildY + 1)}.
 */
public final class ColumnSpanBuffer {
    public static final int GRID_SIZE = LodSection.SIZE; // 16
    public static final int COLUMN_COUNT = GRID_SIZE * GRID_SIZE; // 256
    public static final int DEFAULT_INITIAL_CAPACITY = 1024;

    public static final byte FLAG_SOLID = 1;   // opaque solid terrain/rock/island
    public static final byte FLAG_WATER = 2;   // translucent water
    public static final byte FLAG_LAVA = 4;    // lava
    public static final byte FLAG_CAVE = 8;    // cave wall/floor/ceiling
    public static final byte FLAG_SURFACE = 16; // exposed surface cap

    private int[] bottomY;
    private int[] topYExcl;
    private int[] color;
    private long[] atlasUv;
    private byte[] flags;

    private final int[] colOffset = new int[COLUMN_COUNT];
    private final int[] colCount = new int[COLUMN_COUNT];

    private int minBuildY;
    private int maxBuildY;
    private int totalSpans;
    private int activeCol = -1;

    public ColumnSpanBuffer() {
        this(DEFAULT_INITIAL_CAPACITY);
    }

    public ColumnSpanBuffer(int initialCapacity) {
        int cap = Math.max(16, initialCapacity);
        this.bottomY = new int[cap];
        this.topYExcl = new int[cap];
        this.color = new int[cap];
        this.atlasUv = new long[cap];
        this.flags = new byte[cap];
    }

    private static int columnIndex(int lx, int lz) {
        if ((lx | lz) < 0 || lx >= GRID_SIZE || lz >= GRID_SIZE) {
            throw new IndexOutOfBoundsException("Local column out of range 0..15: (" + lx + ", " + lz + ")");
        }
        return (lz << 4) | lx;
    }

    /**
     * Resets the buffer for reuse without releasing or reallocating backing arrays.
     *
     * @param minBuildY inclusive minimum world Y bound
     * @param maxBuildY inclusive maximum world Y bound
     */
    public void reset(int minBuildY, int maxBuildY) {
        if (maxBuildY < minBuildY) {
            throw new IllegalArgumentException("maxBuildY (" + maxBuildY + ") < minBuildY (" + minBuildY + ")");
        }
        Arrays.fill(colOffset, 0);
        Arrays.fill(colCount, 0);
        this.minBuildY = minBuildY;
        this.maxBuildY = maxBuildY;
        this.totalSpans = 0;
        this.activeCol = -1;
    }

    /**
     * Selects column {@code (lx, lz)} for subsequent {@link #addSpan} / {@link #addVoxel} calls.
     * Each column with spans must be written in a single contiguous batch per {@link #reset}.
     */
    public void beginColumn(int lx, int lz) {
        int col = columnIndex(lx, lz);
        if (colCount[col] != 0) {
            throw new IllegalStateException("Column (" + lx + ", " + lz + ") already populated in this buffer");
        }
        this.activeCol = col;
        this.colOffset[col] = this.totalSpans;
    }

    /**
     * Adds a vertical span {@code [bottomY, topYExcl)} to the active column, clamped to
     * {@code [minBuildY, maxBuildY + 1)}. Adjacent spans with identical color, UV, and flags
     * are merged in place.
     */
    public void addSpan(int bottomY, int topYExcl, int color, long atlasUv, byte flags) {
        if (topYExcl <= bottomY) {
            return;
        }
        addSpanClamped(bottomY, topYExcl, color, atlasUv, flags);
    }

    /**
     * Adds a single-block span {@code [y, y + 1)} to the active column, merging consecutive
     * identical Y values into a single run.
     */
    public void addVoxel(int y, int color, long atlasUv, byte flags) {
        addSpanClamped(y, (long) y + 1L, color, atlasUv, flags);
    }

    private void addSpanClamped(long rawBottomY, long rawTopYExcl, int color, long atlasUv, byte flags) {
        int col = this.activeCol;
        if (col < 0) {
            throw new IllegalStateException("beginColumn must be called before addSpan/addVoxel");
        }
        long lo = Math.max(rawBottomY, (long) this.minBuildY);
        long maxExcl = Math.min((long) this.maxBuildY + 1L, (long) Integer.MAX_VALUE);
        long hi = Math.min(rawTopYExcl, maxExcl);
        if (hi <= lo) {
            return;
        }

        int clampedLo = (int) lo;
        int clampedHi = (int) hi;
        int count = colCount[col];
        if (count > 0) {
            int prev = totalSpans - 1;
            if (this.topYExcl[prev] == clampedLo
                    && this.color[prev] == color
                    && this.atlasUv[prev] == atlasUv
                    && this.flags[prev] == flags) {
                this.topYExcl[prev] = clampedHi;
                return;
            }
        }

        int idx = totalSpans;
        if (idx >= bottomY.length) {
            grow(idx + 1);
        }
        this.bottomY[idx] = clampedLo;
        this.topYExcl[idx] = clampedHi;
        this.color[idx] = color;
        this.atlasUv[idx] = atlasUv;
        this.flags[idx] = flags;
        this.totalSpans = idx + 1;
        this.colCount[col] = count + 1;
    }

    private void grow(int minCapacity) {
        int oldCap = bottomY.length;
        int newCap = oldCap < DEFAULT_INITIAL_CAPACITY ? DEFAULT_INITIAL_CAPACITY : (oldCap << 1);
        if (newCap < 0 || newCap < minCapacity) {
            newCap = minCapacity;
        }
        bottomY = Arrays.copyOf(bottomY, newCap);
        topYExcl = Arrays.copyOf(topYExcl, newCap);
        color = Arrays.copyOf(color, newCap);
        atlasUv = Arrays.copyOf(atlasUv, newCap);
        flags = Arrays.copyOf(flags, newCap);
    }

    public int getSpanCount(int lx, int lz) {
        return colCount[columnIndex(lx, lz)];
    }

    public int getSpanOffset(int lx, int lz) {
        return colOffset[columnIndex(lx, lz)];
    }

    /**
     * Returns the index of the span covering {@code y} in column {@code (lx, lz)}, or {@code -1}.
     */
    public int findSpanIndex(int lx, int lz, int y) {
        int col = columnIndex(lx, lz);
        int off = colOffset[col];
        int end = off + colCount[col];
        for (int i = off; i < end; i++) {
            if (y >= bottomY[i] && y < topYExcl[i]) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Returns the flag bitmask at {@code (lx, y, lz)}, or {@code 0} if empty/out of range.
     */
    public byte getFlagsAt(int lx, int lz, int y) {
        int idx = findSpanIndex(lx, lz, y);
        return idx >= 0 ? flags[idx] : 0;
    }

    public boolean isSolidAt(int lx, int lz, int y) {
        return (getFlagsAt(lx, lz, y) & FLAG_SOLID) != 0;
    }

    public boolean isOpaqueAt(int lx, int lz, int y) {
        return (getFlagsAt(lx, lz, y) & FLAG_SOLID) != 0;
    }

    public int getTotalSpans() {
        return totalSpans;
    }

    public int getMinBuildY() {
        return minBuildY;
    }

    public int getMaxBuildY() {
        return maxBuildY;
    }

    public int getCapacity() {
        return bottomY.length;
    }

    public int bottomAt(int index) {
        return bottomY[index];
    }

    public int topExclAt(int index) {
        return topYExcl[index];
    }

    public int colorAt(int index) {
        return color[index];
    }

    public long uvAt(int index) {
        return atlasUv[index];
    }

    public byte flagsAt(int index) {
        return flags[index];
    }
}

