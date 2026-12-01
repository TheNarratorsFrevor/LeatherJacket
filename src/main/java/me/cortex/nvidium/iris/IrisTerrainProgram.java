package me.cortex.nvidium.iris;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import me.cortex.nvidium.Nvidium;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import me.jellysquid.mods.sodium.client.util.TextureUtil;
import net.coderbot.iris.gl.IrisRenderSystem;
import net.coderbot.iris.gl.blending.BlendModeOverride;
import net.coderbot.iris.gl.blending.BufferBlendOverride;
import net.coderbot.iris.gl.framebuffer.GlFramebuffer;
import net.coderbot.iris.gl.program.ProgramImages;
import net.coderbot.iris.gl.program.ProgramSamplers;
import net.coderbot.iris.gl.program.ProgramUniforms;
import net.coderbot.iris.pipeline.SodiumTerrainPipeline;
import net.coderbot.iris.samplers.IrisSamplers;
import net.coderbot.iris.uniforms.CapturedRenderingState;
import net.coderbot.iris.uniforms.custom.CustomUniforms;
import net.minecraft.client.MinecraftClient;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL41C;

import java.util.List;

/** CONTRACT (owner: Iris glue agent D). One linked task+mesh+fragment program built from a pack program. */
public class IrisTerrainProgram {
    public static final int MODE_PRIMARY = 0, MODE_TEMPORAL = 1, MODE_SHADOW = 2;
    /** Quad filter bits OR-ed into nvd_taskMode (opaque task only, see terrain/iris/task.glsl): all opaque quads
     *  (default), solid quads only, cutout quads only. Never pass a filter to a translucent program. */
    public static final int FILTER_ALL = 0, FILTER_SOLID = 1 << 2, FILTER_CUTOUT = 2 << 2;

    /** Which Iris program / framebuffer this is. */
    enum Kind {
        OPAQUE("opaque", false, false),
        TRANSLUCENT("translucent", true, false),
        SHADOW_OPAQUE("shadow_opaque", false, true),
        SHADOW_TRANSLUCENT("shadow_translucent", true, true),
        // Solid/cutout split partners (perf §3.4). Appended last: the offline harness indexes the first four by ordinal.
        /** Iris GBUFFER_SOLID: terrain solid sources, AlphaTest.ALWAYS, solid blend/buffer overrides, solid FB. */
        SOLID("solid", false, false),
        /** Iris SHADOW (non-cutout) program with the OPAQUE task/payload: shadow VS + getShadowFragmentShaderSource. */
        SHADOW_SOLID("shadow_solid", false, true);

        final String id;
        final boolean translucent;
        final boolean shadow;

        Kind(String id, boolean translucent, boolean shadow) {
            this.id = id;
            this.translucent = translucent;
            this.shadow = shadow;
        }
    }

    private final Kind kind;
    private final int program;
    private final int quadsPerMeshlet;
    private final SodiumTerrainPipeline stp;
    private final GlFramebuffer framebuffer;
    private final BlendModeOverride blendOverride;
    private final List<BufferBlendOverride> bufferOverrides;
    private final boolean hasBufferOverrides;
    private final float alphaRef;
    private final CustomUniforms customUniforms;

    private final ProgramUniforms uniforms;
    private final ProgramSamplers samplers;
    private final ProgramImages images;

    private final int locModelView, locModelViewInv, locProjection, locProjectionInv, locNormal;
    private final int locFogColor, locFogStart, locFogEnd;
    private final int locTaskMode;

    private boolean deleted = false;
    private boolean warnedNoTaskMode = false;
    private int lastTaskMode = -1;

    /** Solid/cutout split partner (OPAQUE -> SOLID, SHADOW_OPAQUE -> SHADOW_SOLID), null when the split is unavailable
     *  for this pack/pair. Set by IrisTerrainPrograms. */
    private IrisTerrainProgram splitSolid = null;
    /** Latched in begin(): whether raster() splits this pass (config may change between passes, never within one). */
    private boolean splitThisPass = false;

