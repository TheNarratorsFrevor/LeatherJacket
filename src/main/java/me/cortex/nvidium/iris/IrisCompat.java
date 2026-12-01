package me.cortex.nvidium.iris;

import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.sodiumCompat.XhfpRepacker;
import me.jellysquid.mods.sodium.client.render.SodiumWorldRenderer;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.material.Material;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.material.parameters.AlphaCutoffParameter;
import me.jellysquid.mods.sodium.client.render.chunk.vertex.format.ChunkVertexEncoder;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.metadata.version.VersionPredicate;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.compat.sodium.impl.block_context.BlockContextHolder;
import net.irisshaders.iris.compat.sodium.impl.block_context.ContextAwareVertexWriter;
import net.irisshaders.iris.compat.sodium.impl.vertex_format.IrisModelVertexFormats;
import net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings;
import net.irisshaders.iris.shadows.ShadowRenderer;
import net.irisshaders.iris.pipeline.SodiumTerrainPipeline;
import net.irisshaders.iris.pipeline.WorldRenderingPipeline;
import net.minecraft.client.MinecraftClient;
import org.lwjgl.system.MemoryUtil;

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

    // ---- Iris version / XHFP layout gate (port-plan B2) ----

    /** Iris versions whose XHFP layout and Sodium-patched vertex interface this build implements. */
    public static final String SUPPORTED_IRIS = ">=1.7.6 <1.8.0";
    private static final String XHFP_TYPE = "net.irisshaders.iris.compat.sodium.impl.vertex_format.terrain_xhfp.XHFPModelVertexType";
    private static boolean layoutChecked = false;

    /**
     * Verifies (once per session; the Iris jar cannot change at run time) that the running Iris writes the XHFP layout
     * {@link XhfpRepacker} decodes: Iris version in {@link #SUPPORTED_IRIS}, the {@code XHFPModelVertexType} constants
     * (read reflectively, not compile-time inlined) and a round trip of one quad through Iris's real encoder. The verdict
     * is stored with {@link XhfpRepacker#setFormatOk}. Never throws.
     * @return null when the layout is supported, else the reason
     */
    public static synchronized String verifyXhfpLayout() {
        if (layoutChecked) {
            return XhfpRepacker.formatProblem();
        }
        layoutChecked = true;
        String problem;
        try {
            problem = computeLayoutProblem();
        } catch (Throwable t) {
            problem = "the XHFP layout check failed (" + t + ")";
        }
        XhfpRepacker.setFormatOk(problem);
        if (problem == null) {
            Nvidium.LOGGER.info("[LeatherJacket/Iris] Iris {} XHFP vertex layout verified", irisVersion());
        } else {
            Nvidium.LOGGER.error("[LeatherJacket/Iris] Iris {} is not supported by this LeatherJacket build ({}): {}. Shaderpacks will be rendered by Sodium+Iris.",
                    irisVersion(), SUPPORTED_IRIS, problem);
        }
        return problem;
    }

    private static String irisVersion() {
        try {
            return FabricLoader.getInstance().getModContainer("iris").map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("?");
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String computeLayoutProblem() throws Exception {
        var container = FabricLoader.getInstance().getModContainer("iris");
        if (container.isEmpty()) {
            return "Iris mod container not found";
        }
        Version version = container.get().getMetadata().getVersion();
        if (!VersionPredicate.parse(SUPPORTED_IRIS).test(version)) {
            return "Iris " + version.getFriendlyString() + " is outside the supported range " + SUPPORTED_IRIS;
        }

        Class<?> xhfp = Class.forName(XHFP_TYPE, true, IrisCompat.class.getClassLoader());
        int stride = xhfp.getField("STRIDE").getInt(null);
        int posMax = xhfp.getField("POSITION_MAX_VALUE").getInt(null);
        int texMax = xhfp.getField("TEXTURE_MAX_VALUE").getInt(null);
        if (stride != XhfpRepacker.SRC_STRIDE || posMax != XhfpRepacker.POSITION_MAX_VALUE || texMax != XhfpRepacker.TEXTURE_MAX_VALUE) {
            return "XHFPModelVertexType constants changed (STRIDE " + stride + ", POSITION_MAX_VALUE " + posMax
                    + ", TEXTURE_MAX_VALUE " + texMax + ")";
        }
        return roundTripProblem();
    }

    /** Encodes one quad with Iris's own XHFP encoder and checks every field LeatherJacket decodes. */
    private static String roundTripProblem() {
        ChunkVertexEncoder encoder = IrisModelVertexFormats.MODEL_VERTEX_XHFP.getEncoder();
        if (!(encoder instanceof ContextAwareVertexWriter writer)) {
            return "Iris's XHFP encoder is not context aware (" + encoder.getClass().getName() + ")";
        }
        // A cutout-mipped block at section-local (5, 9, 14) of world block (-11, 73, 30), with a slightly overhanging quad
        int lx = 5, ly = 9, lz = 14;
        BlockContextHolder holder = new BlockContextHolder();
        holder.setLocalPos(-16 + lx, 64 + ly, 16 + lz);
        holder.blockId = 1234;
        holder.renderType = -1;
        holder.lightValue = 7;
        holder.ignoreMidBlock = false;
        writer.iris$setContextHolder(holder);

        float[] xyz = {lx - 0.25f, ly + 1.0f, lz + 0.5f, lx + 1.0f, ly + 1.0f, lz + 0.5f,
                lx + 1.0f, ly + 0.0f, lz + 0.75f, lx - 0.25f, ly + 0.0f, lz + 0.75f};
        float[] uv = {0.125f, 0.25f, 0.1875f, 0.25f, 0.1875f, 0.3125f, 0.125f, 0.3125f};
        int[] light = {0x00F000F0, 0x00000000, 0x00800037, 0x00F00008};
        int[] color = {0xFF102030, 0x80FFFFFF, 0x00405060, 0xC0123456};
        ChunkVertexEncoder.Vertex[] quad = ChunkVertexEncoder.Vertex.uninitializedQuad();
        for (int k = 0; k < 4; k++) {
            quad[k].x = xyz[k * 3];
            quad[k].y = xyz[k * 3 + 1];
            quad[k].z = xyz[k * 3 + 2];
            quad[k].u = uv[k * 2];
            quad[k].v = uv[k * 2 + 1];
            quad[k].light = light[k];
            quad[k].color = color[k];
        }
        // Material.bits() is all the encoder reads; no render pass needed (keeps the check free of RenderLayer init)
        var material = new Material(null, AlphaCutoffParameter.ONE_TENTH, true);
        long ptr = MemoryUtil.nmemCalloc(1, XhfpRepacker.SRC_QUAD + 64);
        if (ptr == 0) {
            return "out of memory";
        }
        try {
            long end = encoder.write(ptr, material, quad, 3);
            if (end != ptr + XhfpRepacker.SRC_QUAD) {
                return "Iris's encoder wrote " + (end - ptr) + " bytes for one quad, expected " + XhfpRepacker.SRC_QUAD;
            }
            String p = XhfpRepacker.checkEncodedQuad(ptr, xyz, uv, light, color, material.bits(), (short) 1234, (short) -1, 7);
            if (p != null) {
                return p;
            }
            int q = XhfpRepacker.computeQuadWord(ptr);
            int[] local = {lx, ly, lz};
            for (int a = 0; a < 3; a++) {
                int p0 = XhfpRepacker.recordPosition(XhfpRepacker.decodePosition20(ptr, a));
                if (XhfpRepacker.decodeLocal(q, a, p0) != local[a]) {
                    return "block-local coordinate " + a + " does not survive the repack (midBlock layout changed?)";
                }
            }
            if (((q >>> XhfpRepacker.Q_LIGHT_VALUE_SHIFT) & 15) != 7) {
                return "light value does not survive the repack";
            }
            return null;
        } finally {
            MemoryUtil.nmemFree(ptr);
        }
    }

    /** Compute IrisMode.extendedFormat/separateAo from Iris WorldRenderingSettings. Called at RSM &lt;init&gt; TAIL.
     *  <p>When the extended format is on, the Iris version / XHFP layout gate ({@link #verifyXhfpLayout}) runs first; if
     *  it fails the current pipeline is blacklisted (no reload) and {@link #isCurrentPipelineBlacklisted()} reports true
     *  even without a pipeline, so Nvidium stays off and Sodium+Iris render the pack.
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
        String layout = verifyXhfpLayout();
        if (layout != null) {
            String reason = "Iris " + irisVersion() + " not supported by this LeatherJacket build (needs the Iris "
                    + SUPPORTED_IRIS + " XHFP layout): " + layout;
            if (wrp != null) {
                blacklist(wrp, reason, null, false);
            } else {
                lastReason = reason;
            }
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
        if (layoutChecked && !XhfpRepacker.formatOk()) {
            //This Iris can't be supported at all: a reload would only reach the same verdict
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
        if (IrisMode.extendedFormat && layoutChecked && !XhfpRepacker.formatOk()) {
            return true;//unsupported Iris XHFP layout: every pack is refused
        }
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

    /** The current pack set {@code occlusion.culling=false} (Iris 1.7+). False when there is no pipeline or the query fails. */
    public static boolean shouldDisableOcclusionCulling() {
        WorldRenderingPipeline wrp = currentPipeline();
        if (wrp == null) return false;
        try {
            return wrp.shouldDisableOcclusionCulling();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Port-plan I7: LeatherJacket's GPU section culling (region/section box raster = frustum + occlusion test) must be
     * off for the main terrain when the pack disables either frustum culling ({@code frustum.culling=false}) or occlusion
     * culling ({@code occlusion.culling=false}, Iris 1.7+). Never throws.
     */
    public static boolean shouldDisableTerrainGpuCulling() {
        return shouldDisableFrustumCulling() || shouldDisableOcclusionCulling();
    }

    // ---- block-entity shadows (port-plan B8 / R4) ----

    private static java.lang.reflect.Field beLightsOnlyField, beCountField;
    private static boolean beFieldsResolved, warnedBeFields;

    private static void resolveBeFields() {
        if (beFieldsResolved) return;
        beFieldsResolved = true;
        try {
            //Merged into SodiumWorldRenderer by Iris's shadow_map.MixinSodiumWorldRenderer (private static, not @Unique)
            beLightsOnlyField = SodiumWorldRenderer.class.getDeclaredField("renderLightsOnly");
            beLightsOnlyField.setAccessible(true);
        } catch (Throwable t) {
            beLightsOnlyField = null;
            if (!warnedBeFields) {
                warnedBeFields = true;
                Nvidium.LOGGER.warn("[LeatherJacket/Iris] Could not find Iris's block-entity 'lights only' shadow flag; all block entities cast shadows ({})", t.toString());
            }
        }
        try {
            beCountField = SodiumWorldRenderer.class.getDeclaredField("beList");
            beCountField.setAccessible(true);
        } catch (Throwable t) {
            beCountField = null;
        }
    }

    /** Iris's shadow pass asked for light-emitting block entities only (shadow directive). Fails open (false). Never throws. */
    public static boolean shadowBlockEntitiesLightsOnly() {
        resolveBeFields();
        if (beLightsOnlyField == null) return false;
        try {
            return beLightsOnlyField.getBoolean(null);
        } catch (Throwable t) {
            beLightsOnlyField = null;
            return false;
        }
    }

    /** Reports the number of shadow block entities drawn to Iris's debug counter (best effort). Never throws. */
    public static void setShadowBlockEntityCount(int count) {
        resolveBeFields();
        if (beCountField == null) return;
        try {
            beCountField.setInt(null, count);
        } catch (Throwable t) {
            beCountField = null;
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
