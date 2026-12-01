package me.cortex.nvidium.mixin.profile;

import com.mojang.blaze3d.systems.RenderSystem;
import me.cortex.nvidium.util.NvProfiler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Profiler only (applied only with -Dnvidium.profile=true): frame boundaries around the buffer swap. */
@Mixin(value = RenderSystem.class, remap = false)
public class MixinRenderSystemProfile {
    @Inject(method = "flipFrame", at = @At("HEAD"), remap = false)
    private static void leatherjacket$profEndFrame(long window, CallbackInfo ci) {
        NvProfiler.endFrame();
    }

    @Inject(method = "flipFrame", at = @At("RETURN"), remap = false)
    private static void leatherjacket$profBeginFrame(long window, CallbackInfo ci) {
        NvProfiler.beginFrame();
    }
}
