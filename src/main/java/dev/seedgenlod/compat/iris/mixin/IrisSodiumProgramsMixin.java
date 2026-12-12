package dev.seedgenlod.compat.iris.mixin;

import dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import java.util.Map;

/**
 * Patches Iris's compiled Sodium solid/cutout terrain vertex shaders so real loaded chunks
 * sample SeedgenLOD's mountain sun shadow clipmap inside the G-buffer stage before deferred/TAAU passes.
 */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.pipeline.programs.SodiumPrograms", remap = false)
public final class IrisSodiumProgramsMixin {
    @Unique
    private static final ThreadLocal<String> SEEDGEN_ACTIVE_PASS = new ThreadLocal<>();

    @ModifyArg(
            method = "<init>",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/irisshaders/iris/pipeline/programs/SodiumPrograms;createGlShaders(Ljava/lang/String;Ljava/util/Map;)Ljava/util/Map;"
            ),
            index = 0,
            require = 0
    )
    private String seedgenlod$captureSodiumPassName(String passName) {
        SEEDGEN_ACTIVE_PASS.set(passName);
        return passName;
    }

    @ModifyArg(
            method = "<init>",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/irisshaders/iris/pipeline/programs/SodiumPrograms;createGlShaders(Ljava/lang/String;Ljava/util/Map;)Ljava/util/Map;"
            ),
            index = 1,
            require = 0
    )
    private Map<?, String> seedgenlod$patchSodiumTerrainVertex(Map<?, String> sources) {
        String passName = SEEDGEN_ACTIVE_PASS.get();
        SEEDGEN_ACTIVE_PASS.remove();
        return IrisSodiumShadowPatcher.patchShaderSourceMap(passName, sources);
    }
}

