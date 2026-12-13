package dev.seedgenlod.compat.railways;

import dev.seedgenlod.compat.common.CompatFlags;
import dev.seedgenlod.compat.common.DirtyChunkRefreshQueue;
import dev.seedgenlod.compat.common.ModCompat;
import dev.seedgenlod.compat.common.ReflectLookup;
import dev.seedgenlod.lod.LodWorldPyramid;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;

import javax.annotation.Nullable;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Optional compatibility bridge for InfiniteRailways / RailwaysUntold.
 * Uses {@link ReflectLookup} guarded by {@link CompatFlags} so zero compile or runtime dependencies
 * exist when railway mods are absent.
 */
public final class RailwayCompat implements ModCompat {
    public static final RailwayCompat INSTANCE = new RailwayCompat();

    private static final DirtyChunkRefreshQueue SERVER_DIRTY_QUEUE = new DirtyChunkRefreshQueue();

    private static volatile boolean scanLookupAttempted = false;
    private static volatile MethodHandle scanningHandle = null;
    private static volatile MethodHandle routesTotalGetter = null;
    private static volatile MethodHandle routesDoneGetter = null;

    @Nullable
    private static volatile LodWorldPyramid activePyramid = null;
    private static volatile int graceTicksRemaining = 0;

    private RailwayCompat() {
    }

    @Override
    public String modId() {
        return "infiniterailways";
    }

    @Override
    public boolean isAvailable() {
        return CompatFlags.hasAnyRailwayMod();
    }

    @Override
    public void reset() {
        clearActivePyramid();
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
            if (routesDoneGetter != null && routesTotalGetter != null) {
                Object doneObj = routesDoneGetter.invoke();
                Object totalObj = routesTotalGetter.invoke();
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
            if (scanningHandle != null) {
                Object res = scanningHandle.invoke();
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
        Class<?> cls = ReflectLookup.findClass("com.infiniterailways.network.ScanProgress");
        if (cls == null) {
            return;
        }
        scanningHandle = ReflectLookup.findStatic(cls, "scanning");
        routesTotalGetter = ReflectLookup.findFieldGetter(cls, "ROUTES_TOTAL");
        routesDoneGetter = ReflectLookup.findFieldGetter(cls, "ROUTES_DONE");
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
