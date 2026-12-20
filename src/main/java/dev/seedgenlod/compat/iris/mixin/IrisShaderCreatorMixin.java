package dev.seedgenlod.compat.iris.mixin;

import dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.ModifyArgs;
import org.spongepowered.asm.mixin.injection.invoke.arg.Args;

/**
 * Patches Iris's non-Sodium {@code TERRAIN_CUTOUT}/{@code TERRAIN_SOLID} {@code ExtendedShader}
 * sources (used by {@code DhCrossFoliagePass} and {@code IrisLodRenderer}) so forward-lit
 * shaderpacks apply SeedgenLOD's mountain sun-shadow clipmap in the fragment shader identically
 * to {@code dh_terrain}, while skipping deferred shaderpacks cleanly.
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

    @ModifyArgs(
            method = "create",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/irisshaders/iris/pipeline/programs/ShaderCreator$IrisProgramResourceFactory;<init>(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V"
            ),
            require = 0
    )
    private static void seedgenlod$patchVanillaTerrainShaders(Args args) {
        String passName = SEEDGEN_VANILLA_PASS.get();
        SEEDGEN_VANILLA_PASS.remove();
        if (passName == null) {
            return;
        }
        String vertSrc = args.get(1);
        String fragSrc = args.get(5);
        String[] patched = IrisSodiumShadowPatcher.patchVanillaTerrainShaders(passName, vertSrc, fragSrc);
        if (patched[0] != vertSrc) {
            args.set(1, patched[0]);
        }
        if (patched[1] != fragSrc) {
            args.set(5, patched[1]);
        }
    }
}

