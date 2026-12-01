package me.cortex.nvidium.sodiumCompat;

import org.joml.Vector3i;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.Random;

/**
 * Offline test for {@link XhfpRepacker} (plain main, no JUnit wiring needed).
 * Encodes synthetic vertices exactly like Iris 1.6.11 {@code XHFPTerrainVertex.write} and decodes the 16 B output the way
 * the GLSL side is specified to (contract "A → B"), checking every field.
 *
 * Run: javac -cp lwjgl.jar:joml.jar:fastutil.jar:build/classes/java/main -d out XhfpRepackerTest.java
 *      java  -cp out:...:lwjgl-natives-linux.jar me.cortex.nvidium.sodiumCompat.XhfpRepackerTest
 */
public class XhfpRepackerTest {
    static int failures = 0;
    static int checks = 0;

    static void check(boolean ok, String msg) {
        checks++;
        if (!ok) {
            failures++;
            if (failures < 50) System.out.println("FAIL: " + msg);
        }
    }

    // ---- Iris XHFP encoder replica ----
    static short encodePosition(float v) { return (short) ((8.0f + v) * (65536 / 32.0f)); }
    static short encodeBlockTexture(float v) { return (short) (Math.min(0.99999997F, v) * 65536); }
    static int packMidBlock(float x, float y, float z) {
        return ((int) (x * 64) & 0xFF) | (((int) (y * 64) & 0xFF) << 8) | (((int) (z * 64) & 0xFF) << 16);
    }

    static final class V {
        float x, y, z, u, v; int color, light;
    }

    static final class Ctx {
        int worldX, worldY, worldZ; // Iris localPos (world block coords)
        short blockId = -1, renderType = -1; boolean ignoreMidBlock; int materialBits;
    }

    static void writeVertex(long p, V v, Ctx c, int chunkId) {
        MemoryUtil.memPutShort(p, encodePosition(v.x));
        MemoryUtil.memPutShort(p + 2, encodePosition(v.y));
        MemoryUtil.memPutShort(p + 4, encodePosition(v.z));
        MemoryUtil.memPutByte(p + 6, (byte) c.materialBits);
        MemoryUtil.memPutByte(p + 7, (byte) chunkId);
        MemoryUtil.memPutInt(p + 8, v.color);
        MemoryUtil.memPutShort(p + 12, encodeBlockTexture(v.u));
        MemoryUtil.memPutShort(p + 14, encodeBlockTexture(v.v));
        MemoryUtil.memPutInt(p + 16, v.light);
        MemoryUtil.memPutInt(p + 20, 0x12345678);//midTex (ignored)
        MemoryUtil.memPutInt(p + 24, 0x7F7F7F7F);//tangent (ignored)
        MemoryUtil.memPutInt(p + 28, 0x007F0000);//normal (ignored)
        MemoryUtil.memPutShort(p + 32, c.blockId);
        MemoryUtil.memPutShort(p + 34, c.renderType);
        MemoryUtil.memPutInt(p + 36, c.ignoreMidBlock ? 0 : packMidBlock(c.worldX + 0.5f - v.x, c.worldY + 0.5f - v.y, c.worldZ + 0.5f - v.z));
    }

    static final class Quad {
        V[] v = new V[4]; Ctx ctx; int lx, ly, lz;
    }

