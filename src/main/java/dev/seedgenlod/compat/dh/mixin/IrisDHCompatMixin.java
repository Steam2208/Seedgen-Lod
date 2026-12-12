package dev.seedgenlod.compat.dh.mixin;

import dev.seedgenlod.compat.dh.SeedgenDhCompatBridge;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Bridges Iris's {@code DHCompat} directly to SeedgenLOD's LOD renderer so shaderpacks receive
 * {@code #define DISTANT_HORIZONS}, {@code dhDepthTex}/{@code dhDepthTex1}, {@code dhProjection},
 * and compile native {@code dh_terrain}/{@code dh_water}/{@code dh_shadow} programs without Distant Horizons installed.
 */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.compat.dh.DHCompat", remap = false)
public final class IrisDHCompatMixin {
    @Inject(method = "<init>", at = @At("RETURN"), require = 0)
    private void seedgenlod$onDhCompatInit(@Coerce Object pipeline, boolean hasShadowPass, CallbackInfo ci) {
        if (!SeedgenDhCompatBridge.isDhModLoaded()) {
            SeedgenDhCompatBridge.onPipelineConstructed(pipeline, hasShadowPass);
        }
    }

    @Inject(method = "hasRenderingEnabled", at = @At("HEAD"), cancellable = true, require = 0)
    private static void seedgenlod$hasRenderingEnabled(CallbackInfoReturnable<Boolean> cir) {
        if (SeedgenDhCompatBridge.shouldBeEnabled()) {
            cir.setReturnValue(true);
        }
    }

    @Inject(method = "checkFrame", at = @At("HEAD"), cancellable = true, require = 0)
    private static void seedgenlod$checkFrame(CallbackInfoReturnable<Boolean> cir) {
        if (SeedgenDhCompatBridge.shouldBeEnabled()) {
            cir.setReturnValue(true);
        }
    }

    @Inject(method = "lastPackIncompatible", at = @At("HEAD"), cancellable = true, require = 0)
    private static void seedgenlod$lastPackIncompatible(CallbackInfoReturnable<Boolean> cir) {
        if (SeedgenDhCompatBridge.shouldBeEnabled()) {
            cir.setReturnValue(SeedgenDhCompatBridge.isLastPackIncompatible());
        }
    }

    @Inject(method = "getRenderDistance", at = @At("HEAD"), cancellable = true, require = 0)
    private static void seedgenlod$getRenderDistance(CallbackInfoReturnable<Integer> cir) {
        if (SeedgenDhCompatBridge.shouldBeEnabled()) {
            cir.setReturnValue(SeedgenDhCompatBridge.getRenderDistanceBlocks());
        }
    }

    @Inject(method = "getNearPlane", at = @At("HEAD"), cancellable = true, require = 0)
    private static void seedgenlod$getNearPlane(CallbackInfoReturnable<Float> cir) {
        if (SeedgenDhCompatBridge.shouldBeEnabled()) {
            cir.setReturnValue(SeedgenDhCompatBridge.getNearPlane());
        }
    }

    @Inject(method = "getFarPlane", at = @At("HEAD"), cancellable = true, require = 0)
    private static void seedgenlod$getFarPlane(CallbackInfoReturnable<Float> cir) {
        if (SeedgenDhCompatBridge.shouldBeEnabled()) {
            cir.setReturnValue(SeedgenDhCompatBridge.getFarPlane());
        }
    }

    @Inject(method = "getProjection", at = @At("HEAD"), cancellable = true, require = 0)
    private static void seedgenlod$getProjection(CallbackInfoReturnable<Matrix4f> cir) {
        if (SeedgenDhCompatBridge.shouldBeEnabled()) {
            cir.setReturnValue(SeedgenDhCompatBridge.computeProjectionMatrix());
        }
    }

    @Inject(method = "getDepthTex", at = @At("HEAD"), cancellable = true, require = 0)
    private void seedgenlod$getDepthTex(CallbackInfoReturnable<Integer> cir) {
        if (SeedgenDhCompatBridge.shouldBeEnabled()) {
            cir.setReturnValue(SeedgenDhCompatBridge.getDepthTexId());
        }
    }

    @Inject(method = "getDepthTexNoTranslucent", at = @At("HEAD"), cancellable = true, require = 0)
    private void seedgenlod$getDepthTexNoTranslucent(CallbackInfoReturnable<Integer> cir) {
        if (SeedgenDhCompatBridge.shouldBeEnabled()) {
            cir.setReturnValue(SeedgenDhCompatBridge.getDepthTexNoTranslucentId());
        }
    }

    @Inject(method = "clearPipeline", at = @At("HEAD"), require = 0)
    private void seedgenlod$clearPipeline(CallbackInfo ci) {
        if (!SeedgenDhCompatBridge.isDhModLoaded()) {
            SeedgenDhCompatBridge.clearPipeline();
        }
    }
}

