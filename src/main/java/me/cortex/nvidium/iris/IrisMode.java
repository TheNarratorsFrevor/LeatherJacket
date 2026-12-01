package me.cortex.nvidium.iris;

import me.cortex.nvidium.Nvidium;

/** CONTRACT (frozen). Plain static state; safe to touch without Iris on the classpath. */
public final class IrisMode {
    /** True when Sodium's chunk builder emits Iris's 40-byte XHFP vertex format. Set at RSM &lt;init&gt; TAIL. */
    public static volatile boolean extendedFormat = false;
    /** Iris BlockRenderingSettings.shouldUseSeparateAo() at RSM init. */
    public static volatile boolean separateAo = false;

    /** Nvidium is running AND rendering through Iris shaderpack programs. */
    public static boolean isActive() {
        return Nvidium.IS_ENABLED && extendedFormat;
    }
    private IrisMode() {}
}
