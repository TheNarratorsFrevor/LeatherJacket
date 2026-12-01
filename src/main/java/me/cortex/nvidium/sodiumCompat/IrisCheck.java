package me.cortex.nvidium.sodiumCompat;

import me.cortex.nvidium.iris.IrisCompat;
import me.cortex.nvidium.iris.IrisMode;
import net.fabricmc.loader.api.FabricLoader;
import net.irisshaders.iris.api.v0.IrisApi;

//NOTE: every method here that touches an Iris (or me.cortex.nvidium.iris.IrisCompat) class must only be reached
// when IRIS_LOADED is true; the JVM resolves those references lazily so this class itself is always safe to load.
public class IrisCheck {
    public static final boolean IRIS_LOADED = FabricLoader.getInstance().isModLoaded("iris");

    private static boolean checkIrisShaders() {
        return IrisApi.getInstance().isShaderPackInUse();
    }

    /** True when Iris is loaded and a shaderpack pipeline is currently active. */
    public static boolean isShaderPackInUse() {
        return IRIS_LOADED && checkIrisShaders();
    }

    /** Legacy check (pre Iris-compat): true when Nvidium may run, i.e. no shaderpack is in use. No longer used for the gate. */
    @Deprecated
    public static boolean checkIrisShouldDisable() {
        return !(IRIS_LOADED && checkIrisShaders());
    }

    /** True while Iris's shadow renderer is drawing and Nvidium is rendering through Iris programs. */
    public static boolean isIrisShadowPass() {
        return IRIS_LOADED && IrisMode.isActive() && IrisCompat.isShadowPassActive();
    }
}
