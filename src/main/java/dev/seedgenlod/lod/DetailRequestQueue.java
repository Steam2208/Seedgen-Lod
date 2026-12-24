package dev.seedgenlod.lod;

import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe bounded deduplicated queue of packed LOD task keys awaiting finer detail generation.
 * Inspired by Voxy SeedGen's {@code DetailRequests}: rejects duplicates without dropping metrics
 * and counts genuinely dropped keys when capacity is reached.
 */
public final class DetailRequestQueue {
    public static final int DEFAULT_MAX_CAPACITY = 65_536;
    private static final long[] EMPTY_KEYS = new long[0];

    private final int maxCapacity;
    private final Object lock = new Object();
    private final LongOpenHashSet pending;
    private final AtomicLong droppedCount = new AtomicLong();

    public DetailRequestQueue() {
        this(DEFAULT_MAX_CAPACITY);
    }

    public DetailRequestQueue(int maxCapacity) {
        if (maxCapacity < 0) {
            throw new IllegalArgumentException("maxCapacity must be >= 0: " + maxCapacity);
        }
        this.maxCapacity = maxCapacity;
        this.pending = new LongOpenHashSet(Math.min(maxCapacity, 1024));
    }

    public int getMaxCapacity() {
        return maxCapacity;
    }

    /**
     * Enqueues {@code taskKey} if it is not already present and capacity permits.
     *
     * @return {@code true} if newly inserted; {@code false} if duplicate or rejected because full
     */
    public boolean request(long taskKey) {
        synchronized (lock) {
            if (pending.contains(taskKey)) {
                return false;
            }
            if (pending.size() >= maxCapacity) {
                droppedCount.incrementAndGet();
                return false;
            }
            return pending.add(taskKey);
        }
    }

    /**
     * Removes and returns all queued task keys.
     */
    public long[] drainAll() {
        synchronized (lock) {
            if (pending.isEmpty()) {
                return EMPTY_KEYS;
            }
            long[] out = pending.toLongArray();
            pending.clear();
            return out;
        }
    }

    /**
     * Removes and returns up to {@code maxCount} queued task keys.
     */
    public long[] drainUpTo(int maxCount) {
        if (maxCount <= 0) {
            return EMPTY_KEYS;
        }
        synchronized (lock) {
            int size = pending.size();
            if (size == 0) {
                return EMPTY_KEYS;
            }
            if (maxCount >= size) {
                long[] out = pending.toLongArray();
                pending.clear();
                return out;
            }
            long[] out = new long[maxCount];
            LongIterator it = pending.iterator();
            int i = 0;
            while (i < maxCount && it.hasNext()) {
                out[i++] = it.nextLong();
                it.remove();
            }
            return out;
        }
    }

    public int size() {
        synchronized (lock) {
            return pending.size();
        }
    }

    public boolean isEmpty() {
        synchronized (lock) {
            return pending.isEmpty();
        }
    }

    public boolean contains(long taskKey) {
        synchronized (lock) {
            return pending.contains(taskKey);
        }
    }

    public void clear() {
        synchronized (lock) {
            pending.clear();
        }
    }

    public long getDroppedCount() {
        return droppedCount.get();
    }
}
