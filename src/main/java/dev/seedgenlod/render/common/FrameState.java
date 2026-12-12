package dev.seedgenlod.render.common;

/**
 * Per-frame flags shared between render pipelines. Single owner of cross-pipeline frame state:
 * the frame orchestrator writes, pipelines/mixins read. Add new per-frame flags here instead of
 * adding static fields to individual renderers.
 */
public final class FrameState {
    private static volatile boolean universalGbufferActive = false;

    private FrameState() {
    }

    public static void setUniversalGbufferActive(boolean active) {
        universalGbufferActive = active;
    }

    public static boolean isUniversalGbufferActive() {
        return universalGbufferActive;
    }
}