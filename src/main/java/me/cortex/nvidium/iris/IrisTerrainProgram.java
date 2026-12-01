package me.cortex.nvidium.iris;

import me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;

/** CONTRACT (owner: Iris glue agent D). One linked task+mesh+fragment program built from a pack program. */
public class IrisTerrainProgram {
    public static final int MODE_PRIMARY = 0, MODE_TEMPORAL = 1, MODE_SHADOW = 2;

    /** Binds the right Iris framebuffer for this program's kind, calls pass.startDrawing(), binds program, textures
     *  (atlas unit 0, lightmap unit 2), alpha test, blend/buffer overrides, Iris uniforms/samplers/images and matrices.
     *  Must be called BEFORE Nvidium enables NV unified client states. */
    public void begin(ChunkRenderMatrices matrices, TerrainRenderPass pass) { throw new UnsupportedOperationException(); }
    /** Re-binds just the GL program (+ texture units 0/2) after Nvidium's own occlusion programs were used. */
    public void rebind() { throw new UnsupportedOperationException(); }
    /** glProgramUniform1ui(nvd_taskMode). */
    public void setTaskMode(int mode) { throw new UnsupportedOperationException(); }
    /** Undo begin(): clear Iris active uniforms/samplers, restore blend override, program 0, pass.endDrawing(),
     *  rebind MC main framebuffer. Must be called AFTER NV unified client states are disabled. */
    public void end(TerrainRenderPass pass) { throw new UnsupportedOperationException(); }
    public int programId() { throw new UnsupportedOperationException(); }
    /** NVD_QUADS_PER_MESHLET this program was compiled with (8 or 4). Task dispatch math must use it. */
    public int quadsPerMeshlet() { throw new UnsupportedOperationException(); }
    public void delete() {}
}