    /** Takes ownership of the linked {@code program}; on exception here the caller deletes it. */
    IrisTerrainProgram(Kind kind, int program, int quadsPerMeshlet, SodiumTerrainPipeline stp) {
        this.kind = kind;
        this.program = program;
        this.quadsPerMeshlet = quadsPerMeshlet;
        this.stp = stp;

        switch (kind) {
            case SOLID -> {
                // Iris IrisChunkProgramOverrides: GBUFFER_SOLID uses the solid FB, solid overrides and AlphaTest.ALWAYS
                this.framebuffer = stp.getTerrainSolidFramebuffer();
                this.blendOverride = stp.getTerrainSolidBlendOverride();
                this.bufferOverrides = stp.getTerrainSolidBufferOverrides();
                this.alphaRef = net.coderbot.iris.gl.blending.AlphaTest.ALWAYS.getReference();
            }
            case OPAQUE -> {
                // Iris binds the solid framebuffer for every non-reverse-order pass (IrisChunkProgramOverrides.bindFramebuffer)
                this.framebuffer = stp.getTerrainSolidFramebuffer();
                this.blendOverride = stp.getTerrainCutoutBlendOverride();
                this.bufferOverrides = stp.getTerrainCutoutBufferOverrides();
                this.alphaRef = stp.getTerrainCutoutAlpha() == null ? 0.1f
                        : stp.getTerrainCutoutAlpha().orElse(net.coderbot.iris.pipeline.newshader.AlphaTests.ONE_TENTH_ALPHA).getReference();
            }
            case TRANSLUCENT -> {
                this.framebuffer = stp.getTranslucentFramebuffer();
                this.blendOverride = stp.getTranslucentBlendOverride();
                this.bufferOverrides = stp.getTranslucentBufferOverrides();
                this.alphaRef = stp.getTranslucentAlpha() == null ? 0.0f
                        : stp.getTranslucentAlpha().orElse(net.coderbot.iris.gl.blending.AlphaTest.ALWAYS).getReference();
            }
            default -> {
                this.framebuffer = stp.getShadowFramebuffer();
                this.blendOverride = stp.getShadowBlendOverride();
                this.bufferOverrides = stp.getShadowBufferOverrides();
                this.alphaRef = stp.getShadowAlpha() == null ? 0.1f
                        : stp.getShadowAlpha().orElse(net.coderbot.iris.pipeline.newshader.AlphaTests.ONE_TENTH_ALPHA).getReference();
            }
        }
        this.hasBufferOverrides = bufferOverrides != null && !bufferOverrides.isEmpty();
        this.customUniforms = stp.getCustomUniforms();

        // Same as IrisChunkShaderInterface's constructor
        ProgramUniforms.Builder builder = stp.initUniforms(program);
        if (customUniforms != null) {
            customUniforms.mapholderToPass(builder, this);
        }
        this.uniforms = builder.buildUniforms();
        this.samplers = kind.shadow ? stp.initShadowSamplers(program) : stp.initTerrainSamplers(program);
        this.images = kind.shadow ? stp.initShadowImages(program) : stp.initTerrainImages(program);

        this.locModelView = GL20C.glGetUniformLocation(program, "iris_ModelViewMatrix");
        this.locModelViewInv = GL20C.glGetUniformLocation(program, "iris_ModelViewMatrixInverse");
        this.locProjection = GL20C.glGetUniformLocation(program, "iris_ProjectionMatrix");
        this.locProjectionInv = GL20C.glGetUniformLocation(program, "iris_ProjectionMatrixInverse");
        this.locNormal = GL20C.glGetUniformLocation(program, "iris_NormalMatrix");
        this.locFogColor = GL20C.glGetUniformLocation(program, "iris_FogColor");
        this.locFogStart = GL20C.glGetUniformLocation(program, "iris_FogStart");
        this.locFogEnd = GL20C.glGetUniformLocation(program, "iris_FogEnd");
        this.locTaskMode = GL20C.glGetUniformLocation(program, "nvd_taskMode");
        if (locTaskMode < 0) {
            Nvidium.LOGGER.warn("[Nvidium/Iris] Program {} has no active 'nvd_taskMode' uniform; task mode switching is a no-op", kind.id);
            warnedNoTaskMode = true;
        }
        setTaskMode(kind.shadow ? MODE_SHADOW : MODE_PRIMARY);
    }

