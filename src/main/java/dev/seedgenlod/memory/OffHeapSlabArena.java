package dev.seedgenlod.memory;

import org.lwjgl.system.MemoryUtil;

import java.util.Arrays;

/**
 * Lock-safe off-heap slab & power-of-two buddy allocator backed by LWJGL MemoryUtil.
 * Eliminates per-section memAlloc/memFree calls and Java heap GC pressure for LOD voxel data.
 *
 * Handle layout (64-bit, never 0 when valid):
 * - bit 62       : HANDLE_VALID_BIT (1L << 62)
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

    private final boolean trackGlobally;
    private final Object lock = new Object();
    private volatile Slab[] slabs = new Slab[16];
    private int slabCount = 0;
    private long activeAllocatedBytes = 0L;
    private long reservedSlabBytes = 0L;
    private int activeBlocks = 0;
    private boolean closed = false;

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

    public static int unpackOrder(long handle) {
        return (int) ((handle >>> 16) & 0xFL);
    }

    public static int unpackOffsetUnits(long handle) {
        return (int) (handle & 0xFFFFL);
    }

    public static int blockByteSize(long handle) {
        return MIN_BLOCK_BYTES << unpackOrder(handle);
    }

    private static long packHandle(int slabId, int relOrder, int offsetUnits) {
        return HANDLE_VALID_BIT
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
            for (int i = 0; i < slabCount; i++) {
                Slab slab = slabs[i];
                if (slab != null && slab.hasOrderOrLarger(relOrder)) {
                    int offsetUnits = slab.alloc(relOrder);
                    if (offsetUnits >= 0) {
                        int bytes = blockBytesForOrder(relOrder);
                        activeAllocatedBytes += bytes;
                        activeBlocks++;
                        if (trackGlobally) {
                            OffHeapTracker.recordBlockUse(bytes);
                        }
                        return packHandle(i, relOrder, offsetUnits);
                    }
                }
            }
            int newSlabId = allocateSlabLocked();
            Slab slab = slabs[newSlabId];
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
            return packHandle(newSlabId, relOrder, offsetUnits);
        }
    }

    public void free(long handle) {
        if (!isValidHandle(handle)) {
            return;
        }
        int slabId = unpackSlabId(handle);
        int relOrder = unpackOrder(handle);
        int offsetUnits = unpackOffsetUnits(handle);
        synchronized (lock) {
            if (closed || slabId < 0 || slabId >= slabCount) {
                return;
            }
            Slab slab = slabs[slabId];
            if (slab == null) {
                return;
            }
            slab.free(relOrder, offsetUnits);
            int bytes = blockBytesForOrder(relOrder);
            activeAllocatedBytes -= bytes;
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
        if (!isValidHandle(handle)) {
            return 0L;
        }
        int slabId = unpackSlabId(handle);
        Slab[] cur = this.slabs;
        if (slabId < 0 || slabId >= cur.length) {
            return 0L;
        }
        Slab slab = cur[slabId];
        if (slab == null) {
            return 0L;
        }
        return slab.baseAddress + ((long) unpackOffsetUnits(handle) << MIN_ORDER);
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
                if (slabs[i] != null) {
                    releaseSlabLocked(i);
                }
            }
            slabCount = 0;
        }
    }

    private int countLiveSlabsLocked() {
        int count = 0;
        for (int i = 0; i < slabCount; i++) {
            if (slabs[i] != null) {
                count++;
            }
        }
        return count;
    }

    private int allocateSlabLocked() {
        int reuseSlot = -1;
        for (int i = 0; i < slabCount; i++) {
            if (slabs[i] == null) {
                reuseSlot = i;
                break;
            }
        }
        if (reuseSlot < 0) {
            if (slabCount >= slabs.length) {
                slabs = Arrays.copyOf(slabs, slabs.length * 2);
            }
            reuseSlot = slabCount++;
        }
        long base = MemoryUtil.nmemAllocChecked(SLAB_BYTES);
        slabs[reuseSlot] = new Slab(base);
        reservedSlabBytes += SLAB_BYTES;
        if (trackGlobally) {
            OffHeapTracker.recordSlabAlloc(SLAB_BYTES);
        }
        return reuseSlot;
    }

    private void releaseSlabLocked(int slabId) {
        Slab slab = slabs[slabId];
        if (slab == null) {
            return;
        }
        slabs[slabId] = null;
        MemoryUtil.nmemFree(slab.baseAddress);
        reservedSlabBytes = Math.max(0L, reservedSlabBytes - SLAB_BYTES);
        if (trackGlobally) {
            OffHeapTracker.recordSlabFree(SLAB_BYTES);
        }
    }

    private static final class Slab {
        final long baseAddress;
        final int[] freeHead = new int[NUM_ORDERS];
        final int[] freePrev = new int[UNITS_PER_SLAB];
        final int[] freeNext = new int[UNITS_PER_SLAB];
        final byte[] blockTag = new byte[UNITS_PER_SLAB]; // >0: alloc order+1, <0: free -(order+1), 0: interior
        int freeOrderMask = 0;
        int usedBlocks = 0;

        Slab(long baseAddress) {
            this.baseAddress = baseAddress;
            Arrays.fill(freeHead, -1);
            Arrays.fill(freePrev, -1);
            Arrays.fill(freeNext, -1);
            int topOrder = NUM_ORDERS - 1;
            for (int u = 0; u < UNITS_PER_SLAB; u += MAX_BLOCK_UNITS) {
                pushFree(topOrder, u);
            }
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
