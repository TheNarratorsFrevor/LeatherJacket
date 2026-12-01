package me.cortex.nvidium.iris.convert;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Identifiers that pack code may legally use under Iris (which lexes everything as GLSL 3.30) but that are keywords or
 * reserved in the Nvidium mesh stage ({@code #version 460 core} + {@code GL_NV_mesh_shader} + {@code GL_NV_gpu_shader5}).
 * Any of these found as an identifier in the pack vertex shader is renamed to {@code iris_renamed_<word>}, matching
 * Iris's own scheme for {@code texture} (CompatibilityTransformer).
 */
public final class ReservedWords {
    public static final String PREFIX = "iris_renamed_";

    public static final Set<String> WORDS;

    static {
        Set<String> w = new LinkedHashSet<>();
        // GLSL 4.00 - 4.60 keywords not in 3.30
        add(w, "sample", "patch", "subroutine", "precise", "coherent", "volatile", "restrict", "readonly", "writeonly",
                "buffer", "shared", "atomic_uint", "resource", "devicecoherent", "queuefamilycoherent", "workgroupcoherent",
                "subgroupcoherent", "nonprivate", "demote",
                // reserved for future use in 4.60 (some already reserved in 3.30; harmless to list)
                "common", "partition", "active", "filter", "superp", "input", "output", "union", "enum", "typedef",
                "template", "this", "goto", "inline", "noinline", "public", "static", "extern", "external", "interface",
                "long", "short", "half", "fixed", "unsigned", "sizeof", "cast", "namespace", "using", "class", "asm",
                "packed",
                "double", "dvec2", "dvec3", "dvec4",
                "dmat2", "dmat3", "dmat4", "dmat2x2", "dmat2x3", "dmat2x4", "dmat3x2", "dmat3x3", "dmat3x4", "dmat4x2",
                "dmat4x3", "dmat4x4",
                "samplerCubeArray", "samplerCubeArrayShadow", "isamplerCubeArray", "usamplerCubeArray",
                "hvec2", "hvec3", "hvec4", "fvec2", "fvec3", "fvec4", "sampler3DRect");
        for (String p : new String[]{"", "i", "u"}) {
            for (String s : new String[]{"image1D", "image2D", "image3D", "image2DRect", "imageCube", "imageBuffer",
                    "image1DArray", "image2DArray", "imageCubeArray", "image2DMS", "image2DMSArray"}) {
                w.add(p + s);
            }
        }
        // GL_NV_mesh_shader (and EXT twin) qualifiers
        add(w, "taskNV", "perprimitiveNV", "perviewNV", "perprimitiveEXT", "taskPayloadSharedEXT");
        // GL_NV_gpu_shader5 types
        for (String base : new String[]{"int8_t", "int16_t", "int32_t", "int64_t", "uint8_t", "uint16_t", "uint32_t",
                "uint64_t", "float16_t", "float32_t", "float64_t"}) {
            w.add(base);
        }
        for (String p : new String[]{"i8", "i16", "i32", "i64", "u8", "u16", "u32", "u64", "f16", "f32", "f64"}) {
            for (int n = 2; n <= 4; n++) w.add(p + "vec" + n);
        }
        for (String p : new String[]{"f16", "f32", "f64"}) {
            for (int c = 2; c <= 4; c++) {
                w.add(p + "mat" + c);
                for (int r = 2; r <= 4; r++) w.add(p + "mat" + c + "x" + r);
            }
        }
        WORDS = Set.copyOf(w);
    }

    private static void add(Set<String> s, String... words) {
        for (String w : words) s.add(w);
    }

    private ReservedWords() {}
}
