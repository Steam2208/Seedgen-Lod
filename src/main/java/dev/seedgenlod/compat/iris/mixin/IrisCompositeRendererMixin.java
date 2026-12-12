package dev.seedgenlod.compat.iris.mixin;

import dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * Intercepts Iris's {@code CompositeRenderer} fragment shader compilation to gate surface-lighting
 * shadowmap lookups (e.g. Photon {@code deferred4}, Bliss {@code deferred}/{@code composite}/{@code composite1})
 * inside {@code shadowDistance} using {@link IrisSodiumShadowPatcher}.
 */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.pipeline.CompositeRenderer", remap = false)
public final class IrisCompositeRendererMixin {
    @Unique
    private static final ThreadLocal<String> SEEDGEN_COMPOSITE_PASS = new ThreadLocal<>();

    @ModifyArg(
            method = "createProgram",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/irisshaders/iris/gl/program/ProgramBuilder;begin(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Lcom/google/common/collect/ImmutableSet;)Lnet/irisshaders/iris/gl/program/ProgramBuilder;"
            ),
            index = 0,
            require = 0
    )
    private String seedgenlod$captureCompositePassName(String passName) {
        SEEDGEN_COMPOSITE_PASS.set(passName);
        return passName;
    }

    @ModifyArg(
            method = "createProgram",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/irisshaders/iris/gl/program/ProgramBuilder;begin(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Lcom/google/common/collect/ImmutableSet;)Lnet/irisshaders/iris/gl/program/ProgramBuilder;"
            ),
            index = 3,
            require = 0
    )
    private String seedgenlod$patchCompositeFragment(String fragmentSource) {
        String passName = SEEDGEN_COMPOSITE_PASS.get();
        SEEDGEN_COMPOSITE_PASS.remove();
        return IrisSodiumShadowPatcher.patchCompositeFragmentShader(passName, fragmentSource);
    }
}

