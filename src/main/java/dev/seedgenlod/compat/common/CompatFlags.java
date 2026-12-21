package dev.seedgenlod.compat.common;

import net.neoforged.fml.ModList;

/**
 * Runtime feature flags for optional third-party mod integrations.
 * Every optional compatibility hook gates itself through these flags so removing
 * a mod cleanly disables its integration with zero hard class dependencies.
 */
public final class CompatFlags {
    public static final boolean HAS_STREAMS_REFLOWING = isModLoaded("streamsreflowing");
    public static final boolean HAS_ORIGEON = isModLoaded("origeon");
    public static final boolean HAS_RAILWAYS_UNTOLD = isModLoaded("railwaysuntold");
    public static final boolean HAS_INFINITE_RAILWAYS = isModLoaded("infiniterailways");

    private CompatFlags() {
    }

    public static boolean isModLoaded(String modId) {
        if (modId == null || modId.isEmpty()) {
            return false;
        }
        try {
            ModList list = ModList.get();
            return list != null && list.isLoaded(modId);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean hasAnyRailwayMod() {
        return HAS_RAILWAYS_UNTOLD || HAS_INFINITE_RAILWAYS;
    }
}

