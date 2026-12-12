package dev.seedgenlod.compat.common;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import net.minecraft.world.level.ChunkPos;

import java.util.function.BiConsumer;

/**
 * Debounced queue of loaded client chunks whose blocks changed dynamically after initial load
 * (e.g., Railways Untold / Infinite Railways bridges, embankments, stations, and tracks).
 * Completely disabled with zero overhead when no railway mod is installed.
 */
public final class DirtyChunkRefreshQueue {
    public static final DirtyChunkRefreshQueue INSTANCE = new DirtyChunkRefreshQueue();
    public static final DirtyChunkRefreshQueue VANILLA_INSTANCE = new DirtyChunkRefreshQueue();
    private static final long DEBOUNCE_MS = 500L;
    private static final int MAX_PENDING = 2048;

    private final Long2LongOpenHashMap pendingDeadlines = new Long2LongOpenHashMap();

    public DirtyChunkRefreshQueue() {
    }

    public static void markBlockChanged(int blockX, int blockZ) {
        if (!CompatFlags.hasAnyRailwayMod()) {
            return;
        }
        INSTANCE.markBlockChangedForced(blockX, blockZ, System.currentTimeMillis());
    }

    public static void markVanillaBlockChanged(int blockX, int blockZ) {
        VANILLA_INSTANCE.markBlockChangedForced(blockX, blockZ, System.currentTimeMillis());
    }

    public void markBlockChangedForced(int blockX, int blockZ, long nowMs) {
        long chunkKey = ChunkPos.asLong(blockX >> 4, blockZ >> 4);
        synchronized (pendingDeadlines) {
            if (pendingDeadlines.size() >= MAX_PENDING && !pendingDeadlines.containsKey(chunkKey)) {
                return;
            }
            pendingDeadlines.put(chunkKey, nowMs + DEBOUNCE_MS);
        }
    }

    public int drainReady(long nowMs, int maxCount, BiConsumer<Integer, Integer> chunkConsumer) {
        long[] readyKeys = null;
        int readyCount = 0;
        synchronized (pendingDeadlines) {
            if (pendingDeadlines.isEmpty()) {
                return 0;
            }
            readyKeys = new long[Math.min(maxCount, pendingDeadlines.size())];
            LongIterator it = pendingDeadlines.keySet().iterator();
            while (it.hasNext() && readyCount < readyKeys.length) {
                long key = it.nextLong();
                if (pendingDeadlines.get(key) <= nowMs) {
                    readyKeys[readyCount++] = key;
                    it.remove();
                }
            }
        }
        for (int i = 0; i < readyCount; i++) {
            long key = readyKeys[i];
            chunkConsumer.accept(ChunkPos.getX(key), ChunkPos.getZ(key));
        }
        return readyCount;
    }

    public boolean consumeIfPending(int chunkX, int chunkZ) {
        long chunkKey = ChunkPos.asLong(chunkX, chunkZ);
        synchronized (pendingDeadlines) {
            if (!pendingDeadlines.containsKey(chunkKey)) {
                return false;
            }
            pendingDeadlines.remove(chunkKey);
            return true;
        }
    }

    public void clear() {
        synchronized (pendingDeadlines) {
            pendingDeadlines.clear();
        }
    }
}

