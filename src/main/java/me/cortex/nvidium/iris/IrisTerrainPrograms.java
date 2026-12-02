package me.cortex.nvidium.iris;

import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.config.StatisticsLoggingLevel;
import me.cortex.nvidium.config.TranslucencySortingLevel;
import me.cortex.nvidium.iris.IrisTerrainProgram.Kind;
import me.jellysquid.mods.sodium.client.gl.shader.ShaderConstants;
import me.jellysquid.mods.sodium.client.gl.shader.ShaderParser;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.gl.framebuffer.GlFramebuffer;
import net.irisshaders.iris.pipeline.SodiumTerrainPipeline;
import net.irisshaders.iris.pipeline.WorldRenderingPipeline;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.NVMeshShader;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/** CONTRACT (owner: Iris glue agent D). Program set for the current Iris pipeline, cached by
 *  (SodiumTerrainPipeline identity, PipelineManager.getVersionCounterForSodiumShaderReload()).
 *  Render thread only. */
public class IrisTerrainPrograms {
    private static final String TASK_OPAQUE = "leatherjacket:terrain/iris/task.glsl";
    private static final String TASK_TRANSLUCENT = "leatherjacket:terrain/iris/translucent_task.glsl";
    private static final String MESH_LAYOUT = "leatherjacket:terrain/iris/mesh_layout.glsl";
    private static final String MESH_WRAPPER = "leatherjacket:terrain/iris/mesh_wrapper.glsl";

    /** Spec minimum for GL_MAX_MESH_TOTAL_MEMORY_SIZE_NV. */
    private static final int MIN_MESH_MEMORY = 16384;

    // ---- cache ----
    private static SodiumTerrainPipeline cachedStp = null;
    private static int cachedVersion = Integer.MIN_VALUE;
    private static boolean cachedSeparateAo = false;//NVD_SEPARATE_AO is baked into the mesh stage
    private static IrisTerrainPrograms cached = null;
    private static UnsupportedPackException cachedFailure = null;
    private static boolean warnedNoPipeline = false;
    private static int maxMeshMemory = -1;

    /** @return programs for the current pipeline, or null if Iris has no SodiumTerrainPipeline right now (transient).
     *  @throws UnsupportedPackException if the pack can't be supported (caller blacklists via IrisCompat). The failure is
     *  cached for the same (pipeline, version) key, so calling again just rethrows without recompiling. */
    public static IrisTerrainPrograms current() throws UnsupportedPackException {
        SodiumTerrainPipeline stp = IrisCompat.currentTerrainPipeline();
        if (stp == null) {
            if (!warnedNoPipeline) {
                warnedNoPipeline = true;
                Nvidium.LOGGER.info("[Nvidium/Iris] No Iris SodiumTerrainPipeline available yet; skipping terrain draws until it exists");
            }
            return null;
        }
        warnedNoPipeline = false;
        int version = Iris.getPipelineManager().getVersionCounterForSodiumShaderReload();

        boolean separateAo = IrisMode.separateAo;
        if (stp == cachedStp && version == cachedVersion && separateAo == cachedSeparateAo) {
            if (cachedFailure != null) throw cachedFailure;
            if (cached != null) return cached;
        }

        deleteAll();
        cachedStp = stp;
        cachedVersion = version;
        cachedSeparateAo = separateAo;
        long start = System.nanoTime();
        try {
            cached = build(stp);
            Nvidium.LOGGER.info("[Nvidium/Iris] Built Iris terrain programs for pack '{}' in {} ms (opaque {} quads/meshlet, translucent {}, shadow {})",
                    Iris.getCurrentPackName(), (System.nanoTime() - start) / 1_000_000,
                    cached.opaque.quadsPerMeshlet(), cached.translucent.quadsPerMeshlet(),
                    cached.shadowOpaque != null || cached.shadowTranslucent != null ? "yes" : "no");
            return cached;
        } catch (UnsupportedPackException e) {
            cachedFailure = e;
            throw e;
        } catch (Throwable t) {
            UnsupportedPackException e = new UnsupportedPackException("unexpected error while building Iris terrain programs: " + t, t);
            IrisDebugDump.write("unexpected", "log", IrisDebugDump.stackTrace(t));
            cachedFailure = e;
            throw e;
        } finally {
            drainGlErrors("program build");
        }
    }

    /** Delete all cached GL programs (world renderer teardown). The next {@link #current()} rebuilds. */
    public static void deleteAll() {
        if (cached != null) {
            cached.deletePrograms();
        }
        cached = null;
        cachedFailure = null;
        cachedStp = null;
        cachedVersion = Integer.MIN_VALUE;
    }

    // ---- instance ----
    private final SodiumTerrainPipeline stp;
    private final IrisTerrainProgram opaque;
    private final IrisTerrainProgram translucent;
    private final IrisTerrainProgram shadowOpaque;
    private final IrisTerrainProgram shadowTranslucent;

    // Solid/cutout split partners (perf §3.4), built lazily the first time the split is wanted for this pipeline.
    private IrisTerrainProgram solid = null, shadowSolid = null;
    private boolean solidResolved = false, shadowSolidResolved = false;
    private String solidStatus = "not built", shadowSolidStatus = "not built";

    // Depth prepass pair (perf §4.4), built lazily the first time depth_prepass is on for this pipeline.
    private IrisTerrainProgram prepassDepth = null, prepassColour = null;
    private boolean prepassResolved = false;
    private String prepassStatus = "not built";

    private IrisTerrainPrograms(SodiumTerrainPipeline stp, IrisTerrainProgram opaque, IrisTerrainProgram translucent,
                                IrisTerrainProgram shadowOpaque, IrisTerrainProgram shadowTranslucent) {
        this.stp = stp;
        this.opaque = opaque;
        this.translucent = translucent;
        this.shadowOpaque = shadowOpaque;
        this.shadowTranslucent = shadowTranslucent;
    }

