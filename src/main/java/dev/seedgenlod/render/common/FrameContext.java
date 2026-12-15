package dev.seedgenlod.render.common;

import dev.seedgenlod.lod.VanillaChunkCoverage;
import dev.seedgenlod.render.shadow.TerrainSunShadowClipmap;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;

/**
 * Immutable per-frame inputs passed from the frame orchestrator to the selected {@link LodRenderPipeline}.
 * Eliminates cross-pipeline mutable globals and lets each pipeline operate independently.
 */
public record FrameContext(
        LodGpuArena arena,
        ExpandedQuadArena expandedArena,
        Matrix4f vanillaProj,
        Matrix4f modelView,
        Matrix4f viewProj,
        Vec3 camPos,
        float nearPlane,
        float farPlane,
        float vanillaCutoffBlocks,
        float maxLodDistBlocks,
        boolean undergroundCam,
        boolean shaderActive,
        boolean sunShadowsEnabled,
        float[] fogColor,
        float skyBrightness,
        float seaLevel,
        float transitionWidth,
        int sectionCount,
        LodGpuProfiler profiler,
        @Nullable TerrainSunShadowClipmap sunShadowClipmap,
        @Nullable DepthConsumer hiZConsumer,
        @Nullable VanillaChunkCoverage vanillaCoverage
) {
    @FunctionalInterface
    public interface DepthConsumer {
        void accept(int depthTex, int width, int height, @Nullable Matrix4f customViewProj);

        default void accept(int depthTex, int width, int height) {
            accept(depthTex, width, height, null);
        }
    }
}

