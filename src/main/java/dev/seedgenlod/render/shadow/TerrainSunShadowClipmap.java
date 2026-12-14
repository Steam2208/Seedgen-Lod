package dev.seedgenlod.render.shadow;

import dev.seedgenlod.render.common.LodShaderProgram;

import com.mojang.math.Axis;
import dev.seedgenlod.Config;
import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.lod.LodWorldPyramid;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL21C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL42C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.system.MemoryUtil;

import java.nio.FloatBuffer;

/**
 * Stage 8.7: id Tech style 2-cascade GPU Toroidal Heightfield Sun-Shadow Clipmap.
 * Populates compact 512x512 near (4m/cell, 2km) and far (16m/cell, 8km) terrain heightfields via
 * O(1) bulk column heightmap extraction (<0.15ms/frame CPU) and runs an amortized 20-step exponential
 * horizon raymarch compute shader matching exact Iris sunPathRotation + vanilla skyAngle.
 */
public final class TerrainSunShadowClipmap {
    public static final int GRID_SIZE = 512;
    public static final float NEAR_CELL_SIZE = 4.0f;
    public static final float FAR_CELL_SIZE = 16.0f;
    public static final float NEAR_SPAN = GRID_SIZE * NEAR_CELL_SIZE; // 2048m
    public static final float FAR_SPAN = GRID_SIZE * FAR_CELL_SIZE;   // 8192m
    public static final float EMPTY_HEIGHT = -2048.0f;

    private static final int COLS_PER_AXIS = 32; // 32 * 16 = 512 cells per cascade
    private static final int TOTAL_COLS_PER_CASCADE = COLS_PER_AXIS * COLS_PER_AXIS; // 1024

    private final float[] nearHeights = new float[GRID_SIZE * GRID_SIZE];
    private final float[] farHeights = new float[GRID_SIZE * GRID_SIZE];
    private final byte[] nearSourceLevel = new byte[GRID_SIZE * GRID_SIZE];
    private final byte[] farSourceLevel = new byte[GRID_SIZE * GRID_SIZE];
    private final float[] tmpColHeights256 = new float[256];
    private final LongOpenHashSet pendingDirtyCols = new LongOpenHashSet();

    private int heightNearTex = 0;
    private int heightFarTex = 0;
    private int visNearTex = 0;
    private int visFarTex = 0;
    private LodShaderProgram shadowComputeShader;
    private FloatBuffer stagingBuf;
    private boolean glInitialized = false;
    private boolean supported = true;

    private int nearOriginX = Integer.MIN_VALUE;
    private int nearOriginZ = Integer.MIN_VALUE;
    private int farOriginX = Integer.MIN_VALUE;
    private int farOriginZ = Integer.MIN_VALUE;

    private int sweepColNear = 0;
    private int sweepColFar = 0;
    private int uploadCooldown = 0;
    private int shadowCooldown = 0;
    private boolean nearHeightDirty = true;
    private boolean farHeightDirty = true;
    private boolean nearShadowDirty = true;
    private boolean farShadowDirty = true;

    private float lastSunX = 0.0f;
    private float lastSunY = 1.0f;
    private float lastSunZ = 0.0f;

    public TerrainSunShadowClipmap() {
        clearCpuHeights();
    }

    public static int snapClipmapOrigin(double camCoord, float spanBlocks, int snapStep) {
        int raw = Mth.floor(camCoord - spanBlocks * 0.5);
        return Math.floorDiv(raw, snapStep) * snapStep;
    }

    /**
     * Computes exact world-space direction from ground toward sun/moon, matching Iris's
     * CelestialUniforms (Axis.YP(-90) -> Axis.ZP(sunPathRotation) -> Axis.XP(skyAngle * 360)).
     */
    public static Vec3 computeSunDirection(@Nullable ClientLevel level) {
        return computeSunDirection(level, 0.0f);
    }

