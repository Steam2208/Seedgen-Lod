package dev.seedgenlod.memory;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Tracks native off-heap memory allocated across voxel arenas, buddy slabs, SVDAG nodes, and region buffers.
 */
public final class OffHeapTracker {
    private static final AtomicLong ALLOCATED_BYTES = new AtomicLong(0L);
    private static final AtomicLong USED_BYTES = new AtomicLong(0L);
    private static final AtomicLong PEAK_ALLOCATED_BYTES = new AtomicLong(0L);
    private static final AtomicLong PEAK_USED_BYTES = new AtomicLong(0L);
    private static final AtomicLong SLAB_COUNT = new AtomicLong(0L);
    private static final AtomicLong ACTIVE_BLOCKS = new AtomicLong(0L);
    private static final AtomicLong SVDAG_UNIQUE_BRICKS = new AtomicLong(0L);
    private static final AtomicLong SVDAG_DEDUP_HITS = new AtomicLong(0L);

    private OffHeapTracker() {
    }

    public static void recordAlloc(long bytes) {
        if (bytes > 0L) {
            long cur = ALLOCATED_BYTES.addAndGet(bytes);
            updateMax(PEAK_ALLOCATED_BYTES, cur);
        }
    }

    public static void recordFree(long bytes) {
        if (bytes > 0L) {
            ALLOCATED_BYTES.updateAndGet(cur -> Math.max(0L, cur - bytes));
        }
    }

    public static void recordSlabAlloc(long slabBytes) {
        if (slabBytes > 0L) {
            SLAB_COUNT.incrementAndGet();
            recordAlloc(slabBytes);
        }
    }

    public static void recordSlabFree(long slabBytes) {
        if (slabBytes > 0L) {
            SLAB_COUNT.updateAndGet(v -> Math.max(0L, v - 1L));
            recordFree(slabBytes);
        }
    }

    public static void recordBlockUse(long blockBytes) {
        if (blockBytes > 0L) {
            ACTIVE_BLOCKS.incrementAndGet();
            long cur = USED_BYTES.addAndGet(blockBytes);
            updateMax(PEAK_USED_BYTES, cur);
        }
    }

    public static void recordBlockRelease(long blockBytes) {
        if (blockBytes > 0L) {
            ACTIVE_BLOCKS.updateAndGet(v -> Math.max(0L, v - 1L));
            USED_BYTES.updateAndGet(v -> Math.max(0L, v - blockBytes));
        }
    }

    public static void recordBulkBlockRelease(int blockCount, long totalBytes) {
        if (blockCount > 0) {
            ACTIVE_BLOCKS.updateAndGet(v -> Math.max(0L, v - blockCount));
        }
        if (totalBytes > 0L) {
            USED_BYTES.updateAndGet(v -> Math.max(0L, v - totalBytes));
        }
    }

    public static void recordSvdagUniqueBrickDelta(long delta) {
        if (delta != 0L) {
            SVDAG_UNIQUE_BRICKS.updateAndGet(v -> Math.max(0L, v + delta));
        }
    }

    public static void recordSvdagDedupHit() {
        SVDAG_DEDUP_HITS.incrementAndGet();
    }

    private static void updateMax(AtomicLong peak, long candidate) {
        long prev;
        do {
            prev = peak.get();
            if (candidate <= prev) {
                return;
            }
        } while (!peak.compareAndSet(prev, candidate));
    }

    public static long getAllocatedBytes() {
        return Math.max(0L, ALLOCATED_BYTES.get());
    }

    public static double getAllocatedMb() {
        return getAllocatedBytes() / (1024.0 * 1024.0);
    }

    public static long getUsedBytes() {
        return Math.max(0L, USED_BYTES.get());
    }

    public static double getUsedMb() {
        return getUsedBytes() / (1024.0 * 1024.0);
    }

    public static long getPeakAllocatedBytes() {
        return Math.max(getAllocatedBytes(), PEAK_ALLOCATED_BYTES.get());
    }

    public static long getPeakUsedBytes() {
        return Math.max(getUsedBytes(), PEAK_USED_BYTES.get());
    }

    public static long getSlabCount() {
        return Math.max(0L, SLAB_COUNT.get());
    }

    public static long getActiveBlockCount() {
        return Math.max(0L, ACTIVE_BLOCKS.get());
    }

    public static long getSvdagUniqueBricks() {
        return Math.max(0L, SVDAG_UNIQUE_BRICKS.get());
    }

    public static long getSvdagDedupHits() {
        return Math.max(0L, SVDAG_DEDUP_HITS.get());
    }

    public static double getFragmentationRatio() {
        long alloc = getAllocatedBytes();
        if (alloc <= 0L) {
            return 0.0;
        }
        long used = Math.min(alloc, getUsedBytes());
        return Math.max(0.0, (double) (alloc - used) / alloc);
    }
}
