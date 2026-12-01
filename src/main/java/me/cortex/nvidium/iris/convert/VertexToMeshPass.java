package me.cortex.nvidium.iris.convert;

import io.github.douira.glsl_transformer.ast.node.Identifier;
import io.github.douira.glsl_transformer.ast.node.TranslationUnit;
import io.github.douira.glsl_transformer.ast.node.Version;
import io.github.douira.glsl_transformer.ast.node.abstract_node.ASTNode;
import io.github.douira.glsl_transformer.ast.node.declaration.Declaration;
import io.github.douira.glsl_transformer.ast.node.declaration.DeclarationMember;
import io.github.douira.glsl_transformer.ast.node.declaration.InterfaceBlockDeclaration;
import io.github.douira.glsl_transformer.ast.node.declaration.TypeAndInitDeclaration;
import io.github.douira.glsl_transformer.ast.node.declaration.VariableDeclaration;
import io.github.douira.glsl_transformer.ast.node.expression.ReferenceExpression;
import io.github.douira.glsl_transformer.ast.node.expression.unary.MemberAccessExpression;
import io.github.douira.glsl_transformer.ast.node.external_declaration.DeclarationExternalDeclaration;
import io.github.douira.glsl_transformer.ast.node.external_declaration.ExtensionDirective;
import io.github.douira.glsl_transformer.ast.node.external_declaration.ExternalDeclaration;
import io.github.douira.glsl_transformer.ast.node.external_declaration.FunctionDefinition;
import io.github.douira.glsl_transformer.ast.node.external_declaration.IncludeDirective;
import io.github.douira.glsl_transformer.ast.node.external_declaration.LayoutDefaults;
import io.github.douira.glsl_transformer.ast.node.statement.CompoundStatement;
import io.github.douira.glsl_transformer.ast.node.statement.Statement;
import io.github.douira.glsl_transformer.ast.node.type.initializer.ExpressionInitializer;
import io.github.douira.glsl_transformer.ast.node.type.initializer.Initializer;
import io.github.douira.glsl_transformer.ast.node.type.qualifier.LayoutQualifier;
import io.github.douira.glsl_transformer.ast.node.type.qualifier.StorageQualifier;
import io.github.douira.glsl_transformer.ast.node.type.qualifier.StorageQualifier.StorageType;
import io.github.douira.glsl_transformer.ast.node.type.qualifier.TypeQualifier;
import io.github.douira.glsl_transformer.ast.node.type.qualifier.TypeQualifierPart;
import io.github.douira.glsl_transformer.ast.node.type.specifier.ArraySpecifier;
import io.github.douira.glsl_transformer.ast.node.type.specifier.BuiltinNumericTypeSpecifier;
import io.github.douira.glsl_transformer.ast.node.type.specifier.TypeSpecifier;
import io.github.douira.glsl_transformer.ast.node.type.struct.StructDeclarator;
import io.github.douira.glsl_transformer.ast.node.type.struct.StructMember;
import io.github.douira.glsl_transformer.ast.node.type.struct.StructSpecifier;
import io.github.douira.glsl_transformer.ast.print.ASTPrinter;
import io.github.douira.glsl_transformer.ast.print.PrintType;
import io.github.douira.glsl_transformer.ast.query.Root;
import io.github.douira.glsl_transformer.ast.query.RootSupplier;
import io.github.douira.glsl_transformer.ast.transform.ASTInjectionPoint;
import io.github.douira.glsl_transformer.ast.transform.JobParameters;
import io.github.douira.glsl_transformer.ast.transform.SingleASTTransformer;
import me.cortex.nvidium.iris.UnsupportedPackException;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Second glsl-transformer pass over Iris's Sodium-patched vertex shader that turns it into a per-vertex function body for
 * the Nvidium mesh shader (see docs/IRIS_CONTRACTS.md "B <-> C" and synthesis §4.2).
 *
 * <p>One instance per conversion; not thread safe.</p>
 */
public final class VertexToMeshPass {
    /** Prefix of the private copy of a former output (and of gl_Position etc.). */
    static final String VS_PREFIX = "iris_vs_";