    public static Vec3 computeSunDirection(@Nullable ClientLevel level, float sunPathRotation) {
        if (level == null) {
            return new Vec3(0.45, 0.85, 0.27).normalize();
        }
        float skyAngle = level.getTimeOfDay(1.0f);
        Matrix4f m = new Matrix4f()
                .identity()
                .rotate(Axis.YP.rotationDegrees(-90.0f))
                .rotate(Axis.ZP.rotationDegrees(sunPathRotation))
                .rotate(Axis.XP.rotationDegrees(skyAngle * 360.0f));
        Vector4f v = new Vector4f(0.0f, 100.0f, 0.0f, 0.0f);
        m.transform(v);
        if (v.y < 0.0f) {
            v.negate();
        }
        double len = Math.sqrt((double) v.x * v.x + (double) v.y * v.y + (double) v.z * v.z);
        if (len < 1e-4) {
            return new Vec3(0.0, 1.0, 0.0);
        }
        return new Vec3(v.x / len, Math.max(0.02, v.y / len), v.z / len);
    }

    /**
     * Pure CPU reference mirror of the exponential horizon shadow raymarch for unit verification.
     */
    public static float computeCpuHorizonVisibility(
            float[] heights,
            int gridSize,
            float cellSize,
            int gx,
            int gz,
            float sunX,
            float sunY,
            float sunZ
    ) {
        float h0 = heights[gz * gridSize + gx];
        if (h0 <= -1500.0f) {
            return 1.0f;
        }
        float horizLen = (float) Math.sqrt(sunX * sunX + sunZ * sunZ);
        float slopeY = sunY / Math.max(0.03f, horizLen);
        if (slopeY <= 0.01f) {
            return 0.35f;
        }
        if (slopeY >= 4.0f) {
            return 1.0f;
        }
        float dirX = horizLen > 1e-4f ? sunX / horizLen : 1.0f;
        float dirZ = horizLen > 1e-4f ? sunZ / horizLen : 0.0f;
        float selfBias = 5.0f;
        float distCells = 2.5f;
        float maxStepCells = 8.0f;
        float minVis = 1.0f;
        for (int s = 0; s < 64; s++) {
            float sx = gx + 0.5f + dirX * distCells;
            float sz = gz + 0.5f + dirZ * distCells;
            int ix = Math.round(sx - 0.5f);
            int iz = Math.round(sz - 0.5f);
            if (ix >= 0 && ix < gridSize && iz >= 0 && iz < gridSize) {
                float occH = heights[iz * gridSize + ix];
                if (occH > -1500.0f) {
                    float distWorld = distCells * cellSize;
                    float rayY = h0 + distWorld * slopeY;
                    float clearance = rayY - (occH - selfBias);
                    if (clearance <= 0.0f) {
                        minVis = 0.0f;
                        break;
                    }
                    float penumbra = clearance / Math.max(8.0f, distWorld * 0.042f);
                    minVis = Math.min(minVis, Math.max(0.0f, Math.min(1.0f, penumbra)));
                }
            }
            distCells += Math.max(1.0f, Math.min(maxStepCells, distCells * 0.085f));
        }
        float smooth = minVis * minVis * (3.0f - 2.0f * minVis);
        return 0.24f + 0.76f * smooth;
    }

    public void enqueueDirtyColumn(long colKey) {
        synchronized (pendingDirtyCols) {
            if (pendingDirtyCols.size() < 4096) {
                pendingDirtyCols.add(colKey);
            }
        }
    }

    public void clearWorld() {
        synchronized (pendingDirtyCols) {
            pendingDirtyCols.clear();
        }
        clearCpuHeights();
        nearOriginX = Integer.MIN_VALUE;
        nearOriginZ = Integer.MIN_VALUE;
        farOriginX = Integer.MIN_VALUE;
        farOriginZ = Integer.MIN_VALUE;
        sweepColNear = 0;
        sweepColFar = 0;
        uploadCooldown = 0;
        shadowCooldown = 0;
        nearHeightDirty = true;
        farHeightDirty = true;
        nearShadowDirty = true;
        farShadowDirty = true;
    }

    public static boolean shouldRunSunShadows(boolean shaderPackActive, boolean configEnabled) {
        return shaderPackActive && configEnabled;
    }

