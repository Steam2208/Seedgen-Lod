package dev.seedgenlod.compat.iris.mixin;

import dev.seedgenlod.compat.iris.IrisCompat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Exposes SeedgenLOD's sun-shadow clipmap uniforms cleanly via Iris's DynamicUniformHolder.
 * Programs that do not declare these uniforms incur zero GL calls or overhead.
 */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.uniforms.CommonUniforms", remap = false)
public final class IrisCommonUniformsMixin {
    @Inject(method = "addDynamicUniforms", at = @At("RETURN"), require = 0)
    private static void seedgenlod$registerSunShadowUniforms(
            @Coerce Object dynamicUniformHolder,
            @Coerce Object fogMode,
            CallbackInfo ci
    ) {
        IrisCompat.registerSeedgenShadowUniforms(dynamicUniformHolder);
    }
}