    /** Names the body declares for the wrapper (frozen by the contract). */
    private static final String[] CONTRACT_DECLARATIONS = {
            "vec3 nvd_in_pos;",
            "vec2 nvd_in_uv;",
            "vec2 nvd_in_uvBias;",
            "ivec2 nvd_in_light;",
            "vec4 nvd_in_color;",
            "vec4 nvd_attr_iris_Normal;",
            "vec4 nvd_attr_at_tangent;",
            "vec4 nvd_attr_mc_midTexCoord;",
            "vec4 nvd_attr_mc_Entity;",
            "vec4 nvd_attr_at_midBlock;",
            "int iris_VertexID;",
            "vec4 iris_vs_Position;",
            "float iris_vs_PointSize;",
    };

    /** Built-ins that have no meaning in the mesh stage and are folded to a constant. */
    private static final String[] ZERO_BUILTINS = {
            "gl_InstanceID", "gl_DrawID", "gl_DrawIDARB", "gl_BaseVertex", "gl_BaseVertexARB", "gl_BaseInstance",
            "gl_BaseInstanceARB",
    };
    /** Built-ins we can't map (yet): presence makes the pack unsupported. */
    private static final String[] UNSUPPORTED_BUILTINS = {
            "gl_ClipDistance", "gl_CullDistance", "gl_ClipVertex", "gl_Layer", "gl_ViewportIndex", "gl_ViewportMask",
            "gl_PrimitiveShadingRateEXT", "gl_SecondaryPositionNV", "gl_PositionPerViewNV", "gl_in", "gl_out",
    };

    /**
     * Replacement body of Iris's {@code _vert_init()} (Iris 1.7.6 SodiumTransformer.injectVertInit): the wrapper decodes the
     * Nvidium record into the nvd_in_* globals. {@code _vert_tex_diffuse_coord_bias} (Iris 1.7+, consumed by the
     * gl_MultiTexCoord0 replacement together with {@code u_TexCoordShrink}) is only assigned when the shader declares it,
     * and {@code _vert_tex_light_coord} is converted to whatever type the shader declares (vec2 in 1.7, ivec2 in 1.6).
     */
    private String vertInitBody() {
        StringBuilder b = new StringBuilder();
        b.append("_vert_position = nvd_in_pos;\n");
        b.append("_vert_tex_diffuse_coord = nvd_in_uv;\n");
        if (root.identifierIndex.has("_vert_tex_diffuse_coord_bias")) {
            b.append("_vert_tex_diffuse_coord_bias = nvd_in_uvBias;\n");
        }
        b.append("_vert_tex_light_coord = ").append(lightCoordType).append("(nvd_in_light);\n");
        b.append("_vert_color = nvd_in_color;\n");
        b.append("_draw_id = 0u;");
        return b.toString();
    }

    private static final Pattern LIGHT_COORD_DECL = Pattern.compile("\\b(i?vec2)\\s+_vert_tex_light_coord\\s*;");
    /** Declared type of {@code _vert_tex_light_coord} in the input ("vec2" for Iris 1.7, "ivec2" for 1.6). */
    private String lightCoordType = "vec2";

    private static final Pattern VERSION_LINE = Pattern.compile("(?m)^[ \\t]*#[ \\t]*version[^\\n]*\\n?");

    /** One former vertex output, in mesh-output form. */
    record Output(String meshDeclaration, List<String> copyStatements, int slots) {}

    /** One former vertex input. */
    record Attribute(String name, String type, boolean referenced) {}

    // results
    final List<String> extensions = new ArrayList<>();
    final List<Output> outputs = new ArrayList<>();
    final Map<String, Attribute> attributes = new LinkedHashMap<>();
    /** Reserved words that were renamed and are part of the VS->FS interface: the FS must be renamed too. */
    final Set<String> interfaceReservedRenames = new LinkedHashSet<>();
    final List<String> warnings = new ArrayList<>();
    String printedBody;
    int outputSlots;

    // state
    private final SingleASTTransformer<JobParameters> t = new SingleASTTransformer<>();
    private TranslationUnit tree;
    private Root root;
    private SlotCounter slotCounter;
    private boolean usesPreciseOrInvariant;
    private final Set<String> renamedReserved = new LinkedHashSet<>();
    /** Every name the FS can see through the interface (varying names, block names, block member names). */
    private final Set<String> interfaceNames = new LinkedHashSet<>();

    /** Config iris_reassociate_matrices. */
    private final boolean reassociate;
    /** Summary of the matrix rewrite (null when off), for the log. */
    String reassociation;

