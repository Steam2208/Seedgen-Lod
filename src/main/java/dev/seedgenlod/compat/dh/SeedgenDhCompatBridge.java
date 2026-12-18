package dev.seedgenlod.compat.dh;

import dev.seedgenlod.compat.common.ModCompat;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

import javax.annotation.Nullable;

/**
 * Public facade over SeedgenLOD's built-in Iris Distant Horizons compatibility bridge:
 * {@link DhMacros}, {@link DhDepthMaskPass}, {@link DhShaderBridge}, and {@link DhShadowBridge}.
 */
public final class SeedgenDhCompatBridge implements ModCompat {
    public static final SeedgenDhCompatBridge INSTANCE = new SeedgenDhCompatBridge();

    private SeedgenDhCompatBridge() {
    }

    @Override
    public String modId() {
        return "distanthorizons";
    }

    @Override
    public boolean isAvailable() {
        return isActive();
    }

    @Override
    public void reset() {
        clearPipeline();
    }

    public static boolean isDhModLoaded() {
        return DhMacros.isDhModLoaded();
    }

    public static boolean shouldDefineDistantHorizonsMacro() {
        return DhMacros.shouldDefineDistantHorizonsMacro();
    }

    @Nullable
    public static Object createMacroStringPair(String key, String value) {
        return DhMacros.createMacroStringPair(key, value);
    }

    public static boolean shouldBeEnabled() {
        return DhShaderBridge.shouldBeEnabled();
    }

    public static boolean isActive() {
        return DhShaderBridge.isActive();
    }

    public static boolean hasShadowProgram() {
        return DhShadowBridge.hasShadowProgram();
    }

    public static boolean isLastPackIncompatible() {
        return DhShaderBridge.isLastPackIncompatible();
    }

    public static int getRenderDistanceChunks() {
        return DhMacros.getRenderDistanceChunks();
    }

    public static int getRenderDistanceBlocks() {
        return DhMacros.getRenderDistanceBlocks();
    }

    public static float getNearPlane() {
        return DhShaderBridge.getNearPlane();
    }

    public static float getFarPlane() {
        return DhShaderBridge.getFarPlane();
    }

    public static float getClipNearDistance() {
        return DhShaderBridge.getClipNearDistance();
    }

    public static int getDepthTexId() {
        return DhDepthMaskPass.getDepthTexId();
    }

    public static int getDepthTexNoTranslucentId() {
        return DhDepthMaskPass.getDepthTexNoTranslucentId();
    }

    public static Matrix4f computeProjectionMatrix() {
        return DhShaderBridge.computeProjectionMatrix();
    }

    public static synchronized void onPipelineConstructed(@Nullable Object pipeline, boolean hasShadowPass) {
        DhShaderBridge.onPipelineConstructed(pipeline, hasShadowPass);
    }

    public static synchronized void clearPipeline() {
        DhShaderBridge.clearPipeline();
    }

    public static void updateFrameMatrices(Matrix4f vanillaProj, float vanillaFarBlocks, float lodHorizonBlocks) {
        updateFrameMatrices(vanillaProj, vanillaFarBlocks, lodHorizonBlocks, false);
    }

    public static void updateFrameMatrices(
            Matrix4f vanillaProj, float vanillaFarBlocks, float lodHorizonBlocks, boolean undergroundCam
    ) {
        DhShaderBridge.updateFrameMatrices(vanillaProj, vanillaFarBlocks, lodHorizonBlocks, undergroundCam);
    }

    public static void updateFrameMatrices(
            Matrix4f vanillaProj, float vanillaFarBlocks, float lodHorizonBlocks, boolean undergroundCam, float vanillaCutoffBlocks
    ) {
        DhShaderBridge.updateFrameMatrices(vanillaProj, vanillaFarBlocks, lodHorizonBlocks, undergroundCam, vanillaCutoffBlocks);
    }

    public static boolean ensureDepthTextures(int w, int h) {
        return DhShaderBridge.ensureDepthTextures(w, h);
    }

    public static boolean renderOpaquePass(
            Matrix4f modelView,
            Vec3 camPos,
            int renderOriginX,
            int renderOriginY,
            int renderOriginZ,
            int vaoId,
            int drawSsbo,
            long cmdByteOffset,
            int width,
            int height,
            int vanillaDepthTex
    ) {
        return DhShaderBridge.renderOpaquePass(
                modelView, camPos, renderOriginX, renderOriginY, renderOriginZ,
                vaoId, drawSsbo, cmdByteOffset, width, height, vanillaDepthTex
        );
    }

    public static void renderWaterPass(
            Matrix4f modelView,
            Vec3 camPos,
            int renderOriginX,
            int renderOriginY,
            int renderOriginZ,
            int vaoId,
            int drawSsbo,
            long cmdByteOffset,
            int width,
            int height,
            int vanillaDepthTex
    ) {
        DhShaderBridge.renderWaterPass(
                modelView, camPos, renderOriginX, renderOriginY, renderOriginZ,
                vaoId, drawSsbo, cmdByteOffset, width, height, vanillaDepthTex
        );
    }

    public static void renderShadowPassIfActive(
            @Nullable Matrix4fc shadowProjection,
            @Nullable Matrix4fc shadowModelView,
            Vec3 camPos
    ) {
        DhShadowBridge.renderShadowPassIfActive(shadowProjection, shadowModelView, camPos);
    }

    public static void renderShadowPassDirect(
            @Nullable Matrix4fc shadowProjection,
            @Nullable Matrix4fc shadowModelView,
            Vec3 camPos,
            int originX,
            int originY,
            int originZ,
            int vaoId,
            int drawSsbo,
            long cmdOffset
    ) {
        DhShadowBridge.renderShadowPassDirect(
                shadowProjection, shadowModelView, camPos,
                originX, originY, originZ, vaoId, drawSsbo, cmdOffset
        );
    }
}
