package me.cortex.nvidium;

import me.cortex.nvidium.config.NvidiumConfig;
import me.cortex.nvidium.gl.shader.Shader;
import me.cortex.nvidium.iris.IrisShadowCullData;
import me.cortex.nvidium.iris.IrisTerrainPrograms;
import me.cortex.nvidium.renderers.IrisGlState;
import me.cortex.nvidium.sodiumCompat.ShaderLoader;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.minecraft.util.Identifier;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.lwjgl.opengl.ARBBindlessTexture;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.system.MemoryUtil;

import java.util.List;

import static me.cortex.nvidium.RenderPipeline.GL_DRAW_INDIRECT_ADDRESS_NV;
import static me.cortex.nvidium.RenderPipeline.GL_DRAW_INDIRECT_UNIFIED_NV;
import static me.cortex.nvidium.gl.shader.ShaderType.*;
import static org.lwjgl.opengl.GL11.glEnableClientState;
import static org.lwjgl.opengl.GL42C.*;
import static org.lwjgl.opengl.GL43C.GL_SHADER_STORAGE_BARRIER_BIT;
import static org.lwjgl.opengl.GL45C.*;
import static org.lwjgl.opengl.NVMeshShader.glDrawMeshTasksNV;
import static org.lwjgl.opengl.NVMeshShader.glMultiDrawMeshTasksIndirectNV;
import static org.lwjgl.opengl.NVRepresentativeFragmentTest.GL_REPRESENTATIVE_FRAGMENT_TEST_NV;
import static org.lwjgl.opengl.NVShaderBufferLoad.*;
import static org.lwjgl.opengl.NVShaderBufferStore.GL_SHADER_GLOBAL_ACCESS_BARRIER_BIT_NV;
import static org.lwjgl.opengl.NVUniformBufferUnifiedMemory.GL_UNIFORM_BUFFER_ADDRESS_NV;
import static org.lwjgl.opengl.NVUniformBufferUnifiedMemory.GL_UNIFORM_BUFFER_UNIFIED_NV;
import static org.lwjgl.opengl.NVVertexBufferUnifiedMemory.glBufferAddressRangeNV;

/**
 * Opt-in, experimental light-space occlusion culling of shadow terrain (perf plan §4.3, config
 * {@code shadow_occlusion_cull}, cull block flag bit4). Iris mode, opaque shadow call only.
 *
 * <p>Per shadow frame, before the pack's opaque shadow draw (all with Nvidium's own trivial programs, never pack code,
 * into a private depth-only target; no main-camera buffer is read or written):</p>
 * <ol>
 *   <li><b>Occluders:</b> depth-only raster of the SOLID quads of every section that was shadow-visible in the previous
 *       shadow frame AND passes this frame's shadow cull (Iris frustum / cap / XY clip, the exact test the pack draw
 *       uses), with an undistorted orthographic light matrix: the shadow MVP's x/y/w rows (the pack's undistorted
 *       shadow square) and a private z range covering every region in the command list. Occluder fragments outside
 *       the unsquashed Iris shadow depth range (Iris 1.7.6: shadowNearPlane/shadowFarPlane, default -100.05 / 156
 *       around the player-centred light camera, +-render distance * 16 when the pack sets -1; read from the real
 *       projection, see below) are discarded: an occluder
 *       the pack's own map would clip must not hide what the map still holds (pack z squashing only widens it).</li>
 *   <li><b>Dilation:</b> the depth is max-filtered over 3x3 texels into a second depth target, so holes in the
 *       occluders that are only partly resolved (thin cave openings) stay open.</li>
 *   <li><b>Test:</b> every section box of the command list (tight geometry box + {@link #SLACK_BLOCKS} on every side for
 *       waving/displacement) is rasterized against it (LEQUAL, no writes, representative fragment test). Bit0 of the
 *       private shadow visibility byte = some box fragment is in front of the occluders. Boxes that leave the
 *       occlusion target (outside the shadow square or depth range) are visible by definition.</li>
 * </ol>
 * The pack shadow draws of the same frame (opaque, and translucent via the frame cache) then skip sections whose bit0 is
 * clear, through {@code nvd_shadowOccluded} in task_shadow_cull.glsl, only while flag bit4 is set; bit4 is set in place
 * after a successful run and never survives a command list rebuild.
 *
 * <p><b>Why it is conservative:</b> every occluder is real geometry that the pack also draws this frame (it passes the
 * same cull, and the frontmost occluder at any texel always passes its own box test, since its box encloses it and
 * the dilated depth is never closer than the raw one). Occluders come from a subset of the geometry (last frame's
 * visible set, solid quads only), so the depth is never closer than the truth and nothing is culled that the full
 * scene would not hide. Newly revealed sections are tested before the draw of the same frame, so they never pop in a
 * frame late. Shadow distortion does not matter: it only remaps x/y within the square and keeps depth order.</p>
 *
 * <p><b>Off</b> (never runs, bit4 never set, scene offset 144 keeps the main pointer): config off, light-face cull on
 * (the pack map then holds back faces, which occluded sections must provide), Iris shadow frustum not the default
 * {@code AdvancedShadowCullingFrustum} (box/no culling = packs that want all geometry), a non-orthographic shadow
 * projection, or a pack whose shadow shaders have side effects (image stores/atomics, SSBOs). Any exception or GL
 * error disables it until the option is toggled off and on again (logged once).</p>
 */