    public VertexToMeshPass() {
        this(false);
    }

    public VertexToMeshPass(boolean reassociate) {
        this.reassociate = reassociate;
        t.setRootSupplier(RootSupplier.PREFIX_UNORDERED_ED_EXACT);
        t.setPrintType(PrintType.INDENTED);
        t.setThrowParseErrors(true);
        // Same as Iris (TransformPatcher): lex as GLSL 3.30 so newer keywords are plain identifiers we can rename.
        t.getLexer().version = Version.GLSL33;
        t.setTransformation((TranslationUnit tree, Root root) -> {
            this.tree = tree;
            this.root = root;
            run();
        });
    }

    /** Runs the pass. Throws {@link UnsupportedPackException} for constructs it doesn't handle. */
    public void convert(String irisPatchedVertex) {
        this.usesPreciseOrInvariant = MatrixReassociation.usesPreciseOrInvariant(irisPatchedVertex);
        Matcher lc = LIGHT_COORD_DECL.matcher(irisPatchedVertex);
        this.lightCoordType = lc.find() ? lc.group(1) : "vec2";
        String printed = t.transform(irisPatchedVertex);
        printed = VERSION_LINE.matcher(printed).replaceFirst("");
        this.printedBody = printed;
    }

    private void run() {
        if (root.getPrefixIdentifierIndex().prefixQueryFlat("nvd_").findAny().isPresent()
                || root.getPrefixIdentifierIndex().prefixQueryFlat("NVD_").findAny().isPresent()) {
            throw new UnsupportedPackException("vertex shader uses the reserved prefix nvd_");
        }
        for (String b : UNSUPPORTED_BUILTINS) {
            if (root.identifierIndex.has(b)) throw new UnsupportedPackException("vertex shader uses " + b + " (not supported in the mesh stage)");
        }
        if (tree.getOneFunctionDefinitionBodyOptional("main").isEmpty()) {
            throw new UnsupportedPackException("vertex shader has no main()");
        }
        if (tree.getOneFunctionDefinitionBodyOptional("_vert_init").isEmpty()) {
            throw new UnsupportedPackException("vertex shader is not a Sodium-patched Iris shader (_vert_init missing)");
        }

        renameReservedWords();
        slotCounter = new SlotCounter(tree);
        processGlobalScope();
        builtins();
        if (reassociate) {
            reassociation = usesPreciseOrInvariant
                    ? "matrix reassociation skipped (shader uses precise/invariant)"
                    : new MatrixReassociation(t, tree, root).run();
        }
        List<String> hoisted = hoistGlobalInitializers();
        root.rename("main", "iris_vertMain");
        CompoundStatement mainBody = tree.getOneFunctionDefinitionBody("iris_vertMain");
        insertHoisted(mainBody, hoisted);
        replaceVertInit();
        root.replaceReferenceExpressions(t, "u_RegionOffset", "vec3(0.0)");
        tree.parseAndInjectNodes(t, ASTInjectionPoint.BEFORE_DECLARATIONS, CONTRACT_DECLARATIONS);

        for (String w : renamedReserved) {
            if (interfaceNames.contains(ReservedWords.PREFIX + w)) interfaceReservedRenames.add(w);
        }
        int slots = 0;
        for (Output o : outputs) slots += o.slots();
        outputSlots = slots;
        if (slotCounter.approximated) warnings.add("output slot count is approximate (non-literal array size or unknown type)");
    }

    // ---------------------------------------------------------------------------------------------------------------

    private void renameReservedWords() {
        for (String w : ReservedWords.WORDS) {
            if (root.identifierIndex.has(w)) {
                root.rename(w, ReservedWords.PREFIX + w);
                renamedReserved.add(w);
            }
        }
    }

    /**
     * Renames a variable without touching struct member declarations or member accesses ({@code x.name}), so that a
     * varying named like a struct member or a swizzle ({@code xy}) doesn't break unrelated code.
     */
    private void renameVariable(String from, String to) {
        for (Identifier id : new ArrayList<>(root.identifierIndex.get(from))) {
            ASTNode parent = id.getParent();
            if (parent instanceof MemberAccessExpression mae && mae.getMember() == id) continue;
            if (parent instanceof StructDeclarator) continue;
            id.setName(to);
        }
    }

