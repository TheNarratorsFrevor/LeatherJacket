package me.cortex.nvidium.iris;

import me.cortex.nvidium.Nvidium;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings;
import net.irisshaders.iris.shadows.ShadowRenderer;
import net.irisshaders.iris.pipeline.SodiumTerrainPipeline;
import net.irisshaders.iris.pipeline.WorldRenderingPipeline;
import net.minecraft.client.MinecraftClient;

import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

/** CONTRACT (owner: Iris glue agent D). Only call when IrisCheck.IRIS_LOADED. */
public final class IrisCompat {
    // Pipelines (weakly held, identity semantics: WorldRenderingPipeline does not override equals/hashCode) Nvidium refuses.
    private static final Set<WorldRenderingPipeline> BLACKLISTED = Collections.newSetFromMap(new WeakHashMap<>());
    // Pipelines for which a world-renderer reload has already been scheduled (so repeated calls don't spam reloads).
    private static final Set<WorldRenderingPipeline> RELOAD_SCHEDULED = Collections.newSetFromMap(new WeakHashMap<>());
    private static volatile String lastReason = null;
    // The Iris pipeline that was current when the current RSM decided whether Nvidium is enabled (identity, weakly held).
    private static java.lang.ref.WeakReference<WorldRenderingPipeline> initPipeline = new java.lang.ref.WeakReference<>(null);

    /** Compute IrisMode.extendedFormat/separateAo from Iris WorldRenderingSettings. Called at RSM &lt;init&gt; TAIL.
     *  <p>Additionally, when Nvidium can run and the extended format is on and an Iris pipeline already exists, the pack
     *  is validated eagerly (programs built through {@link IrisTerrainPrograms#current()}). If that fails the pipeline is
     *  blacklisted WITHOUT scheduling a reload, so the caller must evaluate {@link #isCurrentPipelineBlacklisted()}
     *  AFTER calling this method. */
    public static void updateModeAtInit() {
        boolean ext = false, sepAo = false;
        try {
            ext = WorldRenderingSettings.INSTANCE.shouldUseExtendedVertexFormat();
            sepAo = WorldRenderingSettings.INSTANCE.shouldUseSeparateAo();
        } catch (Throwable t) {
            Nvidium.LOGGER.error("[Nvidium/Iris] Failed to query Iris WorldRenderingSettings, assuming vanilla format", t);
        }
        IrisMode.extendedFormat = ext;
        IrisMode.separateAo = sepAo;

        WorldRenderingPipeline wrp = currentPipeline();
        initPipeline = new java.lang.ref.WeakReference<>(wrp);
        if (wrp != null && !BLACKLISTED.contains(wrp)) {
            //The reason shown in the GUI belongs to an earlier pack; don't show it for this one
            lastReason = null;
        }

        if (!ext || !Nvidium.IS_COMPATIBLE || Nvidium.FORCE_DISABLE) {
            return;
        }
        if (wrp == null || BLACKLISTED.contains(wrp)) {
            return;
        }
        try {
            IrisTerrainPrograms.current();
        } catch (UnsupportedPackException e) {
            blacklist(wrp, e.getMessage(), e, false);
        } catch (Throwable t) {
            // Not a pack verdict (e.g. stale pipeline during a transition); the lazy per-frame path will retry.
            Nvidium.LOGGER.warn("[Nvidium/Iris] Eager shaderpack validation failed unexpectedly, will retry at first draw", t);
        }
    }

    /**
     * Called once per renderLayer while Nvidium is disabled for the current RSM. Iris only rebuilds the world renderer
     * on a pack change when the block-rendering settings change, so switching from a blacklisted pack to a supported
     * one with the same settings would otherwise leave Nvidium off until F3+A / a dimension change. When the current
     * pipeline differs from the one the RSM was created for, is not blacklisted and uses the extended vertex format,
     * a world-renderer reload is queued for the next frame (the new RSM then validates the pack eagerly; a failure
     * there blacklists without another reload, so this cannot loop).
     */
    public static void pollPipelineChangeWhileDisabled() {
        if (!Nvidium.IS_COMPATIBLE || Nvidium.FORCE_DISABLE) {
            return;
        }
        WorldRenderingPipeline wrp = currentPipeline();
        if (wrp == null || wrp == initPipeline.get()) {
            return;
        }
        initPipeline = new java.lang.ref.WeakReference<>(wrp);
        if (BLACKLISTED.contains(wrp)) {
            return;
        }
        boolean ext;
        try {
            ext = WorldRenderingSettings.INSTANCE.shouldUseExtendedVertexFormat();
        } catch (Throwable t) {
            return;
        }
        if (!ext) {
            return;
        }
        lastReason = null;
        Nvidium.LOGGER.info("[Nvidium/Iris] Shaderpack changed while Nvidium was disabled; reloading the world renderer to re-enable it");
        scheduleWorldRendererReload();
    }

