package dev.seedgenlod.render.mixin;

import dev.seedgenlod.compat.iris.IrisLodRenderer;

import dev.seedgenlod.compat.iris.IrisLodRenderer;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Extends Minecraft's projection far plane while Iris shaders + SeedgenLOD are active so
 * depthtex0/depthtex1 retain linear 1:1 world meters past vanilla render distance (fixing
 * shader cloud occlusion, water depth unprojection, and border fog uniformity).
 */
@Mixin(GameRenderer.class)
public class GameRendererDepthMixin {
    @Inject(method = "getDepthFar", at = @At("RETURN"), cancellable = true)
    private void seedgenlod$extendShaderDepthFar(CallbackInfoReturnable<Float> cir) {
        float vanillaDepthFar = cir.getReturnValueF();
        float extended = IrisLodRenderer.computeExtendedShaderDepthFar(vanillaDepthFar);
        if (extended > vanillaDepthFar) {
            cir.setReturnValue(extended);
        }
    }
}

