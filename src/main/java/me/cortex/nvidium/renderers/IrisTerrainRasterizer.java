package me.cortex.nvidium.renderers;

import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.iris.IrisCompat;
import me.cortex.nvidium.iris.IrisTerrainProgram;
import me.cortex.nvidium.iris.IrisTerrainPrograms;
import me.cortex.nvidium.iris.UnsupportedPackException;
import me.cortex.nvidium.sodiumCompat.IrisCheck;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;

import org.lwjgl.opengl.GL11C;
import org.lwjgl.system.MemoryStack;

import java.nio.ByteBuffer;

import static me.cortex.nvidium.RenderPipeline.GL_DRAW_INDIRECT_ADDRESS_NV;
import static org.lwjgl.opengl.NVMeshShader.glMultiDrawMeshTasksIndirectNV;
import static org.lwjgl.opengl.NVVertexBufferUnifiedMemory.glBufferAddressRangeNV;

/**
 * Terrain rasterizer used in Iris mode: draws the region command list with an Iris pack program
 * (task + converted mesh + pack fragment) instead of Nvidium's own terrain shaders.
 *
 * Only ever loaded/used when IrisMode.isActive() (which implies Iris is on the classpath). It references
 * only me.cortex.nvidium.iris.* types, never Iris classes directly.
 *
 * The program must already be bound (IrisTerrainProgram.begin(), or rebind() after Nvidium's occlusion
 * programs ran) and the NV unified client states + scene UBO address must be set up by the caller.
 */
public class IrisTerrainRasterizer extends Phase {
    public enum Kind { OPAQUE, TRANSLUCENT, SHADOW_OPAQUE, SHADOW_TRANSLUCENT }

    /**
     * Issue one bindless multi-draw over {@code regionCount} region commands ({count, firstTaskWorkgroup} pairs).
     * The CPU side has no per-meshlet dispatch math (one task workgroup per section, the task shader derives the
     * meshlet count from the quad count with NVD_QUADS_PER_MESHLET), so quadsPerMeshlet() is only validated here.
     */
    public void raster(IrisTerrainProgram program, int taskMode, int regionCount, long commandAddr) {
        if (regionCount <= 0) {
            return;
        }
        if (!validQpm(program)) {
            return;
        }
        glBufferAddressRangeNV(GL_DRAW_INDIRECT_ADDRESS_NV, 0, commandAddr, regionCount * 8L);//Bind the command buffer

        //Depth prepass (perf §4.4, opt-in depth_prepass, gbuffer only): depth-only solid draw, then the solid colour draw
        // with the invariant solid program, then the cutout draw. Only latched by begin() for the gbuffer OPAQUE program.
        IrisTerrainProgram prepassDepth = program.prepassDepthForPass();
        if (prepassDepth != null) {
            IrisTerrainProgram prepassColour = program.prepassColourForPass();
            if (prepassColour != null && validQpm(prepassDepth) && validQpm(prepassColour)
                    && rasterWithPrepass(program, prepassDepth, prepassColour, taskMode, regionCount)) {
                return;
            }
            //Not drawn (state unsuitable this pass, or the prepass failed and was disabled): normal path below
        }

        //Solid/cutout split (perf §3.4): when begin() latched a split partner for this pass, draw the solid quads with
        // the Iris SOLID program (no alpha discard, like Sodium+Iris), then the cutout quads with this (cutout) program.
        // Both draws use the same command list; the task shader filters per facing. Draw order matches Iris (solid pass
        // first). On return the cutout program is current again with its own state, as the caller expects.
        IrisTerrainProgram solid = program.splitSolidForPass();
        if (solid != null && validQpm(solid)) {
            boolean solidActive = false;
            try {
                solid.activateFrom(program);
                solidActive = true;
                solid.setTaskMode(taskMode | IrisTerrainProgram.FILTER_SOLID);
                glMultiDrawMeshTasksIndirectNV(0, regionCount, 0);
                program.activateFrom(solid);
                solidActive = false;
                program.setTaskMode(taskMode | IrisTerrainProgram.FILTER_CUTOUT);
                glMultiDrawMeshTasksIndirectNV(0, regionCount, 0);
                return;
            } catch (RuntimeException | LinkageError e) {
                //Never crash or lose terrain over the optimisation: drop the split and draw everything with the cutout program
                program.disableSplit("switching programs failed: " + e, e);
                if (solidActive) {
                    try {
                        program.activateFrom(solid);
                    } catch (RuntimeException | LinkageError e2) {
                        blacklist("IrisTerrainProgram state restore after a failed solid/cutout split failed: " + e2, e2);
                        return;
                    }
                }
                //Fall through: this frame may draw the solid quads twice (identical depth/colour), never zero times
            }
        }

        program.setTaskMode(taskMode);
        glMultiDrawMeshTasksIndirectNV(0, regionCount, 0);
    }