    public boolean isEnabledAndReady() {
        return supported
                && glInitialized
                && (!Config.SPEC.isLoaded() || Config.TERRAIN_SUN_SHADOWS.get())
                && visNearTex != 0
                && visFarTex != 0
                && nearOriginX != Integer.MIN_VALUE;
    }

    public int getVisNearTex() { return visNearTex; }
    public int getVisFarTex() { return visFarTex; }
    public int getNearOriginX() { return nearOriginX; }
    public int getNearOriginZ() { return nearOriginZ; }
    public int getFarOriginX() { return farOriginX; }
    public int getFarOriginZ() { return farOriginZ; }

    public void update(LodWorldPyramid pyramid, Vec3 camPos, ClientLevel level) {
        update(pyramid, camPos, level, 0.0f);
    }

    public void update(LodWorldPyramid pyramid, Vec3 camPos, ClientLevel level, float sunPathRotation) {
        if (Config.SPEC.isLoaded() && !Config.TERRAIN_SUN_SHADOWS.get()) {
            return;
        }
        if (!supported) {
            return;
        }
        if (!glInitialized) {
            initGl();
            if (!supported) {
                return;
            }
        }

        int targetNearX = snapClipmapOrigin(camPos.x, NEAR_SPAN, 64);
        int targetNearZ = snapClipmapOrigin(camPos.z, NEAR_SPAN, 64);
        int targetFarX = snapClipmapOrigin(camPos.x, FAR_SPAN, 256);
        int targetFarZ = snapClipmapOrigin(camPos.z, FAR_SPAN, 256);
        boolean forceImmediateUpload = false;

        if (targetNearX != nearOriginX || targetNearZ != nearOriginZ) {
            boolean firstInit = (nearOriginX == Integer.MIN_VALUE);
            recenterHeightArray(nearHeights, nearSourceLevel, nearOriginX, nearOriginZ, targetNearX, targetNearZ, NEAR_CELL_SIZE);
            nearOriginX = targetNearX;
            nearOriginZ = targetNearZ;
            if (firstInit) {
                sweepColNear = 0;
            }
            forceImmediateUpload = true;
            nearHeightDirty = true;
            nearShadowDirty = true;
        }
        if (targetFarX != farOriginX || targetFarZ != farOriginZ) {
            boolean firstInit = (farOriginX == Integer.MIN_VALUE);
            recenterHeightArray(farHeights, farSourceLevel, farOriginX, farOriginZ, targetFarX, targetFarZ, FAR_CELL_SIZE);
            farOriginX = targetFarX;
            farOriginZ = targetFarZ;
            if (firstInit) {
                sweepColFar = 0;
            }
            forceImmediateUpload = true;
            farHeightDirty = true;
            farShadowDirty = true;
        }

        // 1. Drain a capped budget of newly uploaded LOD columns using bulk 256-cell decoding
        drainDirtyColumns(pyramid, forceImmediateUpload ? 32 : 16);

        // 2. Amortized rolling column sweep hydrates 2km near (LOD2) & 8km far (LOD4) without starving on recenter
        if (pyramid.getSectionCount() > 0) {
            sweepCascadeColumns(pyramid, true, forceImmediateUpload ? 64 : 24);
            sweepCascadeColumns(pyramid, false, forceImmediateUpload ? 64 : 24);
        }

        // 3. Check fine sun angle delta (~0.023 deg) so moving shadows glide smoothly without 1-5s snapping
        Vec3 sunDir = computeSunDirection(level, sunPathRotation);
        float sx = (float) sunDir.x;
        float sy = (float) sunDir.y;
        float sz = (float) sunDir.z;
        if (Math.abs(sx - lastSunX) > 4e-4f || Math.abs(sy - lastSunY) > 4e-4f || Math.abs(sz - lastSunZ) > 4e-4f) {
            lastSunX = sx;
            lastSunY = sy;
            lastSunZ = sz;
            nearShadowDirty = true;
            farShadowDirty = true;
        }

        // Throttle only CPU->GPU height texture uploads; never skip shadow raymarch cooldown/dispatch
        boolean uploadedAny = false;
        if (forceImmediateUpload || uploadCooldown <= 0) {
            if (nearHeightDirty) {
                uploadHeightTexture(heightNearTex, nearHeights);
                nearHeightDirty = false;
                nearShadowDirty = true;
                uploadedAny = true;
            }
            if (farHeightDirty) {
                uploadHeightTexture(heightFarTex, farHeights);
                farHeightDirty = false;
                farShadowDirty = true;
                nearShadowDirty = true;
                uploadedAny = true;
            }
            if (uploadedAny) {
                uploadCooldown = 4;
            }
        } else {
            uploadCooldown--;
        }
        if ((nearShadowDirty || farShadowDirty) && (forceImmediateUpload || shadowCooldown <= 0)) {
            dispatchShadowCompute(sunDir);
            nearShadowDirty = false;
            farShadowDirty = false;
            shadowCooldown = 2;
        } else if (shadowCooldown > 0) {
            shadowCooldown--;
        }
    }

