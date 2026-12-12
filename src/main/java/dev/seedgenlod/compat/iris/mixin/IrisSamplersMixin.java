package dev.seedgenlod.compat.iris.mixin;

import dev.seedgenlod.compat.iris.IrisCompat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Supplier;

/**
 * Registers SeedgenLOD's near/far sun-shadow clipmap samplers onto Iris deferred/composite
 * passes and resets per-pipeline shadow hook flags cleanly when a shaderpack pipeline initializes.
 */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.samplers.IrisSamplers", remap = false)
public final class IrisSamplersMixin {
    @Inject(method = "addRenderTargetSamplers", at = @At("RETURN"), require = 0)
    private static void seedgenlod$registerCompositeSunShadowSamplers(
            @Coerce Object samplerHolder,
            Supplier<?> flipped,
            @Coerce Object renderTargets,
            boolean isShadowPass,
            @Coerce Object pipeline,
            CallbackInfo ci
    ) {
        IrisCompat.onCompositeSamplerSetup(samplerHolder, isShadowPass, pipeline);
    }
}

