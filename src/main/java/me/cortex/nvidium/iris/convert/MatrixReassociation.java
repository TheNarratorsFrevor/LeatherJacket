package me.cortex.nvidium.iris.convert;

import io.github.douira.glsl_transformer.ast.node.Identifier;
import io.github.douira.glsl_transformer.ast.node.TranslationUnit;
import io.github.douira.glsl_transformer.ast.node.abstract_node.ASTNode;
import io.github.douira.glsl_transformer.ast.node.declaration.DeclarationMember;
import io.github.douira.glsl_transformer.ast.node.declaration.TypeAndInitDeclaration;
import io.github.douira.glsl_transformer.ast.node.expression.Expression;
import io.github.douira.glsl_transformer.ast.node.expression.ReferenceExpression;
import io.github.douira.glsl_transformer.ast.node.expression.binary.MultiplicationExpression;
import io.github.douira.glsl_transformer.ast.node.expression.unary.GroupingExpression;
import io.github.douira.glsl_transformer.ast.node.external_declaration.DeclarationExternalDeclaration;
import io.github.douira.glsl_transformer.ast.node.external_declaration.ExternalDeclaration;
import io.github.douira.glsl_transformer.ast.node.type.qualifier.StorageQualifier;
import io.github.douira.glsl_transformer.ast.node.type.qualifier.TypeQualifier;
import io.github.douira.glsl_transformer.ast.node.type.qualifier.TypeQualifierPart;
import io.github.douira.glsl_transformer.ast.node.type.specifier.BuiltinNumericTypeSpecifier;
import io.github.douira.glsl_transformer.ast.node.type.specifier.TypeSpecifier;
import io.github.douira.glsl_transformer.ast.query.Root;
import io.github.douira.glsl_transformer.ast.transform.ASTInjectionPoint;
import io.github.douira.glsl_transformer.ast.transform.JobParameters;
import io.github.douira.glsl_transformer.ast.transform.SingleASTTransformer;
import io.github.douira.glsl_transformer.util.Type;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Opt-in (config {@code iris_reassociate_matrices}, plan2 §2.1) rewrite of uniform matrix products in the converted pack
 * vertex shader. Mesh threads pay for lane-uniform math per vertex, so a {@code mat4 * mat4} costs 64 FMA per vertex.
 * <ol>
 *   <li>Step a: Iris replaces {@code gl_ModelViewProjectionMatrix} with {@code (iris_ProjectionMatrix * iris_ModelViewMatrix)}
 *   (SodiumTransformer). That product becomes the uniform {@code nvd_ModelViewProjectionMatrix}, which
 *   IrisTerrainProgram computes on the CPU next to the other matrices.</li>
 *   <li>Step b: {@code (F1 * F2 * ... * Fk) * X}, where every Fi is a global uniform square float matrix of one size,
 *   becomes {@code (F1 * (F2 * (... * (Fk * (X)))))}. Valid for any X (vector, matrix or scalar); with a vector X the
 *   k-1 matrix products become matrix-vector products.</li>
 * </ol>
 * Guards: the whole rewrite is skipped for shaders that use {@code precise} or {@code invariant} (the caller checks);
 * a uniform only counts if every other occurrence of its name is a plain reference (no local, parameter, struct field
 * or member access of that name); pure-uniform products with nothing to apply them to are left alone. Results differ
 * from the original only by float rounding, and every program built from the same source gets the same rewrite.
 */
final class MatrixReassociation {
    static final String MVP_UNIFORM = "nvd_ModelViewProjectionMatrix";
    private static final Pattern PRECISE_OR_INVARIANT = Pattern.compile("(?<![A-Za-z0-9_])(precise|invariant)(?![A-Za-z0-9_])");

    private final SingleASTTransformer<JobParameters> t;
    private final TranslationUnit tree;
    private final Root root;

    MatrixReassociation(SingleASTTransformer<JobParameters> t, TranslationUnit tree, Root root) {
        this.t = t;
        this.tree = tree;
        this.root = root;
    }

    static boolean usesPreciseOrInvariant(String source) {
        return PRECISE_OR_INVARIANT.matcher(source).find();
    }

    /** @return a one-line summary for the log. */
    String run() {
        int mvp = replaceIrisMvp();
        int[] chains = reassociateChains();
        return "matrix reassociation: " + mvp + " (projection*modelView) -> " + MVP_UNIFORM + ", " + chains[0]
                + " uniform chains reassociated (" + chains[1] + " matrix products removed)";
    }

    // ---- step a ------------------------------------------------------------------------------------------------------

    private int replaceIrisMvp() {
        Map<String, Integer> uniforms = squareMatrixUniforms();
        if (uniforms.getOrDefault("iris_ProjectionMatrix", 0) != 4 || uniforms.getOrDefault("iris_ModelViewMatrix", 0) != 4) {
            return 0;
        }
        if (root.identifierIndex.has(MVP_UNIFORM)) return 0;// cannot happen (the nvd_ prefix is rejected), be safe
        List<MultiplicationExpression> hits = new ArrayList<>();
        for (MultiplicationExpression m : new ArrayList<>(root.nodeIndex.get(MultiplicationExpression.class))) {
            if (refName(m.getLeft()).equals("iris_ProjectionMatrix") && refName(m.getRight()).equals("iris_ModelViewMatrix")) {
                hits.add(m);
            }
        }
        if (hits.isEmpty()) return 0;
        tree.parseAndInjectNode(t, ASTInjectionPoint.BEFORE_DECLARATIONS, "uniform mat4 " + MVP_UNIFORM + ";");
        for (MultiplicationExpression m : hits) {
            m.replaceByAndDelete(t.parseExpression(root, MVP_UNIFORM));
        }
        return hits.size();
    }

