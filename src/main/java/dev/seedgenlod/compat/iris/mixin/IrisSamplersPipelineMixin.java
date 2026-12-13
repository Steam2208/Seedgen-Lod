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
 * Registers SeedgenLOD's near/far sun-shadow clipmap samplers onto non-shadow Iris shaders
 * so Sodium terrain G-buffer programs bind them automatically alongside shaderpack textures.
 */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.pipeline.IrisRenderingPipeline", remap = false)
public final class IrisSamplersPipelineMixin {
    @Inject(method = "<init>", at = @At("HEAD"), require = 0)
    private static void seedgenlod$resetShadowHooksOnPipelineInit(
            @Coerce Object programSet,
            CallbackInfo ci
    ) {
        IrisCompat.onPipelineConstructStart();
    }

    @Inject(method = "addGbufferOrShadowSamplers", at = @At("RETURN"), require = 0)
    private void seedgenlod$registerSunShadowSamplers(
            @Coerce Object samplerHolder,
            @Coerce Object imageHolder,
            Supplier<?> flipped,
            boolean isShadowPass,
            boolean hasBlockId,
            boolean hasMidUv,
            boolean hasNormal,
            CallbackInfo ci
    ) {
        if (!isShadowPass) {
            IrisCompat.registerSeedgenShadowSamplers(samplerHolder);
        }
    }
}
