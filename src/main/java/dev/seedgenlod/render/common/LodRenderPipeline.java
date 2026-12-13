package dev.seedgenlod.render.common;

import org.joml.Matrix4f;

/**
 * Contract for an isolated LOD rendering backend (Vanilla, Iris universal G-buffer, or DH-compat).
 * Pipelines read {@link FrameContext} and never mutate or query sibling pipelines.
 */
public interface LodRenderPipeline {
    /**
     * Executes the opaque pass for the frame.
     *
     * @return {@code true} if this pipeline successfully rendered the frame's opaque LOD geometry.
     */
    boolean renderOpaque(FrameContext ctx);

    /**
     * Executes the translucent water pass later in the frame when this pipeline handles it separately.
     */
    default void renderTranslucent(
            ExpandedQuadArena expandedArena,
            Matrix4f vanillaProj,
            Matrix4f modelView,
            LodGpuProfiler profiler
    ) {
    }

    /**
     * Releases all GPU resources owned exclusively by this pipeline.
     */
    default void destroy() {
    }
}

