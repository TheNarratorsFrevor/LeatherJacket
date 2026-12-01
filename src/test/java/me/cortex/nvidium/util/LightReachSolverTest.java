package me.cortex.nvidium.util;

import java.util.ArrayDeque;
import java.util.Random;

/**
 * Offline test for {@link LightReachSolver} (plain main, no JUnit wiring needed; no Minecraft classes).
 *
 * <ol>
 *   <li>Synthetic section connectivity: an enclosed cave pocket is culled; an open shaft above it keeps it; a tilted
 *       light makes a narrow vertical shaft insufficient (pocket culled again), i.e. a light-direction change changes
 *       the result, and the validity check ({@link LightReachSolver#covers}) rejects the old result.</li>
 *   <li>Force-mark: opening a block in the shaft (connectivity gain) clears the pocket immediately, and on random
 *       worlds every section a re-solve turns lit after a gain is cleared by {@code forceMarkLit} (tube inverse).</li>
 *   <li>Brute force on random block worlds (terrain + carved caves + glass): vanilla-style per-section flood-fill
 *       connectivity, then millions of DDA rays with directions inside the cone. Every section a ray passes through
 *       non-opaque cells, plus the section of the first opaque block it hits (its meshed face), must be lit.</li>
 * </ol>
 *
 * Run: javac -d out src/main/java/me/cortex/nvidium/util/LightReachSolver.java src/test/java/me/cortex/nvidium/util/LightReachSolverTest.java
 *      java -cp out me.cortex.nvidium.util.LightReachSolverTest
 */
public class LightReachSolverTest {
    static int failures, checks;

    static void check(boolean ok, String msg) {
        checks++;
        if (!ok) {
            failures++;
            if (failures < 40) System.out.println("FAIL: " + msg);
        }
    }

    static LightReachSolver.Input grid(int dx, int dy, int dz, long fill) {
        LightReachSolver.Input in = new LightReachSolver.Input();
        in.dx = dx; in.dy = dy; in.dz = dz;
        in.conn = new long[dx * dy * dz];
        java.util.Arrays.fill(in.conn, fill);
        in.target = new boolean[dx * dy * dz];
        java.util.Arrays.fill(in.target, true);
        in.camX = dx * 8; in.camY = dy * 8; in.camZ = dz * 8;
        in.coneRad = Math.toRadians(2.0);
        in.moveMargin = 16;
        in.nearSafe = 1e9;//near-plane rule off for the synthetic cases
        return in;
    }

    static int idx(LightReachSolver.Input in, int x, int y, int z) {
        return LightReachSolver.index(x, y, z, in.dx, in.dz);
    }

    static void setLight(LightReachSolver.Input in, double x, double y, double z) {
        double l = Math.sqrt(x * x + y * y + z * z);
        in.lx = x / l; in.ly = y / l; in.lz = z / l;
    }

