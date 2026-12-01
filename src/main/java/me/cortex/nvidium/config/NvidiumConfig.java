package me.cortex.nvidium.config;

import com.google.gson.FieldNamingPolicy;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.iris.IrisMode;
import net.fabricmc.loader.api.FabricLoader;

import java.io.FileReader;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;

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

    //Perf contract fields (owner: D; mirrored here by B so the shadow-cull code compiles standalone, integrator dedupes)
    public boolean shadow_section_cull = true;      // safe: per-section Iris shadow frustum cull
    public boolean iris_split_solid = true;         // safe: solid quads via Iris SOLID program
    public boolean debug_gl_errors = false;         // safe: per-pass glGetError drains only when on
    public boolean shadow_clip_xy = false;          // opt-in: light-space XY clip vs pack shadow square
    public float shadow_clip_slack = 1.10f;
    public boolean shadow_light_face_cull = false;  // opt-in (wave 2)
    public int shadow_distance_cap = 0;             // opt-in: chunks; 0 = off
    public boolean shadow_occlusion_cull = false;   // opt-in experimental (wave 2)
    public boolean depth_prepass = false;           // opt-in experimental (wave 2)


    private static final Gson GSON = new GsonBuilder()
            .setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES)
            .setPrettyPrinting()
            .excludeFieldsWithModifiers(Modifier.PRIVATE)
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
    public static NvidiumConfig loadOrCreate() {
        var path = getConfigPath();
        if (Files.exists(path)) {
            try (FileReader reader = new FileReader(path.toFile())) {
                return GSON.fromJson(reader, NvidiumConfig.class);
            } catch (IOException e) {
                Nvidium.LOGGER.error("Could not parse config", e);
            }
        }
        return new NvidiumConfig();
    }

    public void save() {
        //Unsafe, todo: fixme! needs to be atomic!
        try {
            Files.writeString(getConfigPath(), GSON.toJson(this));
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
