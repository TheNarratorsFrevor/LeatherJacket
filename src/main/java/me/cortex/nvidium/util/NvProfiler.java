package me.cortex.nvidium.util;

import me.cortex.nvidium.Nvidium;
import net.fabricmc.loader.api.FabricLoader;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.MemoryUtil;

import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

import static org.lwjgl.opengl.GL45C.*;

/**
 * Built-in frame profiler (perf plan §2 item 0b). Enabled ONLY with {@code -Dnvidium.profile=true}.
 *
 * <p>When the flag is off: {@link #ENABLED} is a static final false, every call site is written as
 * {@code if (NvProfiler.ENABLED) ...} so the JIT removes it, the profiler mixins are not applied
 * ({@link ProfilerMixinPlugin}), and no GL object, array or thread is ever created.
 *
 * <p>When on:
 * <ul>
 *   <li>GPU: GL_TIMESTAMP queries ({@code glQueryCounter}) at named marks, ring of {@value #RING} frames x
 *   {@value #SLOTS} slots. Results are copied GPU-side into a persistently mapped buffer with
 *   {@code glGetQueryBufferObjectui64v} (no CPU wait, no buffer binding touched) followed by a fence; a frame's
 *   results are read once its fence has signalled (polled with timeout 0, oldest first, never blocking). A frame
 *   whose fence has not signalled when its ring slot is needed again is dropped and counted.
 *   Fallback when GL 4.5 / ARB_query_buffer_object is missing: availability-checked glGetQueryObject batch.</li>
 *   <li>CPU: System.nanoTime() at the same marks plus CPU-only sub-step marks.</li>
 *   <li>Output: 120-frame means (and maxima) as F3 lines, and one log line every 10 s.</li>
 *   <li>GPU lag: GPU time of the FRAME_END timestamp minus the (clock-calibrated) CPU time it was issued.
 *   Large (around a frame or more) = the CPU runs ahead, i.e. GPU-bound. Near zero = the GPU is waiting on the
 *   CPU/driver, i.e. CPU-bound.</li>
 *   <li>A/B skip toggles: system properties {@code nvidium.ab.skipShadowTerrain / skipMainTerrain /
 *   skipTranslucent / skipBarrier}, overridable live (no restart) from {@code config/leatherjacket-profile.properties}
 *   (polled every 120 frames). Only honoured when profiling.</li>
 * </ul>
 * Render thread only. Not thread safe by design.
 */
public final class NvProfiler {
    public static final boolean ENABLED = Boolean.getBoolean("nvidium.profile");

    //------------------------------------------------------------------------------------------------ A/B toggles
    //Written only when ENABLED; call sites must test ENABLED first so the JIT folds them away when off.
    public static boolean abSkipShadowTerrain;
    public static boolean abSkipMainTerrain;
    public static boolean abSkipTranslucent;
    /** Skip the glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT) after the main primary terrain draw (plan2 §2.2). */
    public static boolean abSkipBarrier;

    //------------------------------------------------------------------------------------------------ marks
    //GPU+CPU marks (id == GPU query slot). Keep < SLOTS.
    public static final int FRAME_BEGIN = 0;
    public static final int WORLD_BEGIN = 1;
    public static final int SH_OP_DRAW_BEGIN = 2;
    public static final int SH_OP_DRAW_END = 3;
    public static final int SH_TR_DRAW_BEGIN = 4;
    public static final int SH_TR_DRAW_END = 5;
    public static final int MAIN_DRAW_BEGIN = 6;
    public static final int MAIN_PRIMARY = 7;
    public static final int MAIN_OCC_REGION = 8;
    public static final int MAIN_OCC_SECTION = 9;
    public static final int MAIN_TEMPORAL = 10;
    public static final int MAIN_VIS = 11;
    public static final int MAIN_DRAW_END = 12;
    public static final int TR_DRAW_BEGIN = 13;
    public static final int TR_DRAW_END = 14;
    public static final int WORLD_END = 15;
    public static final int FRAME_END = 16;
    private static final int GPU_MARKS = 17;
    //CPU-only marks. Shadow marks: opaque id, translucent = opaque id + SH_TR_OFFSET
    public static final int SH_OP_ENTER = 17;
    public static final int SH_OP_COMMITTED = 18;
    public static final int SH_OP_PREPARED = 19;
    public static final int SH_OP_BEGAN = 20;
    public static final int SH_OP_EXIT = 21;
    public static final int SH_TR_OFFSET = 5;
    public static final int MAIN_ENTER = 27;
    public static final int MAIN_LOOP = 28;
    public static final int MAIN_COMMITTED = 29;
    public static final int MAIN_BEGAN = 30;
    public static final int MAIN_EXIT = 31;
    public static final int TR_ENTER = 32;
    public static final int TR_BEGAN = 33;
    public static final int TR_EXIT = 34;
    private static final int MARK_COUNT = 35;

