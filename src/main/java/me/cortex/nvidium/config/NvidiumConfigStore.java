package me.cortex.nvidium.config;

import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.NvidiumWorldRenderer;
import me.cortex.nvidium.mixin.sodium.SodiumWorldRendererAccessor;
import me.cortex.nvidium.sodiumCompat.INvidiumWorldRendererGetter;
import me.jellysquid.mods.sodium.client.gui.options.storage.OptionStorage;
import me.jellysquid.mods.sodium.client.render.SodiumWorldRenderer;
import net.minecraft.client.MinecraftClient;

import java.util.Objects;

public class NvidiumConfigStore implements OptionStorage<NvidiumConfig> {
    private final NvidiumConfig config;

    /**
     * The shader-affecting options (every option built with NvidiumOptionFlags.REQUIRES_SHADER_RELOAD) as of the last
     * shader build. Reese's Sodium Options replaces SodiumOptionsGUI with its own screen whose applyChanges never handles
     * custom option flags, but both screens call {@link #save()} on dirty storages, so the reload is triggered here.
     */
    private Object shaderOptionsSnapshot;

    public NvidiumConfigStore() {
        config = Nvidium.config;
        shaderOptionsSnapshot = shaderOptions(config);
    }

    @Override
    public NvidiumConfig getData() {
        return config;
    }

    @Override
    public void save() {
        config.save();
        Object now = shaderOptions(config);
        if (!Objects.equals(now, shaderOptionsSnapshot)) {
            shaderOptionsSnapshot = now;
            reloadShaders();
        }
    }

    /** Keep in sync with the REQUIRES_SHADER_RELOAD options in ConfigGuiBuilder. */
    private static Object shaderOptions(NvidiumConfig c) {
        return java.util.List.of(c.statistics_level, c.iris_reassociate_matrices);
    }

    /** Rebuilds the LeatherJacket (and Iris-mode) terrain programs of the live world renderer; no-op outside a world. */
    private static void reloadShaders() {
        try {
            if (MinecraftClient.getInstance().world == null) {
                return;
            }
            SodiumWorldRenderer swr = SodiumWorldRenderer.instanceNullable();
            if (swr == null) {
                return;
            }
            var rsm = ((SodiumWorldRendererAccessor) swr).getRenderSectionManager();
            if (rsm == null) {
                return;
            }
            NvidiumWorldRenderer renderer = ((INvidiumWorldRendererGetter) rsm).getRenderer();
            if (renderer != null) {
                renderer.reloadShaders();
            }
        } catch (Throwable t) {
            Nvidium.LOGGER.error("LeatherJacket: failed to reload shaders after an options change", t);
        }
    }
}