final class ShadowOcclusion {
    /** Test box expansion in blocks (pack shadow vertex displacement / waving, both occluders and occludees). */
    static final float SLACK_BLOCKS = 2.0f;
    /** Extra depth range around the regions' union box (blocks). */
    private static final float Z_MARGIN = 32.0f;

    private final int sceneSize;
    private final long visBytes;

    private Shader occluderShader, dilateShader, testShader;
    private int dilateSizeLoc = -1;
    private int irisZRowLoc = -1;

    private int visBuffer;
    private long visAddress;
    private int sceneBuffer;
    private long sceneAddress;
    private long sceneScratch;

    private int size;
    private int rawDepth, dilatedDepth, rawFbo, dilatedFbo;
    private long rawDepthHandle;

    private boolean allocated;
    private boolean failed;
    private String status = "off (config)";
    private long runs;
    private final Matrix4f occMvp = new Matrix4f();
    private final Matrix4f occProj = new Matrix4f();
    private final Matrix4f irisMvp = new Matrix4f();
    private final Vector3f tmp = new Vector3f();

    ShadowOcclusion(int sceneSize, int maxRegions) {
        this.sceneSize = sceneSize;
        this.visBytes = maxRegions * 256L;
    }

    /**
     * Address of the private shadow visibility buffer for ShadowPass.prepare, or 0 when occlusion cannot run this frame
     * (config off, failed, or resources could not be created). Allocates lazily; frees everything when the option is
     * off. Never throws.
     */
    long visibilityAddressForFrame() {
        NvidiumConfig cfg = Nvidium.config;
        if (cfg == null || !cfg.shadow_occlusion_cull) {
            //Toggling off releases the GPU memory and clears a failure latch (toggle off/on = retry)
            this.failed = false;
            this.status = "off (config)";
            if (this.allocated) free();
            return 0;
        }
        if (this.failed) return 0;
        if (!this.allocated) {
            try {
                allocate();
            } catch (Throwable t) {
                fail("could not create its GPU resources", t);
                return 0;
            }
        }
        return this.visAddress;
    }

    /**
     * Runs the three occlusion passes for the command list ShadowPass just prepared (opaque shadow call, before the Iris
     * shadow program's begin()). Leaves the GL state exactly as it found it. Sets/clears cull flag bit4 through
     * {@link ShadowPass#setOcclusionValid}. Never throws.
     */
    void run(ShadowPass sp, int commandCount, ChunkRenderMatrices crm) {
        boolean ok = false;
        try {
            ok = run0(sp, commandCount, crm);
        } catch (Throwable t) {
            fail("failed while running", t);
        }
        try {
            sp.setOcclusionValid(ok);
        } catch (Throwable t) {
            fail("could not update the shadow cull block", t);
        }
    }

