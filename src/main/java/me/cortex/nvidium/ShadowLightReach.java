package me.cortex.nvidium;

import it.unimi.dsi.fastutil.longs.Long2ReferenceMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import me.cortex.nvidium.managers.SectionManager;
import me.cortex.nvidium.util.LightReachSolver;
import me.jellysquid.mods.sodium.client.render.chunk.RenderSection;
import me.jellysquid.mods.sodium.client.render.chunk.RenderSectionFlags;
import me.jellysquid.mods.sodium.client.render.chunk.data.BuiltSectionInfo;
import net.minecraft.util.math.ChunkSectionPos;
import org.joml.Vector3fc;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.lwjgl.opengl.GL15C.GL_READ_ONLY;
import static org.lwjgl.opengl.GL15C.glDeleteBuffers;
import static org.lwjgl.opengl.GL44C.GL_DYNAMIC_STORAGE_BIT;
import static org.lwjgl.opengl.GL45C.*;
import static org.lwjgl.opengl.NVShaderBufferLoad.*;

/**
 * Opt-in shadow light-reach cull (plan2 §1.1 "W1", config {@code shadow_light_reach_cull}, default off, experimental).
 * Skips shadow sections that no sun/moon ray can reach through non-opaque blocks, from Sodium's per-section face
 * connectivity. The search itself is {@link LightReachSolver} (correctness argument there); this class owns the
 * render-thread side, the worker thread and the GPU grid. It exists only while the option is on (RenderPipeline creates
 * and deletes it), so with the option off there is no thread, no buffer and every hook is a null check.
 *
 * <p><b>Result.</b> A camera-centred grid of at most 33³ sections (one byte each, 1 = no ray reaches it) in a private
 * GPU buffer. ShadowPass puts its address at SHADOW scene offset 136 and its origin/size in cull block h3 (offset 256)
 * and sets cull flag bit7 only while {@link #update} says the applied result is valid for this frame; the shadow task
 * shaders (task_shadow_cull.glsl {@code nvd_shadowLightUnreached}) then drop such sections. Sections outside the grid
 * are always drawn.</p>
 *
 * <p><b>Conservative rules</b> (each only ever keeps more):</p>
 * <ul>
 *   <li>Domain = sections that stay inside Iris's shadow distance box (and the distance cap, when on) for any camera
 *       within {@link #MOVE_MARGIN} blocks of the job camera; everything outside is a lit seed.</li>
 *   <li>Near plane: a section that could be more than {@link #NEAR_SAFE} blocks towards the light from the camera
 *       (Iris places the ortho shadow camera 100 blocks towards the light, near plane 0.05) is a lit seed.</li>
 *   <li>Unbuilt / unloaded / empty sections, sections whose Sodium geometry is not resident in Nvidium (evicted,
 *       hidden) are fully connected. Above / below the world = seed.</li>
 *   <li>The result is used only while the light vector stays within {@link #CONE_RAD} of the job's and the camera
 *       within {@link #MOVE_MARGIN}; the search covers that whole cone (tube inflation + cone travel faces).</li>
 *   <li>Changes: Sodium's {@code updateSectionInfo} (rebuild, load, unload) and Nvidium region eviction / hide report
 *       here on the render thread before the next shadow draw. A section that GAINED connections (or lost its geometry)
 *       immediately clears every dark section downstream of it ({@link LightReachSolver#forceMarkLit}), also in the
 *       result of a job already in flight when it arrives; then a recompute is scheduled lazily.</li>
 * </ul>
 * Gated off by ShadowPass for: the voxelization guard, Iris frustum kinds other than Advanced/Box/None, light-face
 * cull (the map then relies on back faces of culled sections), non-orthographic shadow projections.
 */