    public IrisTerrainProgram opaque() { return opaque; }
    public IrisTerrainProgram translucent() { return translucent; }
    /** null when the pack has no shadow pass. */
    public IrisTerrainProgram shadowOpaque() { return shadowOpaque; }
    /** null when the pack has no shadow pass. */
    public IrisTerrainProgram shadowTranslucent() { return shadowTranslucent; }

    // ---- solid/cutout split (perf plan §3.4) ----

    private static final Pattern DISCARD = Pattern.compile("\\bdiscard\\b");

    /** Why a patched fragment shader can't take the split (null = it can): any discard or gl_FragDepth write removes the
     *  early-depth benefit, so the old single-draw path (cutout program for every opaque quad) is kept. Conservative
     *  text scan of the Iris-patched (preprocessed) source; a false positive only disables the optimisation. */
    static String splitBlocker(String fs) {
        if (fs == null) return "the pack has no such fragment shader";
        if (fs.contains("gl_FragDepth")) return "the fragment shader writes gl_FragDepth";
        if (DISCARD.matcher(fs).find()) return "the fragment shader can discard";
        return null;
    }

    /**
     * Makes sure the gbuffer (shadow = false) or shadow (shadow = true) split partner exists if it can, and attaches it
     * to its cutout program. Runs at most once per pipeline and pair; failures only disable the split (logged once),
     * they never blacklist the pack. Call outside the NV client-state section (it may compile programs).
     */
    public void ensureSplit(boolean shadow) {
        if (shadow ? shadowSolidResolved : solidResolved) return;
        IrisTerrainProgram cutout = shadow ? shadowOpaque : opaque;
        String status;
        IrisTerrainProgram built = null;
        long start = System.nanoTime();
        try {
            if (cutout == null) {
                status = "off (no " + (shadow ? "shadow" : "terrain") + " cutout program)";
            } else if (shadow) {
                String fs = opt(stp.getShadowFragmentShaderSource());
                String vs = opt(stp.getShadowVertexShaderSource());
                String why = splitBlocker(fs);
                if (why != null) {
                    status = "off (" + why + ")";
                } else if (vs == null) {
                    status = "off (no shadow vertex shader)";
                } else {
                    built = buildProgram(stp, Kind.SHADOW_SOLID, vs, fs);
                    status = "on";
                }
            } else {
                String fs = opt(stp.getTerrainSolidFragmentShaderSource());
                String vs = opt(stp.getTerrainSolidVertexShaderSource());
                String why = splitBlocker(fs);
                if (why != null) {
                    status = "off (" + why + ")";
                } else if (vs == null) {
                    status = "off (no terrain solid vertex shader)";
                } else if (opt(stp.getTerrainSolidGeometryShaderSource()) != null) {
                    status = "off (the solid program has a geometry shader)";
                } else if (solidHasTessellation()) {
                    status = "off (the solid program has tessellation shaders)";
                } else if (stp.getTerrainSolidFramebuffer() == null) {
                    status = "off (no terrain solid framebuffer)";
                } else {
                    built = buildProgram(stp, Kind.SOLID, vs, fs);
                    status = "on";
                }
            }
        } catch (Throwable t) {
            status = "off (build failed: " + t.getMessage() + ")";
            Nvidium.LOGGER.warn("[Nvidium/Iris] Could not build the {} program; the solid/cutout split stays off for this pack: {}",
                    shadow ? "shadow solid" : "terrain solid", t.toString());
            built = null;
        } finally {
            drainGlErrors("split program build");
        }
        if (shadow) {
            shadowSolid = built;
            shadowSolidStatus = status;
            shadowSolidResolved = true;
        } else {
            solid = built;
            solidStatus = status;
            solidResolved = true;
        }
        if (cutout != null) {
            cutout.setSplitSolid(built);
        }
        Nvidium.LOGGER.info("[Nvidium/Iris] Solid/cutout split ({}) for pack '{}': {}{}", shadow ? "shadow" : "gbuffer",
                safePackName(), status, built != null ? " (" + (System.nanoTime() - start) / 1_000_000 + " ms, " + built.quadsPerMeshlet() + " quads/meshlet)" : "");
    }

    private static String safePackName() {
        try {
            return String.valueOf(Iris.getCurrentPackName());
        } catch (Throwable t) {
            return "?";
        }
    }

    // ---- depth prepass (perf plan §4.4, opt-in config depth_prepass) ----

    /** Depth-only fragment stage of the DEPTH_PREPASS program. Writes nothing: colour writes are masked during the
     *  prepass draw and depth comes from the rasterizer (no gl_FragDepth, no discard => early depth). */
    static final String DEPTH_ONLY_FRAGMENT = "#version 460 core\nvoid main() {\n}\n";