    static Quad randomQuad(Random r, int sectionX, int sectionY, int sectionZ) {
        Quad q = new Quad();
        q.lx = r.nextInt(16); q.ly = r.nextInt(16); q.lz = r.nextInt(16);
        Ctx c = new Ctx();
        int kind = r.nextInt(10);
        c.materialBits = (r.nextBoolean() ? 1 : 0) | (r.nextInt(4) << 1);
        c.blockId = (short) (r.nextInt(5) == 0 ? -1 : r.nextInt(32768));
        if (kind == 0) {//voxelized light block (Iris MixinChunkRenderRebuildTask)
            c.renderType = 0; c.ignoreMidBlock = true; c.worldX = c.worldY = c.worldZ = 0;
        } else {
            c.renderType = (short) (kind == 1 ? 1 : -1);
            c.worldX = sectionX * 16 + q.lx; c.worldY = sectionY * 16 + q.ly; c.worldZ = sectionZ * 16 + q.lz;
        }
        q.ctx = c;
        for (int k = 0; k < 4; k++) {
            V v = new V();
            if (kind == 0) {
                v.x = q.lx + 0.25f; v.y = q.ly + 0.25f; v.z = q.lz + 0.25f;
            } else {
                // vertices within [-0.6, 1.6] of the block origin (covers overhanging models)
                v.x = q.lx + (r.nextInt(5) == 0 ? (r.nextFloat() * 2.2f - 0.6f) : (r.nextBoolean() ? 0f : 1f));
                v.y = q.ly + (r.nextInt(5) == 0 ? (r.nextFloat() * 2.2f - 0.6f) : (r.nextBoolean() ? 0f : 1f));
                v.z = q.lz + (r.nextInt(5) == 0 ? (r.nextFloat() * 2.2f - 0.6f) : (r.nextBoolean() ? 0f : 1f));
            }
            v.u = r.nextFloat(); v.v = r.nextFloat();
            v.color = r.nextInt();
            int bl = r.nextInt(241), sl = r.nextInt(241);
            v.light = bl | (sl << 16);
            q.v[k] = v;
        }
        return q;
    }

    static int compactPremul(int color) {// literal Sodium 0.5.3 CompactChunkVertex.encodeColor
        float a = (color >>> 24) * 0.003921569f;
        int r = (int) (((color & 255) * 0.003921569f * a) * 255.0f) & 255;
        int g = (int) ((((color >>> 8) & 255) * 0.003921569f * a) * 255.0f) & 255;
        int b = (int) ((((color >>> 16) & 255) * 0.003921569f * a) * 255.0f) & 255;
        return r | g << 8 | b << 16;
    }

    /** Decodes and checks one output quad (64 B at dst) against the synthetic source quad. */
    static void verifyQuad(long dst, Quad q, boolean separateAo, String tag) {
        int Q = 0;
        for (int k = 0; k < 4; k++) {
            long d = dst + k * 16L;
            int vx = MemoryUtil.memGetInt(d), vy = MemoryUtil.memGetInt(d + 4), vz = MemoryUtil.memGetInt(d + 8), vw = MemoryUtil.memGetInt(d + 12);
            V v = q.v[k];
            check((vx & 0xFFFF) == (encodePosition(v.x) & 0xFFFF), tag + " x");
            check((vx >>> 16) == (encodePosition(v.y) & 0xFFFF), tag + " y");
            check((vy & 0xFFFF) == (encodePosition(v.z) & 0xFFFF), tag + " z");
            // positions decode like today: p*(32/65536)-8
            float px = (vx & 0xFFFF) * (32f / 65536f) - 8f;
            check(Math.abs(px - v.x) <= 1f / 2048f + 1e-5f, tag + " x decode " + px + " vs " + v.x);
            check((vw & 0xFFFF) == (encodeBlockTexture(v.u) & 0xFFFF), tag + " u");
            check((vw >>> 16) == (encodeBlockTexture(v.v) & 0xFFFF), tag + " v");
            int bl8 = v.light & 0xFF, sl8 = (v.light >>> 16) & 0xFF;
            int expBl4 = separateAo ? Math.min(15, (bl8 + 8) >> 4) : bl8 >> 4;
            int expSl4 = separateAo ? Math.min(15, (sl8 + 8) >> 4) : sl8 >> 4;
            check(((vz >>> 24) & 15) == expBl4, tag + " block light hi");
            check(((vz >>> 28) & 15) == expSl4, tag + " sky light hi");
            int b6 = (vy >>> 16) & 0xFF;
            if (separateAo) {
                check(b6 == (v.color >>> 24), tag + " ao byte");
                check((vz & 0xFFFFFF) == (v.color & 0xFFFFFF), tag + " raw rgb");
                // GLSL-side light: (hi<<4, hi<<4)
            } else {
                int bl = (((vz >>> 24) & 15) << 4) | (b6 & 15);
                int sl = (((vz >>> 28) & 15) << 4) | (b6 >>> 4);
                check(bl == bl8, tag + " block light 8bit " + bl + " vs " + bl8);
                check(sl == sl8, tag + " sky light 8bit " + sl + " vs " + sl8);
                check((vz & 0xFFFFFF) == compactPremul(v.color), tag + " premul rgb");
            }
            Q |= (vy >>> 24) << (8 * k);
        }
        Ctx c = q.ctx;
        check((Q & 0xFFFF) == (c.blockId & 0xFFFF), tag + " blockId " + (Q & 0xFFFF) + " vs " + c.blockId);
        check((short) (Q & 0xFFFF) == c.blockId, tag + " blockId signed");
        int rt = (Q >>> 16) & 3;
        check(rt - 1 == c.renderType, tag + " renderType " + (rt - 1) + " vs " + c.renderType);
        check(((Q >>> 18) & 1) == (c.materialBits & 1), tag + " mip");
        check(((Q >>> 19) & 1) == (((c.materialBits >> 1) & 3) != 0 ? 1 : 0), tag + " cutout");
        check(((Q >>> 20) & 15) == q.lx, tag + " local x " + ((Q >>> 20) & 15) + " vs " + q.lx + " (v0.x=" + q.v[0].x + " world=" + c.worldX + ")");
        check(((Q >>> 24) & 15) == q.ly, tag + " local y " + ((Q >>> 24) & 15) + " vs " + q.ly);
        check(((Q >>> 28) & 15) == q.lz, tag + " local z " + ((Q >>> 28) & 15) + " vs " + q.lz);
    }