    Kind kind() {
        return kind;
    }

    /** Binds the right Iris framebuffer for this program's kind, calls pass.startDrawing(), binds program, textures
     *  (atlas unit 0, lightmap unit 2), alpha test, blend/buffer overrides, Iris uniforms/samplers/images and matrices.
     *  Must be called BEFORE Nvidium enables NV unified client states.
     *  <p>Also resets {@code nvd_taskMode} to MODE_PRIMARY (gbuffer) / MODE_SHADOW (shadow programs). */
    public void begin(ChunkRenderMatrices matrices, TerrainRenderPass pass) {
        if (deleted) throw new IllegalStateException("IrisTerrainProgram " + kind.id + " used after delete");

        // Iris: IrisChunkProgramOverrides.bindFramebuffer
        if (framebuffer != null) {
            framebuffer.bind();
        }
        // Iris: MixinShaderChunkRenderer.iris$begin
        if (kind.shadow) {
            RenderSystem.disableCull();
        }
        if (pass != null) {
            pass.startDrawing();
        }
        GlStateManager._glUseProgram(program);

        // Iris: IrisChunkShaderInterface.setupState
        IrisRenderSystem.bindTextureToUnit(GL11C.GL_TEXTURE_2D, IrisSamplers.ALBEDO_TEXTURE_UNIT, TextureUtil.getBlockTextureId());
        IrisRenderSystem.bindTextureToUnit(GL11C.GL_TEXTURE_2D, IrisSamplers.LIGHTMAP_TEXTURE_UNIT, TextureUtil.getLightTextureId());
        GlStateManager._activeTexture(GL20C.GL_TEXTURE0 + IrisSamplers.LIGHTMAP_TEXTURE_UNIT);
        CapturedRenderingState.INSTANCE.setCurrentAlphaTest(alphaRef);

        if (blendOverride != null) {
            blendOverride.apply();
        }
        if (hasBufferOverrides) {
            for (BufferBlendOverride o : bufferOverrides) {
                o.apply();
            }
        }

        // IrisShaderFogComponent.setup
        if (locFogColor >= 0) {
            float[] c = RenderSystem.getShaderFogColor();
            GL41C.glProgramUniform4f(program, locFogColor, c[0], c[1], c[2], c[3]);
        }
        if (locFogStart >= 0) {
            GL41C.glProgramUniform1f(program, locFogStart, RenderSystem.getShaderFogStart());
        }
        if (locFogEnd >= 0) {
            GL41C.glProgramUniform1f(program, locFogEnd, RenderSystem.getShaderFogEnd());
        }

        uniforms.update();
        samplers.update();
        images.update();
        if (customUniforms != null) {
            customUniforms.push(this);
        }

        if (matrices != null) {
            setProjectionMatrix(matrices.projection());
            setModelViewMatrix(matrices.modelView());
        }

        setTaskMode(kind.shadow ? MODE_SHADOW : MODE_PRIMARY);

        // Solid/cutout split: the partner's per-program uniforms that only begin() sets (matrices, fog) are uploaded
        // here with DSA calls (no bind); the rest of its state is applied when raster() switches to it.
        splitThisPass = false;
        if (splitSolid != null && splitEnabledByConfig()) {
            try {
                splitSolid.uploadPassUniforms(matrices);
                splitThisPass = true;
            } catch (RuntimeException | LinkageError e) {
                disableSplit("uploading the " + splitSolid.kind.id + " pass uniforms failed: " + e, e);
            }
        }
    }

    private static boolean splitEnabledByConfig() {
        return Nvidium.config == null || Nvidium.config.iris_split_solid;
    }