    /**
     * Makes sure the gbuffer depth prepass pair (DEPTH_PREPASS + SOLID_INVARIANT) exists if it can, and attaches it
     * to the opaque (cutout) program. Runs at most once per pipeline; failures only leave the prepass off (logged once),
     * they never blacklist the pack. Call outside the NV client-state section (it compiles two programs).
     * <p>Only quads the Iris SOLID program would draw take part (no discard / gl_FragDepth in its patched fragment
     * shader), so the prepass never needs alpha testing. Both programs use the same composed task + mesh stage with an
     * invariant gl_Position, so the colour draw's depth equals the prepass depth (plus a polygon-offset safety margin).
     */
    public void ensurePrepass() {
        if (prepassResolved) return;
        prepassResolved = true;
        String status;
        IrisTerrainProgram depth = null, colour = null;
        long start = System.nanoTime();
        try {
            String fs = opt(stp.getTerrainSolidFragmentShaderSource());
            String vs = opt(stp.getTerrainSolidVertexShaderSource());
            String why = splitBlocker(fs);
            if (opaque == null) {
                status = "off (no terrain cutout program)";
            } else if (why != null) {
                status = "off (" + why + ")";
            } else if (vs == null) {
                status = "off (no terrain solid vertex shader)";
            } else if (opt(stp.getTerrainSolidGeometryShaderSource()) != null) {
                status = "off (the solid program has a geometry shader)";
            } else if (solidHasTessellation()) {
                status = "off (the solid program has tessellation shaders)";
            } else if (stp.getTerrainSolidFramebuffer() == null) {
                status = "off (no terrain solid framebuffer)";
            } else {
                // First try invariant + precise position math; if the driver rejects the 'precise' re-qualification,
                // fall back to invariant only (the polygon-offset margin covers what precise would have guaranteed).
                RuntimeException first = null;
                for (boolean precise : new boolean[]{true, false}) {
                    try {
                        depth = buildProgram(stp, Kind.DEPTH_PREPASS, vs, fs, precise);
                        colour = buildProgram(stp, Kind.SOLID_INVARIANT, vs, fs, precise);
                        first = null;
                        break;
                    } catch (RuntimeException e) {
                        if (depth != null) {
                            try { depth.delete(); } catch (Throwable ignored) { }
                            depth = null;
                        }
                        colour = null;
                        if (first == null) first = e;
                        if (precise) {
                            Nvidium.LOGGER.warn("[Nvidium/Iris] Depth prepass build with precise position failed ({}), retrying with invariant only", e.getMessage());
                        }
                    }
                }
                if (first != null) throw first;
                status = "on";
            }
        } catch (Throwable t) {
            status = "off (build failed: " + t.getMessage() + ")";
            Nvidium.LOGGER.warn("[Nvidium/Iris] Could not build the depth prepass programs; the depth prepass stays off for this pack: {}", t.toString());
            if (depth != null) {
                try { depth.delete(); } catch (Throwable ignored) { }
            }
            if (colour != null) {
                try { colour.delete(); } catch (Throwable ignored) { }
            }
            depth = null;
            colour = null;
        } finally {
            drainGlErrors("depth prepass program build");
        }
        prepassDepth = depth;
        prepassColour = colour;
        prepassStatus = status;
        if (opaque != null) {
            opaque.setPrepass(depth, colour);
        }
        Nvidium.LOGGER.info("[Nvidium/Iris] Depth prepass for pack '{}': {}{}", safePackName(), status,
                depth != null ? " (" + (System.nanoTime() - start) / 1_000_000 + " ms, depth " + depth.quadsPerMeshlet()
                        + " / colour " + colour.quadsPerMeshlet() + " quads/meshlet)" : "");
    }

    /** One-line depth prepass status for debug output (F3 / logs). */
    public String prepassStatus() {
        if (Nvidium.config == null || !Nvidium.config.depth_prepass) {
            return "off (config)";
        }
        if (!Nvidium.config.iris_split_solid) {
            return "off (needs Separate solid terrain)";
        }
        if (!"on".equals(prepassStatus)) return prepassStatus;
        if (opaque == null || !opaque.hasPrepass()) return "off (disabled after a runtime error, see log)";
        return prepassStatus;
    }

    /** Depth prepass status of the currently cached programs, or null if none are built. Never throws. */
    public static String currentPrepassStatus() {
        IrisTerrainPrograms p = cached;
        return p == null ? null : p.prepassStatus();
    }

    /** One-line split status for debug output (F3 / logs). */
    public String splitStatus() {
        return "split gbuffer: " + liveStatus(solidStatus, opaque) + ", shadow: " + liveStatus(shadowSolidStatus, shadowOpaque);
    }

    //Build status, corrected for what is true right now: the config kill switch, or a runtime failure that dropped the split
    private static String liveStatus(String built, IrisTerrainProgram cutout) {
        if (!"on".equals(built)) return built;
        if (cutout == null || !cutout.hasSplitSolid()) return "off (disabled after a runtime error, see log)";
        if (Nvidium.config != null && !Nvidium.config.iris_split_solid) return "off (config)";
        return built;
    }

    // ---- shadow voxelization guard (perf plan2 §1.3) ----
    // Packs that voxelize the world in the shadow pass (Complementary COLORED_LIGHTING: imageAtomicMax in the shadow VS;
    // BSL MULTICOLORED_BLOCKLIGHT: imageStore) need every shadow section inside the voxel volume drawn, whether or not it
    // lands in the shadow map. Any opt-in that drops shadow geometry Iris+Sodium would draw (XY clip, light-face cull,
    // distance cap, shadow occlusion, light-reach cull) would silently drop those writes, so ShadowPass forces them off
    // (effective flags only; the user's config is never changed) while this reports a reason. Image stores/atomics,
    // SSBO writes and atomic counters run for hidden / off-map geometry too, so all of them count as side effects.
    private static final Pattern SHADOW_SIDE_EFFECT = Pattern.compile(
            "\\b(imageStore|imageAtomic\\w*|atomicCounter\\w*|atomic(Add|Min|Max|And|Or|Xor|Exchange|CompSwap))\\s*\\("
            + "|\\bbuffer\\s+\\w+\\s*\\{"
            + "|\\bstd430\\b");
    // Occluders are rasterized at their undisplaced positions, so a shadow vertex/geometry stage that moves solid
    // geometry by a position-dependent amount (world curvature: y -= dot(xz, xz) / size) can make the occlusion test
    // wrong by far more than ShadowOcclusion.SLACK_BLOCKS. The sources are already preprocessed with the pack options,
    // so an option that is off leaves nothing to match. Conservative: a match only disables the opt-in.
    private static final Pattern SHADOW_DISPLACEMENT = Pattern.compile(
            "(?i)\\b\\w*curvature\\w*\\b"
            + "|\\.y\\s*[-+]?=[^;]*\\bdot\\s*\\(\\s*([\\w.]+)\\.xz\\s*,\\s*\\1\\.xz\\s*\\)");
    private String shadowSideEffect;
    private boolean shadowSideEffectResolved;
    private String shadowVoxel;
    private boolean shadowVoxelResolved;
    private static boolean warnedVoxelReflection;