    private static final String[] MARK_NAMES = {
            "FRAME_BEGIN", "WORLD_BEGIN", "SH_OP_DRAW_BEGIN", "SH_OP_DRAW_END", "SH_TR_DRAW_BEGIN", "SH_TR_DRAW_END",
            "MAIN_DRAW_BEGIN", "MAIN_PRIMARY", "MAIN_OCC_REGION", "MAIN_OCC_SECTION", "MAIN_TEMPORAL", "MAIN_VIS",
            "MAIN_DRAW_END", "TR_DRAW_BEGIN", "TR_DRAW_END", "WORLD_END", "FRAME_END",
            "SH_OP_ENTER", "SH_OP_COMMITTED", "SH_OP_PREPARED", "SH_OP_BEGAN", "SH_OP_EXIT",
            "SH_TR_ENTER", "SH_TR_COMMITTED", "SH_TR_PREPARED", "SH_TR_BEGAN", "SH_TR_EXIT",
            "MAIN_ENTER", "MAIN_LOOP", "MAIN_COMMITTED", "MAIN_BEGAN", "MAIN_EXIT",
            "TR_ENTER", "TR_BEGAN", "TR_EXIT"
    };

    //------------------------------------------------------------------------------------------------ intervals
    //GPU intervals (both ends must be GPU marks)
    private static final String[] G_NAMES = {"frame", "pre", "w>main", "shOp", "shEnt", "shTr",
            "prim", "occR", "occS", "tmp", "vis", "sort", "mid", "tr", "late", "post"};
    private static final int[] G_FROM = {FRAME_BEGIN, FRAME_BEGIN, WORLD_BEGIN, SH_OP_DRAW_BEGIN, SH_OP_DRAW_END, SH_TR_DRAW_BEGIN,
            MAIN_DRAW_BEGIN, MAIN_PRIMARY, MAIN_OCC_REGION, MAIN_OCC_SECTION, MAIN_TEMPORAL, MAIN_VIS, MAIN_DRAW_END, TR_DRAW_BEGIN, TR_DRAW_END, WORLD_END};
    private static final int[] G_TO = {FRAME_END, WORLD_BEGIN, MAIN_DRAW_BEGIN, SH_OP_DRAW_END, SH_TR_DRAW_BEGIN, SH_TR_DRAW_END,
            MAIN_PRIMARY, MAIN_OCC_REGION, MAIN_OCC_SECTION, MAIN_TEMPORAL, MAIN_VIS, MAIN_DRAW_END, TR_DRAW_BEGIN, TR_DRAW_END, WORLD_END, FRAME_END};
    private static final int GIV = G_NAMES.length;
    private static final int G_LAG = GIV;//extra gpu slot: lag
    private static final int G_SLOTS = GIV + 1;

