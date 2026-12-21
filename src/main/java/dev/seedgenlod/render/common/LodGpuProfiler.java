package dev.seedgenlod.render.common;

import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL31C;
import org.lwjgl.opengl.GL32C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

/**
 * Non-blocking id Tech-style GPU telemetry:
 *  - Triple-buffered GL_TIME_ELAPSED pass timers (never stalls the command queue)
 *  - Double-buffered fence-synced visibility counter readback from cull.comp
 */
public final class LodGpuProfiler {
    public enum Pass {
        CULL, HIZ, EXPAND, OPAQUE, CROSS, DEPTH, WATER, DH_SHADOW, CLIPMAP
    }

    public enum CpuPhase {
        UPLOAD, CUT, CULL, SHADOW, DH_SHADOW, DRAW, TRANSLUCENT, TOTAL
    }

    private static final int RING_SLOTS = 3;
    private static final int PASS_COUNT = Pass.values().length;
    private static final int CPU_PHASE_COUNT = CpuPhase.values().length;
    private static final int COUNTER_BYTES = 32;

    private final int[][] timeQueries = new int[PASS_COUNT][RING_SLOTS];
    private final boolean[][] queryInFlight = new boolean[PASS_COUNT][RING_SLOTS];
    private final double[] smoothedPassMs = new double[PASS_COUNT];
    private int writeSlot = 0;
    private boolean queriesInitialized = false;
    private boolean activeQueryOpen = false;
    private Pass activePass = null;
    private int activeSlot = 0;

    private final int[] counterReadbackBufs = new int[2];
    private final long[] counterFences = new long[2];
    private int counterWriteSlot = 0;
    private ByteBuffer counterScratch;
    private boolean readbackInitialized = false;

    private volatile int visibleSections = 0;
    private volatile int frustumCulledSections = 0;
    private volatile int hizOccludedSections = 0;
    private volatile int visibleQuads = 0;
    private volatile long lastCpuScheduleUploadNs = 0L;
    private final double[] smoothedCpuPhaseMs = new double[CPU_PHASE_COUNT];
    private long lastBeginFrameNs = 0L;
    private volatile double smoothedFrameMs = 0.0;

