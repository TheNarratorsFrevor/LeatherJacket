package me.cortex.nvidium.iris;

import java.util.List;

/** CONTRACT (owner: converter agent C). See docs/IRIS_CONTRACTS.md section C. */
public final class MeshShaderConverter {
    /**
     * @param body       converted pack vertex code: NO #version, NO #extension lines. Declares nvd_in_*, nvd_attr_*, iris_VertexID,
     *                   iris_vs_Position, iris_vs_PointSize, the per-vertex mesh output arrays, and defines
     *                   iris_vertMain(), nvd_assignAttributes(), nvd_copyOut(uint slot).
     * @param fragment   the pack fragment shader, with any renames applied consistently (otherwise unchanged).
     * @param extensions pack #extension lines (full lines) to put in the mesh header.
     * @param outputSlots number of vec4 output slots used per vertex (for mesh memory budgeting).
     */
    public record Result(String body, String fragment, List<String> extensions, int outputSlots) {}

    /** @param irisPatchedVertex Iris-patched (Sodium-transformed) VS; @param irisPatchedFragment Iris-patched FS. */
    public static Result convert(String irisPatchedVertex, String irisPatchedFragment) throws UnsupportedPackException {
        throw new UnsupportedPackException("MeshShaderConverter not implemented");
    }
    private MeshShaderConverter() {}
}
