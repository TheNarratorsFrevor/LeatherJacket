package me.cortex.nvidium.mixin.sodium;

import me.cortex.nvidium.config.ConfigGuiBuilder;
import me.jellysquid.mods.sodium.client.gui.SodiumOptionsGUI;
import me.jellysquid.mods.sodium.client.gui.options.*;
import net.minecraft.client.gui.screen.Screen;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.*;

@Mixin(value = SodiumOptionsGUI.class, remap = false)
public class MixinSodiumOptionsGUI {
    @Shadow @Final private List<OptionPage> pages;

    @Inject(method = "<init>", at = @At(value = "INVOKE", target = "Ljava/util/List;add(Ljava/lang/Object;)Z", ordinal = 3, shift = At.Shift.AFTER))
    private void addNvidiumOptions(Screen prevScreen, CallbackInfo ci) {
        ConfigGuiBuilder.addNvidiumGui(pages);
    }

    //No applyChanges hook: shader reloads for REQUIRES_SHADER_RELOAD options are triggered by NvidiumConfigStore.save(),
    // which both Sodium's screen and Reese's Sodium Options' replacement screen call (the latter never runs
    // SodiumOptionsGUI.applyChanges). Hooking both would rebuild the programs twice.
}