    private boolean run0(ShadowPass sp, int commandCount, ChunkRenderMatrices crm) {
        if (!this.allocated || this.failed || commandCount <= 0) return false;
        NvidiumConfig cfg = Nvidium.config;
        if (cfg == null || !cfg.shadow_occlusion_cull) return false;

        // ---- gating (all conservative: off = everything drawn, exactly as without the option) ----
        if (cfg.shadow_light_face_cull) {
            return refuse("off (light-face cull is on)");
        }
        int kind = sp.lastKind();
        if (kind != IrisShadowCullData.KIND_ADVANCED) {
            return refuse("off (Iris shadow frustum is " + IrisShadowCullData.kindName(kind) + ", not the default)");
        }
        String blocker = IrisTerrainPrograms.currentShadowOcclusionBlocker();
        if (blocker != null) {
            return refuse("off (" + blocker + ")");
        }
        Matrix4fc p = crm.projection();
        if (Math.abs(p.m03()) > 1e-6f || Math.abs(p.m13()) > 1e-6f || Math.abs(p.m23()) > 1e-6f || Math.abs(p.m33() - 1.0f) > 1e-6f
                || !(Math.abs(p.m00()) > 1e-9f) || !Float.isFinite(p.m00())) {
            return refuse("off (shadow projection is not orthographic)");
        }
        float[] b = sp.regionBounds();
        if (!(b[0] <= b[3] && b[1] <= b[4] && b[2] <= b[5]) || !Float.isFinite(b[0] + b[1] + b[2] + b[3] + b[4] + b[5])) {
            return refuse("off (no region bounds)");
        }

        // ---- target size: 1024^2 up to a 192-block shadow half plane (<= 0.375 blocks/texel), 2048^2 above ----
        float halfPlane = 1.0f / Math.abs(p.m00());
        int want = halfPlane > 192.0f ? 2048 : 1024;
        if (want != this.size) {
            createTargets(want);
        }

        // ---- occlusion matrix: shadow projection x/y/w rows + own z range over the union of all listed regions ----
        Matrix4fc mv = crm.modelView();
        float zMin = Float.POSITIVE_INFINITY, zMax = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < 8; i++) {
            float x = (i & 1) != 0 ? b[3] : b[0];
            float y = (i & 2) != 0 ? b[4] : b[1];
            float z = (i & 4) != 0 ? b[5] : b[2];
            mv.transformPosition(x, y, z, this.tmp);
            zMin = Math.min(zMin, this.tmp.z);
            zMax = Math.max(zMax, this.tmp.z);
        }
        zMin -= Z_MARGIN;
        zMax += Z_MARGIN;
        if (!Float.isFinite(zMin) || !Float.isFinite(zMax) || !(zMax > zMin)) {
            this.status = "off (degenerate depth range)";
            return false;
        }
        //View space looks down -Z from the light: z = zMax (nearest the light) -> ndc -1, z = zMin -> ndc +1
        float a = -2.0f / (zMax - zMin);
        float c = 1.0f + 2.0f * zMin / (zMax - zMin);
        this.occProj.set(p).m02(0.0f).m12(0.0f).m22(a).m32(c);

        long src = sp.sceneScratch();
        //Shadow scene subchunk offset (offset 80) = -(camera - cameraChunk * 16), the translation baked into the MVP
        float dx = MemoryUtil.memGetFloat(src + 80), dy = MemoryUtil.memGetFloat(src + 84), dz = MemoryUtil.memGetFloat(src + 88);
        this.occMvp.set(this.occProj).mul(mv).translate(dx, dy, dz);
        //Unsquashed Iris shadow clip z (row 2 of projection * modelView * translation): occluder fragments outside it
        // are dropped, the pack's map never holds anything Iris itself clips (packs only ever widen the range)
        this.irisMvp.set(p).mul(mv).translate(dx, dy, dz);
        glProgramUniform4f(this.occluderShader.getId(), this.irisZRowLoc,
                this.irisMvp.m02(), this.irisMvp.m12(), this.irisMvp.m22(), this.irisMvp.m32());

