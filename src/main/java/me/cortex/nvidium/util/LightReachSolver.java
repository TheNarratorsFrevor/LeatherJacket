package me.cortex.nvidium.util;

/**
 * Light-reach solver for the opt-in shadow light-reach cull (plan2 §1.1 "W1", config {@code shadow_light_reach_cull}).
 * Pure Java, no Minecraft / GL references (runs on a worker thread, unit-tested offline by
 * {@code src/test/.../LightReachSolverTest}).
 *
 * <p>Decides, per 16³ section of a camera-centred grid, whether ANY straight light ray whose direction lies within
 * {@link Input#coneRad} of the light travel direction can reach the section through non-opaque blocks. Input is
 * Sodium's per-section face connectivity ({@code VisibilityEncoding}: bit {@code from*8+to} set iff faces
 * {@code from}/{@code to} are connected through cells that are not {@code isOpaqueFullCube}; face order = Sodium
 * {@code GraphDirection}: 0 DOWN -y, 1 UP +y, 2 NORTH -z, 3 SOUTH +z, 4 WEST -x, 5 EAST +x).</p>
 *
 * <p><b>Search (per target section S, reverse, tube-constrained).</b> State (T, f) = "light leaves section T through
 * its face f". S is lit iff some state (T, f) with T = S - n_f (f a travel face) can be proven: T is a seed (outside the
 * grid = outside the domain / world, or the near-plane rule), or T was entered through a face e = opp(g) of a travel
 * face g with {@code conn_T(e, f)} and (U = T - n_g, g) is provable, where U must lie in S's cone tube
 * ({@link #inTube}). A face is a travel face iff some direction of the cone crosses it outwards (n·d &gt; -sin θ).
 * Nothing is memoised across targets: a chain proven for one target may leave another target's tube, and reusing it
 * would silently turn the search back into the (much weaker) unconstrained flood. Faces are pushed so the one most
 * aligned with the light is explored first (open sky resolves in about one step per section). A target whose search
 * exceeds {@link Input#stateBudget} states is lit.</p>
 *
 * <p><b>Why culling a dark section cannot change the shadow map.</b> Take any ray R of the cone that hits a point of
 * a dark section S. Walk R from the light. The cells it passes are a sequence of face-adjacent cells (edge/corner
 * crossings have measure zero). If every cell before S were non-opaque, the sections R passes would form a chain of
 * states (entry face connected to exit face through those very cells) from a seed (R starts outside the domain or
 * beyond the near limit) to S, all inside S's tube (R ends in S) - so S would be lit. Hence R passes an opaque full
 * cube X before reaching S. The first solid point Q along R is where R leaves non-opaque space; the face there is
 * meshed (it borders a non-opaque cell R came through) in the section of the block containing it, which R entered
 * through the same kind of chain, so that section is lit and drawn. Q is strictly closer to the light than any point
 * of S on R, so S never wins the shadow depth test on R.</p>
 */
public final class LightReachSolver {
    /** Every face connected to every face (unknown / unbuilt / empty / not resident sections). */
    public static final long ALL;
    static {
        long a = 0;
        for (int i = 0; i < 6; i++) for (int j = 0; j < 6; j++) a |= 1L << (i * 8 + j);
        ALL = a;
    }
    public static final int[] NX = {0, 0, 0, 0, -1, 1};
    public static final int[] NY = {-1, 1, 0, 0, 0, 0};
    public static final int[] NZ = {0, 0, -1, 1, 0, 0};
    private static final double SQRT3 = Math.sqrt(3.0);

    private LightReachSolver() {}

