package dev.seedgenlod.lod;

import java.util.Arrays;

/**
 * Chunk bitmask centered around the camera tracking which chunk columns are already loaded
 * and light-ready in vanilla Minecraft so LODs never overlap them.
 *
 * <p>Always maintains the 64x64 (128-word) GPU uniform window centered on the camera for shader
 * uniforms ({@code u_VanillaChunkMask[128]} / {@code u_VanillaLoadedMask[128]}), while dynamically
 * expanding its CPU-side coverage grid when {@code renderDistance >= 32} so quadtree cut
 * suppression and border splitting never truncate past 31 chunks.</p>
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

    private int[] cpuMaskWords = maskWords;
    private int[] cpuLoadedWords = loadedWords;
    private int cpuOriginChunkX = 0;
    private int cpuOriginChunkZ = 0;
    private int cpuGridChunks = GRID_CHUNKS;
    private int cpuGridShift = 6;

    private boolean active = false;
    private boolean loadedActive = false;
    private float verticalCutoffBlocks = 0.0f;

    public void reset(int originChunkX, int originChunkZ) {
        this.originChunkX = originChunkX;
        this.originChunkZ = originChunkZ;
        this.cpuOriginChunkX = originChunkX;
        this.cpuOriginChunkZ = originChunkZ;
        this.cpuGridChunks = GRID_CHUNKS;
        this.cpuGridShift = 6;
        this.cpuMaskWords = this.maskWords;
        this.cpuLoadedWords = this.loadedWords;
        this.active = false;
        this.loadedActive = false;
        this.verticalCutoffBlocks = 0.0f;
        Arrays.fill(this.maskWords, 0);
        Arrays.fill(this.loadedWords, 0);
    }

    /**
     * Resets coverage centered around {@code (centerChunkX, centerChunkZ)} with a dynamic
     * power-of-two CPU grid large enough for {@code radiusChunks} while keeping the 64x64 GPU
     * uniform window centered on the camera.
     */
    public void resetCentered(int centerChunkX, int centerChunkZ, int radiusChunks) {
        int safeRadius = Math.max(0, radiusChunks);
        int gpuHalf = GRID_CHUNKS >>> 1;
        this.originChunkX = centerChunkX - gpuHalf;
        this.originChunkZ = centerChunkZ - gpuHalf;

        int minSpan = Math.max(GRID_CHUNKS, safeRadius * 2 + 2);
        int grid = GRID_CHUNKS;
        int shift = 6;
        while (grid < minSpan && shift < 12) {
            grid <<= 1;
            shift++;
        }
        this.cpuGridChunks = grid;
        this.cpuGridShift = shift;
        int cpuHalf = grid >>> 1;
        this.cpuOriginChunkX = centerChunkX - cpuHalf;
        this.cpuOriginChunkZ = centerChunkZ - cpuHalf;

        if (grid == GRID_CHUNKS) {
            this.cpuMaskWords = this.maskWords;
            this.cpuLoadedWords = this.loadedWords;
        } else {
            int neededWords = (grid * grid) >>> 5;
            if (this.cpuMaskWords == this.maskWords || this.cpuMaskWords.length != neededWords) {
                this.cpuMaskWords = new int[neededWords];
                this.cpuLoadedWords = new int[neededWords];
            } else {
                Arrays.fill(this.cpuMaskWords, 0);
                Arrays.fill(this.cpuLoadedWords, 0);
            }
        }
        this.active = false;
        this.loadedActive = false;
        this.verticalCutoffBlocks = 0.0f;
        Arrays.fill(this.maskWords, 0);
        Arrays.fill(this.loadedWords, 0);
    }

    public void clear() {
        this.active = false;
        this.loadedActive = false;
        this.verticalCutoffBlocks = 0.0f;
        Arrays.fill(this.maskWords, 0);
        Arrays.fill(this.loadedWords, 0);
        if (this.cpuMaskWords != this.maskWords) {
            Arrays.fill(this.cpuMaskWords, 0);
            Arrays.fill(this.cpuLoadedWords, 0);
        }
    }

    public void setChunkLoaded(int chunkX, int chunkZ) {
        int cdx = chunkX - cpuOriginChunkX;
        int cdz = chunkZ - cpuOriginChunkZ;
        int cpuMask = cpuGridChunks - 1;
        if ((cdx & ~cpuMask) == 0 && (cdz & ~cpuMask) == 0) {
            int bitIdx = (cdz << cpuGridShift) | cdx;
            cpuLoadedWords[bitIdx >>> 5] |= (1 << (bitIdx & 31));
            loadedActive = true;
        }
        if (cpuLoadedWords != loadedWords) {
            int gdx = chunkX - originChunkX;
            int gdz = chunkZ - originChunkZ;
            if ((gdx & ~63) == 0 && (gdz & ~63) == 0) {
                int gBitIdx = (gdz << 6) | gdx;
                loadedWords[gBitIdx >>> 5] |= (1 << (gBitIdx & 31));
            }
        }
    }

    public boolean isChunkLoaded(int chunkX, int chunkZ) {
        if (!loadedActive) {
            return false;
        }
        int dx = chunkX - cpuOriginChunkX;
        int dz = chunkZ - cpuOriginChunkZ;
        int cpuMask = cpuGridChunks - 1;
        if ((dx & ~cpuMask) != 0 || (dz & ~cpuMask) != 0) {
            return false;
        }
        int bitIdx = (dz << cpuGridShift) | dx;
        return (cpuLoadedWords[bitIdx >>> 5] & (1 << (bitIdx & 31))) != 0;
    }

    public void setChunkCovered(int chunkX, int chunkZ) {
        int cdx = chunkX - cpuOriginChunkX;
        int cdz = chunkZ - cpuOriginChunkZ;
        int cpuMask = cpuGridChunks - 1;
        if ((cdx & ~cpuMask) == 0 && (cdz & ~cpuMask) == 0) {
            int bitIdx = (cdz << cpuGridShift) | cdx;
            cpuMaskWords[bitIdx >>> 5] |= (1 << (bitIdx & 31));
            active = true;
        }
        if (cpuMaskWords != maskWords) {
            int gdx = chunkX - originChunkX;
            int gdz = chunkZ - originChunkZ;
            if ((gdx & ~63) == 0 && (gdz & ~63) == 0) {
                int gBitIdx = (gdz << 6) | gdx;
                maskWords[gBitIdx >>> 5] |= (1 << (gBitIdx & 31));
            }
        }
    }

    public boolean isChunkCovered(int chunkX, int chunkZ) {
        if (!active) {
            return false;
        }
        int dx = chunkX - cpuOriginChunkX;
        int dz = chunkZ - cpuOriginChunkZ;
        int cpuMask = cpuGridChunks - 1;
        if ((dx & ~cpuMask) != 0 || (dz & ~cpuMask) != 0) {
            return false;
        }
        int bitIdx = (dz << cpuGridShift) | dx;
        return (cpuMaskWords[bitIdx >>> 5] & (1 << (bitIdx & 31))) != 0;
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

        int winX1 = cpuOriginChunkX + cpuGridChunks;
        int winZ1 = cpuOriginChunkZ + cpuGridChunks;
        if (x1 <= cpuOriginChunkX || x0 >= winX1 || z1 <= cpuOriginChunkZ || z0 >= winZ1) {
            return State.NONE;
        }

        int ix0 = Math.max(x0, cpuOriginChunkX);
        int ix1 = Math.min(x1, winX1);
        int iz0 = Math.max(z0, cpuOriginChunkZ);
        int iz1 = Math.min(z1, winZ1);

        boolean hasCovered = false;
        boolean hasUncovered = (ix0 > x0 || ix1 < x1 || iz0 > z0 || iz1 < z1);
        for (int cz = iz0; cz < iz1; cz++) {
            int dz = cz - cpuOriginChunkZ;
            int rowBitBase = dz << cpuGridShift;
            for (int cx = ix0; cx < ix1; cx++) {
                int dx = cx - cpuOriginChunkX;
                int bitIdx = rowBitBase | dx;
                boolean covered = (cpuMaskWords[bitIdx >>> 5] & (1 << (bitIdx & 31))) != 0;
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

    public int getCoverageGridChunks() {
        return cpuGridChunks;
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

    public void setVerticalCutoffBlocks(float verticalCutoffBlocks) {
        this.verticalCutoffBlocks = (Float.isFinite(verticalCutoffBlocks) && verticalCutoffBlocks > 0.0f)
                ? verticalCutoffBlocks
                : 0.0f;
    }

    public float getVerticalCutoffBlocks() {
        return verticalCutoffBlocks;
    }
}

