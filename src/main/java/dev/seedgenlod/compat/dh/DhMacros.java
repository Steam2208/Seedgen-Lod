package dev.seedgenlod.compat.dh;

import dev.seedgenlod.Config;
import dev.seedgenlod.compat.common.ReflectLookup;
import net.neoforged.fml.loading.FMLLoader;

import javax.annotation.Nullable;
import java.lang.invoke.MethodHandle;

/**
 * Distant Horizons mod-presence detection, Iris {@code DISTANT_HORIZONS} macro injection,
 * and render-distance configuration queries.
 */
final class DhMacros {
    private static final boolean DH_MOD_LOADED;

    static {
        boolean loaded = false;
        try {
            loaded = FMLLoader.getLoadingModList().getModFileById("distanthorizons") != null;
        } catch (Throwable ignored) {
        }
        DH_MOD_LOADED = loaded;
    }

    private static final Object MACRO_PAIR_LOCK = new Object();
    private static volatile boolean macroPairInit = false;
    @Nullable
    private static volatile MethodHandle stringPairCtorHandle;

    private DhMacros() {
    }

    static boolean isDhModLoaded() {
        return DH_MOD_LOADED;
    }

    static boolean shouldDefineDistantHorizonsMacro() {
        return !DH_MOD_LOADED && (!Config.SPEC.isLoaded() || Config.SEEDGEN_ENABLED.get());
    }

    @Nullable
    static Object createMacroStringPair(String key, String value) {
        if (!macroPairInit) {
            synchronized (MACRO_PAIR_LOCK) {
                if (!macroPairInit) {
                    try {
                        Class<?> spClass = ReflectLookup.findClass("net.irisshaders.iris.helpers.StringPair");
                        if (spClass != null) {
                            stringPairCtorHandle = ReflectLookup.findConstructor(spClass, String.class, String.class);
                        }
                    } finally {
                        macroPairInit = true;
                    }
                }
            }
        }
        MethodHandle ctor = stringPairCtorHandle;
        if (ctor == null) {
            return null;
        }
        try {
            return ctor.invoke(key, value);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static int getRenderDistanceChunks() {
        if (Config.SPEC.isLoaded()) {
            return Math.max(8, Config.LOD_DISTANCE_CHUNKS.get());
        }
        return 64;
    }

    static int getRenderDistanceBlocks() {
        return getRenderDistanceChunks() * 16;
    }
}

