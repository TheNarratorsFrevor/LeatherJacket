package me.cortex.nvidium.iris;

/** CONTRACT (owner: Iris glue agent D). Only call when IrisCheck.IRIS_LOADED. */
public final class IrisCompat {
    /** Compute IrisMode.extendedFormat/separateAo from Iris BlockRenderingSettings. Called at RSM &lt;init&gt; TAIL. */
    public static void updateModeAtInit() {}
    /** True when the current Iris pipeline was blacklisted (Nvidium must disable itself for it). */
    public static boolean isCurrentPipelineBlacklisted() { return false; }
    /** Blacklist the current pipeline, log + dump debug info, show reason in GUI, and schedule a world renderer reload
     *  (MinecraftClient.execute(worldRenderer::reload)) so Nvidium falls back to Sodium+Iris. Safe to call repeatedly. */
    public static void blacklistCurrent(String reason, Throwable cause) {}
    /** Last blacklist reason, or null. */
    public static String lastBlacklistReason() { return null; }
    /** True while Iris's ShadowRenderer is rendering (ShadowRenderer.ACTIVE). */
    public static boolean isShadowPassActive() { return false; }
    /** Iris pipeline wants shadows (SodiumTerrainPipeline.hasShadowPass()). */
    public static boolean hasShadowPass() { return false; }
    private IrisCompat() {}
}
