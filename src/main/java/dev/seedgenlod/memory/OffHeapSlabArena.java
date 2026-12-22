package dev.seedgenlod.memory;

import org.lwjgl.system.MemoryUtil;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Lock-safe off-heap slab & power-of-two buddy allocator backed by LWJGL MemoryUtil.
 * Eliminates per-section memAlloc/memFree calls and Java heap GC pressure for LOD voxel data.
 *
 * Handle layout (64-bit, never 0 when valid):
 * - bit 62       : HANDLE_VALID_BIT (1L << 62)
 * - bits 50..61  : reserved for caller tags (ignored by arena)
 * - bits 40..49  : slabGeneration (10 bits, guards against stale handles after slab reuse)
 * - bits 20..39  : slabId (20 bits)
 * - bits 16..19  : relOrder (0..10 -> blockSize = 64 << relOrder)
 * - bits 0..15   : offsetUnits (block offset in 64-byte units within slab)
 */
public final class OffHeapSlabArena implements AutoCloseable {
    public static final int MIN_ORDER = 6;  // 64 bytes
    public static final int MAX_ORDER = 16; // 65,536 bytes (64 KB)
    public static final int NUM_ORDERS = MAX_ORDER - MIN_ORDER + 1; // 11 classes: 64B .. 64KB
    public static final int MIN_BLOCK_BYTES = 1 << MIN_ORDER;
    public static final int MAX_BLOCK_BYTES = 1 << MAX_ORDER;
    public static final int SLAB_BYTES = 4 * 1024 * 1024; // 4 MiB per slab
    public static final int UNITS_PER_SLAB = SLAB_BYTES >> MIN_ORDER; // 65,536 units
    public static final int MAX_BLOCK_UNITS = 1 << (NUM_ORDERS - 1); // 1024 units = 64 KB
    public static final long NULL_HANDLE = 0L;
    public static final long HANDLE_VALID_BIT = 1L << 62;

    private static final long SLAB_GEN_MASK = 0x3FFL;

    private final boolean trackGlobally;
    private final Object lock = new Object();
    private volatile AtomicReferenceArray<Slab> slabs = new AtomicReferenceArray<>(16);
    private int slabCount = 0;
    private int nextSlabGeneration = 1;
    private long activeAllocatedBytes = 0L;
    private long reservedSlabBytes = 0L;
    private int activeBlocks = 0;
    private volatile boolean closed = false;

    public OffHeapSlabArena() {
        this(true);
    }

    public OffHeapSlabArena(boolean trackGlobally) {
        this.trackGlobally = trackGlobally;
    }

    public static int orderForSize(int byteSize) {
        if (byteSize <= MIN_BLOCK_BYTES) {
            return 0;
        }
        if (byteSize > MAX_BLOCK_BYTES) {
            throw new IllegalArgumentException("Requested block size " + byteSize + " exceeds max buddy order " + MAX_BLOCK_BYTES);
        }
        int v = byteSize - 1;
        int highBit = 31 - Integer.numberOfLeadingZeros(v);
        return Math.max(0, (highBit + 1) - MIN_ORDER);
    }

    public static int blockBytesForOrder(int relOrder) {
        return MIN_BLOCK_BYTES << relOrder;
    }

    public static boolean isValidHandle(long handle) {
        return (handle & HANDLE_VALID_BIT) != 0L && handle > 0L;
    }

    public static int unpackSlabId(long handle) {
        return (int) ((handle >>> 20) & 0xFFFFFL);
    }

    public static int unpackSlabGeneration(long handle) {
        return (int) ((handle >>> 40) & SLAB_GEN_MASK);
    }

    public static int unpackOrder(long handle) {
        return (int) ((handle >>> 16) & 0xFL);
    }

    public static int unpackOffsetUnits(long handle) {
        return (int) (handle & 0xFFFFL);
    }

    public static int blockByteSize(long handle) {
        return MIN_BLOCK_BYTES << unpackOrder(handle);
    }

    private static long packHandle(int slabId, int slabGeneration, int relOrder, int offsetUnits) {
        return HANDLE_VALID_BIT
                | (((long) slabGeneration & SLAB_GEN_MASK) << 40)
                | (((long) slabId & 0xFFFFFL) << 20)
                | (((long) relOrder & 0xFL) << 16)
                | ((long) offsetUnits & 0xFFFFL);
    }