    /** Polygon offset of the depth-only draw: pushes the prepass depth slightly away from the camera so the colour
     *  draw (LEQUAL) passes even if the two programs' positions differed by a few ulp despite 'invariant'. The colour
     *  draw writes depth, so the final depth buffer holds exact values and the margin only costs a little overdraw on
     *  near-coplanar surfaces, never a visual change. */
    private static final float PREPASS_OFFSET_FACTOR = 1.0f, PREPASS_OFFSET_UNITS = 1.0f;

    /**
     * Prepass draw sequence. On return {@code program} (the cutout program) is current again with its own state, and
     * every raw GL state this changed (colour mask, polygon offset, depth func) is back to its value at entry.
     * @return true when the opaque quads were drawn (fully, or as much as possible after a failure that blacklisted the
     *         pack); false when nothing was drawn yet and the caller must use the normal path.
     */
    private boolean rasterWithPrepass(IrisTerrainProgram program, IrisTerrainProgram depth, IrisTerrainProgram colour,
                                      int taskMode, int regionCount) {
        //Snapshot the raw state this touches (cheap client-side gets on NVIDIA, only when the prepass is on)
        boolean depthTest = GL11C.glIsEnabled(GL11C.GL_DEPTH_TEST);
        boolean depthMask = GL11C.glGetBoolean(GL11C.GL_DEPTH_WRITEMASK);
        int depthFunc = GL11C.glGetInteger(GL11C.GL_DEPTH_FUNC);
        if (!depthTest || !depthMask || !(depthFunc == GL11C.GL_LEQUAL || depthFunc == GL11C.GL_LESS)) {
            //Without depth test + writes the prepass cannot help (and GREATER/ALWAYS/... would make it wrong)
            IrisGlState.warnOnce("prepassState", "LeatherJacket: depth prepass skipped: unexpected depth state (test="
                    + depthTest + ", mask=" + depthMask + ", func=0x" + Integer.toHexString(depthFunc) + ")");
            return false;
        }
        boolean[] colourMask = new boolean[4];
        try (var stack = MemoryStack.stackPush()) {
            ByteBuffer cm = stack.malloc(4);
            GL11C.glGetBooleanv(GL11C.GL_COLOR_WRITEMASK, cm);
            for (int i = 0; i < 4; i++) colourMask[i] = cm.get(i) != 0;
        }
        boolean offsetFill = GL11C.glIsEnabled(GL11C.GL_POLYGON_OFFSET_FILL);
        float offsetFactor = GL11C.glGetFloat(GL11C.GL_POLYGON_OFFSET_FACTOR);
        float offsetUnits = GL11C.glGetFloat(GL11C.GL_POLYGON_OFFSET_UNITS);

        IrisTerrainProgram current = program;
        int drawn = 0;//0 nothing, 1 depth, 2 depth + solid colour, 3 all
        try {
            // 1. depth only, solid quads
            depth.activateFrom(current);
            current = depth;
            depth.setTaskMode(taskMode | IrisTerrainProgram.FILTER_SOLID | IrisTerrainProgram.NO_STATS);
            GL11C.glColorMask(false, false, false, false);
            GL11C.glEnable(GL11C.GL_POLYGON_OFFSET_FILL);
            GL11C.glPolygonOffset(PREPASS_OFFSET_FACTOR, PREPASS_OFFSET_UNITS);
            GL11C.glDepthFunc(GL11C.GL_LEQUAL);
            glMultiDrawMeshTasksIndirectNV(0, regionCount, 0);
            drawn = 1;
            GL11C.glColorMask(colourMask[0], colourMask[1], colourMask[2], colourMask[3]);
            restorePolygonOffset(offsetFill, offsetFactor, offsetUnits);

            // 2. solid colour with the invariant solid program; LEQUAL so equal depth passes (depth writes stay on:
            //    exact final depth, and a surface within the offset margin behind the visible one is overwritten later)
            colour.activateFrom(current);
            current = colour;
            colour.setTaskMode(taskMode | IrisTerrainProgram.FILTER_SOLID);
            glMultiDrawMeshTasksIndirectNV(0, regionCount, 0);
            drawn = 2;
            GL11C.glDepthFunc(depthFunc);

            // 3. cutout quads with the cutout program, exactly as the split does
            program.activateFrom(current);
            current = program;
            program.setTaskMode(taskMode | IrisTerrainProgram.FILTER_CUTOUT);
            glMultiDrawMeshTasksIndirectNV(0, regionCount, 0);
            drawn = 3;
            return true;
        } catch (RuntimeException | LinkageError e) {
            program.disablePrepass("drawing failed after step " + drawn + ": " + e, e);
            try {
                GL11C.glColorMask(colourMask[0], colourMask[1], colourMask[2], colourMask[3]);
                restorePolygonOffset(offsetFill, offsetFactor, offsetUnits);
                GL11C.glDepthFunc(depthFunc);
                if (current != program) {
                    program.activateFrom(current);
                }
            } catch (RuntimeException | LinkageError e2) {
                blacklist("IrisTerrainProgram state restore after a failed depth prepass failed: " + e2, e2);
                return true;
            }
            //Steps 0-1: nothing visible drawn yet -> normal path. Step 2: the solid quads are drawn; redrawing them
            // in the normal path is harmless (same surfaces), and the cutout quads still need drawing.
            return drawn >= 3;
        }
    }

