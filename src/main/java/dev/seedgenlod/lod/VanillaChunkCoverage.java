package dev.seedgenlod.lod;

import java.util.Arrays;

/**
 * Compact 64x64 chunk bitmask centered around the camera tracking which chunk columns
 * are already loaded and light-ready in vanilla Minecraft so LODs never overlap them.
 */
public final class VanillaChunkCoverage {
    public static final int GRID_CHUNKS = 64;
    public static final int WORD_COUNT = (GRID_CHUNKS * GRID_CHUNKS) >>> 5; // 128 uint32 words

    public enum State {
        NONE,
        PARTIAL,
        FULL
    }

    private final int[] maskWords = new int[WORD_COUNT];
    private final int[] loadedWords = new int[WORD_COUNT];
    private int originChunkX = 0;
    private int originChunkZ = 0;
    private boolean active = false;
    private boolean loadedActive = false;

    public void reset(int originChunkX, int originChunkZ) {
        this.originChunkX = originChunkX;
        this.originChunkZ = originChunkZ;
        this.active = false;
        this.loadedActive = false;
        Arrays.fill(this.maskWords, 0);
        Arrays.fill(this.loadedWords, 0);
    }

    public void clear() {
        this.active = false;
        this.loadedActive = false;
        Arrays.fill(this.maskWords, 0);
        Arrays.fill(this.loadedWords, 0);
    }

    public void setChunkLoaded(int chunkX, int chunkZ) {
        int dx = chunkX - originChunkX;
        int dz = chunkZ - originChunkZ;
        if ((dx & ~63) != 0 || (dz & ~63) != 0) {
            return;
        }
        int bitIdx = (dz << 6) | dx;
        loadedWords[bitIdx >>> 5] |= (1 << (bitIdx & 31));
        loadedActive = true;
    }

    public boolean isChunkLoaded(int chunkX, int chunkZ) {
        if (!loadedActive) {
            return false;
        }
        int dx = chunkX - originChunkX;
        int dz = chunkZ - originChunkZ;
        if ((dx & ~63) != 0 || (dz & ~63) != 0) {
            return false;
        }
        int bitIdx = (dz << 6) | dx;
        return (loadedWords[bitIdx >>> 5] & (1 << (bitIdx & 31))) != 0;
    }

    public void setChunkCovered(int chunkX, int chunkZ) {
        int dx = chunkX - originChunkX;
        int dz = chunkZ - originChunkZ;
        if ((dx & ~63) != 0 || (dz & ~63) != 0) {
            return;
        }
        int bitIdx = (dz << 6) | dx;
        maskWords[bitIdx >>> 5] |= (1 << (bitIdx & 31));
        active = true;
    }

    public boolean isChunkCovered(int chunkX, int chunkZ) {
        if (!active) {
            return false;
        }
        int dx = chunkX - originChunkX;
        int dz = chunkZ - originChunkZ;
        if ((dx & ~63) != 0 || (dz & ~63) != 0) {
            return false;
        }
        int bitIdx = (dz << 6) | dx;
        return (maskWords[bitIdx >>> 5] & (1 << (bitIdx & 31))) != 0;
    }

    public State classify(int lodLevel, int sx, int sz) {
        if (!active) {
            return State.NONE;
        }
        if (lodLevel <= 0) {
            return isChunkCovered(sx, sz) ? State.FULL : State.NONE;
        }
        int span = 1 << lodLevel;
        int x0 = sx << lodLevel;
        int z0 = sz << lodLevel;
        int x1 = x0 + span;
        int z1 = z0 + span;

        int winX1 = originChunkX + GRID_CHUNKS;
        int winZ1 = originChunkZ + GRID_CHUNKS;
        if (x1 <= originChunkX || x0 >= winX1 || z1 <= originChunkZ || z0 >= winZ1) {
            return State.NONE;
        }

        int ix0 = Math.max(x0, originChunkX);
        int ix1 = Math.min(x1, winX1);
        int iz0 = Math.max(z0, originChunkZ);
        int iz1 = Math.min(z1, winZ1);

        boolean hasCovered = false;
        boolean hasUncovered = (ix0 > x0 || ix1 < x1 || iz0 > z0 || iz1 < z1);
        for (int cz = iz0; cz < iz1; cz++) {
            int dz = cz - originChunkZ;
            int rowBitBase = dz << 6;
            for (int cx = ix0; cx < ix1; cx++) {
                int dx = cx - originChunkX;
                int bitIdx = rowBitBase | dx;
                boolean covered = (maskWords[bitIdx >>> 5] & (1 << (bitIdx & 31))) != 0;
                if (covered) {
                    hasCovered = true;
                } else {
                    hasUncovered = true;
                }
                if (hasCovered && hasUncovered) {
                    return State.PARTIAL;
                }
            }
        }
        return hasCovered ? (hasUncovered ? State.PARTIAL : State.FULL) : State.NONE;
    }

    public boolean isActive() {
        return active || loadedActive;
    }

    public int getOriginChunkX() {
        return originChunkX;
    }

    public int getOriginChunkZ() {
        return originChunkZ;
    }

    public int[] getMaskWords() {
        return maskWords;
    }

    public int[] getLoadedWords() {
        return loadedWords;
    }
}