    /** Fog + matrices only (DSA), as begin() sets them. */
    private void uploadPassUniforms(ChunkRenderMatrices matrices) {
        if (deleted) throw new IllegalStateException("IrisTerrainProgram " + kind.id + " used after delete");
        if (locFogColor >= 0) {
            float[] c = RenderSystem.getShaderFogColor();
            GL41C.glProgramUniform4f(program, locFogColor, c[0], c[1], c[2], c[3]);
        }
        if (locFogStart >= 0) {
            GL41C.glProgramUniform1f(program, locFogStart, RenderSystem.getShaderFogStart());
        }
        if (locFogEnd >= 0) {
            GL41C.glProgramUniform1f(program, locFogEnd, RenderSystem.getShaderFogEnd());
        }
        if (matrices != null) {
            setProjectionMatrix(matrices.projection());
            setModelViewMatrix(matrices.modelView());
        }
    }

    /**
     * Makes this program current in place of {@code previous} in the middle of a pass (solid/cutout split), exactly like
     * Iris switches between its per-pass programs: undo {@code previous}'s blend override (IrisChunkShaderInterface.restore),
     * then bind + IrisChunkShaderInterface.setupState for this program. Does not touch the framebuffer, the RenderLayer
     * state or the NV client states, so it is safe between Nvidium draws.
     */
    public void activateFrom(IrisTerrainProgram previous) {
        if (deleted) throw new IllegalStateException("IrisTerrainProgram " + kind.id + " used after delete");
        if (previous != null && (previous.blendOverride != null || previous.hasBufferOverrides)) {
            BlendModeOverride.restore();
        }
        GlStateManager._glUseProgram(program);
        IrisRenderSystem.bindTextureToUnit(GL11C.GL_TEXTURE_2D, IrisSamplers.ALBEDO_TEXTURE_UNIT, TextureUtil.getBlockTextureId());
        IrisRenderSystem.bindTextureToUnit(GL11C.GL_TEXTURE_2D, IrisSamplers.LIGHTMAP_TEXTURE_UNIT, TextureUtil.getLightTextureId());
        GlStateManager._activeTexture(GL20C.GL_TEXTURE0 + IrisSamplers.LIGHTMAP_TEXTURE_UNIT);
        CapturedRenderingState.INSTANCE.setCurrentAlphaTest(alphaRef);
        if (blendOverride != null) {
            blendOverride.apply();
        }
        if (hasBufferOverrides) {
            for (BufferBlendOverride o : bufferOverrides) {
                o.apply();
            }
        }
        uniforms.update();
        samplers.update();
        images.update();
        if (customUniforms != null) {
            customUniforms.push(this);
        }
    }

    /** The split partner to use for the pass begun last, or null (no split: draw everything with this program). */
    public IrisTerrainProgram splitSolidForPass() {
        return splitThisPass && !deleted ? splitSolid : null;
    }

    /** True while a split partner is attached (false after disableSplit or when none was built). */
    boolean hasSplitSolid() {
        return splitSolid != null && !deleted;
    }

    void setSplitSolid(IrisTerrainProgram solid) {
        this.splitSolid = solid;
        this.splitThisPass = false;
    }

    /** Permanently drops the split for this program (until the pipeline's programs are rebuilt). Never throws. */
    public void disableSplit(String reason, Throwable cause) {
        splitThisPass = false;
        if (splitSolid != null) {
            Nvidium.LOGGER.warn("[Nvidium/Iris] Disabling the solid/cutout split for {}: {}", kind.id, reason, cause);
            splitSolid = null;// the program itself is still owned (and deleted) by IrisTerrainPrograms
        }
    }

    // Same math as IrisChunkShaderInterface.setProjectionMatrix
    private void setProjectionMatrix(Matrix4fc matrix) {
        if (locProjection >= 0) {
            GL41C.glProgramUniformMatrix4fv(program, locProjection, false, matrix.get(new float[16]));
        }
        if (locProjectionInv >= 0) {
            Matrix4f inverted = new Matrix4f(matrix);
            inverted.invert();
            GL41C.glProgramUniformMatrix4fv(program, locProjectionInv, false, inverted.get(new float[16]));
        }
    }

