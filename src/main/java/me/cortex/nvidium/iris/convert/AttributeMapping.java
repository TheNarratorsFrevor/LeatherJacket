package me.cortex.nvidium.iris.convert;

import java.util.Map;

/**
 * Canonical {@code vec4} source expression for every vertex attribute Iris binds for Sodium terrain
 * (IrisChunkShaderBindingPoints + Sodium's own a_* inputs). The declared pack type is produced by a GLSL constructor
 * {@code T(canonical)}, which truncates / converts exactly like the GL attribute fetch would for missing components
 * (canonical vec4s carry the GL defaults (0,0,0,1) in unused components).
 */
public final class AttributeMapping {
    /** Expression used for any attribute we don't know: GL's default for an unbound generic attribute. */
    public static final String UNKNOWN = "vec4(0.0, 0.0, 0.0, 1.0)";

    private static final Map<String, String> CANONICAL = Map.ofEntries(
            Map.entry("iris_Normal", "nvd_attr_iris_Normal"),
            Map.entry("at_tangent", "nvd_attr_at_tangent"),
            Map.entry("mc_midTexCoord", "nvd_attr_mc_midTexCoord"),
            Map.entry("mc_Entity", "nvd_attr_mc_Entity"),
            Map.entry("at_midBlock", "nvd_attr_at_midBlock"),
            // Sodium inputs (Iris 1.7.6 SodiumTransformer.injectVertInit). Only Iris's _vert_init() (which the converter
            // replaces) and its helpers (_get_texcoord, _get_texcoord_bias, _deinterleave_u20x3, dead after the
            // replacement) read them; they are fed values for completeness, never with an "unknown attribute" warning.
            Map.entry("a_Color", "nvd_in_color"),
            Map.entry("a_Position", "vec4(0.0)"),
            Map.entry("a_TexCoord", "vec4(0.0)"),
            Map.entry("a_LightAndData", "vec4(vec2(nvd_in_light), 0.0, 0.0)"),
            // Iris 1.6 names, only seen in Iris's stale built-in default terrain shader (pack without any gbuffers program)
            Map.entry("a_LightCoord", "vec4(vec2(nvd_in_light), 0.0, 1.0)"),
            Map.entry("a_PosId", "vec4(0.0)")
    );

    /** @return canonical vec4 expression, or null if the attribute is unknown. */
    public static String canonical(String attributeName) {
        return CANONICAL.get(attributeName);
    }

    private AttributeMapping() {}
}
