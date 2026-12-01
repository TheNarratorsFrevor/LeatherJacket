package me.cortex.nvidium.mixin.minecraft;

import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.iris.IrisMode;
import net.minecraft.client.render.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(GameRenderer.class)
public class MixinGameRenderer {
    @Inject(method = "getFarPlaneDistance", at = @At("HEAD"), cancellable = true)
    public void method_32796(CallbackInfoReturnable<Float> cir) {
        //Iris mode: shaderpacks linearize depth with the vanilla far plane (gbufferProjection/far), keep it vanilla
        if (Nvidium.IS_ENABLED && !IrisMode.isActive()) {
            cir.setReturnValue(16 * 512f);
            cir.cancel();
        }
    }
}