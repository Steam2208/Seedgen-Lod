package dev.seedgenlod.compat.common;

/**
 * Common lifecycle and availability contract for optional third-party mod integrations.
 */
public interface ModCompat {
    /**
     * Canonical mod ID guarded by this integration (for example {@code "iris"} or {@code "create"}).
     */
    String modId();

    /**
     * Returns {@code true} when the target mod (and any required runtime hooks) is currently available.
     */
    boolean isAvailable();

    /**
     * Resets cached per-world / per-pipeline state when unloading or switching pipelines.
     */
    default void reset() {
    }
}