final class ShadowLightReach {
    /** Half angle of the light-direction cone a result is valid for (sun ~0.25 deg/s: ~16 s). */
    static final double CONE_RAD = Math.toRadians(2.0);
    /** Start the next job once the light has moved this far from the job's direction. */
    static final double RELAUNCH_COS = Math.cos(Math.toRadians(0.75));
    /** Camera displacement (L-inf, blocks) a result stays valid for. */
    static final double MOVE_MARGIN = 16.0;
    /** Start the next job once the camera has moved this far (L-inf, blocks). */
    static final double RELAUNCH_MOVE = 6.0;
    /** Iris ShadowMatrices: shadow camera 100 blocks towards the light (near 0.05), minus interval-snapping slack. */
    static final double NEAR_SAFE = 92.0;
    /** Largest half size of the computed domain (blocks); beyond it every section counts as lit. */
    static final double MAX_HALF = 256.0;
    static final int MAX_DIM = 33;
    static final int BUFFER_BYTES = MAX_DIM * MAX_DIM * MAX_DIM;
    /** More connectivity gains than this between two shadow frames: drop the result instead of force-marking each. */
    static final int MAX_GAINS_PER_FRAME = 64;
    static final long MIN_LAUNCH_INTERVAL_NS = 250_000_000L;
    static final long GAIN_RELAUNCH_NS = 500_000_000L;
    static final long LOSS_RELAUNCH_NS = 2_000_000_000L;
    static final int STATE_BUDGET = 4096;

    private final SectionManager sections;
    private final Supplier<Long2ReferenceMap<RenderSection>> sodiumSections;
    private final int buffer;
    private final long address;
    private final ByteBuffer staging;
    private final Worker worker;

    // ---- applied result (render thread) ----
    private Job applied;
    private byte[] dark;
    private boolean uploadPending;
    private boolean appliedValid;

    // ---- in-flight job + connectivity gains recorded after its snapshot ----
    private Job inFlight;
    private final LongArrayList gainsSinceSnapshot = new LongArrayList();
    private int gainsThisFrame;
    private boolean gainSinceLaunch, lossSinceLaunch;
    private long lastLaunchNs;
    /** Bumped on every change that touched the GPU-visible state (ShadowPass frame cache key). */
    private int changeSerial;

    // ---- stats ----
    private int statDark, statTargets, statBudgetHits, statJobs, statDropped;
    private long statForceMarked;
    private double statJobMs;
    private String statBlocked;

    private boolean deleted;
    private boolean failed;

    private record Job(LightReachSolver.Input in, double half, int minSecY, int maxSecY) {}

    private record Done(Job job, LightReachSolver.Result result, double ms, Throwable error) {}

    ShadowLightReach(SectionManager sections, Supplier<Long2ReferenceMap<RenderSection>> sodiumSections) {
        this.sections = sections;
        this.sodiumSections = sodiumSections;
        this.buffer = glCreateBuffers();
        glNamedBufferStorage(this.buffer, BUFFER_BYTES, GL_DYNAMIC_STORAGE_BIT);
        long[] holder = new long[1];
        glGetNamedBufferParameterui64vNV(this.buffer, GL_BUFFER_GPU_ADDRESS_NV, holder);
        glMakeNamedBufferResidentNV(this.buffer, GL_READ_ONLY);
        if (holder[0] == 0) {
            glDeleteBuffers(this.buffer);
            throw new IllegalStateException("no GPU address for the light-reach buffer");
        }
        this.address = holder[0];
        this.staging = MemoryUtil.memAlloc(BUFFER_BYTES);
        this.worker = new Worker();
        this.worker.start();
    }

    long gridAddress() {
        return this.address;
    }

    /** Monotonic serial of GPU-visible changes (ShadowPass frame cache key). */
    int changeSerial() {
        return this.changeSerial;
    }

    /** Grid origin (absolute section coords) + packed size (x | y<<8 | z<<16) of the applied result, for cull block h3. */
    int[] gridHeader() {
        LightReachSolver.Input in = this.applied.in();
        return new int[]{in.ox, in.oy, in.oz, in.dx | (in.dy << 8) | (in.dz << 16)};
    }