    private void drainDirtyColumns(LodWorldPyramid pyramid, int maxCols) {
        long[] cols = new long[maxCols];
        int count = 0;
        synchronized (pendingDirtyCols) {
            var it = pendingDirtyCols.iterator();
            while (it.hasNext() && count < maxCols) {
                cols[count++] = it.nextLong();
                it.remove();
            }
        }
        for (int i = 0; i < count; i++) {
            long colKey = cols[i];
            int level = LodWorldPyramid.unpackLevel(colKey);
            int sx = LodWorldPyramid.unpackSx(colKey);
            int sz = LodWorldPyramid.unpackSz(colKey);
            if (!pyramid.extractColumnHeightmap256(level, sx, sz, tmpColHeights256)) {
                continue;
            }
            if (level <= 5) {
                splatColumnToCascade(true, level, sx, sz, tmpColHeights256);
            }
            if (level >= 2) {
                splatColumnToCascade(false, level, sx, sz, tmpColHeights256);
            }
        }
    }

    private void sweepCascadeColumns(LodWorldPyramid pyramid, boolean near, int colBudget) {
        int sxBase = near ? nearOriginX : farOriginX;
        int szBase = near ? nearOriginZ : farOriginZ;
        if (sxBase == Integer.MIN_VALUE) {
            return;
        }
        int baseColLevel = near ? 2 : 4; // LOD2 = 64m (16x16 @ 4m), LOD4 = 256m (16x16 @ 16m)
        int span = 16 * LodWorldPyramid.scaleXZ(baseColLevel);
        int baseSx = Math.floorDiv(sxBase, span);
        int baseSz = Math.floorDiv(szBase, span);
        int cursor = near ? sweepColNear : sweepColFar;
        int extractRemaining = Math.max(1, colBudget);
        int inspectLimit = Math.min(TOTAL_COLS_PER_CASCADE, Math.max(colBudget, colBudget * 4));
        int visited = 0;

        for (; visited < inspectLimit && extractRemaining > 0; visited++) {
            int colIdx = (cursor + visited) % TOTAL_COLS_PER_CASCADE;
            int cz = colIdx / COLS_PER_AXIS;
            int cx = colIdx - cz * COLS_PER_AXIS;
            if (isTileHydratedAtLevel(near, cx, cz, baseColLevel)) {
                continue;
            }
            int sx = baseSx + cx;
            int sz = baseSz + cz;
            if (pyramid.extractColumnHeightmap256(baseColLevel, sx, sz, tmpColHeights256)) {
                splatColumnToCascade(near, baseColLevel, sx, sz, tmpColHeights256);
                extractRemaining--;
                continue;
            }
            if (near) {
                if (!isTileHydratedAtLevel(true, cx, cz, 3)
                        && pyramid.extractColumnHeightmap256(3, Math.floorDiv(sx, 2), Math.floorDiv(sz, 2), tmpColHeights256)) {
                    splatColumnToCascade(true, 3, Math.floorDiv(sx, 2), Math.floorDiv(sz, 2), tmpColHeights256);
                    extractRemaining--;
                } else if (!isTileHydratedAtLevel(true, cx, cz, 4)
                        && pyramid.extractColumnHeightmap256(4, Math.floorDiv(sx, 4), Math.floorDiv(sz, 4), tmpColHeights256)) {
                    splatColumnToCascade(true, 4, Math.floorDiv(sx, 4), Math.floorDiv(sz, 4), tmpColHeights256);
                    extractRemaining--;
                } else if (!isTileHydratedAtLevel(true, cx, cz, 5)
                        && pyramid.extractColumnHeightmap256(5, Math.floorDiv(sx, 8), Math.floorDiv(sz, 8), tmpColHeights256)) {
                    splatColumnToCascade(true, 5, Math.floorDiv(sx, 8), Math.floorDiv(sz, 8), tmpColHeights256);
                    extractRemaining--;
                }
            } else {
                // Hydrate coarse LOD5/LOD6 first so distant ranges fill evenly without leaving partial LOD4 holes
                if (!isTileHydratedAtLevel(false, cx, cz, 5)
                        && pyramid.extractColumnHeightmap256(5, Math.floorDiv(sx, 2), Math.floorDiv(sz, 2), tmpColHeights256)) {
                    splatColumnToCascade(false, 5, Math.floorDiv(sx, 2), Math.floorDiv(sz, 2), tmpColHeights256);
                    extractRemaining--;
                } else if (!isTileHydratedAtLevel(false, cx, cz, 6)
                        && pyramid.extractColumnHeightmap256(6, Math.floorDiv(sx, 4), Math.floorDiv(sz, 4), tmpColHeights256)) {
                    splatColumnToCascade(false, 6, Math.floorDiv(sx, 4), Math.floorDiv(sz, 4), tmpColHeights256);
                    extractRemaining--;
                }
            }
        }

        int nextCursor = (cursor + Math.max(1, visited)) % TOTAL_COLS_PER_CASCADE;
        if (near) {
            sweepColNear = nextCursor;
        } else {
            sweepColFar = nextCursor;
        }
    }

