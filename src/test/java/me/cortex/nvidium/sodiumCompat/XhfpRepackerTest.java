package me.cortex.nvidium.sodiumCompat;

import org.joml.Vector3i;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.Random;

/**
 * Offline test for {@link XhfpRepacker} (plain main, no JUnit wiring needed).
 * Encodes synthetic vertices exactly like Iris 1.7.6 {@code XHFPTerrainVertex.write} (replica below, checked against
 * {@link GoldenData}, bytes produced by the real Iris 1.7.6 encoder) and decodes the 16 B output the way
 * mesh_wrapper.glsl does (contract "A → B"), checking every field.
 *
 * Run: javac -cp lwjgl.jar:joml.jar:fastutil.jar:build/classes/java/main -d out XhfpRepackerTest.java GoldenData.java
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

    // ---- Iris 1.7.6 XHFP encoder replica (XHFPModelVertexType / XHFPTerrainVertex / ExtendedDataHelper) ----
    static int quantizePosition(float v) { return ((int) (((8.0f + v) / 32.0f) * (1 << 20))) & 0xFFFFF; }
    static int packPositionHi(int x, int y, int z) { return ((x >>> 10) & 0x3FF) | (((y >>> 10) & 0x3FF) << 10) | (((z >>> 10) & 0x3FF) << 20); }
    static int packPositionLo(int x, int y, int z) { return (x & 0x3FF) | ((y & 0x3FF) << 10) | ((z & 0x3FF) << 20); }
    static int encodeTexture(float center, float x) {
        int bias = (x < center) ? 1 : -1;
        int quantized = Math.round(x * 32768) + bias;
        return (quantized & 0x7FFF) | ((bias >>> 31) << 15);
    }
    static int encodeTextureOld(float u, float v) { return (Math.round(u * 32768) & 0xFFFF) | ((Math.round(v * 32768) & 0xFFFF) << 16); }
    static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }
    static int encodeLight(int light) {
        int sky = clamp((light >>> 16) & 0xFF, 8, 248);
        int block = clamp(light & 0xFF, 8, 248);
        return block | (sky << 8);
    }
    static int packMidBlock(float x, float y, float z) {
        return ((int) (x * 64) & 0xFF) | (((int) (y * 64) & 0xFF) << 8) | (((int) (z * 64) & 0xFF) << 16);
    }

    static final class V {
        float x, y, z, u, v; int color, light;
    }

    static final class Ctx {
        int worldX, worldY, worldZ; // Iris localPos (world block coords)
        short blockId = -1, renderType = -1; boolean ignoreMidBlock; int materialBits; int lightValue;
    }

    /** XHFPTerrainVertex.write for one quad (tangent/normal bytes are not decoded by LJ: fixed filler). */
    static void writeQuad(long p, V[] q, Ctx c, int section) {
        float cu = 0, cv = 0;
        for (V v : q) { cu += v.u; cv += v.v; }
        cu *= 1.0f / 4.0f;
        cv *= 1.0f / 4.0f;
        int midUV = encodeTextureOld(cu, cv);
        for (int k = 0; k < 4; k++) {
            V v = q[k];
            int x = quantizePosition(v.x), y = quantizePosition(v.y), z = quantizePosition(v.z);
            long b = p + k * 40L;
            MemoryUtil.memPutInt(b, packPositionHi(x, y, z));
            MemoryUtil.memPutInt(b + 4, packPositionLo(x, y, z));
            MemoryUtil.memPutInt(b + 8, v.color);
            MemoryUtil.memPutInt(b + 12, (encodeTexture(cu, v.u) & 0xFFFF) | ((encodeTexture(cv, v.v) & 0xFFFF) << 16));
            MemoryUtil.memPutInt(b + 16, (encodeLight(v.light) & 0xFFFF) | ((c.materialBits & 0xFF) << 16) | ((section & 0xFF) << 24));
            MemoryUtil.memPutInt(b + 20, midUV);
            MemoryUtil.memPutInt(b + 24, 0x7F7F7F7F);//tangent (recomputed on the GPU)
            MemoryUtil.memPutInt(b + 28, 0x007F0000);//normal (recomputed on the GPU)
            MemoryUtil.memPutShort(b + 32, c.blockId);
            MemoryUtil.memPutShort(b + 34, c.renderType);
            MemoryUtil.memPutInt(b + 36, c.ignoreMidBlock ? 0 : packMidBlock(c.worldX + 0.5f - v.x, c.worldY + 0.5f - v.y, c.worldZ + 0.5f - v.z));
            MemoryUtil.memPutByte(b + 39, (byte) c.lightValue);
        }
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
        c.lightValue = r.nextInt(3) == 0 ? r.nextInt(16) : 0;
        if (kind == 0) {//voxelized light block (Iris MixinChunkRenderRebuildTask)
            c.renderType = 0; c.ignoreMidBlock = true; c.worldX = c.worldY = c.worldZ = 0;
            c.lightValue = 1 + r.nextInt(15);
        } else {
            c.renderType = (short) (kind == 1 ? 1 : -1);
            c.worldX = sectionX * 16 + q.lx; c.worldY = sectionY * 16 + q.ly; c.worldZ = sectionZ * 16 + q.lz;
        }
        q.ctx = c;
        for (int k = 0; k < 4; k++) {
            V v = new V();
            if (kind == 0) {
                v.x = q.lx + 0.25f; v.y = q.ly + 0.25f; v.z = q.lz + 0.25f;
                v.u = 0; v.v = 0; v.color = 0;
                v.light = (c.lightValue << 4) | (c.lightValue << 20);
            } else {
                // vertices within [-0.6, 1.6] of the block origin (covers overhanging models)
                v.x = q.lx + (r.nextInt(5) == 0 ? (r.nextFloat() * 2.2f - 0.6f) : (r.nextBoolean() ? 0f : 1f));
                v.y = q.ly + (r.nextInt(5) == 0 ? (r.nextFloat() * 2.2f - 0.6f) : (r.nextBoolean() ? 0f : 1f));
                v.z = q.lz + (r.nextInt(5) == 0 ? (r.nextFloat() * 2.2f - 0.6f) : (r.nextBoolean() ? 0f : 1f));
                v.u = r.nextFloat(); v.v = r.nextFloat();
                v.color = r.nextInt();
                int bl = r.nextInt(241), sl = r.nextInt(241);
                if (r.nextInt(4) == 0) { bl = r.nextInt(16) << 4; sl = r.nextInt(16) << 4; }//whole levels
                v.light = bl | (sl << 16);
            }
            q.v[k] = v;
        }
        return q;
    }

    static int roundPremul(int color) {// float Iris rgb * a, rounded to 8 bit
        float a = (color >>> 24) / 255f;
        int r = Math.round((color & 255) * a), g = Math.round(((color >>> 8) & 255) * a), b = Math.round(((color >>> 16) & 255) * a);
        return r | g << 8 | b << 16;
    }

    /** Java model of mesh_wrapper.glsl's nvd_midBlock (from the record position and the reconstructed world block). */
    static int wrapperMidBlock(int worldBlock, float pos) {
        int m = (int) (((float) worldBlock + 0.5f - pos) * 64f);
        return (m << 24) >> 24;
    }

    /** Decodes and checks one output quad (64 B at dst) against the synthetic source quad. */
    static void verifyQuad(long dst, Quad q, boolean separateAo, String tag, int secX, int secY, int secZ) {
        int Q = 0;
        float cu = 0, cv = 0;
        for (V v : q.v) { cu += v.u; cv += v.v; }
        cu *= 0.25f; cv *= 0.25f;
        int sumU = 0, sumV = 0;
        int[] p0 = new int[3];
        for (int k = 0; k < 4; k++) {
            long d = dst + k * 16L;
            int vx = MemoryUtil.memGetInt(d), vy = MemoryUtil.memGetInt(d + 4), vz = MemoryUtil.memGetInt(d + 8), vw = MemoryUtil.memGetInt(d + 12);
            V v = q.v[k];
            int ex = Math.min(0xFFFF, (quantizePosition(v.x) + 8) >> 4);
            int ey = Math.min(0xFFFF, (quantizePosition(v.y) + 8) >> 4);
            int ez = Math.min(0xFFFF, (quantizePosition(v.z) + 8) >> 4);
            check((vx & 0xFFFF) == ex, tag + " x");
            check((vx >>> 16) == ey, tag + " y");
            check((vy & 0xFFFF) == ez, tag + " z");
            if (k == 0) { p0[0] = ex; p0[1] = ey; p0[2] = ez; }
            // positions decode p*(32/65536)-8 within half a record step + Iris's own truncation step
            float px = XhfpRepacker.decodeRecordPosition(vx & 0xFFFF);
            check(Math.abs(px - v.x) <= 1f / 4096f + 1f / 32768f + 1e-5f, tag + " x decode " + px + " vs " + v.x);
            // texture: raw XHFP words copied verbatim; the wrapper undoes the shrink exactly like Iris's shader
            int ru = vw & 0xFFFF, rv = vw >>> 16;
            check(ru == (encodeTexture(cu, v.u) & 0xFFFF), tag + " u raw");
            check(rv == (encodeTexture(cv, v.v) & 0xFFFF), tag + " v raw");
            int tu = (ru & 0x7FFF) + ((ru >>> 15) != 0 ? 1 : -1);
            int tv = (rv & 0x7FFF) + ((rv >>> 15) != 0 ? 1 : -1);
            if (q.ctx.renderType != 0) {
                check(tu == Math.round(v.u * 32768), tag + " u units " + tu + " vs " + Math.round(v.u * 32768));
                check(tv == Math.round(v.v * 32768), tag + " v units");
            }
            sumU += tu; sumV += tv;
            int bl8 = clamp(v.light & 0xFF, 8, 248), sl8 = clamp((v.light >>> 16) & 0xFF, 8, 248);
            int b6 = (vy >>> 16) & 0xFF;
            int n4b = (vz >>> 24) & 15, n4s = (vz >>> 28) & 15;
            if (separateAo) {
                check(b6 == (v.color >>> 24), tag + " ao byte");
                check((vz & 0xFFFFFF) == (v.color & 0xFFFFFF), tag + " raw rgb");
                int bl = XhfpRepacker.decodeLight4(n4b), sl = XhfpRepacker.decodeLight4(n4s);
                check(Math.abs(bl - bl8) <= 8, tag + " sao block light " + bl + " vs " + bl8);
                check(Math.abs(sl - sl8) <= 8, tag + " sao sky light " + sl + " vs " + sl8);
                if (bl8 == 8 || (bl8 & 15) == 0) check(bl == bl8, tag + " sao block light exact for whole levels / dark " + bl + " vs " + bl8);
                if (sl8 == 8 || (sl8 & 15) == 0) check(sl == sl8, tag + " sao sky light exact for whole levels / dark");
            } else {
                int bl = (n4b << 4) | (b6 & 15);
                int sl = (n4s << 4) | (b6 >>> 4);
                check(bl == bl8, tag + " block light 8bit " + bl + " vs " + bl8);
                check(sl == sl8, tag + " sky light 8bit " + sl + " vs " + sl8);
                int pm = vz & 0xFFFFFF, er = roundPremul(v.color);
                for (int ch = 0; ch < 3; ch++) {
                    int a = (pm >>> (8 * ch)) & 0xFF, e = (er >>> (8 * ch)) & 0xFF;
                    check(Math.abs(a - e) <= 1, tag + " premul rgb ch" + ch + " " + a + " vs " + e);
                }
            }
            Q |= (vy >>> 24) << (8 * k);
        }
        // mc_midTexCoord rebuilt by the wrapper: rounded average of round(uv*32768) vs Iris round(avg uv * 32768)
        if (q.ctx.renderType != 0) {
            int mu = (sumU + 2) >> 2, mv = (sumV + 2) >> 2;
            check(Math.abs(mu - Math.round(cu * 32768)) <= 1, tag + " midTex u " + mu + " vs " + Math.round(cu * 32768));
            check(Math.abs(mv - Math.round(cv * 32768)) <= 1, tag + " midTex v");
        }
        Ctx c = q.ctx;
        check((Q & 0xFFFF) == (c.blockId & 0xFFFF), tag + " blockId " + (Q & 0xFFFF) + " vs " + c.blockId);
        check((short) (Q & 0xFFFF) == c.blockId, tag + " blockId signed");
        int rt = (Q >>> 16) & 3;
        check(rt - 1 == c.renderType, tag + " renderType " + (rt - 1) + " vs " + c.renderType);
        check(((Q >>> XhfpRepacker.Q_LIGHT_VALUE_SHIFT) & 15) == c.lightValue, tag + " lightValue");
        check((Q >>> 28) == 0, tag + " Q spare bits zero");
        // section-local block reconstruction (mesh_wrapper.glsl: ceil(p0 + 1.5) - 1 - d, evaluated in float)
        int[] exp = {q.lx, q.ly, q.lz};
        for (int a = 0; a < 3; a++) {
            int gpu = (int) Math.ceil(XhfpRepacker.decodeRecordPosition(p0[a]) + 1.5f) - 1 - ((Q >>> (XhfpRepacker.Q_LOCAL_DX_SHIFT + 2 * a)) & 3);
            check(gpu == XhfpRepacker.decodeLocal(Q, a, p0[a]), tag + " local float == int " + a);
            check(gpu == exp[a], tag + " local " + a + " " + gpu + " vs " + exp[a] + " (v0=" + q.v[0].x + "," + q.v[0].y + "," + q.v[0].z + ")");
        }
        // at_midBlock emulation: wrapper value vs Iris byte (Iris uses the float position, the wrapper the record)
        if (c.renderType != 0) {
            int[] sec = {secX, secY, secZ};
            int[] world = {c.worldX, c.worldY, c.worldZ};
            for (int k = 0; k < 4; k++) {
                float[] pos = {q.v[k].x, q.v[k].y, q.v[k].z};
                long d = dst + k * 16L;
                int[] rec = {MemoryUtil.memGetInt(d) & 0xFFFF, MemoryUtil.memGetInt(d) >>> 16, MemoryUtil.memGetInt(d + 4) & 0xFFFF};
                for (int a = 0; a < 3; a++) {
                    int wb = sec[a] * 16 + exp[a];
                    check(wb == world[a], tag + " world block");
                    int iris = (byte) ((int) ((world[a] + 0.5f - pos[a]) * 64));
                    int wrap = wrapperMidBlock(wb, XhfpRepacker.decodeRecordPosition(rec[a]));
                    check(Math.abs(iris - wrap) <= 1 || Math.abs(iris - wrap) == 255, tag + " midBlock " + a + " " + wrap + " vs " + iris);
                }
            }
        }
    }

    static long alloc(int bytes) {
        ByteBuffer b = ByteBuffer.allocateDirect(Math.max(bytes, 1));
        KEEP.add(b);
        return MemoryUtil.memAddress(b);
    }
    static final java.util.List<ByteBuffer> KEEP = new java.util.ArrayList<>();

    public static void main(String[] args) {
        Random r = new Random(1234);

        // 0) The replica reproduces the real Iris 1.7.6 encoder's bytes (golden vectors)
        {
            long src = alloc(160);
            GoldenData.Input in = GoldenData.input();
            int[][] golden = {GoldenData.V0, GoldenData.V1, GoldenData.V2, GoldenData.V3};
            V[] q = new V[4];
            for (int k = 0; k < 4; k++) {
                V v = new V();
                v.x = in.xyz[k * 3]; v.y = in.xyz[k * 3 + 1]; v.z = in.xyz[k * 3 + 2];
                v.u = in.uv[k * 2]; v.v = in.uv[k * 2 + 1];
                v.color = in.color[k]; v.light = in.light[k];
                q[k] = v;
            }
            Ctx c = new Ctx();
            c.worldX = in.world[0]; c.worldY = in.world[1]; c.worldZ = in.world[2];
            c.blockId = in.blockId; c.renderType = in.renderType; c.materialBits = in.materialBits; c.lightValue = in.lightValue;
            writeQuad(src, q, c, in.section);
            int[] offs = {0, 4, 8, 12, 16, 20, 32, 36};
            for (int k = 0; k < 4; k++) {
                for (int i = 0; i < offs.length; i++) {
                    int got = MemoryUtil.memGetInt(src + k * 40L + offs[i]);
                    check(got == golden[k][i], "golden vertex " + k + " offset " + offs[i] + ": 0x" + Integer.toHexString(got) + " vs 0x" + Integer.toHexString(golden[k][i]));
                }
            }
            // the real bytes (not the replica's) pass the init self test and repack to the right local block
            long real = alloc(160);
            for (int k = 0; k < 4; k++) {
                for (int i = 0; i < offs.length; i++) MemoryUtil.memPutInt(real + k * 40L + offs[i], golden[k][i]);
            }
            String st = XhfpRepacker.checkEncodedQuad(real, in.xyz, in.uv, in.light, in.color, in.materialBits, in.blockId, in.renderType, in.lightValue);
            check(st == null, "golden quad passes the init self test: " + st);
            int gq = XhfpRepacker.computeQuadWord(real);
            int[] local = {in.world[0] & 15, in.world[1] & 15, in.world[2] & 15};
            for (int a = 0; a < 3; a++) {
                int p0 = XhfpRepacker.recordPosition(XhfpRepacker.decodePosition20(real, a));
                check(XhfpRepacker.decodeLocal(gq, a, p0) == local[a], "golden local " + a);
            }
            check(((gq >>> XhfpRepacker.Q_LIGHT_VALUE_SHIFT) & 15) == in.lightValue, "golden light value");
            // the self test rejects the 1.6.11 layout (u16 xyz positions at 0..5, raw light at 16..19)
            long old = alloc(160);
            MemoryUtil.memCopy(real, old, 160);
            for (int k = 0; k < 4; k++) {
                MemoryUtil.memPutShort(old + k * 40L, (short) ((8 + in.xyz[k * 3]) * 2048));
                MemoryUtil.memPutShort(old + k * 40L + 2, (short) ((8 + in.xyz[k * 3 + 1]) * 2048));
                MemoryUtil.memPutShort(old + k * 40L + 4, (short) ((8 + in.xyz[k * 3 + 2]) * 2048));
            }
            check(XhfpRepacker.checkEncodedQuad(old, in.xyz, in.uv, in.light, in.color, in.materialBits, in.blockId, in.renderType, in.lightValue) != null,
                    "self test rejects 1.6.11 positions");
            MemoryUtil.memCopy(real, old, 160);
            MemoryUtil.memPutInt(old + 16, in.light[0]);
            check(XhfpRepacker.checkEncodedQuad(old, in.xyz, in.uv, in.light, in.color, in.materialBits, in.blockId, in.renderType, in.lightValue) != null,
                    "self test rejects 1.6.11 raw light");
        }

        // 1) Single-quad repack over many random quads/sections (incl. negative and far coordinates)
        long src = alloc(160), dst = alloc(64);
        int[][] sections = {{0, 0, 0}, {-1, -4, -1}, {1, 2, 3}, {-1875, 19, 1874}, {12345, -3, -6789}, {-7, 0, 5}};
        for (boolean sao : new boolean[]{false, true}) {
            for (int iter = 0; iter < 30000; iter++) {
                int[] s = sections[iter % sections.length];
                Quad q = randomQuad(r, s[0], s[1], s[2]);
                writeQuad(src, q.v, q.ctx, 7);
                XhfpRepacker.repackQuad(src, dst, sao);
                verifyQuad(dst, q, sao, "quad[" + iter + ",sao=" + sao + "]", s[0], s[1], s[2]);
            }
        }

        // 2) Exhaustive local reconstruction: every block-local coordinate, vertex 0 anywhere in [L-1.5+1/2048, L+2.5]
        {
            int bad = 0;
            for (int L = 0; L < 16; L++) {
                for (int world : new int[]{L, -16 + L, 16 * 1000 + L, -16 * 777 + L}) {
                    for (int step = -3071; step <= 5120; step++) {
                        float p = L + step / 2048f;
                        V v = new V(); v.x = p; v.y = p; v.z = p;
                        V[] quad = {v, v, v, v};
                        Ctx c = new Ctx(); c.worldX = world; c.worldY = world; c.worldZ = world;
                        writeQuad(src, quad, c, 0);
                        int q = XhfpRepacker.computeQuadWord(src);
                        for (int a = 0; a < 3; a++) {
                            int p0 = XhfpRepacker.recordPosition(XhfpRepacker.decodePosition20(src, a));
                            if (XhfpRepacker.decodeLocal(q, a, p0) != L) bad++;
                        }
                    }
                }
            }
            check(bad == 0, "exhaustive local reconstruction, " + bad + " mismatches");
        }

        // 3) Edge values: range ends, white, full light, u = 1.0 / 0.0
        {
            Quad q = new Quad();
            q.lx = 15; q.ly = 0; q.lz = 15;
            Ctx c = new Ctx(); c.blockId = (short) 0xFFFF; c.renderType = -1; c.materialBits = 0b101; c.lightValue = 15;
            c.worldX = -16 + 15; c.worldY = 0; c.worldZ = 16 * 100 + 15; q.ctx = c;
            for (int k = 0; k < 4; k++) {
                V v = new V();
                v.x = 16f; v.y = 0f; v.z = 15f + (k & 1);
                v.u = (k & 1) == 0 ? 1.0f : 0.0f; v.v = (k & 2) == 0 ? 0f : 1f; v.color = 0xFFFFFFFF; v.light = 0x00F000F0 | (k == 0 ? 0x000F000F : 0);
                q.v[k] = v;
            }
            writeQuad(src, q.v, c, 0);
            for (boolean sao : new boolean[]{false, true}) {
                XhfpRepacker.repackQuad(src, dst, sao);
                verifyQuad(dst, q, sao, "edge sao=" + sao, -1, 0, 100);
            }
            XhfpRepacker.repackQuad(src, dst, false);
            check((MemoryUtil.memGetInt(dst + 8) & 0xFFFFFF) == 0xFFFFFF, "white premul stays white");
            check(XhfpRepacker.recordPosition(0xFFFFF) == 0xFFFF, "record position clamps at the top of the range");
            check(XhfpRepacker.recordPosition(0) == 0, "record position 0");
            check(XhfpRepacker.decodeRecordPosition(XhfpRepacker.recordPosition(quantizePosition(-8f))) == -8f, "-8 exact");
        }
        {
            int c = (128 << 24) | 255;//a=128, r=255
            check((XhfpRepacker.premultiplyColor(c) & 0xFF) == 128, "premul 255*128/255 = 128, got " + (XhfpRepacker.premultiplyColor(c) & 0xFF));
            check(XhfpRepacker.premultiplyColor(0xFF123456) == 0x123456, "premul alpha 255 is identity");
            check(XhfpRepacker.premultiplyColor(0x00FFFFFF) == 0, "premul alpha 0 is black");
            for (int l = 8; l <= 248; l++) {
                int n = XhfpRepacker.encodeLight4(l);
                check(n >= 0 && n <= 15, "light4 range");
                check(Math.abs(XhfpRepacker.decodeLight4(n) - l) <= 8, "light4 error " + l);
            }
            check(XhfpRepacker.decodeLight4(XhfpRepacker.encodeLight4(8)) == 8, "light4 dark stays dark");
            check(XhfpRepacker.decodeLight4(XhfpRepacker.encodeLight4(240)) == 240, "light4 full light exact");
        }

        // 4) Full section packaging: translucent sort + opaque facing layout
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
            int[] fs = FILL_SECTION;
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
                        if (!used[i][k] && sameQuad(d, tr[i][k])) { used[i][k] = true; match = tr[i][k]; break outer; }
                    }
                    check(match != null, "translucent quad " + j + " found");
                    if (match == null) continue;
                    verifyQuad(d, match, sao, "tr" + j, fs[0], fs[1], fs[2]);
                    float dist = centroidDist(d, cpx, cpy, cpz);
                    check(dist <= prev + 1e-3f, "translucent far-to-near order");
                    prev = dist;
                }
                int off = trTotal;
                for (int i = 0; i < 7; i++) {
                    for (Quad q : so[i]) verifyQuad(out + (off++) * 64L, q, sao, "solid f" + i, fs[0], fs[1], fs[2]);
                    for (Quad q : cu[i]) verifyQuad(out + (off++) * 64L, q, sao, "cutout f" + i, fs[0], fs[1], fs[2]);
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
            int sum = 0; for (int i = 0; i < 7; i++) sum += soQ[i];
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

        // 5) format gate flag
        XhfpRepacker.setFormatOk("test");
        check(!XhfpRepacker.formatOk() && "test".equals(XhfpRepacker.formatProblem()), "format gate off");
        XhfpRepacker.setFormatOk(null);
        check(XhfpRepacker.formatOk() && XhfpRepacker.formatProblem() == null, "format gate on");

        System.out.println(checks + " checks, " + failures + " failures");
        if (failures != 0) System.exit(1);
    }

    static final int[] FILL_SECTION = {-2, 5, 9};

    static Quad[] fill(Random r, int quads, long[] ptrs, int[] counts, int facing) {
        Quad[] qs = new Quad[quads];
        long p = alloc(quads * 160);
        ptrs[facing] = p; counts[facing] = quads * 4;
        for (int j = 0; j < quads; j++) {
            qs[j] = randomQuad(r, FILL_SECTION[0], FILL_SECTION[1], FILL_SECTION[2]);
            writeQuad(p + j * 160L, qs[j].v, qs[j].ctx, 3);
        }
        return qs;
    }

    static boolean sameQuad(long d, Quad q) {
        float cu = 0, cv = 0;
        for (V v : q.v) { cu += v.u; cv += v.v; }
        cu *= 0.25f; cv *= 0.25f;
        for (int k = 0; k < 4; k++) {
            int vx = MemoryUtil.memGetInt(d + k * 16L), vy = MemoryUtil.memGetInt(d + k * 16L + 4);
            if ((vx & 0xFFFF) != Math.min(0xFFFF, (quantizePosition(q.v[k].x) + 8) >> 4)) return false;
            if ((vx >>> 16) != Math.min(0xFFFF, (quantizePosition(q.v[k].y) + 8) >> 4)) return false;
            if ((vy & 0xFFFF) != Math.min(0xFFFF, (quantizePosition(q.v[k].z) + 8) >> 4)) return false;
            if (MemoryUtil.memGetInt(d + k * 16L + 12) != ((encodeTexture(cu, q.v[k].u) & 0xFFFF) | (encodeTexture(cv, q.v[k].v) << 16))) return false;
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