    //CPU intervals; from == -1 means computed specially (wall, swap)
    private static final String[] C_NAMES = {"wall", "swap", "busy", "world",
            "shOp", "shOpCommit", "shOpPrep", "shOpBegin", "shOpDraw",
            "shTr", "shTrCommit", "shTrPrep", "shTrBegin", "shTrDraw",
            "main", "mainLoop", "mainUpload", "mainBegin", "mainDraw",
            "tr", "trBegin", "trDraw"};
    private static final int C_WALL = 0, C_SWAP = 1;
    private static final int[] C_FROM = {-1, -1, FRAME_BEGIN, WORLD_BEGIN,
            SH_OP_ENTER, SH_OP_ENTER, SH_OP_COMMITTED, SH_OP_PREPARED, SH_OP_BEGAN,
            SH_OP_ENTER + SH_TR_OFFSET, SH_OP_ENTER + SH_TR_OFFSET, SH_OP_COMMITTED + SH_TR_OFFSET, SH_OP_PREPARED + SH_TR_OFFSET, SH_OP_BEGAN + SH_TR_OFFSET,
            MAIN_ENTER, MAIN_ENTER, MAIN_LOOP, MAIN_COMMITTED, MAIN_BEGAN,
            TR_ENTER, TR_ENTER, TR_BEGAN};
    private static final int[] C_TO = {-1, -1, FRAME_END, WORLD_END,
            SH_OP_EXIT, SH_OP_COMMITTED, SH_OP_PREPARED, SH_OP_BEGAN, SH_OP_EXIT,
            SH_OP_EXIT + SH_TR_OFFSET, SH_OP_COMMITTED + SH_TR_OFFSET, SH_OP_PREPARED + SH_TR_OFFSET, SH_OP_BEGAN + SH_TR_OFFSET, SH_OP_EXIT + SH_TR_OFFSET,
            MAIN_EXIT, MAIN_LOOP, MAIN_COMMITTED, MAIN_BEGAN, MAIN_EXIT,
            TR_EXIT, TR_BEGAN, TR_EXIT};
    private static final int CIV = C_NAMES.length;

    //------------------------------------------------------------------------------------------------ counters
    public static final int C_MAIN_REGIONS = 0;     //regions in the main frustum this frame
    public static final int C_REGIONS_TOTAL = 1;    //regions resident
    public static final int C_SH_OP_CMDS = 2;       //shadow opaque region commands
    public static final int C_SH_TR_CMDS = 3;       //shadow translucent region commands
    public static final int C_SH_SEC_DRAWN = 4;     //shadow sections drawn (B / integrator hook)
    public static final int C_SH_SEC_CULLED = 5;    //shadow sections culled (B / integrator hook)
    private static final String[] CNT_NAMES = {"mainRgn", "rgnTotal", "shOpCmd", "shTrCmd", "shSecDrawn", "shSecCulled"};
    private static final int CNT = CNT_NAMES.length;

    //------------------------------------------------------------------------------------------------ ring
    private static final int RING = 8;
    private static final int SLOTS = 24;
    private static final int WINDOW_FRAMES = 120;
    private static final long LOG_INTERVAL_NS = 10_000_000_000L;
    private static final long MAX_SANE_NS = 1_000_000_000L;

    private NvProfiler() {}

    /** All mutable state lives here so nothing is allocated unless the profiler is enabled and used. */
    private static final class S {
        static boolean initTried;
        static boolean disabled;
        static boolean queryBuffer;

        static int[] queries;         //[RING*SLOTS]
        static int resultBuffer;
        static long resultPtr;        //persistently mapped, RING*SLOTS*8 bytes
        static final long[] gpuMask = new long[RING];
        static final long[] fence = new long[RING];
        static final boolean[] pending = new boolean[RING];
        static final long[] cpuFrameEnd = new long[RING];
        static final long[] clockOffset = new long[RING];//gpu - cpu ns at that frame, Long.MIN_VALUE = unknown
        static final long[] tsScratch = new long[GPU_MARKS];

        static long frameIdx;
        static int ring;
        static boolean frameOpen;
        static final long[] cpuNs = new long[MARK_COUNT];
        static long cpuMask;
        static long dupLogged;
        static long lastFrameEndNs;
        static long offset = Long.MIN_VALUE;
        static long lastCalibrateFrame = -WINDOW_FRAMES;
        static long marksOutsideFrame;

        static final Acc win = new Acc();
        static final Acc log = new Acc();
        static long lastLogNs;
        static volatile List<String> f3 = List.of("[LJ prof] collecting...");

        static Path abFile;
        static long abFileStamp = Long.MIN_VALUE;
        static boolean abSysShadow, abSysMain, abSysTranslucent, abSysBarrier;
    }