    public void init() {
        if (!queriesInitialized) {
            for (int p = 0; p < PASS_COUNT; p++) {
                GL15C.glGenQueries(timeQueries[p]);
            }
            queriesInitialized = true;
        }
        if (!readbackInitialized) {
            for (int i = 0; i < 2; i++) {
                counterReadbackBufs[i] = GL15C.glGenBuffers();
                GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, counterReadbackBufs[i]);
                GL15C.glBufferData(GL31C.GL_COPY_WRITE_BUFFER, COUNTER_BYTES, GL15C.GL_STREAM_READ);
            }
            GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, 0);
            counterScratch = MemoryUtil.memCalloc(COUNTER_BYTES);
            readbackInitialized = true;
        }
    }

    public void beginFrame() {
        long nowNs = System.nanoTime();
        if (lastBeginFrameNs != 0L) {
            long dtNs = nowNs - lastBeginFrameNs;
            if (dtNs > 0L && dtNs < 1_000_000_000L) {
                double ms = dtNs / 1_000_000.0;
                double prev = smoothedFrameMs;
                smoothedFrameMs = (prev == 0.0) ? ms : (prev * 0.85 + ms * 0.15);
            }
        }
        lastBeginFrameNs = nowNs;
        if (!queriesInitialized) {
            init();
        }
        pollCompletedQueries();
        pollCompletedCounters();
        writeSlot = (writeSlot + 1) % RING_SLOTS;
    }

    public void beginPass(Pass pass) {
        if (!queriesInitialized || activeQueryOpen) {
            return;
        }
        int p = pass.ordinal();
        if (queryInFlight[p][writeSlot]) {
            return;
        }
        // Avoid GL_INVALID_OPERATION when an external GL_TIME_ELAPSED query (e.g. F3 GPU profiler) is active
        if (GL15C.glGetQueryi(GL33C.GL_TIME_ELAPSED, GL15C.GL_CURRENT_QUERY) != 0) {
            return;
        }
        GL15C.glBeginQuery(GL33C.GL_TIME_ELAPSED, timeQueries[p][writeSlot]);
        activeQueryOpen = true;
        activePass = pass;
        activeSlot = writeSlot;
    }

    public void endPass() {
        if (!activeQueryOpen) {
            return;
        }
        GL15C.glEndQuery(GL33C.GL_TIME_ELAPSED);
        queryInFlight[activePass.ordinal()][activeSlot] = true;
        activeQueryOpen = false;
        activePass = null;
    }

    public void recordCounterReadback(int drawCounterSsbo) {
        if (!readbackInitialized || drawCounterSsbo <= 0 || counterFences[counterWriteSlot] != 0L) {
            return;
        }
        GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, drawCounterSsbo);
        GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, counterReadbackBufs[counterWriteSlot]);
        GL31C.glCopyBufferSubData(GL31C.GL_COPY_READ_BUFFER, GL31C.GL_COPY_WRITE_BUFFER, 0L, 0L, COUNTER_BYTES);
        GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, 0);
        GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, 0);
        counterFences[counterWriteSlot] = GL32C.glFenceSync(GL32C.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        counterWriteSlot ^= 1;
    }

    public void recordCpuUploadNs(long ns) {
        this.lastCpuScheduleUploadNs = ns;
        recordCpuPhaseNs(CpuPhase.UPLOAD, ns);
    }

    public void recordCpuPhaseNs(CpuPhase phase, long ns) {
        double ms = Math.max(0.0, ns / 1_000_000.0);
        int idx = phase.ordinal();
        double prev = smoothedCpuPhaseMs[idx];
        smoothedCpuPhaseMs[idx] = (prev == 0.0) ? ms : (prev * 0.85 + ms * 0.15);
    }

    public double getCpuPhaseMs(CpuPhase phase) {
        return smoothedCpuPhaseMs[phase.ordinal()];
    }

    public double getSmoothedFrameMs() {
        return smoothedFrameMs;
    }

    private void pollCompletedQueries() {
        for (int p = 0; p < PASS_COUNT; p++) {
            for (int s = 0; s < RING_SLOTS; s++) {
                if (!queryInFlight[p][s]) {
                    continue;
                }
                int q = timeQueries[p][s];
                if (GL15C.glGetQueryObjecti(q, GL15C.GL_QUERY_RESULT_AVAILABLE) != 0) {
                    long ns = GL33C.glGetQueryObjecti64(q, GL15C.GL_QUERY_RESULT);
                    double ms = Math.max(0.0, ns / 1_000_000.0);
                    smoothedPassMs[p] = smoothedPassMs[p] == 0.0
                            ? ms
                            : (smoothedPassMs[p] * 0.85 + ms * 0.15);
                    queryInFlight[p][s] = false;
                }
            }
        }
    }

    private void pollCompletedCounters() {
        if (!readbackInitialized || counterScratch == null) {
            return;
        }
        for (int i = 0; i < 2; i++) {
            long fence = counterFences[i];
            if (fence == 0L) {
                continue;
            }
            int status = GL32C.glClientWaitSync(fence, 0, 0L);
            if (status == GL32C.GL_ALREADY_SIGNALED || status == GL32C.GL_CONDITION_SATISFIED) {
                GL32C.glDeleteSync(fence);
                counterFences[i] = 0L;
                counterScratch.clear();
                GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, counterReadbackBufs[i]);
                GL15C.glGetBufferSubData(GL31C.GL_COPY_READ_BUFFER, 0L, counterScratch);
                GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, 0);

                visibleSections = counterScratch.getInt(0);
                frustumCulledSections = counterScratch.getInt(16);
                hizOccludedSections = counterScratch.getInt(20);
                visibleQuads = counterScratch.getInt(24);
            }
        }
    }

    public double getPassMs(Pass pass) {
        return smoothedPassMs[pass.ordinal()];
    }

    public double getTotalGpuMs() {
        double sum = 0.0;
        for (int p = 0; p < PASS_COUNT; p++) {
            sum += smoothedPassMs[p];
        }
        return sum;
    }

    public int getVisibleSections() {
        return visibleSections;
    }

    public int getFrustumCulledSections() {
        return frustumCulledSections;
    }

    public int getHizOccludedSections() {
        return hizOccludedSections;
    }

    public int getVisibleQuads() {
        return visibleQuads;
    }

    public double getCpuUploadMs() {
        return lastCpuScheduleUploadNs / 1_000_000.0;
    }

    public void resetStats() {
        visibleSections = 0;
        frustumCulledSections = 0;
        hizOccludedSections = 0;
        visibleQuads = 0;
        lastCpuScheduleUploadNs = 0L;
        lastBeginFrameNs = 0L;
        smoothedFrameMs = 0.0;
        for (int p = 0; p < PASS_COUNT; p++) {
            smoothedPassMs[p] = 0.0;
        }
        for (int p = 0; p < CPU_PHASE_COUNT; p++) {
            smoothedCpuPhaseMs[p] = 0.0;
        }
    }

    public void destroy() {
        if (activeQueryOpen) {
            GL15C.glEndQuery(GL33C.GL_TIME_ELAPSED);
            activeQueryOpen = false;
        }
        if (queriesInitialized) {
            for (int p = 0; p < PASS_COUNT; p++) {
                GL15C.glDeleteQueries(timeQueries[p]);
                for (int s = 0; s < RING_SLOTS; s++) {
                    queryInFlight[p][s] = false;
                }
            }
            queriesInitialized = false;
        }
        if (readbackInitialized) {
            for (int i = 0; i < 2; i++) {
                if (counterFences[i] != 0L) {
                    GL32C.glDeleteSync(counterFences[i]);
                    counterFences[i] = 0L;
                }
                if (counterReadbackBufs[i] != 0) {
                    GL15C.glDeleteBuffers(counterReadbackBufs[i]);
                    counterReadbackBufs[i] = 0;
                }
            }
            if (counterScratch != null) {
                MemoryUtil.memFree(counterScratch);
                counterScratch = null;
            }
            readbackInitialized = false;
        }
    }
}