    private static void restorePolygonOffset(boolean enabled, float factor, float units) {
        GL11C.glPolygonOffset(factor, units);
        if (enabled) {
            GL11C.glEnable(GL11C.GL_POLYGON_OFFSET_FILL);
        } else {
            GL11C.glDisable(GL11C.GL_POLYGON_OFFSET_FILL);
        }
    }

    /**
     * Shadow-pass draw for the integrator (ShadowPass / RenderPipeline.renderShadowIris). Identical to
     * {@code raster(program, MODE_SHADOW, regionCount, commandAddr)}: for the SHADOW_OPAQUE program it performs the
     * SHADOW_SOLID + SHADOW_CUTOUT split automatically when available, for SHADOW_TRANSLUCENT it is a single draw.
     * The shadow scene UBO address must already be bound, exactly as before.
     */
    public void rasterShadow(IrisTerrainProgram program, int regionCount, long commandAddr) {
        raster(program, IrisTerrainProgram.MODE_SHADOW, regionCount, commandAddr);
    }

    private static boolean validQpm(IrisTerrainProgram program) {
        int qpm = program.quadsPerMeshlet();
        if (qpm != 8 && qpm != 4) {
            IrisGlState.warnOnce("qpm", "Iris terrain program reports unsupported quadsPerMeshlet=" + qpm + ", skipping terrain draw");
            return false;
        }
        return true;
    }

    public void delete() {
    }

    // ---------------------------------------------------------------------------------------------------------
    // Program resolution / lifecycle helpers (all failures are funnelled into IrisCompat.blacklistCurrent)
    // ---------------------------------------------------------------------------------------------------------

