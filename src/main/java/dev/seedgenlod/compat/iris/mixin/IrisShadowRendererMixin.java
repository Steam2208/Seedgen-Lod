package dev.seedgenlod.compat.iris.mixin;

import dev.seedgenlod.render.vanilla.LodRenderer;
import dev.seedgenlod.compat.dh.SeedgenDhCompatBridge;
import net.minecraft.client.Camera;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Draws SeedgenLOD opaque terrain into Iris's {@code dh_shadow} framebuffer during Iris's shadow
 * pass whenever the active shaderpack supports DH shadowmap rendering (e.g. Bliss).
 */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.shadows.ShadowRenderer", remap = false)
public final class IrisShadowRendererMixin {
    @Shadow
    public static Matrix4f PROJECTION;

    @Shadow
    public static Matrix4f MODELVIEW;

    @Inject(
            method = "renderShadows",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/irisshaders/iris/gl/IrisRenderSystem;restorePlayerProjection()V"
            ),
            require = 0
    )
    private void seedgenlod$renderDhShadowPass(
            @Coerce Object levelRenderer,
            Camera camera,
            CallbackInfo ci
    ) {
        if (camera != null) {
            LodRenderer active = LodRenderer.getActiveInstance();
            if (active != null) {
                active.renderDhShadowPassIfActive(PROJECTION, MODELVIEW, camera.getPosition());
            } else {
                SeedgenDhCompatBridge.renderShadowPassIfActive(PROJECTION, MODELVIEW, camera.getPosition());
            }
        }
    }
}

