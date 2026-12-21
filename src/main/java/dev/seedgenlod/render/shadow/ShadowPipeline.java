package dev.seedgenlod.render.shadow;

import dev.seedgenlod.lod.LodWorldPyramid;
import dev.seedgenlod.render.common.LodGpuProfiler;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;

/**
 * Orchestrates the terrain sun-shadow subsystem: updates the 2-cascade heightfield clipmap,
 * publishes per-frame state to {@link ShadowResources}, and renders the fallback real-chunk
 * shadow overlay pass when needed. Free of any mod-compat dependencies.
 */
public final class ShadowPipeline {
    private final TerrainSunShadowClipmap clipmap = new TerrainSunShadowClipmap();
    private final RealChunkSunShadowOverlay realChunkOverlay = new RealChunkSunShadowOverlay();

    public TerrainSunShadowClipmap getClipmap() {
        return clipmap;
    }

    public void enqueueDirtyColumn(long colKey) {
        clipmap.enqueueDirtyColumn(colKey);
    }

    public void updateForFrame(
            LodWorldPyramid pyramid,
            @Nullable ClientLevel level,
            Vec3 camPos,
            boolean shaderActive,
            boolean configSunShadowsEnabled,
            float sunPathRotation,
            float taaRenderScale
    ) {
        updateForFrame(pyramid, level, camPos, shaderActive, configSunShadowsEnabled, sunPathRotation, taaRenderScale, 0.0f);
    }

    public void updateForFrame(
            LodWorldPyramid pyramid,
            @Nullable ClientLevel level,
            Vec3 camPos,
            boolean shaderActive,
            boolean configSunShadowsEnabled,
            float sunPathRotation,
            float taaRenderScale,
            float vanillaCutoffBlocks
    ) {
        updateForFrame(pyramid, level, camPos, shaderActive, configSunShadowsEnabled,
                sunPathRotation, taaRenderScale, vanillaCutoffBlocks, null);
    }

    public void updateForFrame(
            LodWorldPyramid pyramid,
            @Nullable ClientLevel level,
            Vec3 camPos,
            boolean shaderActive,
            boolean configSunShadowsEnabled,
            float sunPathRotation,
            float taaRenderScale,
            float vanillaCutoffBlocks,
            @Nullable LodGpuProfiler profiler
    ) {
        boolean runSunShadows = TerrainSunShadowClipmap.shouldRunSunShadows(shaderActive, configSunShadowsEnabled);
        if (!runSunShadows || level == null) {
            ShadowResources.clearFrameState();
            return;
        }
        clipmap.update(pyramid, camPos, level, sunPathRotation, profiler);
        int camSkyLight = sampleEffectiveSkyLight(level, BlockPos.containing(camPos));
        float caveSuppressFactor = (camSkyLight <= 1)
                ? 1.0f
                : ((camSkyLight >= 5) ? 0.0f : (5.0f - camSkyLight) / 4.0f);
        ShadowResources.updateFrameState(
                clipmap.isEnabledAndReady(),
                clipmap.getVisNearTex(),
                clipmap.getVisFarTex(),
                camPos.x,
                camPos.y,
                camPos.z,
                clipmap.getNearOriginX(),
                clipmap.getNearOriginZ(),
                clipmap.getFarOriginX(),
                clipmap.getFarOriginZ(),
                TerrainSunShadowClipmap.NEAR_SPAN,
                TerrainSunShadowClipmap.FAR_SPAN,
                taaRenderScale,
                caveSuppressFactor,
                !dev.seedgenlod.Config.SPEC.isLoaded() || dev.seedgenlod.Config.NEAR_LOD_SHADOWS.get(),
                vanillaCutoffBlocks
        );
    }

    public void renderRealChunkOverlay(
            int vanillaRealDepthTex,
            int depthWidth,
            int depthHeight,
            int irisDepthTexId,
            int irisNoHandDepthTexId,
            Matrix4f frameVanillaViewProj,
            Matrix4f vanillaProj,
            Vec3 frameCamPos,
            float taaRenderScale
    ) {
        realChunkOverlay.render(
                clipmap,
                vanillaRealDepthTex,
                depthWidth,
                depthHeight,
                irisDepthTexId,
                irisNoHandDepthTexId,
                frameVanillaViewProj,
                vanillaProj,
                frameCamPos,
                taaRenderScale
        );
    }

    /**
     * Samples sky light at {@code pos}, walking upward through open water columns so deep
     * open-sky oceans are not misclassified as enclosed caves while roofed underwater caverns
     * still report low sky light.
     */
    public static int sampleEffectiveSkyLight(ClientLevel level, BlockPos pos) {
        int rawSky = level.getBrightness(LightLayer.SKY, pos);
        if (rawSky >= 5 || !level.getFluidState(pos).is(FluidTags.WATER)) {
            return rawSky;
        }
        int maxY = level.getMaxBuildHeight();
        BlockPos.MutableBlockPos cursor = pos.mutable();
        int topWaterY = pos.getY();
        while (cursor.getY() + 1 < maxY) {
            cursor.setY(cursor.getY() + 1);
            if (level.getFluidState(cursor).is(FluidTags.WATER)) {
                topWaterY = cursor.getY();
                continue;
            }
            if (!level.getBlockState(cursor).canOcclude()) {
                return Math.max(rawSky, level.getBrightness(LightLayer.SKY, cursor));
            }
            break;
        }
        cursor.setY(topWaterY);
        return Math.max(rawSky, level.getBrightness(LightLayer.SKY, cursor));
    }

    public void clearFrameState() {
        ShadowResources.clearFrameState();
    }

    public void clearWorld() {
        clipmap.clearWorld();
        realChunkOverlay.releaseTargets();
        ShadowResources.clearFrameState();
    }

    public void destroy() {
        clipmap.destroy();
        realChunkOverlay.destroy();
        ShadowResources.clearFrameState();
    }
}