    private static final class Acc {
        final double[] gSum = new double[G_SLOTS];
        final double[] gMax = new double[G_SLOTS];
        final int[] gN = new int[G_SLOTS];
        final double[] cSum = new double[CIV];
        final double[] cMax = new double[CIV];
        final int[] cN = new int[CIV];
        final double[] kSum = new double[CNT];
        final int[] kN = new int[CNT];
        final long[] kLast = new long[CNT];
        int frames;
        int gpuFrames;
        int dropped;
        int bad;

        void g(int i, long ns) {
            double ms = ns * 1e-6;
            gSum[i] += ms;
            if (ms > gMax[i]) gMax[i] = ms;
            gN[i]++;
        }

        void c(int i, long ns) {
            double ms = ns * 1e-6;
            cSum[i] += ms;
            if (ms > cMax[i]) cMax[i] = ms;
            cN[i]++;
        }

        void k(int i, long v) {
            kSum[i] += v;
            kN[i]++;
            kLast[i] = v;
        }

        double gAvg(int i) { return gN[i] == 0 ? Double.NaN : gSum[i] / gN[i]; }
        double cAvg(int i) { return cN[i] == 0 ? Double.NaN : cSum[i] / cN[i]; }
        double kAvg(int i) { return kN[i] == 0 ? Double.NaN : kSum[i] / kN[i]; }

        void reset() {
            java.util.Arrays.fill(gSum, 0); java.util.Arrays.fill(gMax, 0); java.util.Arrays.fill(gN, 0);
            java.util.Arrays.fill(cSum, 0); java.util.Arrays.fill(cMax, 0); java.util.Arrays.fill(cN, 0);
            java.util.Arrays.fill(kSum, 0); java.util.Arrays.fill(kN, 0);
            frames = 0; gpuFrames = 0; dropped = 0; bad = 0;
        }
    }

    //================================================================================================ public API

    /** Records a CPU timestamp (and a GPU timestamp for GPU marks) for the current frame. */
    public static void mark(int id) {
        if (!ENABLED || S.disabled) return;
        if (!S.frameOpen) {
            //Before the first flip, or the flipFrame hook failed to apply
            if (++S.marksOutsideFrame == 20000) {
                Nvidium.LOGGER.warn("[LJ prof] marks are being recorded outside of a frame; the RenderSystem.flipFrame hook seems missing, profiler output will be empty");
            }
            return;
        }
        long bit = 1L << id;
        if ((S.cpuMask & bit) != 0 && (S.dupLogged & bit) == 0) {
            S.dupLogged |= bit;
            Nvidium.LOGGER.warn("[LJ prof] mark {} was recorded more than once in a frame (the later one wins; logged once)", MARK_NAMES[id]);
        }
        S.cpuNs[id] = System.nanoTime();
        S.cpuMask |= bit;
        if (id < GPU_MARKS) {
            try {
                glQueryCounter(S.queries[S.ring * SLOTS + id], GL_TIMESTAMP);
                S.gpuMask[S.ring] |= bit;
            } catch (Throwable t) {
                fail("glQueryCounter", t);
            }
        }
    }

    /** Shadow-pass mark helper: {@code opaqueId} is an SH_OP_* constant. */
    public static void shadowMark(int opaqueId, boolean translucent) {
        if (!ENABLED) return;
        if (opaqueId < GPU_MARKS) {
            mark(translucent ? opaqueId + 2 : opaqueId);//SH_OP_DRAW_* -> SH_TR_DRAW_*
        } else {
            mark(translucent ? opaqueId + SH_TR_OFFSET : opaqueId);
        }
    }

    /** Adds a counter sample (averaged over the window; the last value is also shown). */
    public static void counter(int id, long value) {
        if (!ENABLED || S.disabled) return;
        S.win.k(id, value);
        S.log.k(id, value);
    }

    /**
     * Hook for the shadow section cull (role B / integrator): number of shadow sections drawn vs culled, typically
     * read back from a profile-only GPU atomic counter a few frames late. Call any time on the render thread.
     */
    public static void setShadowSectionCounts(long drawn, long culled) {
        if (!ENABLED) return;
        counter(C_SH_SEC_DRAWN, drawn);
        counter(C_SH_SEC_CULLED, culled);
    }