    private void processGlobalScope() {
        List<ExternalDeclaration> children = new ArrayList<>(tree.getChildren());
        List<String> plainOutNames = new ArrayList<>();
        for (ExternalDeclaration ed : children) {
            if (ed instanceof ExtensionDirective ext) {
                String line = extensionLine(print(ext));
                if (line != null && !extensions.contains(line)) extensions.add(line);
                ext.detachAndDelete();
                continue;
            }
            if (ed instanceof IncludeDirective) {
                throw new UnsupportedPackException("unexpected #include in Iris-patched vertex shader");
            }
            if (ed instanceof LayoutDefaults ld) {
                if (ld.mode == LayoutDefaults.LayoutMode.IN || ld.mode == LayoutDefaults.LayoutMode.OUT) ld.detachAndDelete();
                continue;
            }
            if (!(ed instanceof DeclarationExternalDeclaration ded)) continue;
            Declaration decl = ded.getDeclaration();
            if (decl instanceof VariableDeclaration) {
                // "invariant gl_Position;" / "precise x;" re-declarations: meaningless for the private copies
                ded.detachAndDelete();
            } else if (decl instanceof InterfaceBlockDeclaration ib) {
                processInterfaceBlock(ded, ib);
            } else if (decl instanceof TypeAndInitDeclaration taid) {
                TypeQualifier q = taid.getType().getTypeQualifier();
                if (q == null) continue;
                StorageQualifier io = null;
                for (TypeQualifierPart p : q.getParts()) {
                    if (p instanceof StorageQualifier sq && (sq.storageType == StorageType.IN || sq.storageType == StorageType.ATTRIBUTE
                            || sq.storageType == StorageType.OUT || sq.storageType == StorageType.VARYING)) {
                        io = sq;
                    }
                }
                if (io == null) continue;
                boolean isOut = io.storageType == StorageType.OUT || io.storageType == StorageType.VARYING;
                if (isOut) plainOutNames.addAll(processPlainOutput(taid, q, io));
                else processAttribute(taid, q);
            }
        }
        for (String name : plainOutNames) renameVariable(name, VS_PREFIX + name);
    }

    private void processAttribute(TypeAndInitDeclaration taid, TypeQualifier q) {
        TypeSpecifier ts = taid.getType().getTypeSpecifier();
        String type = print(ts);
        boolean scalarOrVector = ts instanceof BuiltinNumericTypeSpecifier b && (b.type.isScalar() || b.type.isVector())
                && ts.getArraySpecifier() == null;
        for (DeclarationMember m : taid.getMembers()) {
            String name = m.getName().getName();
            if (!scalarOrVector || m.getArraySpecifier() != null) {
                throw new UnsupportedPackException("vertex attribute '" + name + "' has unsupported type " + type);
            }
            boolean referenced = root.identifierIndex.getAncestors(name, ReferenceExpression.class).findAny().isPresent();
            attributes.put(name, new Attribute(name, type, referenced));
        }
        q.detachAndDelete();
    }

    /** @return the names to rename to their private copy. */
    private List<String> processPlainOutput(TypeAndInitDeclaration taid, TypeQualifier q, StorageQualifier io) {
        TypeSpecifier ts = taid.getType().getTypeSpecifier();
        if (ts instanceof StructSpecifier) throw new UnsupportedPackException("output with inline struct definition");
        boolean hasLayout = q.getParts().stream().anyMatch(p -> p instanceof LayoutQualifier);
        if (hasLayout && taid.getMembers().size() > 1) {
            throw new UnsupportedPackException("layout-qualified output declaration with several variables");
        }
        StringBuilder qual = new StringBuilder();
        for (TypeQualifierPart p : q.getParts()) {
            if (p == io) continue;
            qual.append(print(p)).append(' ');
        }
        String typeArray = ts.getArraySpecifier() == null ? "" : print(ts.getArraySpecifier());
        String baseType = stripArray(print(ts), typeArray);
        List<String> names = new ArrayList<>();
        for (DeclarationMember m : taid.getMembers()) {
            String name = m.getName().getName();
            if (m.getInitializer() != null) throw new UnsupportedPackException("output '" + name + "' has an initializer");
            String memberArray = m.getArraySpecifier() == null ? "" : print(m.getArraySpecifier());
            // T[A] x[B] == T x[B][A]
            String arrays = memberArray + typeArray;
            if (arrays.replace(" ", "").contains("[]")) throw new UnsupportedPackException("unsized output array '" + name + "'");
            int slots = slotCounter.slots(ts) * slotCounter.arrayCount(m.getArraySpecifier());
            outputs.add(new Output(qual + "out " + baseType + " " + name + "[]" + arrays + ";",
                    List.of(name + "[nvd_slot] = " + VS_PREFIX + name + ";"), slots));
            interfaceNames.add(name);
            addStructInterfaceNames(ts, 0);
            names.add(name);
        }
        q.detachAndDelete();
        return names;
    }