    // ---- step b ------------------------------------------------------------------------------------------------------

    /** @return {chains rewritten, matrix-matrix products removed} */
    private int[] reassociateChains() {
        Map<String, Integer> uniforms = squareMatrixUniforms();
        if (uniforms.isEmpty()) return new int[]{0, 0};

        record Candidate(MultiplicationExpression node, List<String> factors, int depth) {}
        List<Candidate> candidates = new ArrayList<>();
        for (MultiplicationExpression m : new ArrayList<>(root.nodeIndex.get(MultiplicationExpression.class))) {
            List<String> factors = uniformFactors(m.getLeft(), uniforms);
            if (factors == null || factors.size() < 2) continue;
            int dim = uniforms.get(factors.get(0));
            boolean sameDim = true;
            for (String f : factors) sameDim &= uniforms.get(f) == dim;
            if (!sameDim) continue;
            // Nothing to gain when X is itself a uniform product (the whole chain is uniform-only)
            if (uniformFactors(m.getRight(), uniforms) != null) continue;
            candidates.add(new Candidate(m, factors, (int) m.getAncestors().count()));
        }
        // No candidate lies in another's left operand (those are uniform-only). One can lie inside another's right
        // operand X: rewrite the deeper one first, the outer rewrite then prints the already rewritten X.
        candidates.sort(Comparator.comparingInt(Candidate::depth).reversed());
        int removed = 0;
        for (Candidate c : candidates) {
            String x = VertexToMeshPass.print(c.node.getRight());
            StringBuilder sb = new StringBuilder();
            for (String f : c.factors) sb.append('(').append(f).append(" * ");
            sb.append('(').append(x).append(')');
            sb.append(")".repeat(c.factors.size()));
            c.node.replaceByAndDelete(t.parseExpression(root, sb.toString()));
            removed += c.factors.size() - 1;
        }
        return new int[]{candidates.size(), removed};
    }

    /** The factors of a product made only of eligible uniform references (through parentheses), else null. */
    private static List<String> uniformFactors(Expression e, Map<String, Integer> uniforms) {
        e = unwrap(e);
        if (e instanceof ReferenceExpression r) {
            String n = r.getIdentifier().getName();
            if (!uniforms.containsKey(n)) return null;
            List<String> l = new ArrayList<>();
            l.add(n);
            return l;
        }
        if (e instanceof MultiplicationExpression m) {
            List<String> l = uniformFactors(m.getLeft(), uniforms);
            if (l == null) return null;
            List<String> r = uniformFactors(m.getRight(), uniforms);
            if (r == null) return null;
            l.addAll(r);
            return l;
        }
        return null;
    }

    private static Expression unwrap(Expression e) {
        while (e instanceof GroupingExpression g) e = g.getOperand();
        return e;
    }

    private static String refName(Expression e) {
        return e instanceof ReferenceExpression r ? r.getIdentifier().getName() : "";
    }

    /** Global {@code uniform matN} (float, square, not an array) whose name is only ever used as a plain reference. */
    private Map<String, Integer> squareMatrixUniforms() {
        Map<String, Integer> out = new HashMap<>();
        for (ExternalDeclaration ed : tree.getChildren()) {
            if (!(ed instanceof DeclarationExternalDeclaration ded)) continue;
            if (!(ded.getDeclaration() instanceof TypeAndInitDeclaration taid)) continue;
            TypeQualifier q = taid.getType().getTypeQualifier();
            if (q == null || !isUniform(q)) continue;
            TypeSpecifier ts = taid.getType().getTypeSpecifier();
            if (!(ts instanceof BuiltinNumericTypeSpecifier b) || ts.getArraySpecifier() != null) continue;
            int dim = b.type == Type.F32MAT2X2 ? 2 : b.type == Type.F32MAT3X3 ? 3 : b.type == Type.F32MAT4X4 ? 4 : 0;
            if (dim == 0) continue;
            for (DeclarationMember m : taid.getMembers()) {
                if (m.getArraySpecifier() != null || m.getInitializer() != null) continue;
                String name = m.getName().getName();
                if (onlyReferenced(name, m)) out.put(name, dim);
            }
        }
        return out;
    }

    private static boolean isUniform(TypeQualifier q) {
        for (TypeQualifierPart p : q.getParts()) {
            if (p instanceof StorageQualifier sq && sq.storageType == StorageQualifier.StorageType.UNIFORM) return true;
        }
        return false;
    }

    private boolean onlyReferenced(String name, DeclarationMember declaration) {
        var ids = root.identifierIndex.get(name);
        if (ids == null) return false;
        for (Identifier id : ids) {
            ASTNode parent = id.getParent();
            if (parent == declaration) continue;
            if (parent instanceof ReferenceExpression) continue;
            return false;// local/parameter/struct field/member access/second declaration of the same name
        }
        return true;
    }
}
