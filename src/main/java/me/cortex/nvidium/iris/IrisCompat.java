package me.cortex.nvidium.iris;

import me.cortex.nvidium.Nvidium;
import net.coderbot.iris.Iris;
import net.coderbot.iris.block_rendering.BlockRenderingSettings;
import net.coderbot.iris.pipeline.ShadowRenderer;
import net.coderbot.iris.pipeline.SodiumTerrainPipeline;
import net.coderbot.iris.pipeline.WorldRenderingPipeline;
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

    /** Compute IrisMode.extendedFormat/separateAo from Iris BlockRenderingSettings. Called at RSM &lt;init&gt; TAIL.
     *  <p>Additionally, when Nvidium can run and the extended format is on and an Iris pipeline already exists, the pack
     *  is validated eagerly (programs built through {@link IrisTerrainPrograms#current()}). If that fails the pipeline is
     *  blacklisted WITHOUT scheduling a reload, so the caller must evaluate {@link #isCurrentPipelineBlacklisted()}
     *  AFTER calling this method. */
    public static void updateModeAtInit() {
        boolean ext = false, sepAo = false;
        try {
            ext = BlockRenderingSettings.INSTANCE.shouldUseExtendedVertexFormat();
            sepAo = BlockRenderingSettings.INSTANCE.shouldUseSeparateAo();
        } catch (Throwable t) {
            Nvidium.LOGGER.error("[Nvidium/Iris] Failed to query Iris BlockRenderingSettings, assuming vanilla format", t);
        }
        IrisMode.extendedFormat = ext;
        IrisMode.separateAo = sepAo;

        if (!ext || !Nvidium.IS_COMPATIBLE || Nvidium.FORCE_DISABLE) {
            return;
        }
        WorldRenderingPipeline wrp = currentPipeline();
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

    /** True when the current Iris pipeline was blacklisted (Nvidium must disable itself for it). */
    public static boolean isCurrentPipelineBlacklisted() {
        WorldRenderingPipeline wrp = currentPipeline();
        return wrp != null && BLACKLISTED.contains(wrp);
    }

    /** Blacklist the current pipeline, log + dump debug info, show reason in GUI, and schedule a world renderer reload
     *  (MinecraftClient.execute(worldRenderer::reload)) so Nvidium falls back to Sodium+Iris. Safe to call repeatedly. */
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
            try {
                MinecraftClient mc = MinecraftClient.getInstance();
                mc.execute(() -> {
                    try {
                        if (mc.worldRenderer != null) {
                            mc.worldRenderer.reload();
                        }
                    } catch (Throwable t) {
                        Nvidium.LOGGER.error("[Nvidium/Iris] World renderer reload after blacklist failed", t);
                    }
                });
            } catch (Throwable t) {
                Nvidium.LOGGER.error("[Nvidium/Iris] Failed to schedule world renderer reload", t);
            }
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