    /** Called by ShadowPass when the option is on but a gate blocks it this frame (no jobs, no bit7). */
    void blocked(String reason) {
        this.statBlocked = reason;
        this.appliedValid = false;
        this.gainsThisFrame = 0;
    }

    /**
     * Per shadow build (render thread, before the draw): applies a finished job, uploads pending grid changes, starts
     * the next job when needed and returns true iff the applied result may be used for this frame (bit7).
     *
     * @param l    unit light vector (terrain towards light) the shadow map is rendered along
     * @param half half size (blocks) of the camera-centred box inside which every section is drawn (Iris box, cap)
     */
    boolean update(double px, double py, double pz, Vector3fc l, double half, int minSecY, int maxSecY) {
        if (this.deleted || this.failed) return false;
        this.statBlocked = null;
        this.gainsThisFrame = 0;
        long now = System.nanoTime();

        Done d = this.worker.done.getAndSet(null);
        if (d != null && d.job() == this.inFlight) {
            this.inFlight = null;
            if (d.error() != null || d.result() == null) {
                //Never take the renderer down: stay off until the option is toggled (RenderPipeline recreates us)
                this.failed = true;
                me.cortex.nvidium.renderers.IrisGlState.warnOnce("shadowLightReach",
                        "LeatherJacket: shadow light-reach cull disabled after a worker error: " + d.error());
                if (d.error() != null) Nvidium.LOGGER.error("Shadow light-reach worker error", d.error());
                this.applied = null;
                this.dark = null;
                this.appliedValid = false;
                return false;
            }
            this.applied = d.job();
            this.dark = d.result().dark;
            for (int i = 0; i < this.gainsSinceSnapshot.size(); i++) {
                long k = this.gainsSinceSnapshot.getLong(i);
                this.statForceMarked += LightReachSolver.forceMarkLit(this.applied.in(), this.dark,
                        ChunkSectionPos.unpackX(k), ChunkSectionPos.unpackY(k), ChunkSectionPos.unpackZ(k));
            }
            this.gainsSinceSnapshot.clear();
            this.uploadPending = true;
            this.changeSerial++;
            this.statJobs++;
            this.statJobMs = d.ms();
            this.statDark = d.result().darkCount;
            this.statTargets = d.result().targetCount;
            this.statBudgetHits = d.result().budgetHits;
        }

        double h = Math.min(half, MAX_HALF);
        boolean valid = this.applied != null && this.dark != null
                && h >= this.applied.half() && this.applied.minSecY() == minSecY && this.applied.maxSecY() == maxSecY
                && LightReachSolver.covers(this.applied.in(), px, py, pz, l.x(), l.y(), l.z());

        if (this.inFlight == null && now - this.lastLaunchNs >= MIN_LAUNCH_INTERVAL_NS) {
            boolean need = !valid;
            if (!need) {
                LightReachSolver.Input in = this.applied.in();
                need = Math.abs(px - in.camX) > RELAUNCH_MOVE || Math.abs(py - in.camY) > RELAUNCH_MOVE
                        || Math.abs(pz - in.camZ) > RELAUNCH_MOVE
                        || l.x() * in.lx + l.y() * in.ly + l.z() * in.lz < RELAUNCH_COS
                        || h != this.applied.half()
                        || (this.gainSinceLaunch && now - this.lastLaunchNs >= GAIN_RELAUNCH_NS)
                        || (this.lossSinceLaunch && now - this.lastLaunchNs >= LOSS_RELAUNCH_NS);
            }
            if (need) {
                launch(px, py, pz, l, h, minSecY, maxSecY, now);
            }
        }
        if (this.applied == null || this.dark == null) {
            valid = false;//launch() drops the result when the box became too small for a grid
        }

        if (valid && this.uploadPending) {
            LightReachSolver.Input in = this.applied.in();
            int n = in.dx * in.dy * in.dz;
            this.staging.clear();
            this.staging.put(this.dark, 0, n);
            this.staging.flip();
            glNamedBufferSubData(this.buffer, 0, this.staging);
            this.uploadPending = false;
        }
        this.appliedValid = valid;
        return valid;
    }