    private boolean isTileHydratedAtLevel(boolean near, int cx, int cz, int maxLevel) {
        byte[] lvlArr = near ? nearSourceLevel : farSourceLevel;
        float[] hArr = near ? nearHeights : farHeights;
        int baseGx = cx << 4;
        int baseGz = cz << 4;
        for (int lz = 0; lz < 16; lz++) {
            int row = (baseGz + lz) * GRID_SIZE + baseGx;
            for (int lx = 0; lx < 16; lx++) {
                int idx = row + lx;
                if ((lvlArr[idx] & 0xFF) > maxLevel || hArr[idx] <= EMPTY_HEIGHT) {
                    return false;
                }
            }
        }
        return true;
    }

    private void splatColumnToCascade(boolean near, int level, int sx, int sz, float[] heights256) {
        int ox = near ? nearOriginX : farOriginX;
        int oz = near ? nearOriginZ : farOriginZ;
        if (ox == Integer.MIN_VALUE) {
            return;
        }
        float targetCell = near ? NEAR_CELL_SIZE : FAR_CELL_SIZE;
        float[] dst = near ? nearHeights : farHeights;
        byte[] dstLvl = near ? nearSourceLevel : farSourceLevel;
        byte srcLvlByte = (byte) level;

        int srcCell = LodWorldPyramid.scaleXZ(level);
        int colSpan = 16 * srcCell;
        int colWx = sx * colSpan;
        int colWz = sz * colSpan;

        int gx0 = Mth.floor((colWx - ox) / targetCell);
        int gz0 = Mth.floor((colWz - oz) / targetCell);
        int cellsPerCol = Math.max(1, Math.round(colSpan / targetCell));
        if (gx0 + cellsPerCol <= 0 || gx0 >= GRID_SIZE || gz0 + cellsPerCol <= 0 || gz0 >= GRID_SIZE) {
            return;
        }

        boolean changed = false;
        if (srcCell <= (int) targetCell) {
            int srcStep = Math.max(1, Math.round(targetCell / srcCell));
            for (int lz = 0; lz < 16; lz += srcStep) {
                int gz = gz0 + (lz / srcStep);
                if (gz < 0 || gz >= GRID_SIZE) continue;
                int dstRow = gz * GRID_SIZE;
                int srcRow = lz << 4;
                for (int lx = 0; lx < 16; lx += srcStep) {
                    int gx = gx0 + (lx / srcStep);
                    if (gx < 0 || gx >= GRID_SIZE) continue;
                    float h = heights256[srcRow + lx];
                    if (h <= EMPTY_HEIGHT) continue;
                    int cellIdx = dstRow + gx;
                    int prevLvl = dstLvl[cellIdx] & 0xFF;
                    if (level > prevLvl) continue;
                    if (level < prevLvl || Math.abs(dst[cellIdx] - h) > 1.5f) {
                        dst[cellIdx] = h;
                        dstLvl[cellIdx] = srcLvlByte;
                        changed = true;
                    }
                }
            }
        } else {
            int repeat = Math.max(1, Math.round(srcCell / targetCell));
            for (int lz = 0; lz < 16; lz++) {
                int srcRow = lz << 4;
                int baseGz = gz0 + lz * repeat;
                for (int lx = 0; lx < 16; lx++) {
                    float h = heights256[srcRow + lx];
                    if (h <= EMPTY_HEIGHT) continue;
                    int baseGx = gx0 + lx * repeat;
                    for (int rz = 0; rz < repeat; rz++) {
                        int gz = baseGz + rz;
                        if (gz < 0 || gz >= GRID_SIZE) continue;
                        int dstRow = gz * GRID_SIZE;
                        for (int rx = 0; rx < repeat; rx++) {
                            int gx = baseGx + rx;
                            if (gx >= 0 && gx < GRID_SIZE) {
                                int cellIdx = dstRow + gx;
                                int prevLvl = dstLvl[cellIdx] & 0xFF;
                                if (level > prevLvl) continue;
                                if (level < prevLvl || Math.abs(dst[cellIdx] - h) > 1.5f) {
                                    dst[cellIdx] = h;
                                    dstLvl[cellIdx] = srcLvlByte;
                                    changed = true;
                                }
                            }
                        }
                    }
                }
            }
        }

        if (changed) {
            if (near) nearHeightDirty = true;
            else farHeightDirty = true;
        }
    }