    /**
     * Voxelization guard (plan2 §1.3): null if nothing indicates that the pack's shadow pass writes anything besides the
     * shadow map, else a short human-readable reason. Fires on any of
     * <ul>
     *   <li>Iris's own {@code ShadowRenderer.packHasVoxelization} (the pack has a shadow geometry shader; Iris 1.7.6 also
     *       has {@code setUsesImages}, but nothing calls it, so image use is only caught by the source scan below), read
     *       by reflection, optional;</li>
     *   <li>{@code shadow.culling=reversed} in the pack's shaders.properties ({@code ShadowRenderer.packCullingState},
     *       reflection; at run time ShadowPass also treats the Iris reversed frustum class itself as voxelizing);</li>
     *   <li>an image store / image atomic / atomic counter / SSBO in the shadow vertex, geometry, cutout fragment or
     *       fragment shader (Iris-patched, already preprocessed with the pack options).</li>
     * </ul>
     * Resolved once per pipeline (the reflection part once the owning Iris pipeline is current). Never throws.
     * Consumers: ShadowPass (forces the shadow opt-ins off, F3), ShadowOcclusion (through {@link #shadowOcclusionBlocker}),
     * the Shader Perf options page.
     */
    public String shadowWritesImages() {
        if (!shadowVoxelResolved) {
            String why = null;
            boolean done = true;
            try {
                // 1) Iris's own detection + the pack's culling directive
                WorldRenderingPipeline wrp = IrisCompat.currentPipeline();
                if (wrp != null && wrp.getSodiumTerrainPipeline() == stp) {
                    why = irisVoxelizationReason(wrp);
                } else {
                    done = false;//not the current pipeline (GUI call during a transition): retry later
                }
                // 2) source scan of every shadow stage
                if (why == null) {
                    String[][] stages = {
                            {"shadow vertex", opt(stp.getShadowVertexShaderSource())},
                            {"shadow geometry", opt(stp.getShadowGeometryShaderSource())},
                            {"shadow cutout fragment", opt(stp.getShadowCutoutFragmentShaderSource())},
                            {"shadow fragment", opt(stp.getShadowFragmentShaderSource())},
                    };
                    for (String[] st : stages) {
                        if (st[1] == null) continue;
                        var m = SHADOW_SIDE_EFFECT.matcher(st[1]);
                        if (m.find()) {
                            why = "the " + st[0] + " shader writes images/buffers ('" + m.group().trim() + "'), e.g. voxelization";
                            break;
                        }
                    }
                }
            } catch (Throwable t) {
                why = "could not read the pack's shadow shader sources (" + t + ")";
            }
            if (why != null || done) {
                shadowVoxel = why;
                shadowVoxelResolved = true;
                if (why != null) {
                    Nvidium.LOGGER.info("[LeatherJacket/Iris] Shadow voxelization guard active for pack '{}': {}. Shadow XY clip, light-face cull, distance cap, occlusion and light-reach culling are forced off for it.", safePackName(), why);
                }
            } else {
                return null;
            }
        }
        return shadowVoxel;
    }

    /** Iris ShadowRenderer.packHasVoxelization / packCullingState by reflection; null if neither applies or unreadable. */
    private static String irisVoxelizationReason(WorldRenderingPipeline wrp) {
        try {
            Object sr = readField(wrp, "shadowRenderer");
            if (sr == null) return null;//no shadow pass
            Object state = readField(sr, "packCullingState");
            if (state instanceof Enum<?> e && e.name().equals("REVERSED")) {
                return "the pack uses reversed shadow culling (shadow.culling=reversed, voxel volume)";
            }
            Object vox = readField(sr, "packHasVoxelization");
            if (vox instanceof Boolean b && b) {
                return "Iris detected voxelization in the shadow pass";
            }
        } catch (Throwable t) {
            if (!warnedVoxelReflection) {
                warnedVoxelReflection = true;
                Nvidium.LOGGER.info("[LeatherJacket/Iris] Could not read Iris's shadow voxelization state ({}); relying on the shadow shader scan and the shadow frustum type", t.toString());
            }
        }
        return null;
    }

    private static Object readField(Object o, String name) throws ReflectiveOperationException {
        for (Class<?> c = o.getClass(); c != null; c = c.getSuperclass()) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(o.getClass().getName() + "." + name);
    }

    /** {@link #shadowWritesImages()} of the currently cached programs; null if none are built. Never throws. */
    public static String currentShadowWritesImages() {
        IrisTerrainPrograms p = cached;
        try {
            return p == null ? null : p.shadowWritesImages();
        } catch (Throwable t) {
            return null;
        }
    }

    // ---- shadow occlusion gating (perf plan §4.3) ----
    // Shadow occlusion culling removes hidden shadow geometry, which is only invisible if the pack's shadow programs have
    // no side effects beyond depth/colour of the frontmost fragment: the voxelization guard above covers image/SSBO
    // writes and atomics (any of them disables occlusion for the pack); world curvature is checked here on top.

    /** null if the pack's shadow stages look side-effect free, else a short reason. Scanned once per pipeline. */
    public String shadowOcclusionBlocker() {
        if (!shadowSideEffectResolved) {
            String why = null;
            try {
                if (shadowOpaque == null && shadowTranslucent == null) {
                    why = "the pack has no shadow terrain programs";
                } else {
                    String voxel = shadowWritesImages();
                    if (voxel == null && !shadowVoxelResolved) {
                        //Owning Iris pipeline not current (transition): not known yet, refuse for now, retry next call
                        return "the Iris pipeline is not current yet";
                    }
                    why = voxel;
                    if (why == null) {
                        why = shadowDisplacement();
                    }
                }
            } catch (Throwable t) {
                why = "could not read the pack's shadow shader sources (" + t + ")";
            }
            shadowSideEffectResolved = true;
            shadowSideEffect = why;
            if (why != null) {
                Nvidium.LOGGER.info("[LeatherJacket/Iris] Shadow occlusion culling unavailable for pack '{}': {}", safePackName(), why);
            }
        }
        return shadowSideEffect;
    }