    private void processInterfaceBlock(DeclarationExternalDeclaration ded, InterfaceBlockDeclaration ib) {
        TypeQualifier q = ib.getTypeQualifier();
        boolean isOut = SlotCounter.hasStorage(q.getParts(), StorageType.OUT) || SlotCounter.hasStorage(q.getParts(), StorageType.VARYING);
        boolean isIn = SlotCounter.hasStorage(q.getParts(), StorageType.IN) || SlotCounter.hasStorage(q.getParts(), StorageType.ATTRIBUTE);
        String blockName = ib.getBlockName().getName();
        if (isIn) throw new UnsupportedPackException("vertex input interface block '" + blockName + "'");
        if (!isOut) return; // uniform / buffer blocks stay as they are
        if (blockName.equals("gl_PerVertex")) {
            // re-declaration of the built-in output block; gl_Position/gl_PointSize are renamed to private globals
            ded.detachAndDelete();
            return;
        }
        if (ib.getArraySpecifier() != null) throw new UnsupportedPackException("arrayed output block '" + blockName + "'");

        List<StructMember> members = ib.getStructBody().getMembers();
        String qualText = print(q);
        StringBuilder blockBody = new StringBuilder();
        for (StructMember m : members) {
            if (m.getType().getTypeSpecifier() instanceof StructSpecifier) {
                throw new UnsupportedPackException("output block '" + blockName + "' member with inline struct definition");
            }
            blockBody.append("    ").append(print(m)).append('\n');
        }
        int slots = slotCounter.membersSlots(members);
        interfaceNames.add(blockName);
        for (StructMember m : members) addStructInterfaceNames(m.getType().getTypeSpecifier(), 0);

        Identifier instance = ib.getVariableName();
        List<String> privateDecls = new ArrayList<>();
        List<String> copies = new ArrayList<>();
        String meshInstance;
        if (instance != null) {
            String inst = instance.getName();
            if (inst.equals(blockName)) throw new UnsupportedPackException("output block instance named like its block: " + inst);
            String structName = "nvd_blk_" + blockName;
            StringBuilder struct = new StringBuilder("struct ").append(structName).append(" {\n");
            for (StructMember m : members) {
                String ts = print(m.getType().getTypeSpecifier());
                for (StructDeclarator d : m.getDeclarators()) {
                    String member = d.getName().getName();
                    struct.append("    ").append(ts).append(' ').append(print(d)).append(";\n");
                    copies.add(inst + "[nvd_slot]." + member + " = " + VS_PREFIX + inst + "." + member + ";");
                    interfaceNames.add(member);
                }
            }
            struct.append("};");
            privateDecls.add(struct.toString());
            privateDecls.add(structName + " " + VS_PREFIX + inst + ";");
            meshInstance = inst;
        } else {
            meshInstance = "nvd_ob_" + blockName;
            for (StructMember m : members) {
                String ts = print(m.getType().getTypeSpecifier());
                for (StructDeclarator d : m.getDeclarators()) {
                    String member = d.getName().getName();
                    String arr = d.getArraySpecifier() == null ? "" : print(d.getArraySpecifier());
                    privateDecls.add(ts + " " + VS_PREFIX + member + arr + ";");
                    copies.add(meshInstance + "[nvd_slot]." + member + " = " + VS_PREFIX + member + ";");
                    interfaceNames.add(member);
                }
            }
        }
        if (blockBody.toString().replace(" ", "").contains("[]")) {
            throw new UnsupportedPackException("unsized array in output block '" + blockName + "'");
        }
        outputs.add(new Output(qualText + " " + blockName + " {\n" + blockBody + "} " + meshInstance + "[];", copies, slots));

        // replace the block declaration in place by its private copy, then point references at the copy
        int index = tree.getChildren().indexOf(ded);
        ded.detachAndDelete();
        List<ExternalDeclaration> parsed = t.parseExternalDeclarations(root, privateDecls.toArray(new String[0]));
        tree.getChildren().addAll(index, parsed);
        if (instance != null) {
            renameVariable(instance.getName(), VS_PREFIX + instance.getName());
        } else {
            for (StructMember m : members) {
                for (StructDeclarator d : m.getDeclarators()) {
                    String member = d.getName().getName();
                    renameVariable(member, VS_PREFIX + member);
                }
            }
        }
    }

