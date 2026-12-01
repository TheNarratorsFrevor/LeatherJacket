package me.cortex.nvidium.iris.convert;

import io.github.douira.glsl_transformer.ast.node.declaration.DeclarationMember;
import io.github.douira.glsl_transformer.ast.node.declaration.TypeAndInitDeclaration;
import io.github.douira.glsl_transformer.ast.node.expression.Expression;
import io.github.douira.glsl_transformer.ast.node.expression.LiteralExpression;
import io.github.douira.glsl_transformer.ast.node.expression.ReferenceExpression;
import io.github.douira.glsl_transformer.ast.node.external_declaration.DeclarationExternalDeclaration;
import io.github.douira.glsl_transformer.ast.node.external_declaration.ExternalDeclaration;
import io.github.douira.glsl_transformer.ast.node.TranslationUnit;
import io.github.douira.glsl_transformer.ast.node.type.initializer.ExpressionInitializer;
import io.github.douira.glsl_transformer.ast.node.type.qualifier.StorageQualifier;
import io.github.douira.glsl_transformer.ast.node.type.qualifier.TypeQualifierPart;
import io.github.douira.glsl_transformer.ast.node.type.specifier.ArraySpecifier;
import io.github.douira.glsl_transformer.ast.node.type.specifier.BuiltinNumericTypeSpecifier;
import io.github.douira.glsl_transformer.ast.node.type.specifier.TypeReference;
import io.github.douira.glsl_transformer.ast.node.type.specifier.TypeSpecifier;
import io.github.douira.glsl_transformer.ast.node.type.struct.StructDeclarator;
import io.github.douira.glsl_transformer.ast.node.type.struct.StructMember;
import io.github.douira.glsl_transformer.ast.node.type.struct.StructSpecifier;
import io.github.douira.glsl_transformer.util.Type;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Counts vec4 varying slots (the unit of mesh output memory, GL_NV_mesh_shader "Output memory"), conservatively:
 * every scalar / vec2 / vec3 / vec4 takes one slot (no packing assumed), 64-bit vec3/vec4 take two, a matCxR takes C
 * (2C for 64-bit with R > 2), arrays multiply, structs and blocks sum their members.
 */
final class SlotCounter {
    private final Map<String, StructSpecifier> structs = new HashMap<>();
    private final Map<String, Long> intConstants = new HashMap<>();
    boolean approximated;

    SlotCounter(TranslationUnit tree) {
        for (ExternalDeclaration ed : tree.getChildren()) {
            if (!(ed instanceof DeclarationExternalDeclaration ded)) continue;
            if (!(ded.getDeclaration() instanceof TypeAndInitDeclaration taid)) continue;
            TypeSpecifier ts = taid.getType().getTypeSpecifier();
            if (ts instanceof StructSpecifier ss && ss.getName() != null) structs.put(ss.getName().getName(), ss);
            boolean isConst = taid.getType().getTypeQualifier() != null && taid.getType().getTypeQualifier().getParts().stream()
                    .anyMatch(p -> p instanceof StorageQualifier sq && sq.storageType == StorageQualifier.StorageType.CONST);
            if (isConst) {
                for (DeclarationMember m : taid.getMembers()) {
                    if (m.getInitializer() instanceof ExpressionInitializer ei && ei.getExpression() instanceof LiteralExpression le
                            && le.isInteger()) {
                        intConstants.put(m.getName().getName(), le.getInteger());
                    }
                }
            }
        }
    }

    /** @return the named struct definition (global scope), or null. */
    StructSpecifier struct(TypeSpecifier ts) {
        if (ts instanceof StructSpecifier ss) return ss;
        if (ts instanceof TypeReference ref) return structs.get(ref.getReference().getName());
        return null;
    }

    int slots(TypeSpecifier ts) {
        return slotsNoArray(ts) * arrayCount(ts.getArraySpecifier());
    }

    int slotsNoArray(TypeSpecifier ts) {
        if (ts instanceof BuiltinNumericTypeSpecifier b) {
            return slotsOf(b.type);
        }
        if (ts instanceof TypeReference ref) {
            StructSpecifier ss = structs.get(ref.getReference().getName());
            if (ss != null) return structSlots(ss);
        }
        if (ts instanceof StructSpecifier ss) return structSlots(ss);
        approximated = true;
        return 4;
    }

    int structSlots(StructSpecifier ss) {
        return membersSlots(ss.getStructBody().getMembers());
    }

    int membersSlots(List<StructMember> members) {
        int sum = 0;
        for (StructMember m : members) {
            int per = slots(m.getType().getTypeSpecifier());
            for (StructDeclarator d : m.getDeclarators()) sum += per * arrayCount(d.getArraySpecifier());
        }
        return sum;
    }

    static int slotsOf(Type t) {
        boolean wide = t.getBitDepth() > 32;
        if (t.isMatrix()) {
            int[] dims = t.getDimensions(); // {columns, rows}
            int cols = dims.length > 0 ? dims[0] : 4;
            int rows = dims.length > 1 ? dims[1] : 4;
            return cols * (wide && rows > 2 ? 2 : 1);
        }
        int n = t.isVector() ? t.getDimension() : 1;
        return wide && n > 2 ? 2 : 1;
    }

    int arrayCount(ArraySpecifier as) {
        if (as == null) return 1;
        long product = 1;
        for (Expression e : as.getDimensions()) {
            long n;
            if (e instanceof LiteralExpression le && le.isInteger()) {
                n = le.getInteger();
            } else if (e instanceof ReferenceExpression re && intConstants.containsKey(re.getIdentifier().getName())) {
                n = intConstants.get(re.getIdentifier().getName());
            } else {
                approximated = true;
                n = 4;
            }
            product *= Math.max(1, n);
        }
        return (int) Math.min(product, 1 << 16);
    }

    static boolean hasStorage(List<TypeQualifierPart> parts, StorageQualifier.StorageType type) {
        for (TypeQualifierPart p : parts) if (p instanceof StorageQualifier sq && sq.storageType == type) return true;
        return false;
    }
}