    private String shadowDisplacement;
    private boolean shadowDisplacementResolved;

    /**
     * null if the pack's shadow vertex/geometry stages do not visibly move terrain by a position-dependent amount, else a
     * short reason (world curvature, e.g. BSL WORLD_CURVATURE: y -= dot(xz, xz) / size). Both shadow occlusion and the
     * light-reach cull reason about undisplaced block positions, so a match disables both. Scanned once per pipeline;
     * a read failure counts as a match (conservative). Never throws.
     */
    public String shadowDisplacement() {
        if (!shadowDisplacementResolved) {
            String why = null;
            try {
                String[][] stages = {
                        {"shadow vertex", opt(stp.getShadowVertexShaderSource())},
                        {"shadow geometry", opt(stp.getShadowGeometryShaderSource())},
                };
                for (String[] st : stages) {
                    if (st[1] == null) continue;
                    var d = SHADOW_DISPLACEMENT.matcher(st[1]);
                    if (d.find()) {
                        String g = d.group().trim();
                        if (g.length() > 60) g = g.substring(0, 60) + "...";
                        why = "the " + st[0] + " shader displaces terrain, e.g. world curvature ('" + g + "')";
                        break;
                    }
                }
            } catch (Throwable t) {
                why = "could not read the pack's shadow shader sources (" + t + ")";
            }
            shadowDisplacement = why;
            shadowDisplacementResolved = true;
        }
        return shadowDisplacement;
    }

    /**
     * {@link #shadowDisplacement()} of the currently cached programs; "no Iris terrain programs" if none (conservative:
     * callers treat any non-null value as "do not cull"). Never throws.
     */
    public static String currentShadowDisplacement() {
        IrisTerrainPrograms p = cached;
        try {
            return p == null ? "no Iris terrain programs" : p.shadowDisplacement();
        } catch (Throwable t) {
            return "could not read the pack's shadow shader sources";
        }
    }

    /** {@link #shadowOcclusionBlocker()} of the currently cached programs; "no Iris terrain programs" if none. */
    public static String currentShadowOcclusionBlocker() {
        IrisTerrainPrograms p = cached;
        return p == null ? "no Iris terrain programs" : p.shadowOcclusionBlocker();
    }

    /** Split status of the currently cached programs, or null if none are built. Never throws. */
    public static String currentSplitStatus() {
        IrisTerrainPrograms p = cached;
        return p == null ? null : p.splitStatus();
    }

    private void deletePrograms() {
        if (opaque != null) opaque.setSplitSolid(null);
        if (shadowOpaque != null) shadowOpaque.setSplitSolid(null);
        if (opaque != null) opaque.setPrepass(null, null);
        for (IrisTerrainProgram p : new IrisTerrainProgram[]{opaque, translucent, shadowOpaque, shadowTranslucent, solid, shadowSolid, prepassDepth, prepassColour}) {
            if (p != null) {
                try {
                    p.delete();
                } catch (Throwable t) {
                    Nvidium.LOGGER.warn("[Nvidium/Iris] Failed to delete program", t);
                }
            }
        }
    }

    // ---- building ----

    private static String opt(Optional<String> o) {
        return o == null ? null : o.orElse(null);
    }

    private static boolean hasTessellation(Optional<String> control, Optional<String> eval) {
        return opt(control) != null || opt(eval) != null;
    }

    /** The terrain solid program has a tessellation stage (the split / prepass partners can't be built from it). */
    private boolean solidHasTessellation() {
        return hasTessellation(stp.getTerrainSolidTessControlShaderSource(), stp.getTerrainSolidTessEvalShaderSource());
    }