    static void synthetic() {
        //5 x 8 x 5 sections of solid rock (no connections), top row air; pocket at (2,2,2)
        LightReachSolver.Input in = grid(5, 8, 5, 0L);
        for (int x = 0; x < 5; x++) for (int z = 0; z < 5; z++) in.conn[idx(in, x, 7, z)] = LightReachSolver.ALL;
        in.conn[idx(in, 2, 2, 2)] = LightReachSolver.ALL;
        setLight(in, 0, 1, 0);
        LightReachSolver.Result r = LightReachSolver.solve(in);
        check(r.dark[idx(in, 2, 2, 2)] == 1, "enclosed pocket must be culled");
        check(r.dark[idx(in, 2, 6, 2)] == 0, "section under the open sky must be lit");
        check(r.dark[idx(in, 2, 7, 2)] == 0, "sky section must be lit");
        check(r.dark[idx(in, 0, 3, 2)] == 0, "grid-edge section must be lit (outside = seed)");
        check(r.dark[idx(in, 2, 1, 2)] == 1, "rock below the pocket must be culled");

        //open shaft from the sky down to the pocket
        for (int y = 3; y < 7; y++) in.conn[idx(in, 2, y, 2)] = LightReachSolver.ALL;
        LightReachSolver.Result shaft = LightReachSolver.solve(in);
        check(shaft.dark[idx(in, 2, 2, 2)] == 0, "pocket under an open shaft must be lit");
        check(shaft.dark[idx(in, 2, 1, 2)] == 0, "section under the open pocket must be lit (receives light)");

        //tilted light (45 deg in x/y): a 1-section-wide vertical shaft 4 sections deep cannot carry it
        LightReachSolver.Input tilt = grid(9, 8, 5, 0L);
        for (int x = 0; x < 9; x++) for (int z = 0; z < 5; z++) tilt.conn[idx(tilt, x, 7, z)] = LightReachSolver.ALL;
        for (int y = 2; y < 7; y++) tilt.conn[idx(tilt, 2, y, 2)] = LightReachSolver.ALL;
        setLight(tilt, 0, 1, 0);
        check(LightReachSolver.solve(tilt).dark[idx(tilt, 2, 2, 2)] == 0, "vertical light reaches the shaft bottom");
        LightReachSolver.Input tilt45 = grid(9, 8, 5, 0L);
        System.arraycopy(tilt.conn, 0, tilt45.conn, 0, tilt.conn.length);
        setLight(tilt45, 1, 1, 0);
        LightReachSolver.Result r45 = LightReachSolver.solve(tilt45);
        check(r45.dark[idx(tilt45, 2, 2, 2)] == 1, "45 deg light must not reach the bottom of a narrow vertical shaft");
        check(!LightReachSolver.covers(tilt, tilt.camX, tilt.camY, tilt.camZ, 1, 1, 0), "old result invalid after light change");
        check(LightReachSolver.covers(tilt, tilt.camX, tilt.camY, tilt.camZ,
                Math.sin(Math.toRadians(1.5)), Math.cos(Math.toRadians(1.5)), 0), "result valid inside the cone");
        check(!LightReachSolver.covers(tilt, tilt.camX + 17, tilt.camY, tilt.camZ, 0, 1, 0), "result invalid after moving > margin");

        //force-mark: pocket culled with the shaft blocked at y=4; opening y=4 clears the pocket at once
        in.conn[idx(in, 2, 4, 2)] = 0L;
        LightReachSolver.Result blocked = LightReachSolver.solve(in);
        check(blocked.dark[idx(in, 2, 2, 2)] == 1, "pocket under a blocked shaft must be culled");
        byte[] dark = blocked.dark.clone();
        in.conn[idx(in, 2, 4, 2)] = LightReachSolver.ALL;
        int cleared = LightReachSolver.forceMarkLit(in, dark, in.ox + 2, in.oy + 4, in.oz + 2);
        check(cleared > 0 && dark[idx(in, 2, 2, 2)] == 0, "force-mark must clear the pocket after the shaft opens");
        check(LightReachSolver.solve(in).dark[idx(in, 2, 2, 2)] == 0, "re-solve agrees");

        //exactly vertical light, horizontal tunnel open at the grid edge: the cone makes +-x/+-z travel faces, so the
        // section next to the mouth is lit; 3 sections in, no near-vertical ray gets there (dark)
        LightReachSolver.Input side = grid(6, 6, 3, 0L);
        for (int x = 0; x < 6; x++) side.conn[idx(side, x, 3, 1)] = LightReachSolver.ALL;//horizontal tunnel to the grid edge
        setLight(side, 0, 1, 0);
        LightReachSolver.Result sr = LightReachSolver.solve(side);
        check(sr.dark[idx(side, 5, 3, 1)] == 0, "tunnel section at the mouth is lit (sideways travel face via the cone)");
        check(sr.dark[idx(side, 2, 3, 1)] == 1, "tunnel interior far from the mouth is dark under vertical light");
    }

    // ---------------- block-level brute force ----------------

