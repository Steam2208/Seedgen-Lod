package dev.seedgenlod.compat.dh.mixin;

import dev.seedgenlod.compat.common.ConditionalMixinPlugin;
import net.neoforged.fml.loading.FMLLoader;

/** Applies the built-in DH-compat mixins only with Iris present and the real Distant Horizons absent. */
public final class DhMixinPlugin extends ConditionalMixinPlugin {
    @Override
    protected boolean shouldApply(String name) {
        return FMLLoader.getLoadingModList().getModFileById("iris") != null
                && FMLLoader.getLoadingModList().getModFileById("distanthorizons") == null;
    }
}