    /** RenderSystem.flipFrame RETURN: opens a frame. */
    public static void beginFrame() {
        if (!ENABLED) return;
        if (!S.initTried) init();
        if (S.disabled) return;
        try {
            long now = System.nanoTime();
            if (S.lastFrameEndNs != 0) {
                long swap = now - S.lastFrameEndNs;
                if (swap >= 0 && swap < MAX_SANE_NS) {
                    S.win.c(C_SWAP, swap);
                    S.log.c(C_SWAP, swap);
                }
            }
            int r = (int) (S.frameIdx % RING);
            if (S.pending[r]) {
                //Last chance for the frame RING frames ago; never block
                if (!tryRead(r)) {
                    S.win.dropped++;
                    S.log.dropped++;
                    releaseFence(r);
                    S.pending[r] = false;
                }
            }
            S.ring = r;
            S.gpuMask[r] = 0;
            S.cpuMask = 0;

            //Re-calibrate the CPU<->GPU clock offset every window (one glGetInteger64 sync per 120 frames)
            if (S.frameIdx - S.lastCalibrateFrame >= WINDOW_FRAMES) {
                S.lastCalibrateFrame = S.frameIdx;
                long c0 = System.nanoTime();
                long g = glGetInteger64(GL_TIMESTAMP);
                long c1 = System.nanoTime();
                S.offset = g - (c0 + ((c1 - c0) >> 1));
            }
            S.clockOffset[r] = S.offset;

            S.frameOpen = true;
            mark(FRAME_BEGIN);
        } catch (Throwable t) {
            fail("beginFrame", t);
        }
    }

    /** RenderSystem.flipFrame HEAD: closes the frame, schedules GPU readback, accumulates, reports. */
    public static void endFrame() {
        if (!ENABLED) return;
        if (S.disabled) return;
        if (!S.frameOpen) {
            //First flip (no frame opened yet): only remember when it happened
            S.lastFrameEndNs = System.nanoTime();
            return;
        }
        try {
            mark(FRAME_END);
            S.frameOpen = false;
            int r = S.ring;

            //Schedule the GPU-side copy of this frame's timestamps, then a fence
            long mask = S.gpuMask[r];
            if (mask != 0) {
                if (S.queryBuffer) {
                    for (int m = 0; m < GPU_MARKS; m++) {
                        if ((mask & (1L << m)) == 0) continue;
                        int slot = r * SLOTS + m;
                        glGetQueryBufferObjectui64v(S.queries[slot], S.resultBuffer, GL_QUERY_RESULT, slot * 8L);
                    }
                    glMemoryBarrier(GL_CLIENT_MAPPED_BUFFER_BARRIER_BIT);
                }
                S.fence[r] = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
                S.cpuFrameEnd[r] = S.cpuNs[FRAME_END];
                S.pending[r] = true;
            }

            //CPU intervals
            accumulateCpu();

            S.frameIdx++;
            S.win.frames++;
            S.log.frames++;

            //Read every finished frame, oldest first; stop at the first unfinished one (they finish in order)
            for (int k = RING; k >= 1; k--) {
                int rr = (int) ((S.frameIdx - k) % RING);
                if (S.frameIdx - k < 0 || !S.pending[rr]) continue;
                if (!tryRead(rr)) break;
            }

            if (S.win.frames >= WINDOW_FRAMES) {
                S.f3 = format(S.win, "120f");
                S.win.reset();
                pollAbFile();
            }
            long now = System.nanoTime();
            if (S.lastLogNs == 0) S.lastLogNs = now;
            if (now - S.lastLogNs >= LOG_INTERVAL_NS) {
                S.lastLogNs = now;
                Nvidium.LOGGER.info(String.join(" || ", format(S.log, "10s")));
                S.log.reset();
            }
        } catch (Throwable t) {
            fail("endFrame", t);
        }
    }

    /** Appends the F3 lines (latest completed 120-frame window). */
    public static void addDebugInfo(List<String> info) {
        if (!ENABLED) return;
        info.addAll(S.f3);
    }

    //================================================================================================ internals

