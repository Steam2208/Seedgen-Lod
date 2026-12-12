package dev.seedgenlod.compat.railways;

import dev.seedgenlod.compat.common.CompatFlags;
import dev.seedgenlod.compat.common.DirtyChunkRefreshQueue;

import dev.seedgenlod.lod.LodWorldPyramid;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;

import javax.annotation.Nullable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Optional compatibility bridge for InfiniteRailways / RailwaysUntold.
 * Uses pure reflection guarded by CompatFlags so zero compile or runtime dependencies
 * exist when railway mods are absent.
 */
public final class RailwayCompat {
    private static final DirtyChunkRefreshQueue SERVER_DIRTY_QUEUE = new DirtyChunkRefreshQueue();

    private static volatile boolean scanLookupAttempted = false;
    private static volatile Method scanningMethod = null;
    private static volatile Field routesTotalField = null;
    private static volatile Field routesDoneField = null;

    @Nullable
    private static volatile LodWorldPyramid activePyramid = null;
    private static volatile int graceTicksRemaining = 0;

    private RailwayCompat() {
    }

    public static void setActivePyramid(@Nullable LodWorldPyramid pyramid) {
        activePyramid = pyramid;
        SERVER_DIRTY_QUEUE.clear();
        // Allow InfiniteRailways ~20 server ticks (1s) on world entry to raise ScanProgress.scanStarted()
        graceTicksRemaining = (pyramid != null && CompatFlags.HAS_INFINITE_RAILWAYS) ? 20 : 0;
    }

    public static void clearActivePyramid() {
        activePyramid = null;
        SERVER_DIRTY_QUEUE.clear();
        graceTicksRemaining = 0;
    }

    /**
     * Returns true while InfiniteRailways is actively planning rail lines (ScanProgress.scanning())
     * or within the initial 1s startup grace window after session initialization.
     */
    public static boolean isPlanningBusy() {
        if (!CompatFlags.HAS_INFINITE_RAILWAYS) {
            return false;
        }
        if (queryInfiniteRailwaysScanning()) {
            graceTicksRemaining = 0;
            return true;
        }
        if (graceTicksRemaining > 0) {
            graceTicksRemaining--;
            return true;
        }
        return false;
    }

    public static String getScanProgressLabel() {
        if (!CompatFlags.HAS_INFINITE_RAILWAYS) {
            return "";
        }
        try {
            ensureReflectionInit();
            if (routesDoneField != null && routesTotalField != null) {
                Object doneObj = routesDoneField.get(null);
                Object totalObj = routesTotalField.get(null);
                if (doneObj instanceof AtomicInteger done && totalObj instanceof AtomicInteger total && total.get() > 0) {
                    return done.get() + "/" + total.get();
                }
            }
        } catch (Throwable ignored) {
        }
        return graceTicksRemaining > 0 ? "init" : "planning";
    }

    private static boolean queryInfiniteRailwaysScanning() {
        try {
            ensureReflectionInit();
            if (scanningMethod != null) {
                Object res = scanningMethod.invoke(null);
                return Boolean.TRUE.equals(res);
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void ensureReflectionInit() {
        if (scanLookupAttempted) {
            return;
        }
        scanLookupAttempted = true;
        try {
            Class<?> cls = Class.forName("com.infiniterailways.network.ScanProgress");
            Method m = cls.getMethod("scanning");
            m.setAccessible(true);
            scanningMethod = m;

            Field fTotal = cls.getDeclaredField("ROUTES_TOTAL");
            fTotal.setAccessible(true);
            routesTotalField = fTotal;

            Field fDone = cls.getDeclaredField("ROUTES_DONE");
            fDone.setAccessible(true);
            routesDoneField = fDone;
        } catch (Throwable ignored) {
            scanningMethod = null;
        }
    }

    public static void markServerBlockChanged(ServerLevel level, int blockX, int blockZ) {
        if (!CompatFlags.hasAnyRailwayMod() || activePyramid == null || level.dimension() != Level.OVERWORLD) {
            return;
        }
        SERVER_DIRTY_QUEUE.markBlockChangedForced(blockX, blockZ, System.currentTimeMillis());
    }

    public static void drainServerChunks(MinecraftServer server) {
        if (!CompatFlags.hasAnyRailwayMod() || server == null) {
            return;
        }
        LodWorldPyramid pyramid = activePyramid;
        if (pyramid == null) {
            return;
        }
        ServerLevel overworld = server.overworld();
        if (overworld == null) {
            return;
        }
        SERVER_DIRTY_QUEUE.drainReady(System.currentTimeMillis(), 16, (cx, cz) -> {
            LevelChunk chunk = overworld.getChunkSource().getChunkNow(cx, cz);
            if (chunk != null && !chunk.isEmpty()) {
                pyramid.ingestChunk(chunk, true);
            }
        });
    }

    public static void flushAllServerChunks(@Nullable MinecraftServer server) {
        if (!CompatFlags.hasAnyRailwayMod() || server == null) {
            return;
        }
        LodWorldPyramid pyramid = activePyramid;
        if (pyramid == null) {
            return;
        }
        ServerLevel overworld = server.overworld();
        if (overworld == null) {
            return;
        }
        SERVER_DIRTY_QUEUE.drainReady(Long.MAX_VALUE, 2048, (cx, cz) -> {
            LevelChunk chunk = overworld.getChunkSource().getChunkNow(cx, cz);
            if (chunk != null && !chunk.isEmpty()) {
                pyramid.ingestChunk(chunk, true);
            }
        });
    }

    public static void flushUnloadingServerChunk(ServerLevel level, ChunkAccess chunk) {
        if (!CompatFlags.hasAnyRailwayMod() || level.dimension() != Level.OVERWORLD || chunk == null) {
            return;
        }
        LodWorldPyramid pyramid = activePyramid;
        if (pyramid == null) {
            return;
        }
        if (SERVER_DIRTY_QUEUE.consumeIfPending(chunk.getPos().x, chunk.getPos().z)) {
            pyramid.ingestChunk(chunk, true);
        }
    }
}

