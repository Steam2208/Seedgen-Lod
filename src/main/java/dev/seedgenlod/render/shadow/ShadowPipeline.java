package dev.seedgenlod.render.shadow;

import dev.seedgenlod.lod.LodWorldPyramid;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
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
        boolean runSunShadows = TerrainSunShadowClipmap.shouldRunSunShadows(shaderActive, configSunShadowsEnabled);
        if (!runSunShadows || level == null) {
            ShadowResources.clearFrameState();
            return;
        }
        clipmap.update(pyramid, camPos, level, sunPathRotation);
        int camSkyLight = level.getBrightness(LightLayer.SKY, BlockPos.containing(camPos));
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
                !dev.seedgenlod.Config.SPEC.isLoaded() || dev.seedgenlod.Config.NEAR_LOD_SHADOWS.get()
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