    public long alloc(int byteSize) {
        int relOrder = orderForSize(byteSize);
        synchronized (lock) {
            if (closed) {
                throw new IllegalStateException("OffHeapSlabArena is closed");
            }
            AtomicReferenceArray<Slab> cur = this.slabs;
            for (int i = 0; i < slabCount; i++) {
                Slab slab = cur.get(i);
                if (slab != null && slab.hasOrderOrLarger(relOrder)) {
                    int offsetUnits = slab.alloc(relOrder);
                    if (offsetUnits >= 0) {
                        int bytes = blockBytesForOrder(relOrder);
                        activeAllocatedBytes += bytes;
                        activeBlocks++;
                        if (trackGlobally) {
                            OffHeapTracker.recordBlockUse(bytes);
                        }
                        return packHandle(i, slab.generation, relOrder, offsetUnits);
                    }
                }
            }
            int newSlabId = allocateSlabLocked();
            Slab slab = this.slabs.get(newSlabId);
            int offsetUnits = slab.alloc(relOrder);
            if (offsetUnits < 0) {
                throw new OutOfMemoryError("Failed to allocate " + byteSize + " bytes from new off-heap slab");
            }
            int bytes = blockBytesForOrder(relOrder);
            activeAllocatedBytes += bytes;
            activeBlocks++;
            if (trackGlobally) {
                OffHeapTracker.recordBlockUse(bytes);
            }
            return packHandle(newSlabId, slab.generation, relOrder, offsetUnits);
        }
    }

    public void free(long handle) {
        if (!isValidHandle(handle)) {
            return;
        }
        int slabId = unpackSlabId(handle);
        int slabGen = unpackSlabGeneration(handle);
        int relOrder = unpackOrder(handle);
        int offsetUnits = unpackOffsetUnits(handle);
        synchronized (lock) {
            if (closed || slabId < 0 || slabId >= slabCount) {
                return;
            }
            Slab slab = this.slabs.get(slabId);
            if (slab == null || slab.generation != slabGen) {
                return;
            }
            slab.free(relOrder, offsetUnits);
            int bytes = blockBytesForOrder(relOrder);
            activeAllocatedBytes = Math.max(0L, activeAllocatedBytes - bytes);
            activeBlocks = Math.max(0, activeBlocks - 1);
            if (trackGlobally) {
                OffHeapTracker.recordBlockRelease(bytes);
            }
            // Reclaim completely idle overflow slabs (keep at least 1 warm slab while open)
            if (slab.usedBlocks == 0 && countLiveSlabsLocked() > 1) {
                releaseSlabLocked(slabId);
            }
        }
    }

    public long addressOf(long handle) {
        if (closed || !isValidHandle(handle)) {
            return 0L;
        }
        int slabId = unpackSlabId(handle);
        AtomicReferenceArray<Slab> cur = this.slabs;
        if (slabId < 0 || slabId >= cur.length()) {
            return 0L;
        }
        Slab slab = cur.get(slabId);
        if (slab == null || slab.generation != unpackSlabGeneration(handle)) {
            return 0L;
        }
        long base = slab.getBaseAddress();
        if (base == 0L || closed) {
            return 0L;
        }
        return base + ((long) unpackOffsetUnits(handle) << MIN_ORDER);
    }

    public long getReservedBytes() {
        synchronized (lock) {
            return reservedSlabBytes;
        }
    }

    public long getUsedBytes() {
        synchronized (lock) {
            return activeAllocatedBytes;
        }
    }

    public int getActiveBlockCount() {
        synchronized (lock) {
            return activeBlocks;
        }
    }

    public int getLiveSlabCount() {
        synchronized (lock) {
            return countLiveSlabsLocked();
        }
    }

    public double getFragmentationRatio() {
        synchronized (lock) {
            if (reservedSlabBytes <= 0L) {
                return 0.0;
            }
            long used = Math.min(reservedSlabBytes, activeAllocatedBytes);
            return Math.max(0.0, (double) (reservedSlabBytes - used) / reservedSlabBytes);
        }
    }

