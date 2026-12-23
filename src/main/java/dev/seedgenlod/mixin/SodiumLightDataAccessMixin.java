package dev.seedgenlod.mixin;

import dev.seedgenlod.lod.FloatingIslandSkyLight;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Lifts sky-light readouts strictly for open-air space beneath confirmed floating islands
 * during Sodium chunk meshing so shaderpacks (e.g. Complementary) do not render surface grass
 * beneath islands as pitch-black caves. Real enclosed caves remain completely unaffected.
 */
@Pseudo
@Mixin(targets = "net.caffeinemc.mods.sodium.client.model.light.data.LightDataAccess", remap = false)
public abstract class SodiumLightDataAccessMixin {
    private static final int SEEDGEN_SL_MASK = 0xF << 4;
    private static final int SEEDGEN_FO_BIT = 1 << 30;

    @Inject(method = "compute", at = @At("RETURN"), cancellable = true, require = 0)
    private void seedgenlod$liftFloatingIslandSkyLight(int x, int y, int z, CallbackInfoReturnable<Integer> cir) {
        if (FloatingIslandSkyLight.isEmpty()) {
            return;
        }
        int word = cir.getReturnValueI();
        // Skip full opaque interior blocks (FO bit is verified before relying on packed sky light)
        int sl = (word >>> 4) & 0xF;
        if (sl >= 15 || (word & SEEDGEN_FO_BIT) != 0) {
            return;
        }
        int lifted = FloatingIslandSkyLight.liftSkyLight(x, y, z, sl);
        if (lifted != sl) {
            cir.setReturnValue((word & ~SEEDGEN_SL_MASK) | ((lifted & 0xF) << 4));
        }
    }
}
