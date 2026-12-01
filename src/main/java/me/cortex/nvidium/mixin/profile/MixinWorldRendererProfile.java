package me.cortex.nvidium.mixin.profile;

import me.cortex.nvidium.util.NvProfiler;
import net.minecraft.client.render.WorldRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Profiler only (applied only with -Dnvidium.profile=true). HEAD of WorldRenderer.render runs before Iris's shadow pass (injected at renderSky). */
@Mixin(WorldRenderer.class)
public class MixinWorldRendererProfile {
    @Inject(method = "render", at = @At("HEAD"))
    private void leatherjacket$profWorldBegin(CallbackInfo ci) {
        NvProfiler.mark(NvProfiler.WORLD_BEGIN);
    }
}