    public static final class Input {
        /** Absolute section coordinates of grid cell (0,0,0) and grid size (cells per axis). Cells outside = seeds. */
        public int ox, oy, oz, dx, dy, dz;
        /** Per cell (index {@link #index}), Sodium visibility encoding; {@link #ALL} for unknown. */
        public long[] conn;
        /** Per cell: true = the section has geometry the result matters for (others are skipped, result 0). */
        public boolean[] target;
        /** Camera position the job was computed for (blocks). */
        public double camX, camY, camZ;
        /** Unit vector from terrain TOWARDS the light (world axes). */
        public double lx, ly, lz;
        /** Half angle (radians) of the light-direction cone the result is valid for. */
        public double coneRad;
        /** Camera displacement (L-inf, blocks) the result must stay valid for (near-plane rule slack). */
        public double moveMargin;
        /** Sections with any point more than this many blocks towards the light from the (moved) camera are seeds. */
        public double nearSafe;
        /** Search budget per target (states); exceeding it keeps the target lit. */
        public int stateBudget = 4096;
    }

    public static final class Result {
        /** 1 = no ray of the cone reaches the section (cull), 0 = lit / not a target. Same indexing as the input. */
        public byte[] dark;
        public int darkCount, targetCount, seedCount, budgetHits;
        public long statesVisited;
    }

    public static int index(int x, int y, int z, int dx, int dz) {
        return x + dx * (z + dz * y);
    }

    /** True iff faces a and b of a section with visibility data c are connected. */
    public static boolean connected(long c, int a, int b) {
        return ((c >>> (a * 8 + b)) & 1L) != 0;
    }

    /**
     * Conservative cone tube test (section units): true if some point of section U lies on a ray, with direction d'
     * within coneRad of the travel direction (tx, ty, tz) (unit, = minus the light vector), that ends in section S,
     * i.e. q = p - t d' with p in S, q in U, t &gt;= 0. Implemented as the swept box of S along -d against U inflated
     * by t_max * coneRad (|d' - d| &lt;= coneRad and t &lt;= |q - p| &lt;= centre distance + sqrt3). Symmetric use:
     * "U is in S's tube" == "S is downstream of U".
     */
    public static boolean inTube(double tx, double ty, double tz, double coneRad,
                                 int sx, int sy, int sz, int ux, int uy, int uz) {
        double cx = ux - sx, cy = uy - sy, cz = uz - sz;
        double tMax = Math.sqrt(cx * cx + cy * cy + cz * cz) + SQRT3;
        double r = tMax * coneRad * 1.01 + 1.0 / 64.0;
        //p - q = t d must lie in [S_lo - U'_hi, S_hi - U'_lo] = [-(c + 1 + r), 1 - c + r] per axis, for some t >= 0
        double tlo = 0.0, thi = Double.POSITIVE_INFINITY;
        for (int i = 0; i < 3; i++) {
            double c = i == 0 ? cx : (i == 1 ? cy : cz);
            double d = i == 0 ? tx : (i == 1 ? ty : tz);
            double lo = -(c + 1.0 + r), hi = 1.0 - c + r;
            if (Math.abs(d) < 1e-12) {
                if (lo > 0.0 || hi < 0.0) return false;
                continue;
            }
            double t1 = lo / d, t2 = hi / d;
            if (t1 > t2) { double s = t1; t1 = t2; t2 = s; }
            if (t1 > tlo) tlo = t1;
            if (t2 < thi) thi = t2;
            if (tlo > thi) return false;
        }
        return true;
    }

    /** Travel-face mask: bit f set iff some direction within coneRad of (tx,ty,tz) leaves a section through face f. */
    public static int travelMask(double tx, double ty, double tz, double coneRad) {
        double s = Math.sin(Math.min(coneRad, Math.PI / 2)) + 1e-9;
        int m = 0;
        for (int f = 0; f < 6; f++) {
            if (NX[f] * tx + NY[f] * ty + NZ[f] * tz > -s) m |= 1 << f;
        }
        return m;
    }

