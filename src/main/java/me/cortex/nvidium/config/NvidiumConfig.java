package me.cortex.nvidium.config;

import com.google.gson.FieldNamingPolicy;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.iris.IrisMode;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.lang.reflect.Modifier;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

public class NvidiumConfig {
    //The options
    public int extra_rd = 100;
    public boolean enable_temporal_coherence = true;
    public int max_geometry_memory = 2048;
    public boolean automatic_memory = true;

    public boolean async_bfs = true;

    public int region_keep_distance = 32;

    public TranslucencySortingLevel translucency_sorting_level = TranslucencySortingLevel.QUADS;

    public StatisticsLoggingLevel statistics_level = StatisticsLoggingLevel.NONE;

    //---- Shaderpack (Iris mode) performance options. Read live every frame unless noted. ----
    //Safe (no visual change):
    /** Per-section Iris shadow frustum cull (same test Sodium+Iris uses). Runtime flag in the shadow cull block. */
    public boolean shadow_section_cull = true;
    /** Solid quads via the Iris SOLID program (no injected alpha discard), gbuffer and shadow. Live: latched per pass,
     *  the partner program is built lazily on first use. Auto-skipped per pack when the patched solid FS has discard/gl_FragDepth. */
    public boolean iris_split_solid = true;
    /** Per-pass glGetError drains in Iris mode. Off: only a heartbeat check every ~256 frames. */
    public boolean debug_gl_errors = false;
    //Opt-in (may change how shadows look):
    /** Light-space XY clip of shadow sections against the pack's shadow square. */
    public boolean shadow_clip_xy = false;
    /** Slack factor for shadow_clip_xy (1.0 = exact square). */
    public float shadow_clip_slack = 1.10f;
    /** Drop light-facing axis faces in the shadow pass (wave 2). */
    public boolean shadow_light_face_cull = false;
    /** Caps shadow terrain to a camera-centred box of this many chunks; 0 = off. */
    public int shadow_distance_cap = 0;
    /** Light-space occlusion cull of shadow sections (experimental; ShadowOcclusion.java, docs/IRIS_CONTRACTS.md "Shadow occlusion culling"). */
    public boolean shadow_occlusion_cull = false;
    /** Skip shadow sections no light ray can reach through Sodium's section connectivity (experimental; ShadowLightReach.java,
     *  docs/IRIS_CONTRACTS.md "Shadow light-reach culling"). */
    public boolean shadow_light_reach_cull = false;
    /** Depth prepass for gbuffer solid terrain (experimental, opt-in; docs/IRIS_CONTRACTS.md "Depth prepass"). */
    public boolean depth_prepass = false;
    /** Converter: CPU-computed nvd_ModelViewProjectionMatrix for Iris's (iris_ProjectionMatrix * iris_ModelViewMatrix),
     *  plus uniform matrix chain reassociation (A*B)*x -> A*(B*x) in the converted pack VS (plan2 §2.1). Baked into the
     *  programs: toggling rebuilds them (REQUIRES_SHADER_RELOAD). */
    public boolean iris_reassociate_matrices = false;

    public static final float SHADOW_CLIP_SLACK_MIN = 1.0f;
    public static final float SHADOW_CLIP_SLACK_MAX = 2.0f;
    public static final int SHADOW_DISTANCE_CAP_MAX = 32;


    private static final Gson GSON = new GsonBuilder()
            .setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES)
            .setPrettyPrinting()
            //Also exclude static/transient (this call replaces Gson's default STATIC|TRANSIENT exclusion)
            .excludeFieldsWithModifiers(Modifier.PRIVATE, Modifier.STATIC, Modifier.TRANSIENT)
            .create();

    private NvidiumConfig() {}

    /** region_keep_distance as the renderer should use it. In Iris mode it is treated as 32 ("Vanilla"):
     *  shaderpacks linearize depth with the vanilla far plane, so terrain beyond the render distance would break them. */
    public int effectiveRegionKeepDistance() {
        return IrisMode.isActive() ? 32 : this.region_keep_distance;
    }

    /** translucency_sorting_level as the renderer should use it. In Iris mode quad sorting is not available
     *  (the Iris mesh wrapper is vertex-per-thread), so it is clamped to SECTIONS. */
    public TranslucencySortingLevel effectiveTranslucencySorting() {
        if (IrisMode.isActive() && this.translucency_sorting_level.ordinal() > TranslucencySortingLevel.SECTIONS.ordinal()) {
            return TranslucencySortingLevel.SECTIONS;
        }
        return this.translucency_sorting_level;
    }
    /** shadow_distance_cap in blocks, or +inf when off. */
    public float shadowDistanceCapBlocks() {
        int c = this.shadow_distance_cap;
        return c <= 0 ? Float.POSITIVE_INFINITY : c * 16.0f;
    }

    /** Clamps values a hand-edited (or older) config file could get wrong; missing fields keep their defaults. */
    private NvidiumConfig sanitize() {
        if (this.translucency_sorting_level == null) this.translucency_sorting_level = TranslucencySortingLevel.QUADS;
        if (this.statistics_level == null) this.statistics_level = StatisticsLoggingLevel.NONE;
        if (!(this.shadow_clip_slack >= SHADOW_CLIP_SLACK_MIN)) this.shadow_clip_slack = Float.isNaN(this.shadow_clip_slack) ? 1.10f : SHADOW_CLIP_SLACK_MIN;
        if (this.shadow_clip_slack > SHADOW_CLIP_SLACK_MAX) this.shadow_clip_slack = SHADOW_CLIP_SLACK_MAX;
        this.shadow_distance_cap = Math.max(0, Math.min(SHADOW_DISTANCE_CAP_MAX, this.shadow_distance_cap));
        return this;
    }

    public static NvidiumConfig loadOrCreate() {
        var path = getConfigPath();
        if (Files.exists(path)) {
            try (Reader reader = Files.newBufferedReader(path)) {
                NvidiumConfig cfg = GSON.fromJson(reader, NvidiumConfig.class);
                if (cfg != null) {
                    return cfg.sanitize();
                }
                Nvidium.LOGGER.warn("Config file is empty, using defaults");
            } catch (IOException | RuntimeException e) {//RuntimeException: JsonSyntaxException etc., never crash on a bad file
                Nvidium.LOGGER.error("Could not parse config, using defaults", e);
            }
        }
        return new NvidiumConfig();
    }

    public void save() {
        this.sanitize();
        Path path = getConfigPath();
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        try {
            Files.writeString(tmp, GSON.toJson(this));
            try {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            Nvidium.LOGGER.error("Failed to write config file", e);
        }
    }

    private static Path getConfigPath() {
        return FabricLoader.getInstance()
                .getConfigDir()
                .resolve("leatherjacket-config.json");
    }
}
