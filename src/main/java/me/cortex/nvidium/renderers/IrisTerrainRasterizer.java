package me.cortex.nvidium.renderers;

import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.iris.IrisCompat;
import me.cortex.nvidium.iris.IrisTerrainProgram;
import me.cortex.nvidium.iris.IrisTerrainPrograms;
import me.cortex.nvidium.iris.UnsupportedPackException;
import me.cortex.nvidium.sodiumCompat.IrisCheck;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;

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
        int qpm = program.quadsPerMeshlet();
        if (qpm != 8 && qpm != 4) {
            IrisGlState.warnOnce("qpm", "Iris terrain program reports unsupported quadsPerMeshlet=" + qpm + ", skipping terrain draw");
            return;
        }
        program.setTaskMode(taskMode);
        glBufferAddressRangeNV(GL_DRAW_INDIRECT_ADDRESS_NV, 0, commandAddr, regionCount * 8L);//Bind the command buffer
        glMultiDrawMeshTasksIndirectNV(0, regionCount, 0);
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