    private void launch(double px, double py, double pz, Vector3fc l, double h, int minSecY, int maxSecY, long now) {
        Long2ReferenceMap<RenderSection> map = this.sodiumSections.get();
        if (map == null) return;
        LightReachSolver.Input in = new LightReachSolver.Input();
        in.camX = px; in.camY = py; in.camZ = pz;
        double len = Math.sqrt((double) l.x() * l.x() + (double) l.y() * l.y() + (double) l.z() * l.z());
        if (!(len > 1e-6)) return;
        in.lx = l.x() / len; in.ly = l.y() / len; in.lz = l.z() / len;
        in.coneRad = CONE_RAD;
        in.moveMargin = MOVE_MARGIN;
        in.nearSafe = NEAR_SAFE;
        in.stateBudget = STATE_BUDGET;
        this.lastLaunchNs = now;
        if (!LightReachSolver.setDomain(in, h, minSecY, maxSecY, MAX_DIM)) {
            //Box too small for the margin: nothing can be culled; drop the result (bit7 off)
            this.applied = null;
            this.dark = null;
            return;
        }
        int cells = in.dx * in.dy * in.dz;
        in.conn = new long[cells];
        in.target = new boolean[cells];
        for (int y = 0; y < in.dy; y++) for (int z = 0; z < in.dz; z++) for (int x = 0; x < in.dx; x++) {
            int i = LightReachSolver.index(x, y, z, in.dx, in.dz);
            long key = ChunkSectionPos.asLong(in.ox + x, in.oy + y, in.oz + z);
            boolean resident = this.sections.sectionIdOf(key) != -1;
            in.target[i] = resident;
            RenderSection rs = map.get(key);
            long c;
            if (rs == null || !rs.isBuilt()) {
                c = LightReachSolver.ALL;
            } else {
                c = rs.getVisibilityData();
                if ((rs.getFlags() & (1 << RenderSectionFlags.HAS_BLOCK_GEOMETRY)) != 0
                        && (!resident || this.sections.isHiddenKey(key))) {
                    c = LightReachSolver.ALL;//Sodium has geometry that Nvidium does not draw: light passes
                }
            }
            in.conn[i] = c;
        }
        Job job = new Job(in, h, minSecY, maxSecY);
        this.inFlight = job;
        this.gainsSinceSnapshot.clear();
        this.gainSinceLaunch = false;
        this.lossSinceLaunch = false;
        this.worker.submit(job);
    }

    // ---- change hooks (render thread) ----

    /** Sodium RenderSectionManager.updateSectionInfo HEAD: {@code render} still has its old state. */
    void onSectionInfo(RenderSection render, BuiltSectionInfo info) {
        if (this.deleted) return;
        long oldC = render.isBuilt() ? render.getVisibilityData() : LightReachSolver.ALL;
        long newC;
        long key = ChunkSectionPos.asLong(render.getChunkX(), render.getChunkY(), render.getChunkZ());
        if (info == null) {
            newC = LightReachSolver.ALL;
        } else {
            newC = info.visibilityData;
            //Nvidium uploaded (or dropped) this build's geometry just before this call
            if ((info.flags & (1 << RenderSectionFlags.HAS_BLOCK_GEOMETRY)) != 0
                    && (this.sections.sectionIdOf(key) == -1 || this.sections.isHiddenKey(key))) {
                newC = LightReachSolver.ALL;
            }
        }
        if (newC == oldC || !inAnyGrid(key)) {
            return;//outside every grid: a seed in every result anyway (render-distance edge loads/unloads land here)
        }
        if ((newC & ~oldC) != 0) {
            gain(key);
        } else {
            this.lossSinceLaunch = true;
        }
    }

    /** Nvidium dropped / hid the geometry of a section (region eviction, NvidiumAPI hide): light may pass now. */
    void onGeometryRemoved(long key) {
        if (this.deleted || !inAnyGrid(key)) return;
        gain(key);
    }

