package dev.seedgenlod.compat.iris.mixin;

import com.google.common.collect.ImmutableList;
import dev.seedgenlod.compat.dh.SeedgenDhCompatBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Exposes {@code #define DISTANT_HORIZONS} in Iris shaderpack environment macros when
 * Distant Horizons is absent so packs enable DH programs, projections, and depth samplers.
 */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.gl.shader.StandardMacros", remap = false)
public final class IrisStandardMacrosMixin {
    @Inject(method = "createStandardEnvironmentDefines", at = @At("RETURN"), cancellable = true, require = 0)
    private static void seedgenlod$appendDistantHorizonsDefine(CallbackInfoReturnable<ImmutableList<Object>> cir) {
        if (!SeedgenDhCompatBridge.shouldDefineDistantHorizonsMacro()) {
            return;
        }
        ImmutableList<Object> current = cir.getReturnValue();
        if (current == null) {
            return;
        }
        Object dhPair = SeedgenDhCompatBridge.createMacroStringPair("DISTANT_HORIZONS", "");
        if (dhPair == null) {
            return;
        }
        for (Object existing : current) {
            if (dhPair.equals(existing)) {
                return;
            }
        }
        ImmutableList.Builder<Object> extended = ImmutableList.builderWithExpectedSize(current.size() + 1);
        extended.addAll(current);
        extended.add(dhPair);
        cir.setReturnValue(extended.build());
    }
}

