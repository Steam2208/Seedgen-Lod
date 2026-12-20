package dev.seedgenlod.compat.iris.mixin;

import dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Patches Iris's non-Sodium {@code TERRAIN_CUTOUT}/{@code TERRAIN_SOLID} {@code ExtendedShader}
 * sources (used by {@code DhCrossFoliagePass} for LOD0 grass/flowers/models) so forward-lit
 * shaderpacks apply SeedgenLOD's mountain sun-shadow clipmap identically to Sodium and DH terrain.
 */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.pipeline.programs.ShaderCreator", remap = false)
public final class IrisShaderCreatorMixin {
    @Unique
    private static final ThreadLocal<String> SEEDGEN_VANILLA_PASS = new ThreadLocal<>();

    @ModifyArg(
            method = "create",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/irisshaders/iris/pipeline/transform/ShaderPrinter;printProgram(Ljava/lang/String;)Lnet/irisshaders/iris/pipeline/transform/ShaderPrinter$ProgramPrintBuilder;"
            ),
            index = 0,
            require = 0
    )
    private static String seedgenlod$captureVanillaPassName(String passName) {
        SEEDGEN_VANILLA_PASS.set(passName);
        return passName;
    }

    @ModifyArg(
            method = "create",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/irisshaders/iris/pipeline/programs/ShaderCreator$IrisProgramResourceFactory;<init>(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V"
            ),
            index = 1,
            require = 0
    )
    private static String seedgenlod$patchVanillaTerrainVertex(String vertexSource) {
        return IrisSodiumShadowPatcher.patchVanillaTerrainVertexShader(SEEDGEN_VANILLA_PASS.get(), vertexSource);
    }

    @ModifyArg(
            method = "create",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/irisshaders/iris/pipeline/programs/ShaderCreator$IrisProgramResourceFactory;<init>(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V"
            ),
            index = 5,
            require = 0
    )
    private static String seedgenlod$patchVanillaTerrainFragment(String fragmentSource) {
        return IrisSodiumShadowPatcher.patchVanillaTerrainFragmentShader(SEEDGEN_VANILLA_PASS.get(), fragmentSource);
    }

    @Inject(
            method = "create",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/irisshaders/iris/pipeline/programs/ShaderCreator$IrisProgramResourceFactory;<init>(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V",
                    shift = At.Shift.AFTER
            ),
            require = 0
    )
    private static void seedgenlod$clearVanillaPassName(CallbackInfoReturnable<?> cir) {
        SEEDGEN_VANILLA_PASS.remove();
    }
}

