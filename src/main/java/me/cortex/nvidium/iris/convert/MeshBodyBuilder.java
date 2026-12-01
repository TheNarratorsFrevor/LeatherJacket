package me.cortex.nvidium.iris.convert;

import me.cortex.nvidium.iris.MeshShaderConverter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * Assembles {@link MeshShaderConverter.Result} from a {@link VertexToMeshPass}: the printed pack code followed by the
 * generated mesh output declarations, {@code nvd_assignAttributes()} and {@code nvd_copyOut(uint)}.
 *
 * <p>Kept free of Minecraft / Nvidium-runtime classes so it can be exercised by the offline harness.</p>
 */
public final class MeshBodyBuilder {
    private static final Logger LOGGER = LoggerFactory.getLogger("Nvidium/IrisMeshConverter");

    public static MeshShaderConverter.Result build(String vertex, String fragment) {
        return build(vertex, fragment, false);
    }

    /** @param reassociate config iris_reassociate_matrices: see {@link MatrixReassociation}. */
    public static MeshShaderConverter.Result build(String vertex, String fragment, boolean reassociate) {
        VertexToMeshPass pass = new VertexToMeshPass(reassociate);
        pass.convert(vertex);

        StringBuilder sb = new StringBuilder(pass.printedBody.length() + 2048);
        sb.append(pass.printedBody);
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');

        sb.append("\n// ---- Nvidium: per-vertex mesh outputs (generated from the pack's vertex outputs) ----\n");
        for (VertexToMeshPass.Output o : pass.outputs) sb.append(o.meshDeclaration()).append('\n');

        sb.append("\nvoid nvd_assignAttributes() {\n");
        for (VertexToMeshPass.Attribute a : pass.attributes.values()) {
            String canonical = AttributeMapping.canonical(a.name());
            if (canonical == null) {
                // e.g. the core-profile vaPosition/vaColor/... that Iris substitutes but leaves declared
                if (!a.referenced()) continue;
                canonical = AttributeMapping.UNKNOWN;
                pass.warnings.add("unknown vertex attribute '" + a.name() + "' (" + a.type() + ") is fed vec4(0,0,0,1)");
            }
            sb.append("    ").append(a.name()).append(" = ").append(a.type()).append('(').append(canonical).append(");\n");
        }
        sb.append("}\n");

        sb.append("\nvoid nvd_copyOut(uint nvd_slot) {\n");
        for (VertexToMeshPass.Output o : pass.outputs) {
            for (String c : o.copyStatements()) sb.append("    ").append(c).append('\n');
        }
        sb.append("}\n");

        String frag = pass.interfaceReservedRenames.isEmpty() ? fragment
                : VertexToMeshPass.renameWordsInFragment(fragment, pass.interfaceReservedRenames);

        for (String w : pass.warnings) LOGGER.warn("Iris mesh conversion: {}", w);
        if (pass.reassociation != null) LOGGER.info("Iris mesh conversion: {}", pass.reassociation);
        return new MeshShaderConverter.Result(sb.toString(), frag, List.copyOf(pass.extensions), pass.outputSlots);
    }

    private MeshBodyBuilder() {}
}