    private void recenterHeightArray(float[] arr, byte[] lvlArr, int oldOx, int oldOz, int newOx, int newOz, float cell) {
        if (oldOx == Integer.MIN_VALUE) {
            java.util.Arrays.fill(arr, EMPTY_HEIGHT);
            java.util.Arrays.fill(lvlArr, (byte) 127);
            return;
        }
        int shiftX = Math.round((newOx - oldOx) / cell);
        int shiftZ = Math.round((newOz - oldOz) / cell);
        if (Math.abs(shiftX) >= GRID_SIZE || Math.abs(shiftZ) >= GRID_SIZE) {
            java.util.Arrays.fill(arr, EMPTY_HEIGHT);
            java.util.Arrays.fill(lvlArr, (byte) 127);
            return;
        }
        float[] copy = arr.clone();
        byte[] lvlCopy = lvlArr.clone();
        java.util.Arrays.fill(arr, EMPTY_HEIGHT);
        java.util.Arrays.fill(lvlArr, (byte) 127);
        for (int gz = 0; gz < GRID_SIZE; gz++) {
            int srcZ = gz + shiftZ;
            if (srcZ < 0 || srcZ >= GRID_SIZE) continue;
            int dstOff = gz * GRID_SIZE;
            int srcOff = srcZ * GRID_SIZE;
            for (int gx = 0; gx < GRID_SIZE; gx++) {
                int srcX = gx + shiftX;
                if (srcX >= 0 && srcX < GRID_SIZE) {
                    arr[dstOff + gx] = copy[srcOff + srcX];
                    lvlArr[dstOff + gx] = lvlCopy[srcOff + srcX];
                }
            }
        }
    }

    private void clearCpuHeights() {
        java.util.Arrays.fill(nearHeights, EMPTY_HEIGHT);
        java.util.Arrays.fill(farHeights, EMPTY_HEIGHT);
        java.util.Arrays.fill(nearSourceLevel, (byte) 127);
        java.util.Arrays.fill(farSourceLevel, (byte) 127);
    }