    static long alloc(int bytes) {
        ByteBuffer b = ByteBuffer.allocateDirect(Math.max(bytes, 1));
        KEEP.add(b);
        return MemoryUtil.memAddress(b);
    }
    static final java.util.List<ByteBuffer> KEEP = new java.util.ArrayList<>();

    public static void main(String[] args) {
        Random r = new Random(1234);

        // 1) Single-quad repack over many random quads/sections (incl. negative and far coordinates)
        long src = alloc(160), dst = alloc(64);
        int[][] sections = {{0, 0, 0}, {-1, -4, -1}, {1, 2, 3}, {-1875, 19, 1874}, {12345, -3, -6789}, {-7, 0, 5}};
        for (boolean sao : new boolean[]{false, true}) {
            for (int iter = 0; iter < 20000; iter++) {
                int[] s = sections[iter % sections.length];
                Quad q = randomQuad(r, s[0], s[1], s[2]);
                for (int k = 0; k < 4; k++) writeVertex(src + k * 40L, q.v[k], q.ctx, 7);
                XhfpRepacker.repackQuad(src, dst, sao);
                verifyQuad(dst, q, sao, "quad[" + iter + ",sao=" + sao + "]");
            }
        }

        // 2) Edge values
        {
            Quad q = new Quad();
            q.lx = 15; q.ly = 0; q.lz = 15;
            Ctx c = new Ctx(); c.blockId = (short) 0xFFFF; c.renderType = -1; c.materialBits = 0b101;//mip, cutoff HALF
            c.worldX = -16 + 15; c.worldY = 0; c.worldZ = 16 * 100 + 15; q.ctx = c;
            for (int k = 0; k < 4; k++) {
                V v = new V();
                v.x = 16f; v.y = 0f; v.z = 15f + (k & 1);
                v.u = 1.0f; v.v = 0f; v.color = 0xFFFFFFFF; v.light = 0x00F000F0 | (k == 0 ? 0x000F000F : 0);
                q.v[k] = v;
            }
            for (int k = 0; k < 4; k++) writeVertex(src + k * 40L, q.v[k], c, 0);
            XhfpRepacker.repackQuad(src, dst, false);
            verifyQuad(dst, q, false, "edge");
            check((MemoryUtil.memGetInt(dst + 8) & 0xFFFFFF) == 0xFFFFFF, "white premul stays white");
        }
        {
            int c = (128 << 24) | 255;//a=128, r=255
            check((XhfpRepacker.premultiplyColor(c) & 0xFF) == 128, "premul 255*128/255 = 128, got " + (XhfpRepacker.premultiplyColor(c) & 0xFF));
        }

        // 3) Full section packaging: translucent sort + opaque facing layout
        {
            int[] trQ = {3, 0, 5, 1, 0, 2, 4}, soQ = {2, 1, 0, 3, 0, 0, 1}, cuQ = {0, 2, 1, 0, 0, 4, 1};
            Quad[][] tr = new Quad[7][], so = new Quad[7][], cu = new Quad[7][];
            long[] trP = new long[7], soP = new long[7], cuP = new long[7];
            int[] trC = new int[7], soC = new int[7], cuC = new int[7];
            int total = 0;
            for (int i = 0; i < 7; i++) {
                tr[i] = fill(r, trQ[i], trP, trC, i);
                so[i] = fill(r, soQ[i], soP, soC, i);
                cu[i] = fill(r, cuQ[i], cuP, cuC, i);
                total += trQ[i] + soQ[i] + cuQ[i];
            }
            int trTotal = 0; for (int n : trQ) trTotal += n;
            long out = alloc(total * 64);
            short[] offsets = new short[8];
            Vector3i min = new Vector3i(2000), max = new Vector3i(-2000);
            float cpx = 3, cpy = 30, cpz = -5;
            for (boolean sao : new boolean[]{false, true}) {
                min.set(2000); max.set(-2000);
                int n = XhfpRepacker.packageSection(out, total * 64L, offsets, trP, trC, soP, soC, cuP, cuC, cpx, cpy, cpz, sao, min, max);
                check(n == total, "packaged quad count");
                check(offsets[7] == trTotal, "translucent offset");
                for (int i = 0; i < 7; i++) check(offsets[i] == soQ[i] + cuQ[i], "opaque offset " + i);
                // translucent: each output quad must match one source quad, and distance must be non-increasing (far to near)
                float prev = Float.MAX_VALUE;
                boolean[][] used = new boolean[7][];
                for (int i = 0; i < 7; i++) used[i] = new boolean[trQ[i]];
                for (int j = 0; j < trTotal; j++) {
                    long d = out + j * 64L;
                    Quad match = null;
                    outer:
                    for (int i = 0; i < 7; i++) for (int k = 0; k < trQ[i]; k++) {
                        if (!used[i][k] && sameQuadPositions(d, tr[i][k])) { used[i][k] = true; match = tr[i][k]; break outer; }
                    }
                    check(match != null, "translucent quad " + j + " found");
                    if (match == null) continue;
                    verifyQuad(d, match, sao, "tr" + j);
                    float dist = centroidDist(d, cpx, cpy, cpz);
                    check(dist <= prev + 1e-3f, "translucent far-to-near order");
                    prev = dist;
                }
                int off = trTotal;
                for (int i = 0; i < 7; i++) {
                    for (Quad q : so[i]) verifyQuad(out + (off++) * 64L, q, sao, "solid f" + i);
                    for (Quad q : cu[i]) verifyQuad(out + (off++) * 64L, q, sao, "cutout f" + i);
                }
                check(min.x >= -1 && max.x <= 17, "bounds sane");
            }
            // length mismatch must throw
            boolean threw = false;
            try {
                XhfpRepacker.packageSection(out, total * 64L + 64, offsets, trP, trC, soP, soC, cuP, cuC, cpx, cpy, cpz, false, min, max);
            } catch (IllegalStateException e) { threw = true; }
            check(threw, "length mismatch throws");
            // null passes
            long out2 = alloc(64 * 13);
            int[] soQ2 = soQ; int sum = 0; for (int i = 0; i < 7; i++) sum += soQ2[i];
            int n2 = XhfpRepacker.packageSection(out2, sum * 64L, offsets, null, null, soP, soC, null, null, 0, 0, 0, false, min, max);
            check(n2 == sum && offsets[7] == 0, "null passes");

            // solid/cutout split record (MIXED section): one extra 64 B slot after the opaque quads
            check(XhfpRepacker.splitClass(soC, cuC) == XhfpRepacker.SPLIT_MIXED, "split class mixed");
            check(XhfpRepacker.splitClass(soC, null) == XhfpRepacker.SPLIT_ALL_SOLID, "split class all solid");
            check(XhfpRepacker.splitClass(null, cuC) == XhfpRepacker.SPLIT_ALL_CUTOUT, "split class all cutout");
            check(XhfpRepacker.splitClass(null, null) == XhfpRepacker.SPLIT_NONE, "split class none");
            check(XhfpRepacker.splitClass(new int[7], new int[7]) == XhfpRepacker.SPLIT_NONE, "split class empty");
            long out3 = alloc((total + 1) * 64);
            MemoryUtil.memSet(out3, 0xAB, (total + 1) * 64L);
            int n3 = XhfpRepacker.packageSection(out3, (total + 1) * 64L, offsets, trP, trC, soP, soC, cuP, cuC, cpx, cpy, cpz, false, min, max, true);
            check(n3 == total + 1, "split record counted");
            for (int i = 0; i < 7; i++) check(offsets[i] == soQ[i] + cuQ[i], "split: opaque offset unchanged " + i);
            check(offsets[7] == trTotal, "split: translucent offset unchanged");
            long rec = out3 + (long) total * 64L;
            for (int i = 0; i < 7; i++) {
                int w = MemoryUtil.memGetInt(rec + (i >> 1) * 4L);
                check(((w >>> ((i & 1) * 16)) & 0xFFFF) == soQ[i], "split record solid count " + i);
            }
            check((MemoryUtil.memGetInt(rec + 12) >>> 16) == XhfpRepacker.SPLIT_RECORD_MAGIC, "split record magic");
            boolean zero = true;
            for (int b = 16; b < 64; b++) zero &= MemoryUtil.memGetByte(rec + b) == 0;
            check(zero, "split record tail zeroed");
            // geometry before the record is identical to the no-record layout
            long out4 = alloc(total * 64);
            XhfpRepacker.packageSection(out4, total * 64L, offsets, trP, trC, soP, soC, cuP, cuC, cpx, cpy, cpz, false, min, max);
            boolean same = true;
            for (long b = 0; b < total * 64L; b++) same &= MemoryUtil.memGetByte(out3 + b) == MemoryUtil.memGetByte(out4 + b);
            check(same, "split record does not change the geometry");
            threw = false;
            try {
                XhfpRepacker.packageSection(out3, total * 64L, offsets, trP, trC, soP, soC, cuP, cuC, cpx, cpy, cpz, false, min, max, true);
            } catch (IllegalStateException e) { threw = true; }
            check(threw, "split record without room throws");
        }

        System.out.println(checks + " checks, " + failures + " failures");
        if (failures != 0) System.exit(1);
    }

