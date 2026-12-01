package me.cortex.nvidium.util;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * Mixin plugin of leatherjacket-profile.mixins.json: the profiler hooks are only applied when
 * -Dnvidium.profile=true, so with profiling off not even an (empty) callback runs.
 * Deliberately does not touch NvProfiler (no GL / game classes loaded this early).
 */
public final class ProfilerMixinPlugin implements IMixinConfigPlugin {
    private static final boolean ENABLED = Boolean.getBoolean("nvidium.profile");

    @Override public void onLoad(String mixinPackage) {}
    @Override public String getRefMapperConfig() { return null; }
    @Override public boolean shouldApplyMixin(String targetClassName, String mixinClassName) { return ENABLED; }
    @Override public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
    @Override public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
}