    /** True when the current Iris pipeline was blacklisted (Nvidium must disable itself for it). */
    public static boolean isCurrentPipelineBlacklisted() {
        WorldRenderingPipeline wrp = currentPipeline();
        return wrp != null && BLACKLISTED.contains(wrp);
    }

    /** Blacklist the current pipeline, log + dump debug info, show reason in GUI, and schedule a world renderer reload
     *  (queued with MinecraftClient.send, runs before the next frame) so Nvidium falls back to Sodium+Iris. Safe to call repeatedly. */
    public static void blacklistCurrent(String reason, Throwable cause) {
        WorldRenderingPipeline wrp = currentPipeline();
        if (wrp == null) {
            lastReason = reason;
            Nvidium.LOGGER.error("[Nvidium/Iris] Shaderpack unsupported ({}), but no Iris pipeline is current; nothing to blacklist", reason, cause);
            return;
        }
        blacklist(wrp, reason, cause, true);
    }

    private static synchronized void blacklist(WorldRenderingPipeline wrp, String reason, Throwable cause, boolean scheduleReload) {
        if (reason == null) reason = cause != null ? String.valueOf(cause) : "unknown reason";
        if (BLACKLISTED.add(wrp)) {
            lastReason = reason;
            Nvidium.LOGGER.error("[Nvidium/Iris] Nvidium disabled for shaderpack '{}': {}. Falling back to Sodium+Iris rendering. Debug output: {}",
                    safePackName(), reason, IrisDebugDump.dir(), cause);
            IrisDebugDump.write("blacklist", "log", "Nvidium disabled for this shaderpack.\nReason: " + reason + "\n\n" + IrisDebugDump.stackTrace(cause));
        }
        if (scheduleReload && RELOAD_SCHEDULED.add(wrp)) {
            scheduleWorldRendererReload();
        }
    }

    /**
     * Queues WorldRenderer.reload() for the next MinecraftClient.runTasks(). Must NOT use mc.execute(): on the render
     * thread outside a task that runs the reload inline, i.e. it would destroy the RSM / NvidiumWorldRenderer while
     * the caller is still in the middle of drawing with it. send() always enqueues.
     */
    private static void scheduleWorldRendererReload() {
        try {
            MinecraftClient mc = MinecraftClient.getInstance();
            mc.send(() -> {
                try {
                    if (mc.worldRenderer != null) {
                        mc.worldRenderer.reload();
                    }
                } catch (Throwable t) {
                    Nvidium.LOGGER.error("[Nvidium/Iris] Deferred world renderer reload failed", t);
                }
            });
        } catch (Throwable t) {
            Nvidium.LOGGER.error("[Nvidium/Iris] Failed to schedule world renderer reload", t);
        }
    }

    /** Last blacklist reason, or null. */
    public static String lastBlacklistReason() { return lastReason; }

    /** True while Iris's ShadowRenderer is rendering (ShadowRenderer.ACTIVE). */
    public static boolean isShadowPassActive() { return ShadowRenderer.ACTIVE; }

    /** Iris pipeline wants shadows (SodiumTerrainPipeline.hasShadowPass()). */
    public static boolean hasShadowPass() {
        SodiumTerrainPipeline stp = currentTerrainPipeline();
        return stp != null && stp.hasShadowPass();
    }

    /** The current pack set {@code frustum.culling=false} in shaders.properties (Iris then swaps in a NonCullingFrustum,
     *  e.g. BSL with WORLD_CURVATURE). False when there is no pipeline or the query fails. */
    public static boolean shouldDisableFrustumCulling() {
        WorldRenderingPipeline wrp = currentPipeline();
        if (wrp == null) return false;
        try {
            return wrp.shouldDisableFrustumCulling();
        } catch (Throwable t) {
            return false;
        }
    }

    static WorldRenderingPipeline currentPipeline() {
        try {
            return Iris.getPipelineManager().getPipelineNullable();
        } catch (Throwable t) {
            return null;
        }
    }

    static SodiumTerrainPipeline currentTerrainPipeline() {
        WorldRenderingPipeline wrp = currentPipeline();
        return wrp == null ? null : wrp.getSodiumTerrainPipeline();
    }

    private static String safePackName() {
        try {
            return Iris.getCurrentPackName();
        } catch (Throwable t) {
            return "?";
        }
    }

    private IrisCompat() {}
}
