package me.cortex.nvidium.renderers;

import me.cortex.nvidium.Nvidium;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.system.MemoryStack;

import java.nio.ByteBuffer;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.lwjgl.opengl.NVRepresentativeFragmentTest.GL_REPRESENTATIVE_FRAGMENT_TEST_NV;
import static org.lwjgl.opengl.NVUniformBufferUnifiedMemory.GL_UNIFORM_BUFFER_UNIFIED_NV;
import static org.lwjgl.opengl.NVVertexBufferUnifiedMemory.GL_ELEMENT_ARRAY_UNIFIED_NV;
import static org.lwjgl.opengl.NVVertexBufferUnifiedMemory.GL_VERTEX_ATTRIB_ARRAY_UNIFIED_NV;

/**
 * GL state hygiene for the Iris-mode paths (synthesis §6). Nvidium issues raw GL calls (depth test/func/mask,
 * colour mask, program binds) that bypass Minecraft's GlStateManager cache. In Iris mode, Iris and the
 * RenderLayer start/end actions rely on that cache, so we snapshot the real GL state right after
 * IrisTerrainProgram.begin() (where GL == cache) and restore it before end().
 * Contains no Iris references; safe to load anywhere.
 */
public final class IrisGlState {
    public static final int GL_DRAW_INDIRECT_UNIFIED_NV = 0x8F40;

    private static final Set<String> warned = ConcurrentHashMap.newKeySet();

    private boolean depthTest;
    private boolean depthMask;
    private int depthFunc;
    private final boolean[] colorMask = new boolean[4];
    private int program;
    private int activeTexture;

    public static IrisGlState capture() {
        var s = new IrisGlState();
        s.depthTest = GL11C.glIsEnabled(GL11C.GL_DEPTH_TEST);
        s.depthMask = GL11C.glGetBoolean(GL11C.GL_DEPTH_WRITEMASK);
        s.depthFunc = GL11C.glGetInteger(GL11C.GL_DEPTH_FUNC);
        try (var stack = MemoryStack.stackPush()) {
            ByteBuffer cm = stack.malloc(4);
            GL11C.glGetBooleanv(GL11C.GL_COLOR_WRITEMASK, cm);
            for (int i = 0; i < 4; i++) {
                s.colorMask[i] = cm.get(i) != 0;
            }
        }
        s.program = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        s.activeTexture = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        return s;
    }

    /** Puts the raw GL state back to what it was at capture() time (i.e. back in sync with GlStateManager). */
    public void restore() {
        if (depthTest) {
            GL11C.glEnable(GL11C.GL_DEPTH_TEST);
        } else {
            GL11C.glDisable(GL11C.GL_DEPTH_TEST);
        }
        GL11C.glDepthMask(depthMask);
        GL11C.glDepthFunc(depthFunc);
        GL11C.glColorMask(colorMask[0], colorMask[1], colorMask[2], colorMask[3]);
        GL20C.glUseProgram(program);
        GL13C.glActiveTexture(activeTexture);
        //Nvidium's occlusion passes enable this; Iris/Sodium/vanilla never do, so it must never leak out (it would
        // drop most fragments of everything drawn afterwards), including when an occlusion pass threw
        GL11C.glDisable(GL_REPRESENTATIVE_FRAGMENT_TEST_NV);
    }

    /** Idempotent: makes sure none of the NV unified-memory client states leak out of Nvidium code. */
    public static void disableNvClientStates() {
        org.lwjgl.opengl.GL11.glDisableClientState(GL_UNIFORM_BUFFER_UNIFIED_NV);
        org.lwjgl.opengl.GL11.glDisableClientState(GL_VERTEX_ATTRIB_ARRAY_UNIFIED_NV);
        org.lwjgl.opengl.GL11.glDisableClientState(GL_ELEMENT_ARRAY_UNIFIED_NV);
        org.lwjgl.opengl.GL11.glDisableClientState(GL_DRAW_INDIRECT_UNIFIED_NV);
    }

    //---- GL error check gating (perf plan 3.3) ----
    //Each Iris pass (main, translucent, shadow opaque, shadow translucent) starts with drainErrors() and ends with
    // checkErrorsLogOnce(). With debug_gl_errors off, both are skipped except during a short heartbeat window every
    // HEARTBEAT_PASSES passes (~4 passes per frame -> about once every 256 frames), so a persistent error state is
    // still logged. The decision is taken in drainErrors() (start of a pass) and reused by the checks of that pass,
    // so a pass is either fully checked (drained at start, checked at end) or not at all.
    private static final int HEARTBEAT_PASSES = 1024;//power of two
    private static final int HEARTBEAT_WINDOW = 4;
    private static int passCounter;
    private static boolean passChecked = true;

    private static boolean debugEnabled() {
        var cfg = Nvidium.config;
        return cfg == null || cfg.debug_gl_errors;
    }

    /** True if the current pass (since the last drainErrors()) does GL error checks. Callers outside this class
     *  (e.g. the bare glGetError in RenderPipeline.renderFrame0 for Iris mode) can gate on this. */
    public static boolean checksActive() {
        return passChecked || debugEnabled();
    }

    /** Start of an Iris pass: decides whether this pass is checked, and if so drains every pending GL error
     *  (glGetError only returns one per call). Returns the first one, or 0 (always 0 when the pass is unchecked). */
    public static int drainErrors() {
        int n = (passCounter = (passCounter + 1) & (HEARTBEAT_PASSES - 1));
        passChecked = debugEnabled() || n < HEARTBEAT_WINDOW;
        if (!passChecked) return 0;
        return drainErrorsNow();
    }

    /** Unconditionally drains every pending GL error. Returns the first one, or 0. */
    public static int drainErrorsNow() {
        int first = 0;
        for (int i = 0; i < 64; i++) {
            int err = GL11C.glGetError();
            if (err == GL11C.GL_NO_ERROR) break;
            if (first == 0) first = err;
        }
        return first;
    }

    /** Drains GL errors and logs (once per site) instead of throwing. Skipped for unchecked passes. */
    public static void checkErrorsLogOnce(String site) {
        if (!checksActive()) return;
        int err = drainErrorsNow();
        if (err != 0) {
            warnOnce("glerror:" + site, "GL error 0x" + Integer.toHexString(err) + " at " + site + " (Iris mode; further errors at this site are not logged)");
        }
    }

    public static void warnOnce(String key, String message) {
        if (warned.add(key)) {
            Nvidium.LOGGER.warn(message);
        }
    }

    public static void warnOnce(String key, String message, Throwable t) {
        if (warned.add(key)) {
            Nvidium.LOGGER.warn(message, t);
        }
    }

    private IrisGlState() {}
}
