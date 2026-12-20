package dev.seedgenlod.compat.iris;

import com.mojang.blaze3d.vertex.VertexFormat;
import dev.seedgenlod.compat.common.ModCompat;
import net.minecraft.client.renderer.ShaderInstance;

import javax.annotation.Nullable;

/**
 * Optional zero-dependency facade over Iris integration subsystems:
 * reflection bridge ({@link IrisBridge}), shader/texture access ({@link IrisTextureAccess}),
 * sun-shadow uniform/sampler hooks ({@link IrisShadowBridge}), and TAA state ({@link IrisTaaState}).
 */
public final class IrisCompat implements ModCompat {
    public static final int EXPECTED_TERRAIN_VERTEX_STRIDE = 52;
    public static final IrisCompat INSTANCE = new IrisCompat();

    private IrisCompat() {
    }

    @Override
    public String modId() {
        return "iris";
    }

    @Override
    public boolean isAvailable() {
        return isShaderPackInUse();
    }

    @Override
    public void reset() {
        IrisTaaState.reset();
        IrisShadowBridge.reset();
    }

    public static boolean isShaderPackInUse() {
        return IrisBridge.isShaderPackInUse();
    }

    /**
     * Works even during Iris {@code StandardMacros} / {@code DHCompat} construction before
     * {@code PipelineManager.getPipelineNullable()} is published.
     */
    public static boolean areShadersConfiguredAndPresent() {
        return IrisBridge.areShadersConfiguredAndPresent();
    }

    public static boolean reloadShadersIfActive() {
        return IrisBridge.reloadShadersIfActive();
    }

    public static boolean isRenderingShadowPass() {
        return IrisBridge.isRenderingShadowPass();
    }

    public static boolean isUniversalGbufferSupported() {
        return IrisTextureAccess.isUniversalGbufferSupported();
    }

    @Nullable
    public static ShaderInstance getTerrainCutoutShader() {
        return IrisTextureAccess.getTerrainCutoutShader();
    }

    @Nullable
    public static ShaderInstance getShadowTerrainCutoutShader() {
        return IrisTextureAccess.getShadowTerrainCutoutShader();
    }

    @Nullable
    public static ShaderInstance getTerrainTranslucentShader() {
        return IrisTextureAccess.getTerrainTranslucentShader();
    }

    @Nullable
    public static VertexFormat getTerrainVertexFormat() {
        return IrisTextureAccess.getTerrainVertexFormat();
    }

    public static float getSunPathRotation() {
        return IrisTextureAccess.getSunPathRotation();
    }

    public static int getWaterBlockEntityId() {
        return IrisTextureAccess.getWaterBlockEntityId();
    }

    public static int getLavaBlockEntityId() {
        return IrisTextureAccess.getLavaBlockEntityId();
    }

    public static int getEmissiveBlockEntityId() {
        return IrisTextureAccess.getEmissiveBlockEntityId();
    }

    public static int getFoliageBlockEntityId() {
        return IrisTextureAccess.getFoliageBlockEntityId();
    }

    public static int getIrisDepthTextureId() {
        return IrisTextureAccess.getIrisDepthTextureId();
    }

    public static int getIrisNoTranslucentsDepthTextureId() {
        return IrisTextureAccess.getIrisNoTranslucentsDepthTextureId();
    }

    public static int getIrisNoHandDepthTextureId() {
        return IrisTextureAccess.getIrisNoHandDepthTextureId();
    }

    public static float getActiveTaaRenderScale() {
        return IrisTaaState.getActiveTaaRenderScale();
    }

    public static void registerSeedgenShadowUniforms(@Nullable Object uniformHolder) {
        IrisShadowBridge.registerSeedgenShadowUniforms(uniformHolder);
    }

    public static void onPipelineConstructStart() {
        IrisShadowBridge.onPipelineConstructStart();
    }

    public static void onCompositeSamplerSetup(
            @Nullable Object samplerHolder,
            boolean isFullsize,
            @Nullable Object pipeline
    ) {
        IrisShadowBridge.onCompositeSamplerSetup(samplerHolder, isFullsize, pipeline);
    }

    public static void registerSeedgenShadowSamplers(@Nullable Object samplerHolder) {
        IrisShadowBridge.registerSeedgenShadowSamplers(samplerHolder);
    }

    public static boolean shouldSuppressDhVertexSkyLightShadow() {
        return IrisSodiumShadowPatcher.shouldSuppressDhVertexSkyLightShadow();
    }

    public static boolean isVanillaTerrainShadowFragActive() {
        return IrisSodiumShadowPatcher.isVanillaTerrainShadowFragActive();
    }
}