    private static void init() {
        S.initTried = true;
        try {
            GLCapabilities caps = GL.getCapabilities();
            if (!caps.OpenGL33 && !caps.GL_ARB_timer_query) {
                throw new IllegalStateException("GL_TIMESTAMP queries are not supported");
            }
            S.queryBuffer = caps.OpenGL45 && !Boolean.getBoolean("nvidium.profile.legacyReadback");
            S.queries = new int[RING * SLOTS];
            if (caps.OpenGL45) {
                glCreateQueries(GL_TIMESTAMP, S.queries);
            } else {
                glGenQueries(S.queries);//become timestamp queries on first glQueryCounter
            }
            long bytes = (long) RING * SLOTS * 8L;
            if (S.queryBuffer) {
                int flags = GL_MAP_READ_BIT | GL_MAP_PERSISTENT_BIT | GL_MAP_COHERENT_BIT;
                S.resultBuffer = glCreateBuffers();
                glNamedBufferStorage(S.resultBuffer, bytes, flags | GL_CLIENT_STORAGE_BIT);
                S.resultPtr = nglMapNamedBufferRange(S.resultBuffer, 0, bytes, flags);
                if (S.resultPtr == 0) {
                    throw new IllegalStateException("could not map the query result buffer");
                }
            }
            java.util.Arrays.fill(S.clockOffset, Long.MIN_VALUE);
            S.abSysShadow = Boolean.getBoolean("nvidium.ab.skipShadowTerrain");
            S.abSysMain = Boolean.getBoolean("nvidium.ab.skipMainTerrain");
            S.abSysTranslucent = Boolean.getBoolean("nvidium.ab.skipTranslucent");
            S.abSysBarrier = Boolean.getBoolean("nvidium.ab.skipBarrier");
            abSkipShadowTerrain = S.abSysShadow;
            abSkipMainTerrain = S.abSysMain;
            abSkipTranslucent = S.abSysTranslucent;
            abSkipBarrier = S.abSysBarrier;
            try {
                S.abFile = FabricLoader.getInstance().getConfigDir().resolve("leatherjacket-profile.properties");
            } catch (Throwable t) {
                S.abFile = null;
            }
            pollAbFile();
            Nvidium.LOGGER.info("[LJ prof] profiler enabled (GL_TIMESTAMP ring {}x{}, readback via {}). A/B: skipShadowTerrain={} skipMainTerrain={} skipTranslucent={} skipBarrier={}; live overrides in {}",
                    RING, SLOTS, S.queryBuffer ? "query buffer + fence" : "glGetQueryObject", abSkipShadowTerrain, abSkipMainTerrain, abSkipTranslucent, abSkipBarrier, S.abFile);
        } catch (Throwable t) {
            fail("init", t);
        }
    }

    private static void fail(String where, Throwable t) {
        if (S.disabled) return;
        S.disabled = true;
        S.frameOpen = false;
        abSkipShadowTerrain = abSkipMainTerrain = abSkipTranslucent = abSkipBarrier = false;
        S.f3 = List.of("[LJ prof] disabled after an error in " + where + " (see log)");
        Nvidium.LOGGER.error("[LJ prof] profiler disabled after an error in " + where, t);
    }

    private static void releaseFence(int r) {
        if (S.fence[r] != 0) {
            glDeleteSync(S.fence[r]);
            S.fence[r] = 0;
        }
    }