    static final class World {
        final int sx, sy, sz;//sections
        final int bx, by, bz;//blocks
        final boolean[] opaque;
        World(int sx, int sy, int sz) {
            this.sx = sx; this.sy = sy; this.sz = sz;
            this.bx = sx * 16; this.by = sy * 16; this.bz = sz * 16;
            this.opaque = new boolean[bx * by * bz];
        }
        int bi(int x, int y, int z) { return x + bx * (z + bz * y); }
        boolean op(int x, int y, int z) { return opaque[bi(x, y, z)]; }
    }

    static World randomWorld(Random rnd, int sx, int sy, int sz) {
        World w = new World(sx, sy, sz);
        double f1 = 0.02 + rnd.nextDouble() * 0.05, f2 = 0.02 + rnd.nextDouble() * 0.05;
        int base = (int) (w.by * (0.5 + rnd.nextDouble() * 0.3));
        int amp = 4 + rnd.nextInt(w.by / 4);
        for (int x = 0; x < w.bx; x++) for (int z = 0; z < w.bz; z++) {
            int h = base + (int) (amp * Math.sin(x * f1 + 1.3) * Math.cos(z * f2 + 0.4));
            h = Math.max(1, Math.min(w.by - 1, h));
            for (int y = 0; y < h; y++) w.opaque[w.bi(x, y, z)] = true;
        }
        //caves: random spheres and tunnels, some reaching the surface
        int caves = 20 + rnd.nextInt(60);
        for (int c = 0; c < caves; c++) {
            double x = rnd.nextDouble() * w.bx, y = rnd.nextDouble() * w.by * 0.8, z = rnd.nextDouble() * w.bz;
            int len = 1 + rnd.nextInt(60);
            double ddx = rnd.nextGaussian(), ddy = rnd.nextGaussian() * 0.5, ddz = rnd.nextGaussian();
            double dl = Math.sqrt(ddx * ddx + ddy * ddy + ddz * ddz) + 1e-9;
            ddx /= dl; ddy /= dl; ddz /= dl;
            double rad = 1.5 + rnd.nextDouble() * 5;
            for (int s = 0; s < len; s++) {
                carve(w, x, y, z, rad);
                x += ddx * 2; y += ddy * 2; z += ddz * 2;
            }
        }
        //glass / leaves style non-opaque blocks in the air and in caves (connectivity passes, geometry exists)
        for (int i = 0; i < w.opaque.length / 400; i++) {
            int k = rnd.nextInt(w.opaque.length);
            if (rnd.nextInt(3) == 0) w.opaque[k] = false;
        }
        //some floating opaque blobs (overhangs)
        for (int i = 0; i < 30; i++) {
            int x = rnd.nextInt(w.bx), y = rnd.nextInt(w.by), z = rnd.nextInt(w.bz), r = 1 + rnd.nextInt(6);
            for (int a = -r; a <= r; a++) for (int b = -r; b <= r; b++) for (int c = -r; c <= r; c++) {
                int X = x + a, Y = y + b, Z = z + c;
                if (X >= 0 && Y >= 0 && Z >= 0 && X < w.bx && Y < w.by && Z < w.bz) w.opaque[w.bi(X, Y, Z)] = true;
            }
        }
        return w;
    }

    static void carve(World w, double cx, double cy, double cz, double r) {
        int r0 = (int) Math.ceil(r);
        for (int x = (int) cx - r0; x <= cx + r0; x++) for (int y = (int) cy - r0; y <= cy + r0; y++) for (int z = (int) cz - r0; z <= cz + r0; z++) {
            if (x < 0 || y < 0 || z < 0 || x >= w.bx || y >= w.by || z >= w.bz) continue;
            double ex = x + 0.5 - cx, ey = y + 0.5 - cy, ez = z + 0.5 - cz;
            if (ex * ex + ey * ey + ez * ez <= r * r) w.opaque[w.bi(x, y, z)] = false;
        }
    }

