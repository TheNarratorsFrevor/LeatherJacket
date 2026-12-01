package me.cortex.nvidium.iris;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import me.cortex.nvidium.Nvidium;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import me.jellysquid.mods.sodium.client.util.TextureUtil;
import net.irisshaders.iris.gl.IrisRenderSystem;
import net.irisshaders.iris.gl.blending.BlendModeOverride;
import net.irisshaders.iris.gl.blending.BufferBlendOverride;
import net.irisshaders.iris.gl.framebuffer.GlFramebuffer;
import net.irisshaders.iris.gl.program.ProgramImages;
import net.irisshaders.iris.gl.program.ProgramSamplers;
import net.irisshaders.iris.gl.program.ProgramUniforms;
import net.irisshaders.iris.pipeline.SodiumTerrainPipeline;
import net.irisshaders.iris.samplers.IrisSamplers;
import net.irisshaders.iris.uniforms.CapturedRenderingState;
import net.irisshaders.iris.uniforms.custom.CustomUniforms;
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
    /** OR-ed into nvd_taskMode for the depth prepass draw (opaque task only): skip the STATISTICS_* counters, so a
     *  section is not counted twice when it is drawn by the prepass and again by the colour pass. */
    public static final int NO_STATS = 1 << 4;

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
        SHADOW_SOLID("shadow_solid", false, true),
        // Depth prepass pair (perf §4.4, config depth_prepass). Appended after the split partners (harness indexes by ordinal).
        /** Same as SOLID, but the mesh stage is built with an invariant (+ precise) gl_Position so that its depth is
         *  bit-identical to DEPTH_PREPASS. Used instead of SOLID for the solid colour draw while the prepass is on. */
        SOLID_INVARIANT("solid_invariant", false, false, true, false),
        /** Depth-only partner of SOLID_INVARIANT: same task + converted solid vertex code (same invariant position),
         *  empty fragment shader. Drawn with colour writes off before the gbuffer solid colour draw. */
        DEPTH_PREPASS("depth_prepass", false, false, true, true);

        final String id;
        final boolean translucent;
        final boolean shadow;
        /** Mesh stage redeclares gl_Position invariant (NVD_INVARIANT_POSITION, see mesh_wrapper.glsl). */
        final boolean invariantPosition;
        /** Fragment stage is an empty main() instead of the converted pack fragment shader. */
        final boolean depthOnly;

        Kind(String id, boolean translucent, boolean shadow) {
            this(id, translucent, shadow, false, false);
        }

        Kind(String id, boolean translucent, boolean shadow, boolean invariantPosition, boolean depthOnly) {
            this.id = id;
            this.translucent = translucent;
            this.shadow = shadow;
            this.invariantPosition = invariantPosition;
            this.depthOnly = depthOnly;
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
    /** nvd_ModelViewProjectionMatrix: only present when the converter's iris_reassociate_matrices rewrite used it. */
    private final int locModelViewProjection;
    private final int locFogColor, locFogStart, locFogEnd;
    private final int locTaskMode;
    /** Iris 1.7 {@code uniform vec2 u_TexCoordShrink} (see {@link #texCoordShrink()}), -1 when the program does not use it. */
    private final int locTexCoordShrink;

    private boolean deleted = false;
    private boolean warnedNoTaskMode = false;
    private int lastTaskMode = -1;

    /** Solid/cutout split partner (OPAQUE -> SOLID, SHADOW_OPAQUE -> SHADOW_SOLID), null when the split is unavailable
     *  for this pack/pair. Set by IrisTerrainPrograms. */
    private IrisTerrainProgram splitSolid = null;
    /** Latched in begin(): whether raster() splits this pass (config may change between passes, never within one). */
    private boolean splitThisPass = false;

    /** Depth prepass pair (OPAQUE only): depth-only program + the invariant solid colour program. Both null when the
     *  prepass is unavailable for this pack. Set by IrisTerrainPrograms. */
    private IrisTerrainProgram prepassDepth = null, prepassColour = null;
    /** Latched in begin(): whether raster() runs the depth prepass this pass. */
    private boolean prepassThisPass = false;

    /** Takes ownership of the linked {@code program}; on exception here the caller deletes it. */
    IrisTerrainProgram(Kind kind, int program, int quadsPerMeshlet, SodiumTerrainPipeline stp) {
        this.kind = kind;
        this.program = program;
        this.quadsPerMeshlet = quadsPerMeshlet;
        this.stp = stp;

        switch (kind) {
            case DEPTH_PREPASS -> {
                // Depth only: solid FB (its depth attachment), no colour output so no blend/buffer overrides
                this.framebuffer = stp.getTerrainSolidFramebuffer();
                this.blendOverride = null;
                this.bufferOverrides = null;
                this.alphaRef = net.irisshaders.iris.gl.blending.AlphaTest.ALWAYS.reference();
            }
            case SOLID, SOLID_INVARIANT -> {
                // Iris IrisChunkProgramOverrides: GBUFFER_SOLID uses the solid FB, solid overrides and AlphaTest.ALWAYS
                this.framebuffer = stp.getTerrainSolidFramebuffer();
                this.blendOverride = stp.getTerrainSolidBlendOverride();
                this.bufferOverrides = stp.getTerrainSolidBufferOverrides();
                this.alphaRef = net.irisshaders.iris.gl.blending.AlphaTest.ALWAYS.reference();
            }
            case OPAQUE -> {
                // Iris binds the solid framebuffer for every non-reverse-order pass (IrisChunkProgramOverrides.bindFramebuffer)
                this.framebuffer = stp.getTerrainSolidFramebuffer();
                this.blendOverride = stp.getTerrainCutoutBlendOverride();
                this.bufferOverrides = stp.getTerrainCutoutBufferOverrides();
                this.alphaRef = stp.getTerrainCutoutAlpha() == null ? 0.1f
                        : stp.getTerrainCutoutAlpha().orElse(net.irisshaders.iris.gl.blending.AlphaTests.ONE_TENTH_ALPHA).reference();
            }
            case TRANSLUCENT -> {
                this.framebuffer = stp.getTranslucentFramebuffer();
                this.blendOverride = stp.getTranslucentBlendOverride();
                this.bufferOverrides = stp.getTranslucentBufferOverrides();
                this.alphaRef = stp.getTranslucentAlpha() == null ? 0.0f
                        : stp.getTranslucentAlpha().orElse(net.irisshaders.iris.gl.blending.AlphaTest.ALWAYS).reference();
            }
            default -> {
                this.framebuffer = stp.getShadowFramebuffer();
                this.blendOverride = stp.getShadowBlendOverride();
                this.bufferOverrides = stp.getShadowBufferOverrides();
                this.alphaRef = stp.getShadowAlpha() == null ? 0.1f
                        : stp.getShadowAlpha().orElse(net.irisshaders.iris.gl.blending.AlphaTests.ONE_TENTH_ALPHA).reference();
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
        this.locModelViewProjection = GL20C.glGetUniformLocation(program, "nvd_ModelViewProjectionMatrix");
        this.locFogColor = GL20C.glGetUniformLocation(program, "iris_FogColor");
        this.locFogStart = GL20C.glGetUniformLocation(program, "iris_FogStart");
        this.locFogEnd = GL20C.glGetUniformLocation(program, "iris_FogEnd");
        this.locTaskMode = GL20C.glGetUniformLocation(program, "nvd_taskMode");
        this.locTexCoordShrink = GL20C.glGetUniformLocation(program, "u_TexCoordShrink");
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
        uploadTexCoordShrink();

        uniforms.update();
        samplers.update();
        images.update();
        if (customUniforms != null) {
            customUniforms.push(this);
        }

        if (matrices != null) {
            setProjectionMatrix(matrices.projection());
            setModelViewMatrix(matrices.modelView());
            setModelViewProjectionMatrix(matrices.projection(), matrices.modelView());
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

        // Depth prepass (gbuffer OPAQUE only; prepassDepth is never attached to any other program). Off = no work at all.
        prepassThisPass = false;
        if (prepassDepth != null && prepassColour != null && prepassEnabledByConfig()) {
            try {
                prepassDepth.uploadPassUniforms(matrices);
                prepassColour.uploadPassUniforms(matrices);
                prepassThisPass = true;
            } catch (RuntimeException | LinkageError e) {
                disablePrepass("uploading the depth prepass uniforms failed: " + e, e);
            }
        }
    }

    private static boolean splitEnabledByConfig() {
        return Nvidium.config == null || Nvidium.config.iris_split_solid;
    }

    //The prepass draws solid quads with the Iris SOLID program, so it is part of the solid/cutout split: turning the
    // split off (its kill switch) also turns the prepass off.
    private static boolean prepassEnabledByConfig() {
        return Nvidium.config != null && Nvidium.config.depth_prepass && Nvidium.config.iris_split_solid;
    }

    /** Depth-only program for the pass begun last, or null (no prepass this pass). Non-null implies
     *  {@link #prepassColourForPass()} is non-null too. */
    public IrisTerrainProgram prepassDepthForPass() {
        return prepassThisPass && !deleted && prepassColour != null ? prepassDepth : null;
    }

    /** Invariant solid colour program paired with {@link #prepassDepthForPass()}, or null. */
    public IrisTerrainProgram prepassColourForPass() {
        return prepassThisPass && !deleted && prepassDepth != null ? prepassColour : null;
    }

    /** True while a prepass pair is attached (false after disablePrepass or when none was built). */
    boolean hasPrepass() {
        return prepassDepth != null && prepassColour != null && !deleted;
    }

    void setPrepass(IrisTerrainProgram depth, IrisTerrainProgram colour) {
        this.prepassDepth = depth;
        this.prepassColour = colour;
        this.prepassThisPass = false;
    }

    /** Permanently drops the depth prepass for this program (until the pipeline's programs are rebuilt). Never throws. */
    public void disablePrepass(String reason, Throwable cause) {
        prepassThisPass = false;
        if (prepassDepth != null || prepassColour != null) {
            Nvidium.LOGGER.warn("[Nvidium/Iris] Disabling the depth prepass for {}: {}", kind.id, reason, cause);
            prepassDepth = null;// the programs themselves are still owned (and deleted) by IrisTerrainPrograms
            prepassColour = null;
        }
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
        uploadTexCoordShrink();
        if (matrices != null) {
            setProjectionMatrix(matrices.projection());
            setModelViewMatrix(matrices.modelView());
            setModelViewProjectionMatrix(matrices.projection(), matrices.modelView());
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
        uploadTexCoordShrink();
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

    private void uploadTexCoordShrink() {
        if (locTexCoordShrink >= 0) {
            float[] v = texCoordShrink();
            GL41C.glProgramUniform2f(program, locTexCoordShrink, v[0], v[1]);
        }
    }

    private static boolean warnedShrink = false;

    /**
     * Iris 1.7 IrisChunkShaderInterface.setupState (same formula as Sodium 0.5.13's ChunkShaderInterface): XHFP texture
     * coordinates are stored shrunk towards the sprite centre by one 1/32768 step, and the patched vertex shader undoes
     * it with {@code _vert_tex_diffuse_coord_bias * u_TexCoordShrink}, minus the smallest step the sampler can resolve
     * (block atlas size and the device's sub-texel precision). Falls back to 1/32768 per axis (logged once) if the atlas
     * or the precision can't be read. Never throws.
     */
    static float[] texCoordShrink() {
        double subTexelOffset = 1.0 / me.cortex.nvidium.sodiumCompat.XhfpRepacker.TEXTURE_MAX_VALUE;
        try {
            var atlas = MinecraftClient.getInstance().getTextureManager().getTexture(net.minecraft.client.texture.SpriteAtlasTexture.BLOCK_ATLAS_TEXTURE);
            var acc = (net.irisshaders.iris.mixin.texture.TextureAtlasAccessor) atlas;
            double subTexelPrecision = 1 << me.jellysquid.mods.sodium.client.gl.device.RenderDevice.INSTANCE.getSubTexelPrecisionBits();
            return new float[]{
                    (float) (subTexelOffset - ((1.0 / acc.callGetWidth()) / subTexelPrecision)),
                    (float) (subTexelOffset - ((1.0 / acc.callGetHeight()) / subTexelPrecision))
            };
        } catch (Throwable t) {
            if (!warnedShrink) {
                warnedShrink = true;
                Nvidium.LOGGER.warn("[LeatherJacket/Iris] Could not compute u_TexCoordShrink from the block atlas, using 1/32768: {}", t.toString());
            }
            return new float[]{(float) subTexelOffset, (float) subTexelOffset};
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

    // Replaces the shader's (iris_ProjectionMatrix * iris_ModelViewMatrix), see convert/MatrixReassociation
    private void setModelViewProjectionMatrix(Matrix4fc projection, Matrix4fc modelView) {
        if (locModelViewProjection >= 0) {
            GL41C.glProgramUniformMatrix4fv(program, locModelViewProjection, false, new Matrix4f(projection).mul(modelView).get(new float[16]));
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