    private static IrisTerrainPrograms build(SodiumTerrainPipeline stp) {
        // When Nvidium renders, Iris's IrisChunkProgramOverrides never runs, so the patched sources don't exist yet.
        // The ChunkVertexType argument is unused by Iris (1.6.11 and 1.7.6).
        stp.patchShaders(null);

        // ---- framebuffer checks (occlusion culling needs the depth attachment) ----
        checkFramebuffer("terrain solid", stp.getTerrainSolidFramebuffer());
        checkFramebuffer("translucent", stp.getTranslucentFramebuffer());

        boolean shadow = stp.hasShadowPass();

        // ---- geometry shader checks (any pass Nvidium draws) ----
        if (opt(stp.getTerrainCutoutGeometryShaderSource()) != null) {
            throw new UnsupportedPackException("shaderpack uses a geometry shader for terrain (gbuffers_terrain / cutout)");
        }
        if (opt(stp.getTranslucentGeometryShaderSource()) != null) {
            throw new UnsupportedPackException("shaderpack uses a geometry shader for translucent terrain (gbuffers_water)");
        }
        if (shadow && opt(stp.getShadowGeometryShaderSource()) != null) {
            throw new UnsupportedPackException("shaderpack uses a geometry shader in the shadow pass");
        }
        // ---- tessellation checks (Iris 1.7+; the mesh stage replaces the vertex stage, nothing can feed tessellation) ----
        if (hasTessellation(stp.getTerrainCutoutTessControlShaderSource(), stp.getTerrainCutoutTessEvalShaderSource())) {
            throw new UnsupportedPackException("shaderpack uses tessellation shaders for terrain (gbuffers_terrain / cutout)");
        }
        if (hasTessellation(stp.getTranslucentTessControlShaderSource(), stp.getTranslucentTessEvalShaderSource())) {
            throw new UnsupportedPackException("shaderpack uses tessellation shaders for translucent terrain (gbuffers_water)");
        }
        if (shadow && hasTessellation(stp.getShadowTessControlShaderSource(), stp.getShadowTessEvalShaderSource())) {
            throw new UnsupportedPackException("shaderpack uses tessellation shaders in the shadow pass");
        }

        List<IrisTerrainProgram> built = new ArrayList<>(4);
        try {
            IrisTerrainProgram opaque = buildProgram(stp, Kind.OPAQUE,
                    require(stp.getTerrainCutoutVertexShaderSource(), "terrain cutout vertex"),
                    require(stp.getTerrainCutoutFragmentShaderSource(), "terrain cutout fragment"));
            built.add(opaque);
            IrisTerrainProgram translucent = buildProgram(stp, Kind.TRANSLUCENT,
                    require(stp.getTranslucentVertexShaderSource(), "translucent vertex"),
                    require(stp.getTranslucentFragmentShaderSource(), "translucent fragment"));
            built.add(translucent);

            IrisTerrainProgram shadowOpaque = null, shadowTranslucent = null;
            String shadowVs = shadow ? opt(stp.getShadowVertexShaderSource()) : null;
            if (shadowVs != null) {
                if (stp.getShadowFramebuffer() == null) {
                    throw new UnsupportedPackException("shaderpack has a shadow pass but no shadow framebuffer");
                }
                // Iris returns no program (and Sodium's would be used) when a stage is missing; mirror that with null.
                String shadowCutoutFs = opt(stp.getShadowCutoutFragmentShaderSource());
                String shadowFs = opt(stp.getShadowFragmentShaderSource());
                if (shadowCutoutFs != null) {
                    shadowOpaque = buildProgram(stp, Kind.SHADOW_OPAQUE, shadowVs, shadowCutoutFs);
                    built.add(shadowOpaque);
                }
                if (shadowFs != null) {
                    shadowTranslucent = buildProgram(stp, Kind.SHADOW_TRANSLUCENT, shadowVs, shadowFs);
                    built.add(shadowTranslucent);
                }
            } else if (shadow) {
                Nvidium.LOGGER.warn("[Nvidium/Iris] Iris reports a shadow pass but there is no shadow vertex shader; terrain will not cast shadows");
            }
            return new IrisTerrainPrograms(stp, opaque, translucent, shadowOpaque, shadowTranslucent);
        } catch (Throwable t) {
            for (IrisTerrainProgram p : built) {
                try {
                    p.delete();
                } catch (Throwable ignored) {
                }
            }
            throw t;
        }
    }

    private static void checkFramebuffer(String name, GlFramebuffer fb) {
        if (fb == null) {
            throw new UnsupportedPackException("Iris has no " + name + " framebuffer");
        }
        if (!fb.hasDepthAttachment()) {
            throw new UnsupportedPackException("Iris " + name + " framebuffer has no depth attachment (Nvidium occlusion culling needs depth)");
        }
    }

    private static String require(Optional<String> src, String what) {
        String s = opt(src);
        if (s == null) {
            throw new UnsupportedPackException("Iris produced no " + what + " shader source");
        }
        return s;
    }

    private static IrisTerrainProgram buildProgram(SodiumTerrainPipeline stp, Kind kind, String vs, String fs) {
        return buildProgram(stp, kind, vs, fs, kind.invariantPosition);
    }

    /** @param precisePosition only for kinds with an invariant position: also mark iris_vs_Position precise. */
    private static IrisTerrainProgram buildProgram(SodiumTerrainPipeline stp, Kind kind, String vs, String fs, boolean precisePosition) {
        MeshShaderConverter.Result conv;
        try {
            // A depth-only kind is converted against the real pack FS too, so its mesh body is identical to its colour
            // partner's; only the composed fragment stage differs (compileAndLink).
            conv = MeshShaderConverter.convert(vs, fs);
            if (conv == null || conv.body() == null || conv.fragment() == null) {
                throw new UnsupportedPackException("converter returned no result");
            }
        } catch (Throwable t) {
            IrisDebugDump.write(kind.id, "iris.vsh", vs);
            IrisDebugDump.write(kind.id, "iris.fsh", fs);
            IrisDebugDump.write(kind.id, "log", "Mesh shader conversion failed for " + kind.id + ":\n" + IrisDebugDump.stackTrace(t));
            throw new UnsupportedPackException(kind.id + ": mesh shader conversion failed: " + t.getMessage(), t);
        }

        int quads = pickQuadsPerMeshlet(kind, conv.outputSlots());
        int program;
        try {
            program = compileAndLink(kind, vs, fs, conv, quads, precisePosition);
        } catch (CompileFailure f) {
            if (quads == 8 && f.retryWithFewerQuads) {
                Nvidium.LOGGER.warn("[Nvidium/Iris] {} failed to build with 8 quads/meshlet, retrying with 4", kind.id);
                try {
                    quads = 4;
                    program = compileAndLink(kind, vs, fs, conv, quads, precisePosition);
                } catch (CompileFailure f2) {
                    throw new UnsupportedPackException(kind.id + ": " + f2.getMessage() + " (also failed with 8 quads/meshlet: " + f.getMessage() + ")");
                }
            } else {
                throw new UnsupportedPackException(kind.id + ": " + f.getMessage());
            }
        }

        try {
            return new IrisTerrainProgram(kind, program, quads, stp);
        } catch (Throwable t) {
            GL20C.glDeleteProgram(program);
            IrisDebugDump.write(kind.id, "log", "Iris uniform/sampler setup failed for " + kind.id + ":\n" + IrisDebugDump.stackTrace(t));
            throw new UnsupportedPackException(kind.id + ": Iris uniform/sampler setup failed: " + t, t);
        }
    }

    // ---- meshlet sizing (§4.4) ----

