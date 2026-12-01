package me.cortex.nvidium.mixin.profile;

import me.cortex.nvidium.util.NvProfiler;
import net.minecraft.client.render.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Profiler only (applied only with -Dnvidium.profile=true). WORLD_END is taken after GameRenderer.renderWorld returns,
 * not at WorldRenderer.render RETURN, so it is guaranteed to be after Iris's composites/final pass.
 */
@Mixin(GameRenderer.class)
public class MixinGameRendererProfile {
    @Inject(method = "render", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/render/GameRenderer;renderWorld(FJLnet/minecraft/client/util/math/MatrixStack;)V", shift = At.Shift.AFTER))
    private void leatherjacket$profWorldEnd(float tickDelta, long startTime, boolean tick, CallbackInfo ci) {
        NvProfiler.mark(NvProfiler.WORLD_END);
    }
}