    // Same math as IrisChunkShaderInterface.setModelViewMatrix
    private void setModelViewMatrix(Matrix4fc modelView) {
        if (locModelView >= 0) {
            GL41C.glProgramUniformMatrix4fv(program, locModelView, false, modelView.get(new float[16]));
        }
        if (locModelViewInv >= 0) {
            Matrix4f inverted = new Matrix4f(modelView);
            inverted.invert();
            GL41C.glProgramUniformMatrix4fv(program, locModelViewInv, false, inverted.get(new float[16]));
            if (locNormal >= 0) {
                inverted.transpose();
                GL41C.glProgramUniformMatrix3fv(program, locNormal, false, new Matrix3f(inverted).get(new float[9]));
            }
        } else if (locNormal >= 0) {
            Matrix3f normal = new Matrix3f(modelView);
            normal.invert();
            normal.transpose();
            GL41C.glProgramUniformMatrix3fv(program, locNormal, false, normal.get(new float[9]));
        }
    }

    /** Re-binds just the GL program (+ texture units 0/2) after Nvidium's own occlusion programs were used.
     *  Uses only plain GL / GlStateManager-cache-coherent calls, so it is safe while NV unified client states are on. */
    public void rebind() {
        if (deleted) throw new IllegalStateException("IrisTerrainProgram " + kind.id + " used after delete");
        GlStateManager._glUseProgram(program);
        IrisRenderSystem.bindTextureToUnit(GL11C.GL_TEXTURE_2D, IrisSamplers.ALBEDO_TEXTURE_UNIT, TextureUtil.getBlockTextureId());
        IrisRenderSystem.bindTextureToUnit(GL11C.GL_TEXTURE_2D, IrisSamplers.LIGHTMAP_TEXTURE_UNIT, TextureUtil.getLightTextureId());
    }

    /** glProgramUniform1ui(nvd_taskMode); mode may carry FILTER_* bits (opaque-task programs only). Redundant
     *  uploads are skipped (the value is per program and persists). */
    public void setTaskMode(int mode) {
        if (deleted) return;
        if (kind.translucent) {
            mode &= 3;// translucent_task.glsl has no filter modes
        }
        if (mode == lastTaskMode) return;
        if (locTaskMode < 0) {
            if (!warnedNoTaskMode) {
                warnedNoTaskMode = true;
                Nvidium.LOGGER.warn("[Nvidium/Iris] nvd_taskMode uniform missing in program {}", kind.id);
            }
            return;
        }
        GL41C.glProgramUniform1ui(program, locTaskMode, mode);
        lastTaskMode = mode;
    }

    /** Undo begin(): clear Iris active uniforms/samplers, restore blend override, program 0, pass.endDrawing(),
     *  rebind MC main framebuffer. Must be called AFTER NV unified client states are disabled. */
    public void end(TerrainRenderPass pass) {
        // Same order as Iris's MixinShaderChunkRenderer.iris$onEnd
        ProgramUniforms.clearActiveUniforms();
        ProgramSamplers.clearActiveSamplers();
        // IrisChunkProgramOverrides.unbindFramebuffer (getMainRenderTarget().bindWrite(false))
        MinecraftClient.getInstance().getFramebuffer().beginWrite(false);
        // IrisChunkShaderInterface.restore
        if (blendOverride != null || hasBufferOverrides) {
            BlendModeOverride.restore();
        }
        GlStateManager._glUseProgram(0);
        if (pass != null) {
            pass.endDrawing();
        }
        // Shadow: do not re-enable cull, Iris does that itself after the shadow pass.
    }

    public int programId() { return program; }

    /** NVD_QUADS_PER_MESHLET this program was compiled with (8 or 4). Task dispatch math must use it. */
    public int quadsPerMeshlet() { return quadsPerMeshlet; }

    public void delete() {
        if (deleted) return;
        deleted = true;
        GL20C.glDeleteProgram(program);
    }
}