    /** Non-blocking: reads ring frame r if its results are ready. @return true if read (or nothing to read). */
    private static boolean tryRead(int r) {
        if (!S.pending[r]) return true;
        long mask = S.gpuMask[r];
        long[] ts = S.tsScratch;
        if (S.queryBuffer) {
            if (S.fence[r] != 0) {
                int st = glClientWaitSync(S.fence[r], 0, 0);
                if (st != GL_ALREADY_SIGNALED && st != GL_CONDITION_SATISFIED) {
                    if (st == GL_WAIT_FAILED) {
                        //Should not happen; drop the sample instead of spinning on it
                        releaseFence(r);
                        S.pending[r] = false;
                        S.win.bad++;
                        S.log.bad++;
                        return true;
                    }
                    return false;
                }
            }
            for (int m = 0; m < GPU_MARKS; m++) {
                if ((mask & (1L << m)) != 0) {
                    ts[m] = MemoryUtil.memGetLong(S.resultPtr + (long) (r * SLOTS + m) * 8L);
                }
            }
        } else {
            if (S.fence[r] != 0) {
                int st = glClientWaitSync(S.fence[r], 0, 0);
                if (st != GL_ALREADY_SIGNALED && st != GL_CONDITION_SATISFIED) return false;
            }
            //The fence covers every earlier timestamp; check availability of the last one anyway
            if (glGetQueryObjecti(S.queries[r * SLOTS + FRAME_END], GL_QUERY_RESULT_AVAILABLE) == 0 && (mask & (1L << FRAME_END)) != 0) {
                return false;
            }
            for (int m = 0; m < GPU_MARKS; m++) {
                if ((mask & (1L << m)) != 0) {
                    ts[m] = glGetQueryObjectui64(S.queries[r * SLOTS + m], GL_QUERY_RESULT);
                }
            }
        }
        releaseFence(r);
        S.pending[r] = false;
        accumulateGpu(mask, ts, r);
        return true;
    }

    private static void accumulateGpu(long mask, long[] ts, int r) {
        boolean bad = false;
        for (int i = 0; i < GIV; i++) {
            int a = G_FROM[i], b = G_TO[i];
            if ((mask & (1L << a)) == 0 || (mask & (1L << b)) == 0) continue;
            long d = ts[b] - ts[a];
            if (d < 0 || d > MAX_SANE_NS) {
                bad = true;
                continue;
            }
            S.win.g(i, d);
            S.log.g(i, d);
        }
        if ((mask & (1L << FRAME_END)) != 0 && S.clockOffset[r] != Long.MIN_VALUE) {
            long lag = ts[FRAME_END] - (S.cpuFrameEnd[r] + S.clockOffset[r]);
            if (lag > -MAX_SANE_NS && lag < MAX_SANE_NS) {
                S.win.g(G_LAG, lag);
                S.log.g(G_LAG, lag);
            }
        }
        if (bad) {
            S.win.bad++;
            S.log.bad++;
        }
        S.win.gpuFrames++;
        S.log.gpuFrames++;
    }

    private static void accumulateCpu() {
        long mask = S.cpuMask;
        long[] t = S.cpuNs;
        for (int i = 0; i < CIV; i++) {
            int a = C_FROM[i], b = C_TO[i];
            if (a < 0) continue;
            if ((mask & (1L << a)) == 0 || (mask & (1L << b)) == 0) continue;
            long d = t[b] - t[a];
            if (d < 0 || d > MAX_SANE_NS) continue;
            S.win.c(i, d);
            S.log.c(i, d);
        }
        long end = t[FRAME_END];
        if (S.lastFrameEndNs != 0) {
            long wall = end - S.lastFrameEndNs;
            if (wall > 0 && wall < MAX_SANE_NS) {
                S.win.c(C_WALL, wall);
                S.log.c(C_WALL, wall);
            }
        }
        S.lastFrameEndNs = end;
    }

    private static void pollAbFile() {
        Path p = S.abFile;
        if (p == null) return;
        try {
            long stamp = Files.exists(p) ? Files.getLastModifiedTime(p).toMillis() : -1;
            if (stamp == S.abFileStamp) return;
            S.abFileStamp = stamp;
            boolean sh = S.abSysShadow, main = S.abSysMain, tr = S.abSysTranslucent, bar = S.abSysBarrier;
            if (stamp != -1) {
                Properties props = new Properties();
                try (Reader rd = Files.newBufferedReader(p)) {
                    props.load(rd);
                }
                sh = parse(props, "nvidium.ab.skipShadowTerrain", sh);
                main = parse(props, "nvidium.ab.skipMainTerrain", main);
                tr = parse(props, "nvidium.ab.skipTranslucent", tr);
                bar = parse(props, "nvidium.ab.skipBarrier", bar);
            }
            if (sh != abSkipShadowTerrain || main != abSkipMainTerrain || tr != abSkipTranslucent || bar != abSkipBarrier) {
                abSkipShadowTerrain = sh;
                abSkipMainTerrain = main;
                abSkipTranslucent = tr;
                abSkipBarrier = bar;
                //Do not mix A and B in one window
                S.win.reset();
                S.log.reset();
                S.lastLogNs = System.nanoTime();
                Nvidium.LOGGER.info("[LJ prof] A/B toggles now: skipShadowTerrain={} skipMainTerrain={} skipTranslucent={} skipBarrier={}", sh, main, tr, bar);
            }
        } catch (Throwable t) {
            Nvidium.LOGGER.warn("[LJ prof] could not read " + p + ": " + t);
            S.abFileStamp = Long.MIN_VALUE + 1;
        }
    }

