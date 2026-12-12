package dev.seedgenlod.compat.iris.mixin;

import dev.seedgenlod.compat.common.ConditionalMixinPlugin;
import net.neoforged.fml.loading.FMLLoader;

/** Applies Iris mixins only when Iris (and, for Sodium hooks, Sodium) is installed. */
public final class IrisMixinPlugin extends ConditionalMixinPlugin {
    @Override
    protected boolean shouldApply(String name) {
        boolean iris = FMLLoader.getLoadingModList().getModFileById("iris") != null;
        if (name.equals("IrisSodiumProgramsMixin")
                || name.equals("IrisCommonUniformsMixin")
                || name.equals("IrisSamplersPipelineMixin")) {
            return iris && FMLLoader.getLoadingModList().getModFileById("sodium") != null;
        }
        return iris;
    }
}