    /**
     * Near-plane seed rule: true if some point of the section could be more than {@code nearSafe} blocks towards the
     * light from a camera within {@code moveMargin} (L-inf) of the job camera, for any light direction in the cone.
     */
    public static boolean nearSeed(Input in, int ax, int ay, int az) {
        double bx = ax * 16.0 - in.camX, by = ay * 16.0 - in.camY, bz = az * 16.0 - in.camZ;
        double maxDot = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < 8; i++) {
            double px = bx + ((i & 1) != 0 ? 16 : 0), py = by + ((i & 2) != 0 ? 16 : 0), pz = bz + ((i & 4) != 0 ? 16 : 0);
            maxDot = Math.max(maxDot, px * in.lx + py * in.ly + pz * in.lz);
        }
        double cx = bx + 8, cy = by + 8, cz = bz + 8;
        double dist = Math.sqrt(cx * cx + cy * cy + cz * cz) + 8 * SQRT3 + SQRT3 * in.moveMargin;
        //dot(p - C, L) <= dot(p - C0, L0) + |C0 - C| + |p - C| |L - L0|, |L - L0| <= coneRad
        double bound = maxDot + SQRT3 * in.moveMargin + dist * in.coneRad * 1.01;
        return bound > in.nearSafe;
    }

    public static Result solve(Input in) {
        final int dx = in.dx, dy = in.dy, dz = in.dz;
        final int cells = dx * dy * dz;
        final double tx = -in.lx, ty = -in.ly, tz = -in.lz;
        final double cone = in.coneRad;
        final int travel = travelMask(tx, ty, tz, cone);
        final int[] tf = new int[6];
        int tfn = 0;
        for (int f = 0; f < 6; f++) if ((travel & (1 << f)) != 0) tf[tfn++] = f;
        //ascending n.d: the face most aligned with the light travel direction is pushed last, i.e. explored first
        for (int a = 1; a < tfn; a++) {
            for (int b = a; b > 0 && dotN(tf[b], tx, ty, tz) < dotN(tf[b - 1], tx, ty, tz); b--) {
                int t = tf[b]; tf[b] = tf[b - 1]; tf[b - 1] = t;
            }
        }

        Result res = new Result();
        res.dark = new byte[cells];

        boolean[] seed = new boolean[cells];
        for (int y = 0; y < dy; y++) for (int z = 0; z < dz; z++) for (int x = 0; x < dx; x++) {
            int i = index(x, y, z, dx, dz);
            if (nearSeed(in, in.ox + x, in.oy + y, in.oz + z)) { seed[i] = true; res.seedCount++; }
        }

        final int states = cells * 6;
        final int[] visit = new int[states];
        final int[] stack = new int[states];
        int stamp = 0;
        final int budget = Math.max(16, in.stateBudget);
        long visited = 0;

        for (int si = 0; si < cells; si++) {
            if (!in.target[si]) continue;
            res.targetCount++;
            int sx = si % dx, sz = (si / dx) % dz, sy = si / (dx * dz);
            if (seed[si]) continue;//lit
            stamp++;
            int sp = 0;
            boolean lit = false;
            for (int n = 0; n < tfn && !lit; n++) {
                int f = tf[n];
                int x = sx - NX[f], y = sy - NY[f], z = sz - NZ[f];
                if (x < 0 || y < 0 || z < 0 || x >= dx || y >= dy || z >= dz) { lit = true; break; }
                int ti = index(x, y, z, dx, dz);
                if (seed[ti]) { lit = true; break; }
                int st = ti * 6 + f;
                if (visit[st] != stamp) { visit[st] = stamp; stack[sp++] = st; }
            }
            int steps = 0;
            while (!lit && sp > 0) {
                int st = stack[--sp];
                if (++steps > budget) { lit = true; res.budgetHits++; break; }
                int ti = st / 6, f = st - ti * 6;
                int x = ti % dx, z = (ti / dx) % dz, y = ti / (dx * dz);
                long c = in.conn[ti];
                for (int n = 0; n < tfn; n++) {
                    int g = tf[n];
                    //light travelling along n_g comes from U = T - n_g and enters T through T's face opp(g) = g^1
                    if (!connected(c, g ^ 1, f)) continue;
                    int ux = x - NX[g], uy = y - NY[g], uz = z - NZ[g];
                    if (!inTube(tx, ty, tz, cone, sx, sy, sz, ux, uy, uz)) continue;
                    if (ux < 0 || uy < 0 || uz < 0 || ux >= dx || uy >= dy || uz >= dz) { lit = true; break; }
                    int ui = index(ux, uy, uz, dx, dz);
                    if (seed[ui]) { lit = true; break; }
                    int su = ui * 6 + g;
                    if (visit[su] != stamp) { visit[su] = stamp; stack[sp++] = su; }
                }
            }
            visited += steps;
            if (!lit) {
                res.dark[si] = 1;
                res.darkCount++;
            }
        }
        res.statesVisited = visited;
        return res;
    }

    private static double dotN(int f, double x, double y, double z) {
        return NX[f] * x + NY[f] * y + NZ[f] * z;
    }

    /**
     * Sets the grid of {@code in} to the sections that stay inside the camera-centred cube of half size {@code half}
     * (blocks) for every camera within {@code in.moveMargin} of the job camera, clipped to the world's section rows
     * [minSecY, maxSecY] and to at most {@code maxDim} cells per axis (centred). Every cell outside the grid is a seed,
     * so a smaller grid only keeps more. Requires camX/Y/Z and moveMargin. Returns false if the grid is empty.
     */
    public static boolean setDomain(Input in, double half, int minSecY, int maxSecY, int maxDim) {
        double h = half - in.moveMargin;
        if (!(h >= 16.0)) return false;//also NaN
        int[] lo = new int[3], hi = new int[3];
        double[] c = {in.camX, in.camY, in.camZ};
        for (int a = 0; a < 3; a++) {
            //cell s is inside iff s*16 >= c - h and s*16 + 16 <= c + h
            long l = (long) Math.ceil((c[a] - h) / 16.0);
            long u = (long) Math.floor((c[a] + h) / 16.0) - 1;
            if (u - l + 1 > maxDim) {
                long mid = (long) Math.floor(c[a] / 16.0);
                l = Math.max(l, mid - maxDim / 2);
                u = Math.min(u, l + maxDim - 1);
            }
            if (a == 1) {
                l = Math.max(l, minSecY);
                u = Math.min(u, maxSecY);
            }
            if (u < l) return false;
            lo[a] = (int) l;
            hi[a] = (int) u;
        }
        in.ox = lo[0]; in.oy = lo[1]; in.oz = lo[2];
        in.dx = hi[0] - lo[0] + 1; in.dy = hi[1] - lo[1] + 1; in.dz = hi[2] - lo[2] + 1;
        return true;
    }

    /** True if a result computed for {@code job} is valid for this camera position and light vector (towards light). */
    public static boolean covers(Input job, double camX, double camY, double camZ, double lx, double ly, double lz) {
        if (!(Math.abs(camX - job.camX) <= job.moveMargin && Math.abs(camY - job.camY) <= job.moveMargin
                && Math.abs(camZ - job.camZ) <= job.moveMargin)) {
            return false;
        }
        double len = Math.sqrt(lx * lx + ly * ly + lz * lz);
        if (!(len > 1e-9)) return false;
        double dot = (lx * job.lx + ly * job.ly + lz * job.lz) / len;
        return dot >= Math.cos(job.coneRad);
    }

    /**
     * Connectivity of the section at absolute (ax, ay, az) may have GAINED connections (or lost its geometry): clears
     * every dark cell whose cone tube contains it (exactly the targets whose search could visit that section), so the
     * result stays conservative until the next solve. Returns the number of cells cleared. A section outside the grid
     * is a seed already and changes nothing.
     */
    public static int forceMarkLit(Input job, byte[] dark, int ax, int ay, int az) {
        int ux = ax - job.ox, uy = ay - job.oy, uz = az - job.oz;
        if (ux < 0 || uy < 0 || uz < 0 || ux >= job.dx || uy >= job.dy || uz >= job.dz) return 0;
        double tx = -job.lx, ty = -job.ly, tz = -job.lz;
        int cleared = 0;
        int dx = job.dx, dz = job.dz;
        for (int i = 0; i < dark.length; i++) {
            if (dark[i] == 0) continue;
            int x = i % dx, z = (i / dx) % dz, y = i / (dx * dz);
            if (inTube(tx, ty, tz, job.coneRad, x, y, z, ux, uy, uz)) {
                dark[i] = 0;
                cleared++;
            }
        }
        return cleared;
    }

}
