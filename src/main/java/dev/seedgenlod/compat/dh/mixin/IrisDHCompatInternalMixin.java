package dev.seedgenlod.compat.dh.mixin;

import dev.seedgenlod.compat.dh.SeedgenDhCompatBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Provides SeedgenLOD DH clip-plane and render-distance values to Iris's {@code DHCompatInternal},
 * where {@code CommonUniforms} reads {@code dhNearPlane}, {@code dhFarPlane}, and {@code dhRenderDistance}.
 */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.compat.dh.DHCompatInternal", remap = false)
public final class IrisDHCompatInternalMixin {
    @Inject(method = "getDhBlockRenderDistance", at = @At("HEAD"), cancellable = true, require = 0)
    private static void seedgenlod$getDhBlockRenderDistance(CallbackInfoReturnable<Integer> cir) {
        if (SeedgenDhCompatBridge.shouldBeEnabled()) {
            cir.setReturnValue(SeedgenDhCompatBridge.getRenderDistanceBlocks());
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
}