    /** Vanilla ChunkOcclusionDataBuilder semantics, Sodium encoding (face order DOWN, UP, NORTH, SOUTH, WEST, EAST). */
    static long sectionConn(World w, int sx, int sy, int sz) {
        int closed = 0;
        for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++)
            if (w.op(sx * 16 + x, sy * 16 + y, sz * 16 + z)) closed++;
        if (closed < 256) return LightReachSolver.ALL;//vanilla: fewer than 256 closed blocks -> everything connected
        boolean[] seen = new boolean[4096];
        long res = 0;
        ArrayDeque<Integer> q = new ArrayDeque<>();
        for (int s = 0; s < 4096; s++) {
            int x0 = s & 15, z0 = (s >> 4) & 15, y0 = s >> 8;
            if (seen[s] || w.op(sx * 16 + x0, sy * 16 + y0, sz * 16 + z0)) continue;
            int faces = 0;
            seen[s] = true; q.add(s);
            while (!q.isEmpty()) {
                int k = q.poll();
                int x = k & 15, z = (k >> 4) & 15, y = k >> 8;
                if (y == 0) faces |= 1;
                if (y == 15) faces |= 2;
                if (z == 0) faces |= 4;
                if (z == 15) faces |= 8;
                if (x == 0) faces |= 16;
                if (x == 15) faces |= 32;
                for (int f = 0; f < 6; f++) {
                    int nx = x + LightReachSolver.NX[f], ny = y + LightReachSolver.NY[f], nz = z + LightReachSolver.NZ[f];
                    if (nx < 0 || ny < 0 || nz < 0 || nx > 15 || ny > 15 || nz > 15) continue;
                    int j = nx | nz << 4 | ny << 8;
                    if (!seen[j] && !w.op(sx * 16 + nx, sy * 16 + ny, sz * 16 + nz)) { seen[j] = true; q.add(j); }
                }
            }
            for (int a = 0; a < 6; a++) if ((faces & (1 << a)) != 0)
                for (int b = 0; b < 6; b++) if ((faces & (1 << b)) != 0) res |= 1L << (a * 8 + b);
        }
        return res;
    }

    static long bruteRays, bruteViolations, darkSections, targetSections;

    static void bruteForce(long seed, int rays) {
        Random rnd = new Random(seed);
        int sx = 4 + rnd.nextInt(4), sy = 4 + rnd.nextInt(4), sz = 4 + rnd.nextInt(4);
        World w = randomWorld(rnd, sx, sy, sz);
        LightReachSolver.Input in = new LightReachSolver.Input();
        in.dx = sx; in.dy = sy; in.dz = sz;
        in.ox = 0; in.oy = 0; in.oz = 0;
        in.conn = new long[sx * sy * sz];
        in.target = new boolean[sx * sy * sz];
        for (int y = 0; y < sy; y++) for (int z = 0; z < sz; z++) for (int x = 0; x < sx; x++) {
            int i = LightReachSolver.index(x, y, z, sx, sz);
            in.conn[i] = sectionConn(w, x, y, z);
            in.target[i] = true;
        }
        in.camX = w.bx / 2.0; in.camY = w.by * 0.7; in.camZ = w.bz / 2.0;
        in.moveMargin = 16;
        in.nearSafe = rnd.nextBoolean() ? 1e9 : 40 + rnd.nextInt(60);
        in.coneRad = Math.toRadians(2.0);
        in.stateBudget = rnd.nextBoolean() ? 4096 : 64;
        //light: random elevation 8..90 deg, sometimes exactly vertical / axis aligned
        double el = Math.toRadians(8 + rnd.nextDouble() * 82), az = rnd.nextDouble() * Math.PI * 2;
        int mode = rnd.nextInt(5);
        double lx = Math.cos(el) * Math.cos(az), ly = Math.sin(el), lz = Math.cos(el) * Math.sin(az);
        if (mode == 0) { lx = 0; ly = 1; lz = 0; }
        if (mode == 1) { lx = Math.cos(el); ly = Math.sin(el); lz = 0; }
        if (mode == 2) { ly = -ly; }//light from below (moon/sun under the horizon style)
        double ll = Math.sqrt(lx * lx + ly * ly + lz * lz);
        in.lx = lx / ll; in.ly = ly / ll; in.lz = lz / ll;
        LightReachSolver.Result res = LightReachSolver.solve(in);
        darkSections += res.darkCount;
        targetSections += res.targetCount;

        //Rays: directions uniformly inside the cone, through a random point of the world, traced from outside
        for (int r = 0; r < rays; r++) {
            double[] d = coneDir(rnd, -in.lx, -in.ly, -in.lz, in.coneRad);
            double px = rnd.nextDouble() * w.bx, py = rnd.nextDouble() * w.by, pz = rnd.nextDouble() * w.bz;
            //back up to the world box entry
            double tEnter = Double.NEGATIVE_INFINITY;
            double[] p = {px, py, pz}, lo = {0, 0, 0}, hi = {w.bx, w.by, w.bz};
            for (int a = 0; a < 3; a++) {
                if (Math.abs(d[a]) < 1e-12) continue;
                double t1 = (lo[a] - p[a]) / d[a], t2 = (hi[a] - p[a]) / d[a];
                tEnter = Math.max(tEnter, Math.min(t1, t2));
            }
            if (tEnter == Double.NEGATIVE_INFINITY) continue;
            double ox = px + d[0] * (tEnter + 1e-7), oy = py + d[1] * (tEnter + 1e-7), oz = pz + d[2] * (tEnter + 1e-7);
            bruteRays++;
            trace(w, in, res, ox, oy, oz, d);
        }
    }

    static double[] coneDir(Random rnd, double dx, double dy, double dz, double cone) {
        //uniform on the spherical cap of half-angle cone around d
        double cosMax = Math.cos(cone * 0.999);
        double cos = 1 - rnd.nextDouble() * (1 - cosMax), sin = Math.sqrt(Math.max(0, 1 - cos * cos));
        double phi = rnd.nextDouble() * Math.PI * 2;
        //orthonormal basis
        double ax = Math.abs(dx) < 0.9 ? 1 : 0, ay = ax == 1 ? 0 : 1, az = 0;
        double ux = dy * az - dz * ay, uy = dz * ax - dx * az, uz = dx * ay - dy * ax;
        double ul = Math.sqrt(ux * ux + uy * uy + uz * uz); ux /= ul; uy /= ul; uz /= ul;
        double vx = dy * uz - dz * uy, vy = dz * ux - dx * uz, vz = dx * uy - dy * ux;
        return new double[]{dx * cos + (ux * Math.cos(phi) + vx * Math.sin(phi)) * sin,
                dy * cos + (uy * Math.cos(phi) + vy * Math.sin(phi)) * sin,
                dz * cos + (uz * Math.cos(phi) + vz * Math.sin(phi)) * sin};
    }

    /** DDA through the block grid; every section entered before (and including) the first opaque block must be lit. */
    static void trace(World w, LightReachSolver.Input in, LightReachSolver.Result res, double ox, double oy, double oz, double[] d) {
        int x = (int) Math.floor(ox), y = (int) Math.floor(oy), z = (int) Math.floor(oz);
        x = Math.min(Math.max(x, 0), w.bx - 1); y = Math.min(Math.max(y, 0), w.by - 1); z = Math.min(Math.max(z, 0), w.bz - 1);
        int stx = d[0] > 0 ? 1 : -1, sty = d[1] > 0 ? 1 : -1, stz = d[2] > 0 ? 1 : -1;
        double tdx = Math.abs(1 / d[0]), tdy = Math.abs(1 / d[1]), tdz = Math.abs(1 / d[2]);
        double tmx = ((stx > 0 ? x + 1 : x) - ox) / d[0], tmy = ((sty > 0 ? y + 1 : y) - oy) / d[1], tmz = ((stz > 0 ? z + 1 : z) - oz) / d[2];
        if (!Double.isFinite(tmx)) tmx = Double.POSITIVE_INFINITY;
        if (!Double.isFinite(tmy)) tmy = Double.POSITIVE_INFINITY;
        if (!Double.isFinite(tmz)) tmz = Double.POSITIVE_INFINITY;
        while (x >= 0 && y >= 0 && z >= 0 && x < w.bx && y < w.by && z < w.bz) {
            int si = LightReachSolver.index(x >> 4, y >> 4, z >> 4, in.dx, in.dz);
            if (res.dark[si] != 0) {
                bruteViolations++;
                if (bruteViolations < 10) {
                    System.out.println("VIOLATION: ray reaches dark section " + (x >> 4) + "," + (y >> 4) + "," + (z >> 4)
                            + " at block " + x + "," + y + "," + z + " opaque=" + w.op(x, y, z));
                }
                return;
            }
            if (w.op(x, y, z)) return;//first opaque block: its face is in this (lit) section
            if (tmx < tmy && tmx < tmz) { x += stx; tmx += tdx; }
            else if (tmy < tmz) { y += sty; tmy += tdy; }
            else { z += stz; tmz += tdz; }
        }
    }

    /** Random worlds: after a gain at a random section, every section the re-solve lights must be force-marked. */
    static void forceMarkRandom(long seed) {
        Random rnd = new Random(seed);
        int sx = 5, sy = 6, sz = 5;
        World w = randomWorld(rnd, sx, sy, sz);
        LightReachSolver.Input in = new LightReachSolver.Input();
        in.dx = sx; in.dy = sy; in.dz = sz;
        in.conn = new long[sx * sy * sz];
        in.target = new boolean[sx * sy * sz];
        for (int y = 0; y < sy; y++) for (int z = 0; z < sz; z++) for (int x = 0; x < sx; x++) {
            int i = LightReachSolver.index(x, y, z, sx, sz);
            in.conn[i] = sectionConn(w, x, y, z);
            in.target[i] = true;
        }
        in.camX = w.bx / 2.0; in.camY = w.by; in.camZ = w.bz / 2.0;
        in.moveMargin = 16; in.nearSafe = 1e9; in.coneRad = Math.toRadians(2.0);
        double el = Math.toRadians(15 + rnd.nextDouble() * 75), az = rnd.nextDouble() * Math.PI * 2;
        in.lx = Math.cos(el) * Math.cos(az); in.ly = Math.sin(el); in.lz = Math.cos(el) * Math.sin(az);
        LightReachSolver.Result before = LightReachSolver.solve(in);
        for (int k = 0; k < 6; k++) {
            int cx = rnd.nextInt(sx), cy = rnd.nextInt(sy), cz = rnd.nextInt(sz);
            byte[] dark = before.dark.clone();
            long saved = in.conn[LightReachSolver.index(cx, cy, cz, sx, sz)];
            in.conn[LightReachSolver.index(cx, cy, cz, sx, sz)] = LightReachSolver.ALL;
            LightReachSolver.forceMarkLit(in, dark, cx, cy, cz);
            LightReachSolver.Result after = LightReachSolver.solve(in);
            for (int i = 0; i < dark.length; i++) {
                check(!(dark[i] != 0 && after.dark[i] == 0), "force-mark missed section " + i + " after gain at " + cx + "," + cy + "," + cz);
            }
            in.conn[LightReachSolver.index(cx, cy, cz, sx, sz)] = saved;
        }
    }

    public static void main(String[] args) {
        synthetic();
        System.out.println("synthetic: " + checks + " checks, " + failures + " failures");
        int worlds = args.length > 0 ? Integer.parseInt(args[0]) : 40;
        int rays = args.length > 1 ? Integer.parseInt(args[1]) : 50000;
        long t0 = System.nanoTime();
        for (int s = 0; s < worlds; s++) bruteForce(1000 + s, rays);
        System.out.printf("brute force: %d worlds, %d rays, %d violations, dark %d / %d target sections (%.1f%%), %.1f s%n",
                worlds, bruteRays, bruteViolations, darkSections, targetSections, 100.0 * darkSections / Math.max(1, targetSections),
                (System.nanoTime() - t0) / 1e9);
        check(bruteViolations == 0, "brute-force ray violations: " + bruteViolations);
        int c0 = checks, f0 = failures;
        for (int s = 0; s < 20; s++) forceMarkRandom(5000 + s);
        System.out.println("force-mark random: " + (checks - c0) + " checks, " + (failures - f0) + " failures");
        System.out.println(checks + " checks, " + failures + " failures");
        if (failures != 0) System.exit(1);
    }
}