    /**
     * @return the program of the given kind for the current Iris pipeline, or null when terrain should not be
     *         drawn this frame (no pipeline yet, pack has no such program, or the pipeline is/was just blacklisted).
     */
    public static IrisTerrainProgram resolve(Kind kind) {
        if (!IrisCheck.IRIS_LOADED) {
            return null;
        }
        try {
            if (IrisCompat.isCurrentPipelineBlacklisted()) {
                return null;
            }
            IrisTerrainPrograms programs = IrisTerrainPrograms.current();
            if (programs == null) {
                IrisGlState.warnOnce("noPipeline", "Nvidium Iris mode: no Iris terrain pipeline available yet, skipping terrain draws (transient)");
                return null;
            }
            //Solid/cutout split partners are built lazily here (outside the NV client-state section) the first time
            // the split is wanted; ensureSplit never throws for split problems, it only leaves the split off.
            if (Nvidium.config == null || Nvidium.config.iris_split_solid) {
                if (kind == Kind.OPAQUE) {
                    programs.ensureSplit(false);
                } else if (kind == Kind.SHADOW_OPAQUE) {
                    programs.ensureSplit(true);
                }
            }
            //Depth prepass pair (gbuffer only, opt-in): built lazily on the first frame it is wanted; off = untouched
            if (kind == Kind.OPAQUE && Nvidium.config != null && Nvidium.config.depth_prepass && Nvidium.config.iris_split_solid) {
                programs.ensurePrepass();
            }
            return switch (kind) {
                case OPAQUE -> programs.opaque();
                case TRANSLUCENT -> programs.translucent();
                case SHADOW_OPAQUE -> programs.shadowOpaque();
                case SHADOW_TRANSLUCENT -> programs.shadowTranslucent();
            };
        } catch (UnsupportedPackException e) {
            blacklist(e.getMessage(), e);
            return null;
        } catch (RuntimeException | LinkageError e) {
            blacklist("Unexpected error while preparing Iris terrain programs: " + e, e);
            return null;
        }
    }

    /** True when the current Iris pipeline is blacklisted: Nvidium must not draw (or run its occlusion passes) for it
     *  any more; a world-renderer reload to Sodium+Iris is queued for the next frame. Never throws. */
    public static boolean isCurrentBlacklisted() {
        if (!IrisCheck.IRIS_LOADED) {
            return false;
        }
        try {
            return IrisCompat.isCurrentPipelineBlacklisted();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Blacklists the current Iris pipeline (Nvidium falls back to Sodium+Iris after the scheduled reload). Never throws. */
    public static void blacklist(String reason, Throwable cause) {
        IrisGlState.warnOnce("blacklist:" + reason, "Nvidium: disabling for the current shaderpack: " + reason, cause);
        if (!IrisCheck.IRIS_LOADED) {
            return;
        }
        try {
            IrisCompat.blacklistCurrent(reason, cause);
        } catch (Throwable t) {
            Nvidium.LOGGER.error("Nvidium: failed to blacklist current Iris pipeline", t);
        }
    }

    /** Calls program.begin(); on failure blacklists the pipeline, tries to undo, and returns false. */
    public static boolean begin(IrisTerrainProgram program, ChunkRenderMatrices matrices, TerrainRenderPass pass) {
        try {
            program.begin(matrices, pass);
            return true;
        } catch (RuntimeException | LinkageError e) {
            blacklist("IrisTerrainProgram.begin failed: " + e, e);
            try {
                program.end(pass);
            } catch (Throwable ignored) {
            }
            return false;
        }
    }

    /** Calls program.end(); failures are logged once and blacklist the pipeline. */
    public static void end(IrisTerrainProgram program, TerrainRenderPass pass) {
        try {
            program.end(pass);
        } catch (RuntimeException | LinkageError e) {
            blacklist("IrisTerrainProgram.end failed: " + e, e);
        }
    }
}