    @Override
    public void close() {
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            if (trackGlobally && (activeAllocatedBytes > 0L || activeBlocks > 0)) {
                OffHeapTracker.recordBulkBlockRelease(activeBlocks, activeAllocatedBytes);
            }
            activeAllocatedBytes = 0L;
            activeBlocks = 0;
            for (int i = 0; i < slabCount; i++) {
                if (this.slabs.get(i) != null) {
                    releaseSlabLocked(i);
                }
            }
            slabCount = 0;
        }
    }

    private int countLiveSlabsLocked() {
        int count = 0;
        AtomicReferenceArray<Slab> cur = this.slabs;
        for (int i = 0; i < slabCount; i++) {
            if (cur.get(i) != null) {
                count++;
            }
        }
        return count;
    }

    private int allocateSlabLocked() {
        AtomicReferenceArray<Slab> cur = this.slabs;
        int reuseSlot = -1;
        for (int i = 0; i < slabCount; i++) {
            if (cur.get(i) == null) {
                reuseSlot = i;
                break;
            }
        }
        long base = MemoryUtil.nmemAllocChecked(SLAB_BYTES);
        int gen = (nextSlabGeneration++) & (int) SLAB_GEN_MASK;
        Slab created = new Slab(base, gen);
        if (reuseSlot < 0) {
            if (slabCount >= cur.length()) {
                AtomicReferenceArray<Slab> grown = new AtomicReferenceArray<>(cur.length() * 2);
                for (int i = 0; i < cur.length(); i++) {
                    grown.set(i, cur.get(i));
                }
                this.slabs = grown;
                cur = grown;
            }
            reuseSlot = slabCount++;
        }
        cur.set(reuseSlot, created);
        reservedSlabBytes += SLAB_BYTES;
        if (trackGlobally) {
            OffHeapTracker.recordSlabAlloc(SLAB_BYTES);
        }
        return reuseSlot;
    }

    private void releaseSlabLocked(int slabId) {
        Slab slab = this.slabs.getAndSet(slabId, null);
        if (slab == null) {
            return;
        }
        long addr = slab.invalidateAndGetBase();
        if (addr != 0L) {
            MemoryUtil.nmemFree(addr);
        }
        reservedSlabBytes = Math.max(0L, reservedSlabBytes - SLAB_BYTES);
        if (trackGlobally) {
            OffHeapTracker.recordSlabFree(SLAB_BYTES);
        }
    }

    private static final class Slab {
        private final AtomicLong baseAddress;
        final int generation;
        final int[] freeHead = new int[NUM_ORDERS];
        final int[] freePrev = new int[UNITS_PER_SLAB];
        final int[] freeNext = new int[UNITS_PER_SLAB];
        final byte[] blockTag = new byte[UNITS_PER_SLAB]; // >0: alloc order+1, <0: free -(order+1), 0: interior
        int freeOrderMask = 0;
        int usedBlocks = 0;

        Slab(long baseAddress, int generation) {
            this.baseAddress = new AtomicLong(baseAddress);
            this.generation = generation;
            Arrays.fill(freeHead, -1);
            Arrays.fill(freePrev, -1);
            Arrays.fill(freeNext, -1);
            int topOrder = NUM_ORDERS - 1;
            for (int u = 0; u < UNITS_PER_SLAB; u += MAX_BLOCK_UNITS) {
                pushFree(topOrder, u);
            }
        }

        long getBaseAddress() {
            return baseAddress.get();
        }

        long invalidateAndGetBase() {
            return baseAddress.getAndSet(0L);
        }

        boolean hasOrderOrLarger(int relOrder) {
            return (freeOrderMask >>> relOrder) != 0;
        }

        int alloc(int relOrder) {
            int availMask = freeOrderMask >>> relOrder;
            if (availMask == 0) {
                return -1;
            }
            int foundOrder = relOrder + Integer.numberOfTrailingZeros(availMask);
            int unit = popFree(foundOrder);
            while (foundOrder > relOrder) {
                foundOrder--;
                int buddy = unit + (1 << foundOrder);
                pushFree(foundOrder, buddy);
            }
            blockTag[unit] = (byte) (relOrder + 1);
            usedBlocks++;
            return unit;
        }

        void free(int relOrder, int unit) {
            if (unit < 0 || unit >= UNITS_PER_SLAB) {
                return;
            }
            byte expected = (byte) (relOrder + 1);
            if (blockTag[unit] != expected) {
                throw new IllegalStateException("Double free or corrupted buddy tag at unit=" + unit + " expected=" + expected + " actual=" + blockTag[unit]);
            }
            blockTag[unit] = 0;
            usedBlocks = Math.max(0, usedBlocks - 1);

            int curOrder = relOrder;
            int curUnit = unit;
            while (curOrder < NUM_ORDERS - 1) {
                int buddy = curUnit ^ (1 << curOrder);
                if (blockTag[buddy] != (byte) -(curOrder + 1)) {
                    break;
                }
                removeFree(curOrder, buddy);
                blockTag[buddy] = 0;
                curUnit = Math.min(curUnit, buddy);
                curOrder++;
            }
            pushFree(curOrder, curUnit);
        }

        private void pushFree(int relOrder, int unit) {
            int head = freeHead[relOrder];
            freePrev[unit] = -1;
            freeNext[unit] = head;
            if (head != -1) {
                freePrev[head] = unit;
            }
            freeHead[relOrder] = unit;
            blockTag[unit] = (byte) -(relOrder + 1);
            freeOrderMask |= (1 << relOrder);
        }

        private int popFree(int relOrder) {
            int head = freeHead[relOrder];
            if (head == -1) {
                return -1;
            }
            removeFree(relOrder, head);
            blockTag[head] = 0;
            return head;
        }

        private void removeFree(int relOrder, int unit) {
            int prev = freePrev[unit];
            int next = freeNext[unit];
            if (prev != -1) {
                freeNext[prev] = next;
            } else {
                freeHead[relOrder] = next;
                if (next == -1) {
                    freeOrderMask &= ~(1 << relOrder);
                }
            }
            if (next != -1) {
                freePrev[next] = prev;
            }
            freePrev[unit] = -1;
            freeNext[unit] = -1;
        }
    }
}