        MemoryUtil.memCopy(src, this.sceneScratch, this.sceneSize);
        this.occMvp.getToAddress(this.sceneScratch);
        MemoryUtil.memPutLong(this.sceneScratch + 144, this.visAddress);
        nglNamedBufferSubData(this.sceneBuffer, 0, this.sceneSize, this.sceneScratch);

        // ---- passes ----
        if (this.runs == 0) {
            //First run is always error-checked: don't blame earlier, unrelated errors on it
            IrisGlState.drainErrorsNow();
        }
        SavedState saved = SavedState.capture();
        try {
            glEnableClientState(GL_UNIFORM_BUFFER_UNIFIED_NV);
            glEnableClientState(GL_DRAW_INDIRECT_UNIFIED_NV);
            glBufferAddressRangeNV(GL_UNIFORM_BUFFER_ADDRESS_NV, 0, this.sceneAddress, this.sceneSize);
            glBufferAddressRangeNV(GL_DRAW_INDIRECT_ADDRESS_NV, 0, sp.commandAddress(), commandCount * 8L);

            GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
            GL11C.glDisable(GL11C.GL_CULL_FACE);
            GL11C.glDisable(GL11C.GL_BLEND);
            GL11C.glDisable(GL11C.GL_POLYGON_OFFSET_FILL);
            GL11C.glDisable(GL_REPRESENTATIVE_FRAGMENT_TEST_NV);
            GL11C.glViewport(0, 0, this.size, this.size);
            GL11C.glColorMask(false, false, false, false);

            //1. occluders (depth only)
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, this.rawFbo);
            GL11C.glEnable(GL11C.GL_DEPTH_TEST);
            GL11C.glDepthMask(true);
            GL11C.glDepthFunc(GL11C.GL_LESS);
            glClearNamedFramebufferfv(this.rawFbo, GL11C.GL_DEPTH, 0, new float[]{1.0f});
            this.occluderShader.bind();
            glMultiDrawMeshTasksIndirectNV(0, commandCount, 0);

