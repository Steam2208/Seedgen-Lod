package dev.seedgenlod.render.shadow;

import dev.seedgenlod.render.common.LodGpuProfiler;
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
import java.util.concurrent.locks.LockSupport;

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

    private float[] nearBackBuf = new float[GRID_SIZE * GRID_SIZE];
    private float[] nearMailboxBuf = new float[GRID_SIZE * GRID_SIZE];
    private float[] nearGlReadBuf = new float[GRID_SIZE * GRID_SIZE];
    private float[] farBackBuf = new float[GRID_SIZE * GRID_SIZE];
    private float[] farMailboxBuf = new float[GRID_SIZE * GRID_SIZE];
    private float[] farGlReadBuf = new float[GRID_SIZE * GRID_SIZE];
    private final Object publishLock = new Object();
    private boolean nearMailboxReady = false;
    private int nearMailboxOx = Integer.MIN_VALUE;
    private int nearMailboxOz = Integer.MIN_VALUE;
    private float nearMailboxMaxH = EMPTY_HEIGHT;
    private boolean farMailboxReady = false;
    private int farMailboxOx = Integer.MIN_VALUE;
    private int farMailboxOz = Integer.MIN_VALUE;
    private float farMailboxMaxH = EMPTY_HEIGHT;
    private volatile boolean hasPendingMailbox = false;
    private float nearMaxHeight = EMPTY_HEIGHT;
    private float farMaxHeight = EMPTY_HEIGHT;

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

    private int workerNearOriginX = Integer.MIN_VALUE;
    private int workerNearOriginZ = Integer.MIN_VALUE;
    private int workerFarOriginX = Integer.MIN_VALUE;
    private int workerFarOriginZ = Integer.MIN_VALUE;
    private volatile int desiredNearX = Integer.MIN_VALUE;
    private volatile int desiredNearZ = Integer.MIN_VALUE;
    private volatile int desiredFarX = Integer.MIN_VALUE;
    private volatile int desiredFarZ = Integer.MIN_VALUE;
    @Nullable
    private volatile LodWorldPyramid activePyramid;
    private volatile long resetEpoch = 0L;
    private long observedResetEpoch = 0L;
    private volatile boolean workerRunning = false;
    @Nullable
    private Thread workerThread;

    private int sweepColNear = 0;
    private int sweepColFar = 0;
    private int shadowCooldown = 0;
    private boolean nearHeightDirty = true;
    private boolean farHeightDirty = true;
    private boolean nearShadowDirty = true;
    private boolean farShadowDirty = true;
    private long lastPublishMs = 0L;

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
        LockSupport.unpark(workerThread);
    }

    public void clearWorld() {
        resetEpoch++;
        synchronized (pendingDirtyCols) {
            pendingDirtyCols.clear();
        }
        synchronized (publishLock) {
            nearMailboxReady = false;
            farMailboxReady = false;
            nearMailboxOx = Integer.MIN_VALUE;
            nearMailboxOz = Integer.MIN_VALUE;
            nearMailboxMaxH = EMPTY_HEIGHT;
            farMailboxOx = Integer.MIN_VALUE;
            farMailboxOz = Integer.MIN_VALUE;
            farMailboxMaxH = EMPTY_HEIGHT;
            hasPendingMailbox = false;
        }
        nearMaxHeight = EMPTY_HEIGHT;
        farMaxHeight = EMPTY_HEIGHT;
        desiredNearX = Integer.MIN_VALUE;
        desiredNearZ = Integer.MIN_VALUE;
        desiredFarX = Integer.MIN_VALUE;
        desiredFarZ = Integer.MIN_VALUE;
        activePyramid = null;
        nearOriginX = Integer.MIN_VALUE;
        nearOriginZ = Integer.MIN_VALUE;
        farOriginX = Integer.MIN_VALUE;
        farOriginZ = Integer.MIN_VALUE;
        shadowCooldown = 0;
        nearShadowDirty = true;
        farShadowDirty = true;
        LockSupport.unpark(workerThread);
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
        update(pyramid, camPos, level, 0.0f, null);
    }

    public void update(LodWorldPyramid pyramid, Vec3 camPos, ClientLevel level, float sunPathRotation) {
        update(pyramid, camPos, level, sunPathRotation, null);
    }

    public void update(
            LodWorldPyramid pyramid,
            Vec3 camPos,
            ClientLevel level,
            float sunPathRotation,
            @Nullable LodGpuProfiler profiler
    ) {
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

        boolean wakeWorker = (activePyramid != pyramid);
        activePyramid = pyramid;
        if (targetNearX != desiredNearX || targetNearZ != desiredNearZ
                || targetFarX != desiredFarX || targetFarZ != desiredFarZ) {
            desiredNearX = targetNearX;
            desiredNearZ = targetNearZ;
            desiredFarX = targetFarX;
            desiredFarZ = targetFarZ;
            wakeWorker = true;
        }
        if (wakeWorker) {
            LockSupport.unpark(workerThread);
        }

        // Check fine sun angle delta (~0.023 deg) so moving shadows glide smoothly without 1-5s snapping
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

        boolean doUploadNear = false;
        boolean doUploadFar = false;
        int uploadedNearOx = nearOriginX;
        int uploadedNearOz = nearOriginZ;
        int uploadedFarOx = farOriginX;
        int uploadedFarOz = farOriginZ;
        if (hasPendingMailbox) {
            synchronized (publishLock) {
                if (nearMailboxReady) {
                    float[] swap = nearGlReadBuf;
                    nearGlReadBuf = nearMailboxBuf;
                    nearMailboxBuf = swap;
                    uploadedNearOx = nearMailboxOx;
                    uploadedNearOz = nearMailboxOz;
                    nearMaxHeight = nearMailboxMaxH;
                    nearMailboxReady = false;
                    doUploadNear = true;
                }
                if (farMailboxReady) {
                    float[] swap = farGlReadBuf;
                    farGlReadBuf = farMailboxBuf;
                    farMailboxBuf = swap;
                    uploadedFarOx = farMailboxOx;
                    uploadedFarOz = farMailboxOz;
                    farMaxHeight = farMailboxMaxH;
                    farMailboxReady = false;
                    doUploadFar = true;
                }
                hasPendingMailbox = false;
            }
        }

        boolean forceImmediateShadow = false;
        if (doUploadNear && uploadedNearOx != Integer.MIN_VALUE) {
            if (uploadedNearOx != nearOriginX || uploadedNearOz != nearOriginZ) {
                forceImmediateShadow = true;
            }
            nearOriginX = uploadedNearOx;
            nearOriginZ = uploadedNearOz;
            uploadHeightTexture(heightNearTex, nearGlReadBuf);
            nearShadowDirty = true;
        }
        if (doUploadFar && uploadedFarOx != Integer.MIN_VALUE) {
            if (uploadedFarOx != farOriginX || uploadedFarOz != farOriginZ) {
                forceImmediateShadow = true;
            }
            farOriginX = uploadedFarOx;
            farOriginZ = uploadedFarOz;
            uploadHeightTexture(heightFarTex, farGlReadBuf);
            farShadowDirty = true;
            nearShadowDirty = true;
        }
        if ((nearShadowDirty || farShadowDirty) && (forceImmediateShadow || shadowCooldown <= 0)) {
            // Amortize steady-state shadow raymarching to 1 cascade per frame to cut GPU spikes in half.
            boolean runFar = farShadowDirty;
            boolean runNear = nearShadowDirty && (forceImmediateShadow || !runFar);
            if (profiler != null) {
                profiler.beginPass(LodGpuProfiler.Pass.CLIPMAP);
            }
            try {
                dispatchShadowCompute(sunDir, runFar, runNear);
            } finally {
                if (profiler != null) {
                    profiler.endPass();
                }
            }
            if (runFar) farShadowDirty = false;
            if (runNear) nearShadowDirty = false;
            shadowCooldown = (nearShadowDirty || farShadowDirty) ? 0 : 3;
        } else if (shadowCooldown > 0) {
            shadowCooldown--;
        }
    }

    private void startWorkerThread() {
        if (workerThread != null) {
            return;
        }
        workerRunning = true;
        Thread t = new Thread(this::workerLoop, "SeedgenLOD-SunShadow");
        t.setDaemon(true);
        t.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 2));
        workerThread = t;
        t.start();
    }

    private void workerLoop() {
        int cleanNearStreak = 0;
        int cleanFarStreak = 0;
        while (workerRunning) {
            long targetEpoch = resetEpoch;
            if (observedResetEpoch != targetEpoch) {
                clearCpuHeights();
                workerNearOriginX = Integer.MIN_VALUE;
                workerNearOriginZ = Integer.MIN_VALUE;
                workerFarOriginX = Integer.MIN_VALUE;
                workerFarOriginZ = Integer.MIN_VALUE;
                sweepColNear = 0;
                sweepColFar = 0;
                nearHeightDirty = false;
                farHeightDirty = false;
                cleanNearStreak = 0;
                cleanFarStreak = 0;
                observedResetEpoch = targetEpoch;
            }

            LodWorldPyramid pyramid = activePyramid;
            int targetNearX = desiredNearX;
            int targetNearZ = desiredNearZ;
            int targetFarX = desiredFarX;
            int targetFarZ = desiredFarZ;
            if (pyramid == null || targetNearX == Integer.MIN_VALUE || targetFarX == Integer.MIN_VALUE) {
                LockSupport.parkNanos(50_000_000L);
                continue;
            }

            boolean forcePublish = false;
            if (targetNearX != workerNearOriginX || targetNearZ != workerNearOriginZ) {
                boolean firstInit = (workerNearOriginX == Integer.MIN_VALUE);
                recenterHeightArray(nearHeights, nearSourceLevel, workerNearOriginX, workerNearOriginZ, targetNearX, targetNearZ, NEAR_CELL_SIZE);
                workerNearOriginX = targetNearX;
                workerNearOriginZ = targetNearZ;
                if (firstInit) {
                    sweepColNear = 0;
                }
                forcePublish = true;
                nearHeightDirty = true;
                cleanNearStreak = 0;
            }
            if (targetFarX != workerFarOriginX || targetFarZ != workerFarOriginZ) {
                boolean firstInit = (workerFarOriginX == Integer.MIN_VALUE);
                recenterHeightArray(farHeights, farSourceLevel, workerFarOriginX, workerFarOriginZ, targetFarX, targetFarZ, FAR_CELL_SIZE);
                workerFarOriginX = targetFarX;
                workerFarOriginZ = targetFarZ;
                if (firstInit) {
                    sweepColFar = 0;
                }
                forcePublish = true;
                farHeightDirty = true;
                cleanFarStreak = 0;
            }

            int drained = drainDirtyColumns(pyramid, forcePublish ? 64 : 32);
            boolean didWork = drained > 0;

            if (pyramid.getSectionCount() > 0) {
                int budget = forcePublish ? 64 : 24;
                if (cleanNearStreak < 16 || forcePublish) {
                    boolean nearExtracted = sweepCascadeColumns(pyramid, true, budget);
                    cleanNearStreak = nearExtracted ? 0 : (cleanNearStreak + 1);
                    didWork |= nearExtracted;
                }
                if (cleanFarStreak < 16 || forcePublish) {
                    boolean farExtracted = sweepCascadeColumns(pyramid, false, budget);
                    cleanFarStreak = farExtracted ? 0 : (cleanFarStreak + 1);
                    didWork |= farExtracted;
                }
            }

            if (observedResetEpoch != resetEpoch) {
                continue;
            }

            long nowMs = System.currentTimeMillis();
            boolean publishNear = nearHeightDirty;
            boolean publishFar = farHeightDirty;
            if ((publishNear || publishFar) && (forcePublish || (nowMs - lastPublishMs) >= 65L)) {
                float computedNearMax = EMPTY_HEIGHT;
                float computedFarMax = EMPTY_HEIGHT;
                if (publishNear) {
                    System.arraycopy(nearHeights, 0, nearBackBuf, 0, nearHeights.length);
                    computedNearMax = findMaxValidHeight(nearBackBuf);
                    nearHeightDirty = false;
                }
                if (publishFar) {
                    System.arraycopy(farHeights, 0, farBackBuf, 0, farHeights.length);
                    computedFarMax = findMaxValidHeight(farBackBuf);
                    farHeightDirty = false;
                }
                synchronized (publishLock) {
                    if (observedResetEpoch == resetEpoch) {
                        if (publishNear) {
                            float[] swap = nearMailboxBuf;
                            nearMailboxBuf = nearBackBuf;
                            nearBackBuf = swap;
                            nearMailboxOx = workerNearOriginX;
                            nearMailboxOz = workerNearOriginZ;
                            nearMailboxMaxH = computedNearMax;
                            nearMailboxReady = true;
                        }
                        if (publishFar) {
                            float[] swap = farMailboxBuf;
                            farMailboxBuf = farBackBuf;
                            farBackBuf = swap;
                            farMailboxOx = workerFarOriginX;
                            farMailboxOz = workerFarOriginZ;
                            farMailboxMaxH = computedFarMax;
                            farMailboxReady = true;
                        }
                        hasPendingMailbox = nearMailboxReady || farMailboxReady;
                    }
                }
                lastPublishMs = nowMs;
            }

            boolean moreDirty;
            synchronized (pendingDirtyCols) {
                moreDirty = !pendingDirtyCols.isEmpty();
            }
            if (moreDirty) {
                continue;
            }
            if (didWork || (cleanNearStreak < 16 && cleanFarStreak < 16)) {
                LockSupport.parkNanos(16_000_000L);
            } else {
                LockSupport.parkNanos(250_000_000L);
            }
        }
    }

    private int drainDirtyColumns(LodWorldPyramid pyramid, int maxCols) {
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
        return count;
    }

    private boolean sweepCascadeColumns(LodWorldPyramid pyramid, boolean near, int colBudget) {
        int sxBase = near ? workerNearOriginX : workerFarOriginX;
        int szBase = near ? workerNearOriginZ : workerFarOriginZ;
        if (sxBase == Integer.MIN_VALUE) {
            return false;
        }
        int baseColLevel = near ? 2 : 4; // LOD2 = 64m (16x16 @ 4m), LOD4 = 256m (16x16 @ 16m)
        int span = 16 * LodWorldPyramid.scaleXZ(baseColLevel);
        int baseSx = Math.floorDiv(sxBase, span);
        int baseSz = Math.floorDiv(szBase, span);
        int cursor = near ? sweepColNear : sweepColFar;
        int extractRemaining = Math.max(1, colBudget);
        int inspectLimit = Math.min(TOTAL_COLS_PER_CASCADE, Math.max(colBudget, colBudget * 4));
        int visited = 0;
        boolean extractedAny = false;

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
                extractedAny = true;
                continue;
            }
            if (near) {
                if (!isTileHydratedAtLevel(true, cx, cz, 3)
                        && pyramid.extractColumnHeightmap256(3, Math.floorDiv(sx, 2), Math.floorDiv(sz, 2), tmpColHeights256)) {
                    splatColumnToCascade(true, 3, Math.floorDiv(sx, 2), Math.floorDiv(sz, 2), tmpColHeights256);
                    extractRemaining--;
                    extractedAny = true;
                } else if (!isTileHydratedAtLevel(true, cx, cz, 4)
                        && pyramid.extractColumnHeightmap256(4, Math.floorDiv(sx, 4), Math.floorDiv(sz, 4), tmpColHeights256)) {
                    splatColumnToCascade(true, 4, Math.floorDiv(sx, 4), Math.floorDiv(sz, 4), tmpColHeights256);
                    extractRemaining--;
                    extractedAny = true;
                } else if (!isTileHydratedAtLevel(true, cx, cz, 5)
                        && pyramid.extractColumnHeightmap256(5, Math.floorDiv(sx, 8), Math.floorDiv(sz, 8), tmpColHeights256)) {
                    splatColumnToCascade(true, 5, Math.floorDiv(sx, 8), Math.floorDiv(sz, 8), tmpColHeights256);
                    extractRemaining--;
                    extractedAny = true;
                }
            } else {
                // Hydrate coarse LOD5/LOD6 first so distant ranges fill evenly without leaving partial LOD4 holes
                if (!isTileHydratedAtLevel(false, cx, cz, 5)
                        && pyramid.extractColumnHeightmap256(5, Math.floorDiv(sx, 2), Math.floorDiv(sz, 2), tmpColHeights256)) {
                    splatColumnToCascade(false, 5, Math.floorDiv(sx, 2), Math.floorDiv(sz, 2), tmpColHeights256);
                    extractRemaining--;
                    extractedAny = true;
                } else if (!isTileHydratedAtLevel(false, cx, cz, 6)
                        && pyramid.extractColumnHeightmap256(6, Math.floorDiv(sx, 4), Math.floorDiv(sz, 4), tmpColHeights256)) {
                    splatColumnToCascade(false, 6, Math.floorDiv(sx, 4), Math.floorDiv(sz, 4), tmpColHeights256);
                    extractRemaining--;
                    extractedAny = true;
                }
            }
        }

        int nextCursor = (cursor + Math.max(1, visited)) % TOTAL_COLS_PER_CASCADE;
        if (near) {
            sweepColNear = nextCursor;
        } else {
            sweepColFar = nextCursor;
        }
        return extractedAny;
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
        int ox = near ? workerNearOriginX : workerFarOriginX;
        int oz = near ? workerNearOriginZ : workerFarOriginZ;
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
            startWorkerThread();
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

    private static float findMaxValidHeight(float[] heights) {
        float maxH = EMPTY_HEIGHT;
        for (int i = 0; i < heights.length; i++) {
            float h = heights[i];
            if (h > maxH) {
                maxH = h;
            }
        }
        return maxH;
    }

    private void dispatchShadowCompute(Vec3 sunDir, boolean runFar, boolean runNear) {
        if (shadowComputeShader == null || (!runFar && !runNear)) {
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
        int maxYLoc = shadowComputeShader.getUniformLocation("u_MaxTerrainY");
        if (maxYLoc >= 0) {
            float peakH = Math.max(nearMaxHeight, farMaxHeight);
            GL20C.glUniform1f(maxYLoc, peakH > -1500.0f ? (peakH + 96.0f) : EMPTY_HEIGHT);
        }

        int groups = (GRID_SIZE + 7) / 8;
        if (runFar) {
            GL20C.glUniform1i(shadowComputeShader.getUniformLocation("u_Cascade"), 1);
            GL42C.glBindImageTexture(0, visFarTex, 0, false, 0, GL15C.GL_WRITE_ONLY, GL30C.GL_RG16F);
            GL43C.glDispatchCompute(groups, groups, 1);
        }
        if (runNear) {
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
        workerRunning = false;
        Thread wt = workerThread;
        workerThread = null;
        if (wt != null) {
            LockSupport.unpark(wt);
        }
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