    /** Struct-typed varyings must have identical struct definitions (member names) in both stages. */
    private void addStructInterfaceNames(TypeSpecifier ts, int depth) {
        StructSpecifier ss = slotCounter.struct(ts);
        if (ss == null || depth > 16) return;
        if (ss.getName() != null) interfaceNames.add(ss.getName().getName());
        for (StructMember m : ss.getStructBody().getMembers()) {
            for (StructDeclarator d : m.getDeclarators()) interfaceNames.add(d.getName().getName());
            addStructInterfaceNames(m.getType().getTypeSpecifier(), depth + 1);
        }
    }

    private void builtins() {
        root.rename("gl_Position", "iris_vs_Position");
        root.rename("gl_PointSize", "iris_vs_PointSize");
        root.rename("gl_VertexID", "iris_VertexID");
        for (String b : ZERO_BUILTINS) {
            if (root.identifierIndex.has(b)) {
                root.replaceReferenceExpressions(t, b, "0");
                warnings.add(b + " replaced by 0");
            }
        }
    }

    /**
     * Global initializers run once per invocation before main in a VS. Here the former attributes are only valid once
     * the wrapper has assigned them (and GLSL 4.60 requires constant global initializers), so every global initializer
     * that reads a non-constant global (uniform, former in/out, other non-const global) or calls a user function becomes
     * an assignment at the top of iris_vertMain (in declaration order). Constant initializers stay where they are, which
     * also keeps implicitly sized arrays ({@code vec3 x[] = vec3[](...)}) legal.
     */
    private List<String> hoistGlobalInitializers() {
        Set<String> nonConstGlobals = new HashSet<>();
        Set<String> userFunctions = new HashSet<>();
        for (ExternalDeclaration ed : tree.getChildren()) {
            if (ed instanceof FunctionDefinition fd) {
                userFunctions.add(fd.getFunctionPrototype().getName().getName());
                continue;
            }
            if (!(ed instanceof DeclarationExternalDeclaration ded)) continue;
            if (ded.getDeclaration() instanceof TypeAndInitDeclaration taid) {
                TypeQualifier q = taid.getType().getTypeQualifier();
                boolean isConst = q != null && SlotCounter.hasStorage(q.getParts(), StorageType.CONST);
                if (!isConst) for (DeclarationMember m : taid.getMembers()) nonConstGlobals.add(m.getName().getName());
            } else if (ded.getDeclaration() instanceof InterfaceBlockDeclaration ib) {
                if (ib.getVariableName() != null) nonConstGlobals.add(ib.getVariableName().getName());
                for (StructMember m : ib.getStructBody().getMembers()) {
                    for (StructDeclarator d : m.getDeclarators()) nonConstGlobals.add(d.getName().getName());
                }
            }
        }
        List<String> hoisted = new ArrayList<>();
        for (ExternalDeclaration ed : tree.getChildren()) {
            if (!(ed instanceof DeclarationExternalDeclaration ded)) continue;
            if (!(ded.getDeclaration() instanceof TypeAndInitDeclaration taid)) continue;
            TypeQualifier q = taid.getType().getTypeQualifier();
            if (q != null && q.getParts().stream().anyMatch(p -> p instanceof StorageQualifier)) continue; // const/uniform/buffer/shared
            for (DeclarationMember m : taid.getMembers()) {
                Initializer init = m.getInitializer();
                if (init == null) continue;
                String name = m.getName().getName();
                String expr = print(init);
                if (!readsNonConstant(expr, nonConstGlobals, userFunctions)) continue;
                if (!(init instanceof ExpressionInitializer)) {
                    throw new UnsupportedPackException("global '" + name + "' uses a non-constant initializer list");
                }
                boolean unsized = (m.getArraySpecifier() != null && print(m.getArraySpecifier()).replace(" ", "").contains("[]"))
                        || (taid.getType().getTypeSpecifier().getArraySpecifier() != null
                        && print(taid.getType().getTypeSpecifier().getArraySpecifier()).replace(" ", "").contains("[]"));
                if (unsized) throw new UnsupportedPackException("implicitly sized global array '" + name + "' with a non-constant initializer");
                hoisted.add(name + " = " + expr + ";");
                init.detachAndDelete();
            }
        }
        return hoisted;
    }