    private static int maxMeshMemory() {
        if (maxMeshMemory < 0) {
            int v = 0;
            try {
                v = GL11C.glGetInteger(NVMeshShader.GL_MAX_MESH_TOTAL_MEMORY_SIZE_NV);
            } catch (Throwable t) {
                Nvidium.LOGGER.warn("[Nvidium/Iris] Querying GL_MAX_MESH_TOTAL_MEMORY_SIZE_NV failed", t);
            }
            drainGlErrors("GL_MAX_MESH_TOTAL_MEMORY_SIZE_NV query");
            if (v <= 0) {
                Nvidium.LOGGER.warn("[Nvidium/Iris] GL_MAX_MESH_TOTAL_MEMORY_SIZE_NV unavailable, assuming spec minimum {}", MIN_MESH_MEMORY);
                v = MIN_MESH_MEMORY;
            } else {
                Nvidium.LOGGER.info("[Nvidium/Iris] GL_MAX_MESH_TOTAL_MEMORY_SIZE_NV = {}", v);
            }
            maxMeshMemory = v;
        }
        return maxMeshMemory;
    }

    /** Mesh output memory for q quads: 4q vertices x (outSlots + gl_Position) vec4s + 2q triangles x 3 indices (4 B, conservative). */
    static long meshMemoryBytes(int quads, int outputSlots) {
        return (long) quads * 4 * (outputSlots + 1) * 16 + (long) quads * 2 * 3 * 4;
    }

    private static int pickQuadsPerMeshlet(Kind kind, int outputSlots) {
        int slots = Math.max(outputSlots, 0);
        int limit = maxMeshMemory();
        for (int q : new int[]{8, 4}) {
            if (meshMemoryBytes(q, slots) <= limit) {
                if (q != 8) {
                    Nvidium.LOGGER.info("[Nvidium/Iris] {} uses {} output slots; using {} quads/meshlet", kind.id, slots, q);
                }
                return q;
            }
        }
        throw new UnsupportedPackException(kind.id + ": vertex shader outputs too many varyings (" + slots + " vec4 slots need "
                + meshMemoryBytes(4, slots) + " bytes at 4 quads/meshlet, GPU limit is " + limit + ")");
    }

    // ---- source composition (contract "B <-> C: mesh shader composition") ----

    /** Same defines as {@link me.cortex.nvidium.sodiumCompat.ShaderLoader}, except translucency sorting is capped at
     *  SECTIONS (the Iris mesh wrapper has no per-quad GPU sort, synthesis §2.2). */
    private static ShaderConstants.Builder baseDefines() {
        var builder = ShaderConstants.builder();
        if (Nvidium.IS_DEBUG) {
            builder.add("DEBUG");
        }
        for (int i = 1; i <= Nvidium.config.statistics_level.ordinal(); i++) {
            builder.add("STATISTICS_" + StatisticsLoggingLevel.values()[i].name());
        }
        int sortCap = Math.min(Nvidium.config.translucency_sorting_level.ordinal(), TranslucencySortingLevel.SECTIONS.ordinal());
        for (int i = 1; i <= sortCap; i++) {
            builder.add("TRANSLUCENCY_SORTING_" + TranslucencySortingLevel.values()[i].name());
        }
        return builder;
    }

    private static void addNvdDefines(ShaderConstants.Builder b, Kind kind, int quads) {
        b.add("NVD_QUADS_PER_MESHLET", Integer.toString(quads));
        if (kind.translucent) b.add("NVD_TRANSLUCENT");
        if (kind.shadow) b.add("NVD_SHADOW");
    }

    static String composeTask(Kind kind, int quads) {
        var b = baseDefines();
        addNvdDefines(b, kind, quads);
        return ShaderParser.parseShader("#import <" + (kind.translucent ? TASK_TRANSLUCENT : TASK_OPAQUE) + ">", b.build());
    }

    static String composeMesh(Kind kind, int quads, MeshShaderConverter.Result conv) {
        return composeMesh(kind, quads, conv, kind.invariantPosition);
    }

    /** @param precisePosition with kind.invariantPosition: also re-qualify iris_vs_Position as precise. */
    static String composeMesh(Kind kind, int quads, MeshShaderConverter.Result conv, boolean precisePosition) {
        StringBuilder sb = new StringBuilder(conv.body().length() + 16384);
        // 1. header + pack extensions
        sb.append("#version 460 core\n");
        sb.append("#extension GL_NV_mesh_shader : require\n");
        sb.append("#extension GL_NV_gpu_shader5 : require\n");
        // The wrapper's scene UBO has NV pointer members (same as occlusion/scene.glsl). Nvidium's own shaders compile
        // with gpu_shader5 alone on NVIDIA; enable shader_buffer_load explicitly anyway (warn-only if unknown).
        sb.append("#extension GL_NV_shader_buffer_load : enable\n");
        if (conv.extensions() != null) {
            for (String ext : conv.extensions()) {
                if (ext == null) continue;
                String line = ext.strip();
                if (!line.isEmpty()) sb.append(line).append('\n');
            }
        }
        // 2. NVD_* defines (reserved prefix, safe ahead of pack code)
        var nvd = ShaderConstants.builder();
        addNvdDefines(nvd, kind, quads);
        // Vertex byte 6 holds AO instead of the light low nibbles when the pack sets separateAo (A -> B contract);
        // the wrapper decodes it according to this define. IrisMode.separateAo is fixed per RSM / pipeline.
        if (IrisMode.separateAo) nvd.add("NVD_SEPARATE_AO");
        // Depth prepass pair: invariant (+ precise) gl_Position, see mesh_wrapper.glsl. Never set for the default kinds.
        if (kind.invariantPosition) {
            nvd.add("NVD_INVARIANT_POSITION");
            if (precisePosition) nvd.add("NVD_PRECISE_POSITION");
        }
        appendLines(sb, nvd.build().getDefineStrings());
        // 3. mesh layout
        appendLines(sb, ShaderParser.parseShader("#import <" + MESH_LAYOUT + ">"));
        // 4. converted pack vertex code
        sb.append(conv.body());
        if (!conv.body().endsWith("\n")) sb.append('\n');
        // 5. Nvidium's generic defines (DEBUG, STATISTICS_*, TRANSLUCENCY_SORTING_*) only AFTER the pack code so they
        //    can't rewrite pack identifiers, then the wrapper (+ its #imports) which defines main().
        appendLines(sb, baseDefines().build().getDefineStrings());
        appendLines(sb, ShaderParser.parseShader("#import <" + MESH_WRAPPER + ">"));
        return sb.toString();
    }