    private boolean inAnyGrid(long key) {
        return (this.applied != null && inGrid(this.applied.in(), key)) || (this.inFlight != null && inGrid(this.inFlight.in(), key));
    }

    private static boolean inGrid(LightReachSolver.Input in, long key) {
        int x = ChunkSectionPos.unpackX(key) - in.ox, y = ChunkSectionPos.unpackY(key) - in.oy, z = ChunkSectionPos.unpackZ(key) - in.oz;
        return x >= 0 && y >= 0 && z >= 0 && x < in.dx && y < in.dy && z < in.dz;
    }

    private void gain(long key) {
        this.gainSinceLaunch = true;
        if (this.inFlight != null) {
            this.gainsSinceSnapshot.add(key);
        }
        if (this.applied == null) return;
        if (++this.gainsThisFrame > MAX_GAINS_PER_FRAME) {
            //Mass change (explosion, world edit): drop the result rather than force-marking each one
            this.applied = null;
            this.dark = null;
            this.inFlight = null;//its result would need every gain re-applied; a fresh job is launched instead
            this.gainsSinceSnapshot.clear();
            this.changeSerial++;
            this.statDropped++;
            return;
        }
        int cleared = LightReachSolver.forceMarkLit(this.applied.in(), this.dark,
                ChunkSectionPos.unpackX(key), ChunkSectionPos.unpackY(key), ChunkSectionPos.unpackZ(key));
        if (cleared > 0) {
            this.statForceMarked += cleared;
            this.uploadPending = true;
            this.changeSerial++;
        }
    }

    void addDebugInfo(List<String> info) {
        String s;
        if (this.failed) {
            s = "failed (see log)";
        } else if (this.statBlocked != null) {
            s = "off (" + this.statBlocked + ")";
        } else if (this.appliedValid) {
            s = "on";
        } else {
            s = this.inFlight != null ? "computing" : "waiting";
        }
        info.add("LJ shadow light reach: " + s + ", unreached " + this.statDark + "/" + this.statTargets
                + " sections, job " + String.format(java.util.Locale.ROOT, "%.1f", this.statJobMs) + " ms x" + this.statJobs
                + (this.statBudgetHits > 0 ? ", budget " + this.statBudgetHits : "")
                + ", force-lit " + this.statForceMarked + (this.statDropped > 0 ? ", dropped " + this.statDropped : ""));
    }

    void delete() {
        if (this.deleted) return;
        this.deleted = true;
        this.worker.shutdown();
        glMakeNamedBufferNonResidentNV(this.buffer);
        glDeleteBuffers(this.buffer);
        MemoryUtil.memFree(this.staging);
        this.applied = null;
        this.dark = null;
        this.inFlight = null;
    }

    /** Single daemon worker; the newest submitted job replaces an older one that has not started yet. */
    private static final class Worker extends Thread {
        final AtomicReference<Done> done = new AtomicReference<>();
        private Job pending;
        private boolean stop;

        Worker() {
            super("LeatherJacket shadow light reach");
            setDaemon(true);
            setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 2));
        }

        synchronized void submit(Job job) {
            this.pending = job;
            notifyAll();
        }

        synchronized void shutdown() {
            this.stop = true;
            this.pending = null;
            notifyAll();
        }

        @Override
        public void run() {
            while (true) {
                Job job;
                synchronized (this) {
                    while (this.pending == null && !this.stop) {
                        try {
                            wait();
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                    if (this.stop) return;
                    job = this.pending;
                    this.pending = null;
                }
                long t0 = System.nanoTime();
                try {
                    LightReachSolver.Result r = LightReachSolver.solve(job.in());
                    this.done.set(new Done(job, r, (System.nanoTime() - t0) / 1e6, null));
                } catch (Throwable t) {
                    this.done.set(new Done(job, null, 0, t));
                }
            }
        }
    }
}
