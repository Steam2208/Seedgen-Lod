package dev.seedgenlod.mixin;

import dev.seedgenlod.compat.dh.mixin.IrisDHCompatInternalMixin;
import dev.seedgenlod.compat.dh.mixin.IrisDHCompatMixin;
import dev.seedgenlod.compat.iris.mixin.IrisCameraUniformsMixin;
import dev.seedgenlod.compat.iris.mixin.IrisCommonUniformsMixin;
import dev.seedgenlod.compat.iris.mixin.IrisCompositeRendererMixin;
import dev.seedgenlod.compat.iris.mixin.IrisSamplersMixin;
import dev.seedgenlod.compat.iris.mixin.IrisSamplersPipelineMixin;
import dev.seedgenlod.compat.iris.mixin.IrisShadowRendererMixin;
import dev.seedgenlod.compat.iris.mixin.IrisSodiumProgramsMixin;
import dev.seedgenlod.compat.iris.mixin.IrisStandardMacrosMixin;

import net.neoforged.fml.loading.FMLLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * Guards optional mod-integration mixins (e.g., Iris fog distance bridging) so they only load when the target mod is present.
 */
public final class SeedgenMixinPlugin implements IMixinConfigPlugin {
    @Override
    public void onLoad(String mixinPackage) {
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (mixinClassName.endsWith("IrisSodiumProgramsMixin")
                || mixinClassName.endsWith("IrisCommonUniformsMixin")
                || mixinClassName.endsWith("IrisSamplersPipelineMixin")) {
            return FMLLoader.getLoadingModList().getModFileById("iris") != null
                    && FMLLoader.getLoadingModList().getModFileById("sodium") != null;
        }
        if (mixinClassName.endsWith("IrisCameraUniformsMixin")
                || mixinClassName.endsWith("IrisCompositeRendererMixin")
                || mixinClassName.endsWith("IrisSamplersMixin")) {
            return FMLLoader.getLoadingModList().getModFileById("iris") != null;
        }
        if (mixinClassName.endsWith("IrisDHCompatMixin")
                || mixinClassName.endsWith("IrisDHCompatInternalMixin")
                || mixinClassName.endsWith("IrisStandardMacrosMixin")
                || mixinClassName.endsWith("IrisShadowRendererMixin")) {
            return FMLLoader.getLoadingModList().getModFileById("iris") != null
                    && FMLLoader.getLoadingModList().getModFileById("distanthorizons") == null;
        }
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }
}