    private static boolean parse(Properties props, String key, boolean def) {
        String v = props.getProperty(key);
        if (v == null) v = props.getProperty(key.substring("nvidium.ab.".length()));
        return v == null ? def : Boolean.parseBoolean(v.trim());
    }

    //================================================================================================ formatting

    private static String f(double v) {
        if (Double.isNaN(v)) return "-";
        return String.format(Locale.ROOT, v >= 10 ? "%.1f" : "%.2f", v);
    }

    private static List<String> format(Acc a, String label) {
        List<String> out = new ArrayList<>(6);
        double wall = a.cAvg(C_WALL);
        double lag = a.gAvg(G_LAG);
        String bound;
        if (Double.isNaN(lag) || Double.isNaN(wall) || wall <= 0) {
            bound = "?";
        } else {
            bound = lag > 0.5 * wall ? "GPU-bound" : (lag < 0.15 * wall ? "CPU/driver-bound" : "mixed");
        }
        out.add("[LJ prof " + label + "] wall " + f(wall) + " ms (" + (Double.isNaN(wall) ? "-" : String.format(Locale.ROOT, "%.0f", 1000.0 / wall)) + " fps), max " + f(a.cMax[C_WALL])
                + " | gpuLag " + f(lag) + " ms -> " + bound + " | gpuFrames " + a.gpuFrames + "/" + a.frames + " drop " + a.dropped + " bad " + a.bad);

        StringBuilder g = new StringBuilder("GPU ms");
        for (int i = 0; i < GIV; i++) {
            g.append(i == 0 ? " " : (i == 3 || i == 6 || i == 12) ? " | " : " ").append(G_NAMES[i]).append(' ').append(f(a.gAvg(i)));
        }
        out.add(g.toString());

        out.add("CPU ms busy " + f(a.cAvg(2)) + " swap " + f(a.cAvg(C_SWAP)) + " world " + f(a.cAvg(3))
                + " | shOp " + f(a.cAvg(4)) + " (cm " + f(a.cAvg(5)) + " pp " + f(a.cAvg(6)) + " bg " + f(a.cAvg(7)) + " dr " + f(a.cAvg(8)) + ")"
                + " shTr " + f(a.cAvg(9)) + " (cm " + f(a.cAvg(10)) + " pp " + f(a.cAvg(11)) + " bg " + f(a.cAvg(12)) + " dr " + f(a.cAvg(13)) + ")");
        out.add("CPU ms main " + f(a.cAvg(14)) + " (loop " + f(a.cAvg(15)) + " up " + f(a.cAvg(16)) + " bg " + f(a.cAvg(17)) + " dr " + f(a.cAvg(18)) + ")"
                + " tr " + f(a.cAvg(19)) + " (bg " + f(a.cAvg(20)) + " dr " + f(a.cAvg(21)) + ")");

        StringBuilder k = new StringBuilder("cnt");
        for (int i = 0; i < CNT; i++) {
            k.append(' ').append(CNT_NAMES[i]).append(' ').append(Double.isNaN(a.kAvg(i)) ? "-" : String.format(Locale.ROOT, "%.0f", a.kAvg(i)));
        }
        out.add(k.toString());
        if (abSkipShadowTerrain || abSkipMainTerrain || abSkipTranslucent || abSkipBarrier) {
            out.add("A/B ACTIVE: " + (abSkipShadowTerrain ? "skipShadowTerrain " : "") + (abSkipMainTerrain ? "skipMainTerrain " : "") + (abSkipTranslucent ? "skipTranslucent " : "") + (abSkipBarrier ? "skipBarrier" : ""));
        }
        return List.copyOf(out);
    }
}
