package me.cortex.nvidium.config;

import com.google.common.collect.ImmutableList;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.iris.IrisCompat;
import me.cortex.nvidium.iris.IrisMode;
import me.cortex.nvidium.sodiumCompat.IrisCheck;
import me.cortex.nvidium.sodiumCompat.NvidiumOptionFlags;
import me.jellysquid.mods.sodium.client.gui.options.*;
import me.jellysquid.mods.sodium.client.gui.options.control.ControlValueFormatter;
import me.jellysquid.mods.sodium.client.gui.options.control.CyclingControl;
import me.jellysquid.mods.sodium.client.gui.options.control.SliderControl;
import me.jellysquid.mods.sodium.client.gui.options.control.TickBoxControl;
import net.minecraft.text.Text;

import java.util.ArrayList;
import java.util.List;

public class ConfigGuiBuilder {
    private static final NvidiumConfigStore store = new NvidiumConfigStore();

    private static String blacklistReason() {
        if (!IrisCheck.IRIS_LOADED) {
            return null;
        }
        try {
            return IrisCompat.lastBlacklistReason();
        } catch (Throwable t) {
            return null;
        }
    }
    public static void addNvidiumGui(List<OptionPage> pages) {
        List<OptionGroup> groups = new ArrayList<>();

        groups.add(OptionGroup.createBuilder()
                .add(OptionImpl.createBuilder(boolean.class, store)
                        .setName(Text.literal("Disable nvidium"))
                        .setTooltip(Text.literal("Used to disable nvidium (DOES NOT SAVE, WILL RE-ENABLE AFTER A RE-LAUNCH)"))
                        .setControl(TickBoxControl::new)
                        .setImpact(OptionImpact.HIGH)
                        .setBinding((opts, value) -> Nvidium.FORCE_DISABLE = value, opts -> Nvidium.FORCE_DISABLE)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build()
                ).build());

        if (Nvidium.IS_COMPATIBLE && !Nvidium.IS_ENABLED && !Nvidium.FORCE_DISABLE) {
            String reason = blacklistReason();
            String name = reason != null ? "LeatherJacket disabled: shaderpack unsupported" : "LeatherJacket disabled for the current shaderpack";
            String tooltip = reason != null
                    ? "LeatherJacket cannot render this shaderpack and fell back to Sodium + Iris. Reason: " + reason
                    : "LeatherJacket is disabled for the current shaderpack";
            groups.add(OptionGroup.createBuilder()
                    .add(OptionImpl.createBuilder(boolean.class, store)
                            .setName(Text.literal(name))
                            .setTooltip(Text.literal(tooltip))
                            .setControl(TickBoxControl::new)
                            .setImpact(OptionImpact.VARIES)
                            .setBinding((opts, value) -> {}, opts -> false)
                            .setFlags()
                            .build()
                    ).build());
        }
        groups.add(OptionGroup.createBuilder()
                .add(OptionImpl.createBuilder(int.class, store)
                        .setName(Text.translatable("nvidium.options.region_keep_distance.name"))
                        .setTooltip(Text.translatable("nvidium.options.region_keep_distance.tooltip"))
                        .setControl(option -> new SliderControl(option, 32, 256, 1, x->Text.literal(x==32?"Vanilla":(x==256?"Keep All":x+" chunks"))))
                        .setImpact(OptionImpact.VARIES)
                        //Iris mode treats region_keep_distance as 32 ("Vanilla")
                        .setEnabled(Nvidium.IS_ENABLED && !IrisMode.isActive())
                        .setBinding((opts, value) -> opts.region_keep_distance = value, opts -> opts.region_keep_distance)
                        .setFlags()
                        .build()
                ).add(OptionImpl.createBuilder(boolean.class, store)
                        .setName(Text.translatable("nvidium.options.enable_temporal_coherence.name"))
                        .setTooltip(Text.translatable("nvidium.options.enable_temporal_coherence.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setImpact(OptionImpact.MEDIUM)
                        .setEnabled(Nvidium.IS_ENABLED)
                        .setBinding((opts, value) -> opts.enable_temporal_coherence = value, opts -> opts.enable_temporal_coherence)
                        .setFlags()
                        .build()
                ).add(OptionImpl.createBuilder(boolean.class, store)
                        .setName(Text.translatable("nvidium.options.async_bfs.name"))
                        .setTooltip(Text.translatable("nvidium.options.async_bfs.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setImpact(OptionImpact.HIGH)
                        .setEnabled(Nvidium.IS_ENABLED)
                        .setBinding((opts, value) -> opts.async_bfs = value, opts -> opts.async_bfs)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build()
                ).add(OptionImpl.createBuilder(boolean.class, store)
                        .setName(Text.translatable("nvidium.options.automatic_memory_limit.name"))
                        .setTooltip(Text.translatable("nvidium.options.automatic_memory_limit.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setImpact(OptionImpact.VARIES)
                        .setEnabled(Nvidium.IS_ENABLED)
                        .setBinding((opts, value) -> opts.automatic_memory = value, opts -> opts.automatic_memory)
                        .setFlags()
                        .build())
                .add(OptionImpl.createBuilder(int.class, store)
                        .setName(Text.translatable("nvidium.options.max_gpu_memory.name"))
                        .setTooltip(Text.translatable("nvidium.options.max_gpu_memory.tooltip"))
                        .setControl(option -> new SliderControl(option, 2048, 32768, 512, ControlValueFormatter.translateVariable("nvidium.options.mb")))
                        .setImpact(OptionImpact.VARIES)
                        .setEnabled(Nvidium.IS_ENABLED && !Nvidium.config.automatic_memory)
                        .setBinding((opts, value) -> opts.max_geometry_memory = value, opts -> opts.max_geometry_memory)
                        .setFlags(Nvidium.SUPPORTS_PERSISTENT_SPARSE_ADDRESSABLE_BUFFER?new OptionFlag[0]:new OptionFlag[]{OptionFlag.REQUIRES_RENDERER_RELOAD})
                        .build()
                ).add(OptionImpl.createBuilder(TranslucencySortingLevel.class, store)
                        .setName(Text.translatable("nvidium.options.translucency_sorting.name"))
                        .setTooltip(Text.translatable("nvidium.options.translucency_sorting.tooltip"))
                        .setControl(
                                opts -> new CyclingControl<>(
                                        opts,
                                        TranslucencySortingLevel.class,
                                        new Text[]{
                                                Text.translatable("nvidium.options.translucency_sorting.none"),
                                                Text.translatable("nvidium.options.translucency_sorting.sections"),
                                                Text.translatable("nvidium.options.translucency_sorting.quads")
                                        }
                                )
                        )
                        .setBinding((opts, value) -> opts.translucency_sorting_level = value, opts -> opts.translucency_sorting_level)
                        .setEnabled(Nvidium.IS_ENABLED)
                        .setImpact(OptionImpact.MEDIUM)
                        //Technically, only need to reload when going from NONE->SECTIONS
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build()
                ).add(OptionImpl.createBuilder(StatisticsLoggingLevel.class, store)
                        .setName(Text.translatable("nvidium.options.statistics_level.name"))
                        .setTooltip(Text.translatable("nvidium.options.statistics_level.tooltip"))
                        .setControl(
                                opts -> new CyclingControl<>(
                                        opts,
                                        StatisticsLoggingLevel.class,
                                        new Text[]{
                                                Text.translatable("nvidium.options.statistics_level.none"),
                                                Text.translatable("nvidium.options.statistics_level.frustum"),
                                                Text.translatable("nvidium.options.statistics_level.regions"),
                                                Text.translatable("nvidium.options.statistics_level.sections"),
                                                Text.translatable("nvidium.options.statistics_level.quads")
                                        }
                                )
                        )
                        .setBinding((opts, value) -> opts.statistics_level = value, opts -> opts.statistics_level)
                        .setEnabled(Nvidium.IS_ENABLED)
                        .setImpact(OptionImpact.LOW)
                        .setFlags(NvidiumOptionFlags.REQUIRES_SHADER_RELOAD)
                        .build()
                )
                .build());
        if (Nvidium.IS_COMPATIBLE) {
            pages.add(new OptionPage(Text.translatable("nvidium.options.pages.nvidium"), ImmutableList.copyOf(groups)));
            if (IrisCheck.IRIS_LOADED) {
                pages.add(new OptionPage(Text.translatable("nvidium.options.pages.shader_perf"), buildShaderPerfGroups()));
            }
        }
    }

    //Wave-2 opt-ins: the GUI only enables a toggle once its implementation is merged. Flip to true when it lands
    // (the config field itself always exists and persists).
    static final boolean LIGHT_FACE_CULL_AVAILABLE = true;
    static final boolean SHADOW_OCCLUSION_CULL_AVAILABLE = true;
    static final boolean DEPTH_PREPASS_AVAILABLE = true;

    /** Voxelization guard reason of the current shaderpack (plan2 §1.3), null if inactive / unknown. Never throws. */
    private static String voxelGuardReason() {
        if (!IrisCheck.IRIS_LOADED || !IrisMode.isActive()) {
            return null;
        }
        try {
            return me.cortex.nvidium.iris.IrisTerrainPrograms.currentShadowWritesImages();
        } catch (Throwable t) {
            return null;
        }
    }

    private static OptionImpl<NvidiumConfig, Boolean> tick(String key, OptionImpact impact, boolean available,
                                                           java.util.function.BiConsumer<NvidiumConfig, Boolean> set,
                                                           java.util.function.Function<NvidiumConfig, Boolean> get,
                                                           OptionFlag... flags) {
        return tick(key, impact, available, null, set, get, flags);
    }

    private static OptionImpl<NvidiumConfig, Boolean> tick(String key, OptionImpact impact, boolean available, String guard,
                                                           java.util.function.BiConsumer<NvidiumConfig, Boolean> set,
                                                           java.util.function.Function<NvidiumConfig, Boolean> get,
                                                           OptionFlag... flags) {
        return OptionImpl.createBuilder(boolean.class, store)
                .setName(Text.translatable("nvidium.options." + key + ".name"))
                .setTooltip(tooltip(key, available, guard))
                .setControl(TickBoxControl::new)
                .setImpact(impact)
                .setEnabled(Nvidium.IS_COMPATIBLE && available)
                .setBinding(set, get)
                .setFlags(flags)
                .build();
    }

    private static Text tooltip(String key, boolean available, String guard) {
        Text tooltip = Text.translatable("nvidium.options." + key + ".tooltip");
        if (!available) {
            tooltip = Text.empty().append(tooltip).append("\n\n").append(Text.translatable("nvidium.options.not_available"));
        }
        if (guard != null) {
            tooltip = Text.empty().append(tooltip).append("\n\n").append(Text.translatable("nvidium.options.shadow_voxel_guard.forced_off", guard));
        }
        return tooltip;
    }

    /** Shaderpack (Iris mode) performance options. All read live by the renderer (iris_split_solid is latched per
     *  pass and builds its partner program lazily on first use, so it needs no program rebuild either), except
     *  iris_reassociate_matrices, which is baked into the converted programs and rebuilds them on apply. */
    private static ImmutableList<OptionGroup> buildShaderPerfGroups() {
        //Voxelization guard (plan2 §1.3): the renderer forces these opt-ins off for the current pack (config untouched)
        String guard = voxelGuardReason();
        OptionGroup safe = OptionGroup.createBuilder()
                .add(tick("shadow_section_cull", OptionImpact.MEDIUM, true,
                        (o, v) -> o.shadow_section_cull = v, o -> o.shadow_section_cull))
                .add(tick("iris_split_solid", OptionImpact.MEDIUM, true,
                        (o, v) -> o.iris_split_solid = v, o -> o.iris_split_solid))
                .add(tick("debug_gl_errors", OptionImpact.LOW, true,
                        (o, v) -> o.debug_gl_errors = v, o -> o.debug_gl_errors))
                .build();

        OptionGroup.Builder experimentalB = OptionGroup.createBuilder();
        if (guard != null) {
            experimentalB.add(OptionImpl.createBuilder(boolean.class, store)
                    .setName(Text.translatable("nvidium.options.shadow_voxel_guard.name"))
                    .setTooltip(Text.translatable("nvidium.options.shadow_voxel_guard.tooltip", guard))
                    .setControl(TickBoxControl::new)
                    .setImpact(OptionImpact.VARIES)
                    .setEnabled(false)
                    .setBinding((o, v) -> {}, o -> true)
                    .setFlags()
                    .build());
        }
        OptionGroup experimental = experimentalB
                .add(tick("shadow_clip_xy", OptionImpact.MEDIUM, true, guard,
                        (o, v) -> o.shadow_clip_xy = v, o -> o.shadow_clip_xy))
                .add(OptionImpl.createBuilder(int.class, store)
                        .setName(Text.translatable("nvidium.options.shadow_clip_slack.name"))
                        .setTooltip(Text.translatable("nvidium.options.shadow_clip_slack.tooltip"))
                        .setControl(option -> new SliderControl(option,
                                Math.round(NvidiumConfig.SHADOW_CLIP_SLACK_MIN * 100), Math.round(NvidiumConfig.SHADOW_CLIP_SLACK_MAX * 100), 5,
                                x -> Text.literal(String.format(java.util.Locale.ROOT, "%.2fx", x / 100.0f))))
                        .setImpact(OptionImpact.LOW)
                        .setEnabled(Nvidium.IS_COMPATIBLE)
                        .setBinding((o, v) -> o.shadow_clip_slack = v / 100.0f, o -> Math.round(o.shadow_clip_slack * 100.0f))
                        .setFlags()
                        .build())
                .add(OptionImpl.createBuilder(int.class, store)
                        .setName(Text.translatable("nvidium.options.shadow_distance_cap.name"))
                        .setTooltip(tooltip("shadow_distance_cap", true, guard))
                        .setControl(option -> new SliderControl(option, 0, NvidiumConfig.SHADOW_DISTANCE_CAP_MAX, 1,
                                x -> x == 0 ? Text.translatable("nvidium.options.off") : Text.translatable("nvidium.options.chunks", x)))
                        .setImpact(OptionImpact.HIGH)
                        .setEnabled(Nvidium.IS_COMPATIBLE)
                        .setBinding((o, v) -> o.shadow_distance_cap = v, o -> o.shadow_distance_cap)
                        .setFlags()
                        .build())
                .add(tick("shadow_light_face_cull", OptionImpact.MEDIUM, LIGHT_FACE_CULL_AVAILABLE, guard,
                        (o, v) -> o.shadow_light_face_cull = v, o -> o.shadow_light_face_cull))
                .add(tick("shadow_occlusion_cull", OptionImpact.HIGH, SHADOW_OCCLUSION_CULL_AVAILABLE, guard,
                        (o, v) -> o.shadow_occlusion_cull = v, o -> o.shadow_occlusion_cull))
                .add(tick("shadow_light_reach_cull", OptionImpact.MEDIUM, true, guard,
                        (o, v) -> o.shadow_light_reach_cull = v, o -> o.shadow_light_reach_cull))
                .add(tick("depth_prepass", OptionImpact.VARIES, DEPTH_PREPASS_AVAILABLE,
                        (o, v) -> o.depth_prepass = v, o -> o.depth_prepass))
                //Baked into the converted pack VS: rebuild the Iris programs on apply (reloadShaders -> deleteAll)
                .add(tick("iris_reassociate_matrices", OptionImpact.LOW, true,
                        (o, v) -> o.iris_reassociate_matrices = v, o -> o.iris_reassociate_matrices,
                        NvidiumOptionFlags.REQUIRES_SHADER_RELOAD == null ? new OptionFlag[0]
                                : new OptionFlag[]{NvidiumOptionFlags.REQUIRES_SHADER_RELOAD}))
                .build();

        return ImmutableList.of(safe, experimental);
    }
}
