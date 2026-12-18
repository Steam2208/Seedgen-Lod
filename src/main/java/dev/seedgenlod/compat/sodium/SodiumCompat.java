package dev.seedgenlod.compat.sodium;

import dev.seedgenlod.compat.common.CompatFlags;
import dev.seedgenlod.compat.common.ModCompat;
import dev.seedgenlod.compat.common.ReflectLookup;

import java.lang.invoke.MethodHandle;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Optional Sodium integration via {@link ReflectLookup} ({@code MethodHandle}) so
 * {@code render/vanilla} can query whether a chunk section's mesh is actually built
 * without taking a hard runtime dependency on Sodium.
 */
public final class SodiumCompat implements ModCompat {
    public static final SodiumCompat INSTANCE = new SodiumCompat();
    private static final boolean HAS_SODIUM = CompatFlags.isModLoaded("sodium");
    private static final AtomicBoolean WARNED = new AtomicBoolean(false);

    private static volatile boolean lookupInit = false;
    private static volatile boolean lookupOk = false;
    private static MethodHandle instanceNullableHandle;
    private static MethodHandle isSectionReadyHandle;

    private SodiumCompat() {
    }

    @Override
    public String modId() {
        return "sodium";
    }

    @Override
    public boolean isAvailable() {
        return HAS_SODIUM && ensureLookup();
    }

    /**
     * Returns {@code true} if Sodium is absent/uninitialized or reports the target section as built.
     */
    public static boolean isSectionBuiltOrFallback(int chunkX, int sectionY, int chunkZ) {
        if (!HAS_SODIUM || !ensureLookup()) {
            return true;
        }
        try {
            Object renderer = instanceNullableHandle.invoke();
            if (renderer == null) {
                return true;
            }
            return (boolean) isSectionReadyHandle.invoke(renderer, chunkX, sectionY, chunkZ);
        } catch (Throwable t) {
            ReflectLookup.warnOnce(WARNED, "Failed querying Sodium section readiness", t);
            return true;
        }
    }

    private static synchronized boolean ensureLookup() {
        if (lookupInit) {
            return lookupOk;
        }
        lookupInit = true;
        Class<?> swrClass = ReflectLookup.findClass("net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer");
        if (swrClass == null) {
            lookupOk = false;
            return false;
        }
        instanceNullableHandle = ReflectLookup.findStatic(swrClass, "instanceNullable");
        isSectionReadyHandle = ReflectLookup.findVirtual(swrClass, "isSectionReady", int.class, int.class, int.class);
        lookupOk = instanceNullableHandle != null && isSectionReadyHandle != null;
        return lookupOk;
    }
}
