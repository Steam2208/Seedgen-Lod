package dev.seedgenlod.compat.iris.mixin;

import dev.seedgenlod.compat.iris.IrisLodRenderer;

import dev.seedgenlod.compat.iris.IrisLodRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Extends Iris's per-frame `far` uniform to match our re-projected LOD horizon in depthtex0
 * so deferred/composite border fog pushes cleanly out to the LOD horizon across all shader packs.
 */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.uniforms.CameraUniforms", remap = false)
public final class IrisCameraUniformsMixin {
    @Inject(method = "getRenderDistanceInBlocks", at = @At("RETURN"), cancellable = true, require = 0)
    private static void seedgenlod$extendIrisFarPlane(CallbackInfoReturnable<Integer> cir) {
        int vanillaBlocks = cir.getReturnValueI();
        int extended = IrisLodRenderer.computeEffectiveIrisFarBlocks(vanillaBlocks);
        if (extended > vanillaBlocks) {
            cir.setReturnValue(extended);
        }
    }
}

