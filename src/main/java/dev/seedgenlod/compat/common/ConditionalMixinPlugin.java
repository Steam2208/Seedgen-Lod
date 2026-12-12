package dev.seedgenlod.compat.common;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/** Boilerplate for per-mod mixin plugins: subclasses only decide which mixins apply. */
public abstract class ConditionalMixinPlugin implements IMixinConfigPlugin {
    /** @param mixinSimpleName simple class name of the mixin, e.g. "IrisSamplersMixin" */
    protected abstract boolean shouldApply(String mixinSimpleName);

    @Override
    public final boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return shouldApply(mixinClassName.substring(mixinClassName.lastIndexOf('.') + 1));
    }

    @Override
    public void onLoad(String mixinPackage) {
    }

    @Override
    public String getRefMapperConfig() {
        return null;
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