    private static final Pattern IDENTIFIER = Pattern.compile("(?<![A-Za-z0-9_.])([A-Za-z_][A-Za-z0-9_]*)");

    private static boolean readsNonConstant(String expr, Set<String> nonConstGlobals, Set<String> userFunctions) {
        Matcher m = IDENTIFIER.matcher(expr);
        while (m.find()) {
            String id = m.group(1);
            if (nonConstGlobals.contains(id) || userFunctions.contains(id)) return true;
        }
        return false;
    }

    private void insertHoisted(CompoundStatement mainBody, List<String> hoisted) {
        if (hoisted.isEmpty()) return;
        List<Statement> statements = mainBody.getStatements();
        int at = 0;
        for (int i = 0; i < statements.size(); i++) {
            if (print(statements.get(i)).replace(" ", "").equals("_vert_init();")) {
                at = i + 1;
                break;
            }
        }
        List<String> code = new ArrayList<>();
        if (at == 0) code.add("_vert_init();"); // idempotent; hoisted initializers may read _vert_* values
        code.addAll(hoisted);
        statements.addAll(at, t.parseStatements(root, code.toArray(new String[0])));
    }

    private void replaceVertInit() {
        CompoundStatement body = tree.getOneFunctionDefinitionBody("_vert_init");
        for (Statement s : new ArrayList<>(body.getStatements())) s.detachAndDelete();
        body.getStatements().addAll(t.parseStatements(root, vertInitBody().split("\n")));
        // sanity: it must still be a function definition
        if (!(body.getParent() instanceof FunctionDefinition)) throw new UnsupportedPackException("_vert_init is not a function definition");
    }

    // ---------------------------------------------------------------------------------------------------------------

    static String print(ASTNode node) {
        return ASTPrinter.printSimple(node).trim();
    }

    private static final Pattern EXTENSION = Pattern.compile("#\\s*extension\\s+([A-Za-z0-9_]+)\\s*:\\s*([A-Za-z]+)");

    /**
     * Normalizes a pack {@code #extension} line for the mesh header. Directives for the extensions the header itself
     * requires (and {@code all}) are dropped so a pack can't disable them; {@code require} becomes {@code enable}, so an
     * extension the driver doesn't expose in the mesh stage only warns (code that really needs it still fails to
     * compile, which blacklists the pack as before).
     */
    static String extensionLine(String printed) {
        Matcher m = EXTENSION.matcher(printed);
        if (!m.find()) return null;
        String name = m.group(1);
        String behavior = m.group(2).toLowerCase(java.util.Locale.ROOT);
        if (name.equals("all") || name.equals("GL_NV_mesh_shader") || name.equals("GL_NV_gpu_shader5") || name.equals("GL_EXT_mesh_shader")) {
            return null;
        }
        if (behavior.equals("require")) behavior = "enable";
        return "#extension " + name + " : " + behavior;
    }

    private static String stripArray(String printedType, String printedArray) {
        if (printedArray.isEmpty()) return printedType;
        String t = printedType.trim();
        if (t.endsWith(printedArray)) return t.substring(0, t.length() - printedArray.length()).trim();
        int bracket = t.indexOf('[');
        if (bracket < 0) throw new UnsupportedPackException("cannot split array type " + printedType);
        return t.substring(0, bracket).trim();
    }

    static String renameWordsInFragment(String fragment, Set<String> words) {
        String out = fragment;
        for (String w : words) {
            out = Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(w) + "(?![A-Za-z0-9_])").matcher(out)
                    .replaceAll(Matcher.quoteReplacement(ReservedWords.PREFIX + w));
        }
        return out;
    }
}
