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

    private static final Map<String, String> CANONICAL = Map.of(
            "iris_Normal", "nvd_attr_iris_Normal",
            "at_tangent", "nvd_attr_at_tangent",
            "mc_midTexCoord", "nvd_attr_mc_midTexCoord",
            "mc_Entity", "nvd_attr_mc_Entity",
            "at_midBlock", "nvd_attr_at_midBlock",
            // Sodium inputs. Only Iris's _vert_init() (which we replace) reads these, except a_LightCoord, which
            // SodiumCoreTransformer substitutes for vaUV2 and reads directly. Give each its raw GL attribute value.
            "a_Color", "nvd_in_color",
            "a_TexCoord", "vec4(nvd_in_uv * 65536.0, 0.0, 1.0)",
            "a_LightCoord", "vec4(vec2(nvd_in_light), 0.0, 1.0)",
            "a_PosId", "vec4(0.0)"
    );

    /** @return canonical vec4 expression, or null if the attribute is unknown. */
    public static String canonical(String attributeName) {
        return CANONICAL.get(attributeName);
    }

    private AttributeMapping() {}
}
