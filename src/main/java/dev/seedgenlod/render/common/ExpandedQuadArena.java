package dev.seedgenlod.render.common;

import dev.seedgenlod.SeedgenLodMod;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL31C;
import org.lwjgl.opengl.GL32C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.opengl.GL44C;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;

/**
 * Shared GPU quad-expansion buffer arena (opaque/water VBOs, shared quad EBO, indirect draw SSBO,
 * and async capacity readback fences). Pipelines attach their own vertex format VAOs using
 * {@link #getOpaqueLayoutVersion()} and {@link #getWaterLayoutVersion()} to detect reallocations.
 */
public final class ExpandedQuadArena {
    public static final int INITIAL_OPAQUE_QUADS = 1_048_576;
    public static final int MAX_OPAQUE_QUADS_LIMIT = 8_388_608;
    public static final int INITIAL_WATER_QUADS = 262_144;
    public static final int MAX_WATER_QUADS_LIMIT = 2_097_152;
    public static final int DH_VERTEX_STRIDE_BYTES = 28;
    public static final int MAX_VERTEX_STRIDE_BYTES = 52; // fits both 52B Iris terrain and 28B DH vertices
    public static final int DRAW_BUFFER_BYTES = 64; // 4 uint counters/pad + 2 DrawElementsIndirectCommand (20B each)
    public static final long OPAQUE_CMD_OFFSET = 16L;
    public static final long WATER_CMD_OFFSET = 36L;
    public static final int OVERFLOW_STREAK_THRESHOLD = 2;

    private boolean initialized = false;
    private boolean supported = true;

    private int vertexStrideBytes = DH_VERTEX_STRIDE_BYTES;
    private int opaqueQuadCapacity = INITIAL_OPAQUE_QUADS;
    private int waterQuadCapacity = INITIAL_WATER_QUADS;
    private int eboQuadCapacity = INITIAL_OPAQUE_QUADS;

    private int opaqueOverflowStreak = 0;
    private int waterOverflowStreak = 0;
    private boolean vramCapWarned = false;

    private int opaqueVbo = 0;
    private int waterVbo = 0;
    private int sharedEbo = 0;
    private int drawSsbo = 0;
    private int opaqueLayoutVersion = 0;
    private int waterLayoutVersion = 0;

    private final int[] counterReadbackBuffers = new int[2];
    private final long[] counterReadbackFences = new long[2];
    private int readbackWriteSlot = 0;
    private ByteBuffer readbackScratch;
    private ByteBuffer zeroDrawBuffer;

    public boolean ensureReady() {
        return ensureReady(MAX_VERTEX_STRIDE_BYTES);
    }

    public boolean ensureReady(int requiredVertexStrideBytes) {
        if (!supported) {
            return false;
        }
        int neededStride = Math.max(DH_VERTEX_STRIDE_BYTES, Math.min(MAX_VERTEX_STRIDE_BYTES, requiredVertexStrideBytes));
        if (initialized) {
            if (neededStride > vertexStrideBytes) {
                reallocateForStride(neededStride);
            }
            return true;
        }
        initialized = true;
        if (!GL.getCapabilities().OpenGL43) {
            supported = false;
            return false;
        }
        try {
            zeroDrawBuffer = MemoryUtil.memCalloc(DRAW_BUFFER_BYTES);
            readbackScratch = MemoryUtil.memAlloc(8).order(ByteOrder.nativeOrder());
            vertexStrideBytes = neededStride;
            opaqueQuadCapacity = INITIAL_OPAQUE_QUADS;
            waterQuadCapacity = INITIAL_WATER_QUADS;
            eboQuadCapacity = Math.max(opaqueQuadCapacity, waterQuadCapacity);

            long opaqueBytes = (long) opaqueQuadCapacity * 4L * vertexStrideBytes;
            long waterBytes = (long) waterQuadCapacity * 4L * vertexStrideBytes;

            opaqueVbo = allocateDeviceLocalVbo(opaqueBytes);
            waterVbo = allocateDeviceLocalVbo(waterBytes);

            sharedEbo = createSharedQuadIndexBuffer(eboQuadCapacity);

            drawSsbo = GL15C.glGenBuffers();
            GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, drawSsbo);
            GL15C.glBufferData(GL43C.GL_SHADER_STORAGE_BUFFER, DRAW_BUFFER_BYTES, GL15C.GL_DYNAMIC_DRAW);
            GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, 0);