    static Quad[] fill(Random r, int quads, long[] ptrs, int[] counts, int facing) {
        Quad[] qs = new Quad[quads];
        long p = alloc(quads * 160);
        ptrs[facing] = p; counts[facing] = quads * 4;
        for (int j = 0; j < quads; j++) {
            qs[j] = randomQuad(r, -2, 5, 9);
            for (int k = 0; k < 4; k++) writeVertex(p + j * 160L + k * 40L, qs[j].v[k], qs[j].ctx, 3);
        }
        return qs;
    }

    static boolean sameQuadPositions(long d, Quad q) {
        for (int k = 0; k < 4; k++) {
            int vx = MemoryUtil.memGetInt(d + k * 16L), vy = MemoryUtil.memGetInt(d + k * 16L + 4);
            if ((vx & 0xFFFF) != (encodePosition(q.v[k].x) & 0xFFFF)) return false;
            if ((vx >>> 16) != (encodePosition(q.v[k].y) & 0xFFFF)) return false;
            if ((vy & 0xFFFF) != (encodePosition(q.v[k].z) & 0xFFFF)) return false;
            if (MemoryUtil.memGetInt(d + k * 16L + 12) != ((encodeBlockTexture(q.v[k].u) & 0xFFFF) | (encodeBlockTexture(q.v[k].v) << 16))) return false;
        }
        return true;
    }

    static float centroidDist(long d, float cpx, float cpy, float cpz) {
        float cx = 0, cy = 0, cz = 0;
        for (int k = 0; k < 4; k++) {
            int vx = MemoryUtil.memGetInt(d + k * 16L), vy = MemoryUtil.memGetInt(d + k * 16L + 4);
            cx += (vx & 0xFFFF) / 2048f - 8; cy += (vx >>> 16) / 2048f - 8; cz += (vy & 0xFFFF) / 2048f - 8;
        }
        cx /= 4; cy /= 4; cz /= 4;
        float dx = cx - cpx, dy = cy - cpy, dz = cz - cpz;
        return dx * dx + dy * dy + dz * dz;
    }
}
