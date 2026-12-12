package dev.seedgenlod.render.mixin;

import com.mojang.blaze3d.shaders.FogShape;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.seedgenlod.Config;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.FogRenderer;
import net.minecraft.world.level.material.FogType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Overrides terrain fog at HEAD of FogRenderer.setupFog (before BCLib/DSurround/vanilla rain fog)
 * so vanilla chunks remain completely clear until the distant LOD horizon.
 */
@Mixin(value = FogRenderer.class, priority = 500)
public final class FogRendererMixin {
    @Inject(method = "setupFog", at = @At("HEAD"), cancellable = true)
    private static void seedgenlod$pushTerrainFog(
            Camera camera,
            FogRenderer.FogMode fogMode,
            float farPlaneDistance,
            boolean isFoggy,
            float partialTick,
            CallbackInfo ci) {
        if (!Config.SPEC.isLoaded() || !Config.SEEDGEN_ENABLED.get() || !Config.PUSH_VANILLA_FOG.get()) {
            return;
        }
        if (fogMode != FogRenderer.FogMode.FOG_TERRAIN) {
            return;
        }
        if (camera.getFluidInCamera() != FogType.NONE) {
            return;
        }
        float lodDistBlocks = Config.LOD_DISTANCE_CHUNKS.get() * 16.0f;
        float near = Math.max(farPlaneDistance, lodDistBlocks * 0.78f);
        float far = Math.max(near + 64.0f, lodDistBlocks * 1.05f);
        RenderSystem.setShaderFogStart(near);
        RenderSystem.setShaderFogEnd(far);
        RenderSystem.setShaderFogShape(FogShape.CYLINDER);
        ci.cancel();
    }
}