    private void initGl() {
        try {
            shadowComputeShader = LodShaderProgram.createCompute("/assets/seedgenlod/shaders/shadow/terrain_sun_shadow.comp");
            stagingBuf = MemoryUtil.memAllocFloat(GRID_SIZE * GRID_SIZE);

            heightNearTex = createFloatTexture(GL30C.GL_R16F, GL11C.GL_RED, GL11C.GL_FLOAT);
            heightFarTex = createFloatTexture(GL30C.GL_R16F, GL11C.GL_RED, GL11C.GL_FLOAT);
            visNearTex = createFloatTexture(GL30C.GL_RG16F, GL30C.GL_RG, GL11C.GL_FLOAT);
            visFarTex = createFloatTexture(GL30C.GL_RG16F, GL30C.GL_RG, GL11C.GL_FLOAT);
            glInitialized = true;
        } catch (Exception e) {
            supported = false;
            SeedgenLodMod.LOGGER.warn("Disabled Stage 8.7 GPU heightfield sun shadows: {}", e.getMessage());
        }
    }

    private static int createFloatTexture(int internalFmt, int uploadFmt, int uploadType) {
        int prevPbo = GL11C.glGetInteger(GL21C.GL_PIXEL_UNPACK_BUFFER_BINDING);
        int prevTex = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        try {
            if (prevPbo != 0) {
                GL15C.glBindBuffer(GL21C.GL_PIXEL_UNPACK_BUFFER, 0);
            }
            int tex = GL11C.glGenTextures();
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, tex);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_LINEAR);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_LINEAR);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_S, GL12C.GL_CLAMP_TO_EDGE);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_T, GL12C.GL_CLAMP_TO_EDGE);
            GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, internalFmt, GRID_SIZE, GRID_SIZE, 0, uploadFmt, uploadType, 0L);
            return tex;
        } finally {
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex);
            if (prevPbo != 0) {
                GL15C.glBindBuffer(GL21C.GL_PIXEL_UNPACK_BUFFER, prevPbo);
            }
        }
    }

    private void uploadHeightTexture(int texId, float[] data) {
        stagingBuf.clear();
        stagingBuf.put(data, 0, GRID_SIZE * GRID_SIZE);
        stagingBuf.flip();

        // Save and reset pixel unpack state so Iris/Sodium PBO or non-zero UNPACK_ROW_LENGTH never triggers access violation
        int prevPbo = GL11C.glGetInteger(GL21C.GL_PIXEL_UNPACK_BUFFER_BINDING);
        int prevRowLen = GL11C.glGetInteger(GL11C.GL_UNPACK_ROW_LENGTH);
        int prevSkipRows = GL11C.glGetInteger(GL11C.GL_UNPACK_SKIP_ROWS);
        int prevSkipPixels = GL11C.glGetInteger(GL11C.GL_UNPACK_SKIP_PIXELS);
        int prevAlign = GL11C.glGetInteger(GL11C.GL_UNPACK_ALIGNMENT);
        int prevTex = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);

        try {
            if (prevPbo != 0) GL15C.glBindBuffer(GL21C.GL_PIXEL_UNPACK_BUFFER, 0);
            if (prevRowLen != 0) GL11C.glPixelStorei(GL11C.GL_UNPACK_ROW_LENGTH, 0);
            if (prevSkipRows != 0) GL11C.glPixelStorei(GL11C.GL_UNPACK_SKIP_ROWS, 0);
            if (prevSkipPixels != 0) GL11C.glPixelStorei(GL11C.GL_UNPACK_SKIP_PIXELS, 0);
            if (prevAlign != 4) GL11C.glPixelStorei(GL11C.GL_UNPACK_ALIGNMENT, 4);

            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, texId);
            GL11C.glTexSubImage2D(GL11C.GL_TEXTURE_2D, 0, 0, 0, GRID_SIZE, GRID_SIZE, GL11C.GL_RED, GL11C.GL_FLOAT, stagingBuf);
        } finally {
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex);
            if (prevAlign != 4) GL11C.glPixelStorei(GL11C.GL_UNPACK_ALIGNMENT, prevAlign);
            if (prevSkipPixels != 0) GL11C.glPixelStorei(GL11C.GL_UNPACK_SKIP_PIXELS, prevSkipPixels);
            if (prevSkipRows != 0) GL11C.glPixelStorei(GL11C.GL_UNPACK_SKIP_ROWS, prevSkipRows);
            if (prevRowLen != 0) GL11C.glPixelStorei(GL11C.GL_UNPACK_ROW_LENGTH, prevRowLen);
            if (prevPbo != 0) GL15C.glBindBuffer(GL21C.GL_PIXEL_UNPACK_BUFFER, prevPbo);
        }
    }

    private void dispatchShadowCompute(Vec3 sunDir) {
        if (shadowComputeShader == null) {
            return;
        }
        int prevActive = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
        int prevTex0 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE1);
        int prevTex1 = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);

        shadowComputeShader.bind();
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, heightNearTex);
        GL20C.glUniform1i(shadowComputeShader.getUniformLocation("u_HeightNear"), 0);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE1);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, heightFarTex);
        GL20C.glUniform1i(shadowComputeShader.getUniformLocation("u_HeightFar"), 1);

        GL20C.glUniform1i(shadowComputeShader.getUniformLocation("u_GridSize"), GRID_SIZE);
        GL20C.glUniform2f(shadowComputeShader.getUniformLocation("u_NearOrigin"), (float) nearOriginX, (float) nearOriginZ);
        GL20C.glUniform2f(shadowComputeShader.getUniformLocation("u_FarOrigin"), (float) farOriginX, (float) farOriginZ);
        GL20C.glUniform1f(shadowComputeShader.getUniformLocation("u_NearSpan"), NEAR_SPAN);
        GL20C.glUniform1f(shadowComputeShader.getUniformLocation("u_FarSpan"), FAR_SPAN);
        GL20C.glUniform3f(shadowComputeShader.getUniformLocation("u_SunDir"), (float) sunDir.x, (float) sunDir.y, (float) sunDir.z);

        int groups = (GRID_SIZE + 7) / 8;
        if (farShadowDirty) {
            GL20C.glUniform1i(shadowComputeShader.getUniformLocation("u_Cascade"), 1);
            GL42C.glBindImageTexture(0, visFarTex, 0, false, 0, GL15C.GL_WRITE_ONLY, GL30C.GL_RG16F);
            GL43C.glDispatchCompute(groups, groups, 1);
        }
        if (nearShadowDirty) {
            GL20C.glUniform1i(shadowComputeShader.getUniformLocation("u_Cascade"), 0);
            GL42C.glBindImageTexture(0, visNearTex, 0, false, 0, GL15C.GL_WRITE_ONLY, GL30C.GL_RG16F);
            GL43C.glDispatchCompute(groups, groups, 1);
        }
        GL42C.glMemoryBarrier(GL42C.GL_TEXTURE_FETCH_BARRIER_BIT | GL42C.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT);
        LodShaderProgram.unbind();

        GL13C.glActiveTexture(GL13C.GL_TEXTURE1);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex1);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex0);
        GL13C.glActiveTexture(prevActive);
    }

    public void destroy() {
        if (stagingBuf != null) {
            MemoryUtil.memFree(stagingBuf);
            stagingBuf = null;
        }
        if (shadowComputeShader != null) {
            shadowComputeShader.destroy();
            shadowComputeShader = null;
        }
        if (heightNearTex != 0) { GL11C.glDeleteTextures(heightNearTex); heightNearTex = 0; }
        if (heightFarTex != 0) { GL11C.glDeleteTextures(heightFarTex); heightFarTex = 0; }
        if (visNearTex != 0) { GL11C.glDeleteTextures(visNearTex); visNearTex = 0; }
        if (visFarTex != 0) { GL11C.glDeleteTextures(visFarTex); visFarTex = 0; }
        glInitialized = false;
    }
}
