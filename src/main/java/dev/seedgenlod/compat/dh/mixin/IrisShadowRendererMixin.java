package dev.seedgenlod.compat.dh.mixin;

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
 * Draws SeedgenLOD opaque terrain into Iris's {@code shadowtex0} before {@code copyPreTranslucentDepth}
 * so both {@code shadowtex0} and {@code shadowtex1} include near-ring LODs seamlessly up to {@code shadowDistance}.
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
                    target = "Lnet/irisshaders/iris/shadows/ShadowRenderer;copyPreTranslucentDepth(Lnet/irisshaders/iris/mixin/LevelRendererAccessor;)V"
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

