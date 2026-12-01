package me.cortex.nvidium.mixin.minecraft;

import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.iris.IrisMode;
import net.minecraft.client.render.BackgroundRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;

@Mixin(BackgroundRenderer.class)

public class MixinBackgroundRenderer {
    @ModifyConstant(method = "applyFog", constant = @Constant(floatValue = 192.0F))
    private static float changeFog(float fog) {
        //Iris mode: the pack owns fog, keep vanilla values
        if (Nvidium.IS_ENABLED && !IrisMode.isActive()) {
            return 9999999f;
        } else {
            return fog;
        }
    }
}