            for (int i = 0; i < 2; i++) {
                counterReadbackBuffers[i] = GL15C.glGenBuffers();
                GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, counterReadbackBuffers[i]);
                GL15C.glBufferData(GL31C.GL_COPY_WRITE_BUFFER, 8L, GL15C.GL_STREAM_READ);
            }
            GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, 0);

            opaqueLayoutVersion++;
            waterLayoutVersion++;
            return true;
        } catch (Throwable t) {
            supported = false;
            SeedgenLodMod.LOGGER.warn("Failed initializing ExpandedQuadArena cleanly", t);
            destroy();
            supported = false;
            return false;
        }
    }

    private void reallocateForStride(int newStride) {
        if (opaqueVbo != 0) GL15C.glDeleteBuffers(opaqueVbo);
        if (waterVbo != 0) GL15C.glDeleteBuffers(waterVbo);
        vertexStrideBytes = newStride;
        opaqueVbo = allocateDeviceLocalVbo((long) opaqueQuadCapacity * 4L * vertexStrideBytes);
        waterVbo = allocateDeviceLocalVbo((long) waterQuadCapacity * 4L * vertexStrideBytes);
        opaqueLayoutVersion++;
        waterLayoutVersion++;
    }

    /**
     * Allocates GPU-only VRAM storage (no CPU access flags) so OpenGL drivers place compute-written
     * vertex buffers in fast device-local GDDR6 instead of host-visible/PCIe memory.
     */
    public static int allocateDeviceLocalVbo(long bytes) {
        int buf = GL15C.glGenBuffers();
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, buf);
        if (GL.getCapabilities().OpenGL44) {
            GL44C.glBufferStorage(GL15C.GL_ARRAY_BUFFER, bytes, 0);
        } else {
            GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, bytes, GL15C.GL_STATIC_DRAW);
        }
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);
        return buf;
    }

    public void pollAsyncCapacityFeedback() {
        long maxOpaqueNeeded = 0L;
        long maxWaterNeeded = 0L;
        boolean anySignaled = false;
        for (int i = 0; i < 2; i++) {
            long fence = counterReadbackFences[i];
            if (fence == 0L) {
                continue;
            }
            int status = GL32C.glClientWaitSync(fence, 0, 0L);
            if (status == GL32C.GL_ALREADY_SIGNALED || status == GL32C.GL_CONDITION_SATISFIED) {
                GL32C.glDeleteSync(fence);
                counterReadbackFences[i] = 0L;
                if (readbackScratch != null && counterReadbackBuffers[i] != 0) {
                    readbackScratch.clear();
                    GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, counterReadbackBuffers[i]);
                    GL15C.glGetBufferSubData(GL31C.GL_COPY_READ_BUFFER, 0L, readbackScratch);
                    GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, 0);
                    maxOpaqueNeeded = Math.max(maxOpaqueNeeded, Integer.toUnsignedLong(readbackScratch.getInt(0)));
                    maxWaterNeeded = Math.max(maxWaterNeeded, Integer.toUnsignedLong(readbackScratch.getInt(4)));
                    anySignaled = true;
                }
            }
        }

        if (!anySignaled) {
            return;
        }

        long availVram = LodGpuArena.queryAvailableVramBytes();
        int effectiveOpaqueLimit = computeEffectiveQuadLimit(
                opaqueQuadCapacity, MAX_OPAQUE_QUADS_LIMIT, availVram, vertexStrideBytes, true);
        int effectiveWaterLimit = computeEffectiveQuadLimit(
                waterQuadCapacity, MAX_WATER_QUADS_LIMIT, availVram, vertexStrideBytes, false);

        if (maxOpaqueNeeded > opaqueQuadCapacity && opaqueQuadCapacity < effectiveOpaqueLimit) {
            opaqueOverflowStreak++;
        } else {
            opaqueOverflowStreak = 0;
        }
        if (maxWaterNeeded > waterQuadCapacity && waterQuadCapacity < effectiveWaterLimit) {
            waterOverflowStreak++;
        } else {
            waterOverflowStreak = 0;
        }

        int newOpaqueCap = (opaqueOverflowStreak >= OVERFLOW_STREAK_THRESHOLD)
                ? DepthRangeMath.computeNextBufferCapacity(opaqueQuadCapacity, maxOpaqueNeeded, effectiveOpaqueLimit)
                : opaqueQuadCapacity;
        int newWaterCap = (waterOverflowStreak >= OVERFLOW_STREAK_THRESHOLD)
                ? DepthRangeMath.computeNextBufferCapacity(waterQuadCapacity, maxWaterNeeded, effectiveWaterLimit)
                : waterQuadCapacity;
        if (newOpaqueCap == opaqueQuadCapacity && newWaterCap == waterQuadCapacity) {
            return;
        }

        int neededEboCap = Math.max(newOpaqueCap, newWaterCap);
        long currentBytes = computeAllocatedBytes(opaqueQuadCapacity, waterQuadCapacity, eboQuadCapacity, vertexStrideBytes);
        long candidateBytes = computeAllocatedBytes(newOpaqueCap, newWaterCap, Math.max(eboQuadCapacity, neededEboCap), vertexStrideBytes);
        if (!canAffordExpansion(currentBytes, candidateBytes, availVram)) {
            if (!vramCapWarned) {
                vramCapWarned = true;
                SeedgenLodMod.LOGGER.warn(
                        "Skipping LOD quad buffer expansion to {} opaque / {} water quads (+{} MB) to preserve driver VRAM headroom ({} MB free)",
                        newOpaqueCap, newWaterCap,
                        Math.max(0L, candidateBytes - currentBytes) / (1024L * 1024L),
                        availVram / (1024L * 1024L));
            }
            return;
        }
        vramCapWarned = false;

        boolean eboChanged = neededEboCap > eboQuadCapacity;
        if (eboChanged) {
            if (sharedEbo != 0) {
                GL15C.glDeleteBuffers(sharedEbo);
            }
            sharedEbo = createSharedQuadIndexBuffer(neededEboCap);
            eboQuadCapacity = neededEboCap;
        }

        boolean opaqueChanged = newOpaqueCap != opaqueQuadCapacity;
        if (opaqueChanged) {
            if (opaqueVbo != 0) {
                GL15C.glDeleteBuffers(opaqueVbo);
            }
            opaqueVbo = allocateDeviceLocalVbo((long) newOpaqueCap * 4L * vertexStrideBytes);
            opaqueQuadCapacity = newOpaqueCap;
            opaqueOverflowStreak = 0;
            SeedgenLodMod.LOGGER.info("Expanded opaque LOD quad buffer to {} quads (stride={}B, scene needed {})",
                    newOpaqueCap, vertexStrideBytes, maxOpaqueNeeded);
        }

        boolean waterChanged = newWaterCap != waterQuadCapacity;
        if (waterChanged) {
            if (waterVbo != 0) {
                GL15C.glDeleteBuffers(waterVbo);
            }
            waterVbo = allocateDeviceLocalVbo((long) newWaterCap * 4L * vertexStrideBytes);
            waterQuadCapacity = newWaterCap;
            waterOverflowStreak = 0;
            SeedgenLodMod.LOGGER.info("Expanded water LOD quad buffer to {} quads (stride={}B, scene needed {})",
                    newWaterCap, vertexStrideBytes, maxWaterNeeded);
        }

        if (opaqueChanged || eboChanged) {
            opaqueLayoutVersion++;
        }
        if (waterChanged || eboChanged) {
            waterLayoutVersion++;
        }
    }

    public void zeroDrawBuffer() {
        zeroDrawBuffer.clear();
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, drawSsbo);
        GL15C.glBufferSubData(GL43C.GL_SHADER_STORAGE_BUFFER, 0L, zeroDrawBuffer);
    }

    public void bindTerrainExpandBuffers(LodGpuArena arena) {
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 0, arena.getSectionMetaSsbo());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 1, arena.getIndirectCmdSsbo());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 2, arena.getDrawCounterSsbo());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 3, arena.getQuadSsbo());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 4, arena.getSubBoxSsbo());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 5, opaqueVbo);
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 6, waterVbo);
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 7, drawSsbo);
    }

    public void bindModelExpandBuffers(LodGpuArena arena) {
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 0, arena.getSectionMetaSsbo());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 1, arena.getModelIndirectCmdSsbo());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 2, arena.getModelDrawCounterSsbo());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 3, arena.getModelQuadSsbo());
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 4, opaqueVbo);
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 5, drawSsbo);
    }

    public void recordAsyncCounterReadback() {
        if (counterReadbackFences[readbackWriteSlot] != 0L || counterReadbackBuffers[readbackWriteSlot] == 0) {
            return;
        }
        GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, drawSsbo);
        GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, counterReadbackBuffers[readbackWriteSlot]);
        GL31C.glCopyBufferSubData(GL31C.GL_COPY_READ_BUFFER, GL31C.GL_COPY_WRITE_BUFFER, 0L, 0L, 8L);
        GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, 0);
        GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, 0);
        counterReadbackFences[readbackWriteSlot] = GL32C.glFenceSync(GL32C.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        readbackWriteSlot ^= 1;
    }

    public int getOpaqueVbo() { return opaqueVbo; }
    public int getWaterVbo() { return waterVbo; }
    public int getSharedEbo() { return sharedEbo; }
    public int getDrawSsbo() { return drawSsbo; }
    public int getOpaqueQuadCapacity() { return opaqueQuadCapacity; }
    public int getWaterQuadCapacity() { return waterQuadCapacity; }
    public int getEboQuadCapacity() { return eboQuadCapacity; }
    public int getVertexStrideBytes() { return vertexStrideBytes; }
    public int getOpaqueLayoutVersion() { return opaqueLayoutVersion; }
    public int getWaterLayoutVersion() { return waterLayoutVersion; }

    /**
     * Returns actual GPU bytes currently allocated for opaque/water VBOs, shared quad EBO,
     * and indirect draw SSBO. Returns {@code 0L} when uninitialized or unsupported.
     */
    public long getAllocatedMemoryBytes() {
        if (!initialized || !supported) {
            return 0L;
        }
        return computeAllocatedBytes(opaqueQuadCapacity, waterQuadCapacity, eboQuadCapacity, vertexStrideBytes);
    }

    /**
     * Pure byte-size calculation for expanded quad arena GPU buffers.
     */
    public static long computeAllocatedBytes(int opaqueQuads, int waterQuads, int eboQuads, int vertexStrideBytes) {
        long stride = Math.max(0L, vertexStrideBytes);
        long opaqueBytes = Math.max(0L, opaqueQuads) * 4L * stride;
        long waterBytes = Math.max(0L, waterQuads) * 4L * stride;
        long eboBytes = Math.max(0L, eboQuads) * 6L * 4L;
        return opaqueBytes + waterBytes + eboBytes + DRAW_BUFFER_BYTES;
    }

    /**
     * Checks whether growing the expanded arena from {@code currentAllocatedBytes} to
     * {@code candidateAllocatedBytes} preserves at least 50% of currently reported free VRAM.
     * Returns {@code true} when {@code availableVramBytes <= 0} (driver does not report VRAM).
     */
    /**
     * Derives the maximum safe quad capacity dynamically from currently available driver VRAM
     * so WDDM never spills multi-gigabyte vertex/index buffers into Windows system RAM or swap.
     */
    public static int computeEffectiveQuadLimit(
            int currentCapacity,
            int hardMaxLimit,
            long availableVramBytes,
            int vertexStrideBytes,
            boolean includesSharedEbo
    ) {
        if (availableVramBytes <= 0L) {
            return hardMaxLimit;
        }
        long bytesPerQuad = Math.max(4L, vertexStrideBytes) * 4L + (includesSharedEbo ? 24L : 0L);
        long additionalAffordableQuads = Math.max(0L, (availableVramBytes / 2L) / bytesPerQuad);
        long capped = Math.min((long) hardMaxLimit, Math.max((long) currentCapacity, (long) currentCapacity + additionalAffordableQuads));
        return (int) Math.max(1L, capped);
    }

    /**
     * Shrinks oversized opaque/water VBOs and shared EBO back to initial capacities
     * when unloading or switching worlds so large expanded GPU allocations do not linger.
     */
    public void shrinkToInitialCapacity() {
        if (!initialized || !supported) {
            return;
        }
        for (int i = 0; i < 2; i++) {
            if (counterReadbackFences[i] != 0L) {
                GL32C.glDeleteSync(counterReadbackFences[i]);
                counterReadbackFences[i] = 0L;
            }
        }
        opaqueOverflowStreak = 0;
        waterOverflowStreak = 0;
        vramCapWarned = false;

        int targetEboCap = Math.max(INITIAL_OPAQUE_QUADS, INITIAL_WATER_QUADS);
        boolean opaqueChanged = opaqueQuadCapacity > INITIAL_OPAQUE_QUADS;
        boolean waterChanged = waterQuadCapacity > INITIAL_WATER_QUADS;
        boolean eboChanged = eboQuadCapacity > targetEboCap;
        if (!opaqueChanged && !waterChanged && !eboChanged) {
            return;
        }
        if (eboChanged) {
            if (sharedEbo != 0) GL15C.glDeleteBuffers(sharedEbo);
            sharedEbo = createSharedQuadIndexBuffer(targetEboCap);
            eboQuadCapacity = targetEboCap;
        }
        if (opaqueChanged) {
            if (opaqueVbo != 0) GL15C.glDeleteBuffers(opaqueVbo);
            opaqueQuadCapacity = INITIAL_OPAQUE_QUADS;
            opaqueVbo = allocateDeviceLocalVbo((long) opaqueQuadCapacity * 4L * vertexStrideBytes);
        }
        if (waterChanged) {
            if (waterVbo != 0) GL15C.glDeleteBuffers(waterVbo);
            waterQuadCapacity = INITIAL_WATER_QUADS;
            waterVbo = allocateDeviceLocalVbo((long) waterQuadCapacity * 4L * vertexStrideBytes);
        }
        if (opaqueChanged || eboChanged) {
            opaqueLayoutVersion++;
        }
        if (waterChanged || eboChanged) {
            waterLayoutVersion++;
        }
    }

    public static boolean canAffordExpansion(
            long currentAllocatedBytes,
            long candidateAllocatedBytes,
            long availableVramBytes
    ) {
        long additionalBytes = candidateAllocatedBytes - currentAllocatedBytes;
        if (additionalBytes <= 0L || availableVramBytes <= 0L) {
            return true;
        }
        return additionalBytes <= (availableVramBytes / 2L);
    }

    private static int createSharedQuadIndexBuffer(int maxQuads) {
        int ebo = GL15C.glGenBuffers();
        long indexBytes = (long) maxQuads * 6L * 4L;
        // Upload via GL_COPY_WRITE_BUFFER instead of GL_ELEMENT_ARRAY_BUFFER so we never clobber
        // the EBO binding of whatever VAO Minecraft/Iris/BufferUploader currently has bound.
        GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, ebo);
        GL15C.glBufferData(GL31C.GL_COPY_WRITE_BUFFER, indexBytes, GL15C.GL_STATIC_DRAW);

        final int chunkQuads = 65_536;
        IntBuffer batch = MemoryUtil.memAllocInt(chunkQuads * 6);
        try {
            int offsetQuads = 0;
            while (offsetQuads < maxQuads) {
                int count = Math.min(chunkQuads, maxQuads - offsetQuads);
                batch.clear();
                for (int i = 0; i < count; i++) {
                    int base = (offsetQuads + i) * 4;
                    batch.put(base).put(base + 1).put(base + 2)
                         .put(base + 2).put(base + 3).put(base);
                }
                batch.flip();
                GL15C.glBufferSubData(GL31C.GL_COPY_WRITE_BUFFER, (long) offsetQuads * 6L * 4L, batch);
                offsetQuads += count;
            }
        } finally {
            MemoryUtil.memFree(batch);
            GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, 0);
        }
        return ebo;
    }

    public void destroy() {
        if (opaqueVbo != 0) { GL15C.glDeleteBuffers(opaqueVbo); opaqueVbo = 0; }
        if (waterVbo != 0) { GL15C.glDeleteBuffers(waterVbo); waterVbo = 0; }
        if (sharedEbo != 0) { GL15C.glDeleteBuffers(sharedEbo); sharedEbo = 0; }
        if (drawSsbo != 0) { GL15C.glDeleteBuffers(drawSsbo); drawSsbo = 0; }
        for (int i = 0; i < 2; i++) {
            if (counterReadbackFences[i] != 0L) {
                GL32C.glDeleteSync(counterReadbackFences[i]);
                counterReadbackFences[i] = 0L;
            }
            if (counterReadbackBuffers[i] != 0) {
                GL15C.glDeleteBuffers(counterReadbackBuffers[i]);
                counterReadbackBuffers[i] = 0;
            }
        }
        if (zeroDrawBuffer != null) { MemoryUtil.memFree(zeroDrawBuffer); zeroDrawBuffer = null; }
        if (readbackScratch != null) { MemoryUtil.memFree(readbackScratch); readbackScratch = null; }
        opaqueOverflowStreak = 0;
        waterOverflowStreak = 0;
        vramCapWarned = false;
        initialized = false;
    }
}