            //2. 3x3 max dilation into the test target
            glMemoryBarrier(GL_TEXTURE_FETCH_BARRIER_BIT | GL_FRAMEBUFFER_BARRIER_BIT);
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, this.dilatedFbo);
            GL11C.glDepthFunc(GL11C.GL_ALWAYS);
            this.dilateShader.bind();
            glDrawMeshTasksNV(0, 1);

            //3. section box test (no depth/colour writes, representative fragment test, like the main occlusion)
            glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT);
            GL11C.glDepthMask(false);
            GL11C.glDepthFunc(GL11C.GL_LEQUAL);
            GL11C.glEnable(GL_REPRESENTATIVE_FRAGMENT_TEST_NV);
            this.testShader.bind();
            glMultiDrawMeshTasksIndirectNV(0, commandCount, 0);
            GL11C.glDisable(GL_REPRESENTATIVE_FRAGMENT_TEST_NV);

            //Visibility writes (global stores) -> the shadow task reads of this frame's pack draws
            glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT | GL_SHADER_GLOBAL_ACCESS_BARRIER_BIT_NV);
        } finally {
            IrisGlState.disableNvClientStates();
            saved.restore();
        }

        if (IrisGlState.checksActive() || this.runs == 0) {
            int err = IrisGlState.drainErrorsNow();
            if (err != 0) {
                fail("raised GL error 0x" + Integer.toHexString(err), null);
                return false;
            }
        }
        this.runs++;
        this.status = "on (" + this.size + "x" + this.size + ")";
        return true;
    }

    // ---- resources ----

    private void allocate() {
        //Drain stale errors so a failure below is attributed correctly (one-time, on enable)
        IrisGlState.drainErrorsNow();
        try {
            this.occluderShader = Shader.make()
                    .addSource(TASK, ShaderLoader.parse(new Identifier("leatherjacket", "occlusion/shadow/occluder_task.glsl")))
                    .addSource(MESH, ShaderLoader.parse(new Identifier("leatherjacket", "occlusion/shadow/occluder_mesh.glsl")))
                    .addSource(FRAGMENT, ShaderLoader.parse(new Identifier("leatherjacket", "occlusion/shadow/depth_only.frag")))
                    .compile();
            this.dilateShader = Shader.make()
                    .addSource(MESH, ShaderLoader.parse(new Identifier("leatherjacket", "occlusion/shadow/dilate_mesh.glsl")))
                    .addSource(FRAGMENT, ShaderLoader.parse(new Identifier("leatherjacket", "occlusion/shadow/dilate.frag")))
                    .compile();
            this.testShader = Shader.make()
                    .addSource(MESH, ShaderLoader.parse(new Identifier("leatherjacket", "occlusion/shadow/test_mesh.glsl")))
                    .addSource(FRAGMENT, ShaderLoader.parse(new Identifier("leatherjacket", "occlusion/shadow/test.frag")))
                    .compile();
            this.dilateSizeLoc = GL20C.glGetUniformLocation(this.dilateShader.getId(), "nvd_size");
            this.irisZRowLoc = GL20C.glGetUniformLocation(this.occluderShader.getId(), "nvd_irisZRow");
            if (this.dilateSizeLoc < 0 || this.irisZRowLoc < 0) {
                throw new IllegalStateException("shadow occlusion programs lack their uniforms");
            }

            this.visBuffer = glCreateBuffers();
            glNamedBufferStorage(this.visBuffer, this.visBytes, 0);
            glClearNamedBufferData(this.visBuffer, GL30C.GL_R8UI, GL30C.GL_RED_INTEGER, GL11C.GL_UNSIGNED_BYTE, new int[]{0});
            this.visAddress = resident(this.visBuffer, org.lwjgl.opengl.GL15C.GL_READ_WRITE);

            this.sceneBuffer = glCreateBuffers();
            glNamedBufferStorage(this.sceneBuffer, this.sceneSize, GL_DYNAMIC_STORAGE_BIT);
            this.sceneAddress = resident(this.sceneBuffer, org.lwjgl.opengl.GL15C.GL_READ_ONLY);
            this.sceneScratch = MemoryUtil.nmemCalloc(1, this.sceneSize);

            this.allocated = true;
            this.size = 0;
            this.runs = 0;
            int err = IrisGlState.drainErrorsNow();
            if (err != 0) {
                throw new IllegalStateException("GL error 0x" + Integer.toHexString(err) + " while creating resources");
            }
            this.status = "on (warming up)";
            Nvidium.LOGGER.info("[LeatherJacket/Iris] Shadow occlusion culling enabled (experimental)");
        } catch (Throwable t) {
            this.allocated = true;//so free() releases whatever was created
            free();
            throw t;
        }
    }

    private static long resident(int buffer, int access) {
        long[] holder = new long[1];
        glGetNamedBufferParameterui64vNV(buffer, GL_BUFFER_GPU_ADDRESS_NV, holder);
        glMakeNamedBufferResidentNV(buffer, access);
        if (holder[0] == 0) {
            throw new IllegalStateException("no GPU address for a shadow occlusion buffer");
        }
        return holder[0];
    }

    private void createTargets(int newSize) {
        deleteTargets();
        this.rawDepth = depthTexture(newSize);
        this.dilatedDepth = depthTexture(newSize);
        this.rawFbo = glCreateFramebuffers();
        glNamedFramebufferTexture(this.rawFbo, GL30C.GL_DEPTH_ATTACHMENT, this.rawDepth, 0);
        glNamedFramebufferDrawBuffer(this.rawFbo, GL11C.GL_NONE);
        glNamedFramebufferReadBuffer(this.rawFbo, GL11C.GL_NONE);
        this.dilatedFbo = glCreateFramebuffers();
        glNamedFramebufferTexture(this.dilatedFbo, GL30C.GL_DEPTH_ATTACHMENT, this.dilatedDepth, 0);
        glNamedFramebufferDrawBuffer(this.dilatedFbo, GL11C.GL_NONE);
        glNamedFramebufferReadBuffer(this.dilatedFbo, GL11C.GL_NONE);
        int s1 = glCheckNamedFramebufferStatus(this.rawFbo, GL30C.GL_FRAMEBUFFER);
        int s2 = glCheckNamedFramebufferStatus(this.dilatedFbo, GL30C.GL_FRAMEBUFFER);
        if (s1 != GL30C.GL_FRAMEBUFFER_COMPLETE || s2 != GL30C.GL_FRAMEBUFFER_COMPLETE) {
            deleteTargets();
            throw new IllegalStateException("shadow occlusion framebuffer incomplete (0x" + Integer.toHexString(s1) + ", 0x" + Integer.toHexString(s2) + ")");
        }
        this.rawDepthHandle = ARBBindlessTexture.glGetTextureHandleARB(this.rawDepth);
        if (this.rawDepthHandle == 0) {
            deleteTargets();
            throw new IllegalStateException("no bindless handle for the shadow occlusion depth");
        }
        ARBBindlessTexture.glMakeTextureHandleResidentARB(this.rawDepthHandle);
        ARBBindlessTexture.glProgramUniformHandleui64ARB(this.dilateShader.getId(),
                GL20C.glGetUniformLocation(this.dilateShader.getId(), "nvd_rawDepth"), this.rawDepthHandle);
        glProgramUniform1i(this.dilateShader.getId(), this.dilateSizeLoc, newSize);
        this.size = newSize;
    }

    private static int depthTexture(int size) {
        int t = glCreateTextures(GL11C.GL_TEXTURE_2D);
        glTextureStorage2D(t, 1, GL30C.GL_DEPTH_COMPONENT32F, size, size);
        glTextureParameteri(t, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
        glTextureParameteri(t, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
        glTextureParameteri(t, GL30C.GL_TEXTURE_COMPARE_MODE, GL11C.GL_NONE);
        glTextureParameteri(t, GL11C.GL_TEXTURE_WRAP_S, org.lwjgl.opengl.GL12C.GL_CLAMP_TO_EDGE);
        glTextureParameteri(t, GL11C.GL_TEXTURE_WRAP_T, org.lwjgl.opengl.GL12C.GL_CLAMP_TO_EDGE);
        return t;
    }

    //Gating refused this frame: everything is drawn. Also release the (up to ~32 MB) depth targets, which would otherwise
    // stay allocated while unused (light-face cull on, pack with side effects, non-default Iris frustum, ...); they are
    // recreated by the next run that passes gating. Only the targets: the small visibility buffer stays (freed by the
    // config toggle). GL defers the deletes until earlier commands using them have completed.
    private boolean refuse(String status) {
        this.status = status;
        if (this.size != 0) deleteTargets();
        return false;
    }

    private void deleteTargets() {
        if (this.rawDepthHandle != 0) {
            try { ARBBindlessTexture.glMakeTextureHandleNonResidentARB(this.rawDepthHandle); } catch (Throwable ignored) {}
            this.rawDepthHandle = 0;
        }
        if (this.rawFbo != 0) { glDeleteFramebuffers(this.rawFbo); this.rawFbo = 0; }
        if (this.dilatedFbo != 0) { glDeleteFramebuffers(this.dilatedFbo); this.dilatedFbo = 0; }
        if (this.rawDepth != 0) { GL11C.glDeleteTextures(this.rawDepth); this.rawDepth = 0; }
        if (this.dilatedDepth != 0) { GL11C.glDeleteTextures(this.dilatedDepth); this.dilatedDepth = 0; }
        this.size = 0;
    }

    private void free() {
        if (!this.allocated) return;
        this.allocated = false;
        try { deleteTargets(); } catch (Throwable ignored) {}
        if (this.occluderShader != null) { try { this.occluderShader.delete(); } catch (Throwable ignored) {} this.occluderShader = null; }
        if (this.dilateShader != null) { try { this.dilateShader.delete(); } catch (Throwable ignored) {} this.dilateShader = null; }
        if (this.testShader != null) { try { this.testShader.delete(); } catch (Throwable ignored) {} this.testShader = null; }
        if (this.visBuffer != 0) {
            try { if (this.visAddress != 0) glMakeNamedBufferNonResidentNV(this.visBuffer); } catch (Throwable ignored) {}
            glDeleteBuffers(this.visBuffer);
            this.visBuffer = 0;
            this.visAddress = 0;
        }
        if (this.sceneBuffer != 0) {
            try { if (this.sceneAddress != 0) glMakeNamedBufferNonResidentNV(this.sceneBuffer); } catch (Throwable ignored) {}
            glDeleteBuffers(this.sceneBuffer);
            this.sceneBuffer = 0;
            this.sceneAddress = 0;
        }
        if (this.sceneScratch != 0) {
            MemoryUtil.nmemFree(this.sceneScratch);
            this.sceneScratch = 0;
        }
    }

    private void fail(String what, Throwable t) {
        this.failed = true;
        this.status = "off (disabled after an error, see log; toggle the option to retry)";
        String msg = "[LeatherJacket/Iris] Shadow occlusion culling " + what + "; disabled until the option is toggled off and on";
        if (t != null) {
            IrisGlState.warnOnce("shadowOcclusion:" + what, msg, t);
        } else {
            IrisGlState.warnOnce("shadowOcclusion:" + what, msg);
        }
        try { free(); } catch (Throwable ignored) {}
    }

    void addDebugInfo(List<String> info) {
        NvidiumConfig cfg = Nvidium.config;
        if (cfg == null || !cfg.shadow_occlusion_cull) return;
        info.add("LJ shadow occlusion: " + this.status);
    }

    void delete() {
        free();
    }

    /** Raw GL state touched by the passes that GlStateManager / Iris track or rely on. */
    private static final class SavedState {
        private IrisGlState base;
        private int drawFb, readFb;
        private final int[] viewport = new int[4];
        private boolean scissor, cull, blend, polyOffset;

        static SavedState capture() {
            SavedState s = new SavedState();
            s.base = IrisGlState.capture();
            s.drawFb = GL11C.glGetInteger(GL30C.GL_DRAW_FRAMEBUFFER_BINDING);
            s.readFb = GL11C.glGetInteger(GL30C.GL_READ_FRAMEBUFFER_BINDING);
            GL11C.glGetIntegerv(GL11C.GL_VIEWPORT, s.viewport);
            s.scissor = GL11C.glIsEnabled(GL11C.GL_SCISSOR_TEST);
            s.cull = GL11C.glIsEnabled(GL11C.GL_CULL_FACE);
            s.blend = GL11C.glIsEnabled(GL11C.GL_BLEND);
            s.polyOffset = GL11C.glIsEnabled(GL11C.GL_POLYGON_OFFSET_FILL);
            return s;
        }

        void restore() {
            GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, this.drawFb);
            GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, this.readFb);
            GL11C.glViewport(this.viewport[0], this.viewport[1], this.viewport[2], this.viewport[3]);
            set(GL11C.GL_SCISSOR_TEST, this.scissor);
            set(GL11C.GL_CULL_FACE, this.cull);
            set(GL11C.GL_BLEND, this.blend);
            set(GL11C.GL_POLYGON_OFFSET_FILL, this.polyOffset);
            this.base.restore();//depth test/mask/func, colour mask, program, active texture, representative test off
        }

        private static void set(int cap, boolean on) {
            if (on) GL11C.glEnable(cap); else GL11C.glDisable(cap);
        }
    }
}