    private static void appendLines(StringBuilder sb, List<String> lines) {
        for (String l : lines) {
            sb.append(l).append('\n');
        }
    }

    // ---- compile / link ----

    private static final class CompileFailure extends Exception {
        final boolean retryWithFewerQuads;

        CompileFailure(String msg, boolean retryWithFewerQuads) {
            super(msg);
            this.retryWithFewerQuads = retryWithFewerQuads;
        }
    }

    private static int compileAndLink(Kind kind, String irisVs, String irisFs, MeshShaderConverter.Result conv, int quads,
                                      boolean precisePosition) throws CompileFailure {
        String name = kind.id + "-q" + quads;
        String task, mesh;
        try {
            task = composeTask(kind, quads);
            mesh = composeMesh(kind, quads, conv, precisePosition);
        } catch (Throwable t) {
            IrisDebugDump.write(name, "log", "Failed to load/compose Nvidium Iris shader sources:\n" + IrisDebugDump.stackTrace(t));
            throw new CompileFailure("failed to compose shader sources: " + t, false);
        }
        String frag = kind.depthOnly ? DEPTH_ONLY_FRAGMENT : conv.fragment();

        StringBuilder log = new StringBuilder();
        log.append("Nvidium Iris program '").append(kind.id).append("' (NVD_QUADS_PER_MESHLET=").append(quads)
                .append(", output slots=").append(conv.outputSlots()).append(")\n");

        int ts = compileShader(NVMeshShader.GL_TASK_SHADER_NV, "task", task, log);
        int ms = compileShader(NVMeshShader.GL_MESH_SHADER_NV, "mesh", mesh, log);
        int fs = compileShader(GL20C.GL_FRAGMENT_SHADER, "fragment", frag, log);

        if (ts == 0 || ms == 0 || fs == 0) {
            for (int s : new int[]{ts, ms, fs}) if (s != 0) GL20C.glDeleteShader(s);
            String failed = (ts == 0 ? "task " : "") + (ms == 0 ? "mesh " : "") + (fs == 0 ? "fragment " : "");
            dump(name, task, mesh, frag, irisVs, irisFs, log.toString());
            Nvidium.LOGGER.error("[Nvidium/Iris] {} shader compilation failed ({}), see {}\n{}", name, failed.trim(), IrisDebugDump.dir(), log);
            throw new CompileFailure("shader compilation failed (" + failed.trim() + ")", ms == 0 && ts != 0 && fs != 0);
        }

        int program = GL20C.glCreateProgram();
        GL20C.glAttachShader(program, ts);
        GL20C.glAttachShader(program, ms);
        GL20C.glAttachShader(program, fs);
        GL20C.glLinkProgram(program);
        GL20C.glDetachShader(program, ts);
        GL20C.glDetachShader(program, ms);
        GL20C.glDetachShader(program, fs);
        GL20C.glDeleteShader(ts);
        GL20C.glDeleteShader(ms);
        GL20C.glDeleteShader(fs);

        String linkLog = GL20C.glGetProgramInfoLog(program);
        boolean linked = GL20C.glGetProgrami(program, GL20C.GL_LINK_STATUS) == GL11C.GL_TRUE;
        log.append("=== link: ").append(linked ? "OK" : "FAILED").append('\n');
        if (linkLog != null && !linkLog.isBlank()) log.append(linkLog).append('\n');

        if (!linked) {
            GL20C.glDeleteProgram(program);
            dump(name, task, mesh, frag, irisVs, irisFs, log.toString());
            Nvidium.LOGGER.error("[Nvidium/Iris] {} program link failed, see {}\n{}", name, IrisDebugDump.dir(), log);
            throw new CompileFailure("program link failed", true);
        }

        if (Nvidium.IS_DEBUG) {
            dump(name, task, mesh, frag, irisVs, irisFs, log.toString());
        } else if (linkLog != null && !linkLog.isBlank()) {
            Nvidium.LOGGER.info("[Nvidium/Iris] {} link log:\n{}", name, linkLog);
        }
        return program;
    }

    /** @return shader id, or 0 on failure (the shader is deleted). Appends status + info log to {@code log}. */
    private static int compileShader(int type, String stage, String src, StringBuilder log) {
        int shader = GL20C.glCreateShader(type);
        if (shader == 0) {
            log.append("=== ").append(stage).append(": glCreateShader failed\n");
            return 0;
        }
        GL20C.glShaderSource(shader, src);
        GL20C.glCompileShader(shader);
        String info = GL20C.glGetShaderInfoLog(shader);
        boolean ok = GL20C.glGetShaderi(shader, GL20C.GL_COMPILE_STATUS) == GL11C.GL_TRUE;
        log.append("=== ").append(stage).append(": ").append(ok ? "OK" : "FAILED").append('\n');
        if (info != null && !info.isBlank()) log.append(info).append('\n');
        if (!ok) {
            GL20C.glDeleteShader(shader);
            return 0;
        }
        return shader;
    }

    private static void dump(String name, String task, String mesh, String frag, String irisVs, String irisFs, String log) {
        IrisDebugDump.write(name, "task", task);
        IrisDebugDump.write(name, "mesh", mesh);
        IrisDebugDump.write(name, "frag", frag);
        IrisDebugDump.write(name, "iris.vsh", irisVs);
        IrisDebugDump.write(name, "iris.fsh", irisFs);
        IrisDebugDump.write(name, "log", log);
    }

    private static void drainGlErrors(String where) {
        int err, n = 0;
        while ((err = GL11C.glGetError()) != GL11C.GL_NO_ERROR && n++ < 64) {
            Nvidium.LOGGER.warn("[Nvidium/Iris] GL error 0x{} after {}", Integer.toHexString(err), where);
        }
    }
}
