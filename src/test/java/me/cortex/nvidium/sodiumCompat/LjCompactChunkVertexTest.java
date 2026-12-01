package me.cortex.nvidium.sodiumCompat;

import me.jellysquid.mods.sodium.client.render.chunk.terrain.material.Material;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.material.parameters.AlphaCutoffParameter;
import me.jellysquid.mods.sodium.client.render.chunk.vertex.format.ChunkVertexEncoder;
import org.lwjgl.system.MemoryUtil;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

/**
 * Offline test for {@link LjCompactChunkVertex} (plain main, no JUnit wiring needed, like XhfpRepackerTest).
 *
 * <p>Checks that LJ's per-quad encoder (written against the Sodium 0.5.13 {@code ChunkVertexEncoder} API) produces
 * exactly the bytes of Sodium <b>0.5.3</b>'s {@code CompactChunkVertex} encoder, which every vanilla-path shader and
 * {@code SodiumResultCompatibility} assume. The 0.5.3 encoder is loaded from its original class files in an isolated
 * child-first class loader (argument 1: a directory with the extracted Sodium 0.5.3 jar) and invoked reflectively,
 * vertex by vertex. Without the argument only the decode/self-consistency checks run.</p>
 *
 * Run (classpath: lwjgl, the compiled LJ main classes, the extracted Sodium 0.5.13 jar):
 *   javac -cp lwjgl.jar:build/classes/java/main:sodium0513 -d out LjCompactChunkVertexTest.java
 *   java  -cp out:lwjgl.jar:lwjgl-natives.jar:build/classes/java/main:sodium0513 \
 *         me.cortex.nvidium.sodiumCompat.LjCompactChunkVertexTest path/to/sodium053
 */
public class LjCompactChunkVertexTest {
    static int failures = 0;
    static long checks = 0;

    static void check(boolean ok, String msg) {
        checks++;
        if (!ok) {
            failures++;
            if (failures < 50) System.out.println("FAIL: " + msg);
        }
    }

    /** Child-first for Sodium/Sodium-API packages so the 0.5.3 classes shadow the 0.5.13 ones on the classpath. */
    static final class ChildFirstLoader extends ClassLoader {
        private final Path root;

        ChildFirstLoader(Path root, ClassLoader parent) {
            super(parent);
            this.root = root;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> c = findLoadedClass(name);
                if (c == null && (name.startsWith("me.jellysquid.mods.sodium.") || name.startsWith("net.caffeinemc.mods.sodium."))) {
                    Path file = root.resolve(name.replace('.', '/') + ".class");
                    if (Files.isRegularFile(file)) {
                        try (InputStream in = Files.newInputStream(file)) {
                            ByteArrayOutputStream bos = new ByteArrayOutputStream();
                            in.transferTo(bos);
                            byte[] b = bos.toByteArray();
                            c = defineClass(name, b, 0, b.length);
                        } catch (java.io.IOException e) {
                            throw new ClassNotFoundException(name, e);
                        }
                    }
                }
                if (c == null) {
                    return super.loadClass(name, resolve);
                }
                if (resolve) resolveClass(c);
                return c;
            }
        }
    }

    /** Reflective handle on Sodium 0.5.3 {@code CompactChunkVertex}'s per-vertex encoder lambda. */
    static final class Ref053 {
        final Method encode;
        final Class<?> vertexClass;
        final Field fx, fy, fz, fcolor, fu, fv, flight;
        final java.lang.reflect.Constructor<?> materialCtor;
        final Object[] cutoffs;

        Ref053(Path dir) throws Exception {
            ClassLoader cl = new ChildFirstLoader(dir, LjCompactChunkVertexTest.class.getClassLoader());
            Class<?> ccv = Class.forName("me.jellysquid.mods.sodium.client.render.chunk.vertex.format.impl.CompactChunkVertex", false, cl);
            this.vertexClass = Class.forName("me.jellysquid.mods.sodium.client.render.chunk.vertex.format.ChunkVertexEncoder$Vertex", true, cl);
            Class<?> material = Class.forName("me.jellysquid.mods.sodium.client.render.chunk.terrain.material.Material", true, cl);
            Class<?> cutoff = Class.forName("me.jellysquid.mods.sodium.client.render.chunk.terrain.material.parameters.AlphaCutoffParameter", true, cl);
            Class<?> pass = Class.forName("me.jellysquid.mods.sodium.client.render.chunk.terrain.TerrainRenderPass", false, cl);
            if (vertexClass.getClassLoader() != cl || material.getClassLoader() != cl) {
                throw new IllegalStateException("0.5.3 classes were not isolated");
            }
            Method m = null;
            for (Method cand : ccv.getDeclaredMethods()) {
                if (cand.getName().startsWith("lambda$getEncoder$") && cand.getParameterCount() == 4
                        && cand.getParameterTypes()[2] == vertexClass) {
                    m = cand;
                }
            }
            if (m == null) throw new IllegalStateException("0.5.3 per-vertex encoder lambda not found");
            m.setAccessible(true);
            this.encode = m;
            this.fx = vertexClass.getField("x");
            this.fy = vertexClass.getField("y");
            this.fz = vertexClass.getField("z");
            this.fcolor = vertexClass.getField("color");
            this.fu = vertexClass.getField("u");
            this.fv = vertexClass.getField("v");
            this.flight = vertexClass.getField("light");
            this.materialCtor = material.getConstructor(pass, cutoff, boolean.class);
            this.cutoffs = cutoff.getEnumConstants();
        }

        Object material(int cutoffOrdinal, boolean mipped) throws Exception {
            return materialCtor.newInstance(null, cutoffs[cutoffOrdinal], mipped);
        }

        long write(long ptr, Object material, ChunkVertexEncoder.Vertex v, int section) throws Exception {
            Object rv = vertexClass.getConstructor().newInstance();
            fx.setFloat(rv, v.x);
            fy.setFloat(rv, v.y);
            fz.setFloat(rv, v.z);
            fcolor.setInt(rv, v.color);
            fu.setFloat(rv, v.u);
            fv.setFloat(rv, v.v);
            flight.setInt(rv, v.light);
            return (long) encode.invoke(null, ptr, material, rv, section);
        }
    }

    static final float[] POS_EDGES = {-8f, -7.9995f, -0.0001f, 0f, 0.0001f, 0.5f, 1f, 15.9999f, 16f, 23.999f, 23.99951f};
    static final float[] UV_EDGES = {0f, 1e-7f, 1f / 65536f, 0.5f, 0.99998f, 0.99999994f, 0.99999997f, 1f};

    static float pickPos(Random r) {
        return r.nextInt(4) == 0 ? POS_EDGES[r.nextInt(POS_EDGES.length)] : -8f + r.nextFloat() * 31.999f;
    }

    static float pickUv(Random r) {
        return r.nextInt(4) == 0 ? UV_EDGES[r.nextInt(UV_EDGES.length)] : r.nextFloat();
    }

    static int pickLight(Random r) {
        switch (r.nextInt(3)) {
            case 0: return r.nextInt();//arbitrary bits
            case 1: return (r.nextInt(16) << 4) | ((r.nextInt(16) << 4) << 16);//vanilla lightmap coords
            default: return r.nextInt(241) | (r.nextInt(241) << 16);//smooth-lit (Sodium 0.5.8+ interpolates)
        }
    }

    static int pickColor(Random r) {
        switch (r.nextInt(4)) {
            case 0: return 0xFFFFFFFF;
            case 1: return 0xFF000000 | r.nextInt(0x1000000);
            case 2: return r.nextInt(256) << 24 | 0xFFFFFF;
            default: return r.nextInt();
        }
    }

    public static void main(String[] args) throws Exception {
        Ref053 ref = null;
        if (args.length > 0) {
            ref = new Ref053(Path.of(args[0]));
            System.out.println("Comparing against Sodium 0.5.3 CompactChunkVertex from " + args[0]);
        } else {
            System.out.println("No Sodium 0.5.3 class directory given: byte-equality against 0.5.3 skipped");
        }

        check(LjCompactChunkVertex.STRIDE == 16, "stride");
        check(LjCompactChunkVertex.INSTANCE.getVertexFormat().getStride() == 16, "format stride");
        check(XhfpRepacker.DST_STRIDE == LjCompactChunkVertex.STRIDE, "Iris-mode record stride == vanilla stride");

        ByteBuffer mine = MemoryUtil.memAlloc(64);
        ByteBuffer theirs = MemoryUtil.memAlloc(64);
        long pm = MemoryUtil.memAddress(mine), pt = MemoryUtil.memAddress(theirs);
        Random r = new Random(0x1EA7E5L);
        AlphaCutoffParameter[] cutoffs = AlphaCutoffParameter.values();
        ChunkVertexEncoder encoder = LjCompactChunkVertex.INSTANCE.getEncoder();

        final int quads = 50_000;
        for (int q = 0; q < quads; q++) {
            int cutoff = r.nextInt(cutoffs.length);
            boolean mipped = r.nextBoolean();
            int section = r.nextInt(8) == 0 ? r.nextInt() : r.nextInt(256);
            Material mat = new Material(null, cutoffs[cutoff], mipped);

            ChunkVertexEncoder.Vertex[] quad = ChunkVertexEncoder.Vertex.uninitializedQuad();
            for (int i = 0; i < 4; i++) {
                var v = quad[i];
                v.x = pickPos(r); v.y = pickPos(r); v.z = pickPos(r);
                v.u = pickUv(r); v.v = pickUv(r);
                v.color = pickColor(r);
                v.light = pickLight(r);
            }

            MemoryUtil.memSet(pm, 0xA5, 64);
            long end = encoder.write(pm, mat, quad, section);
            check(end == pm + 64, "encoder returns ptr+64");

            if (ref != null) {
                MemoryUtil.memSet(pt, 0x5A, 64);
                Object refMat = ref.material(cutoff, mipped);
                long p = pt;
                for (int i = 0; i < 4; i++) {
                    long next = ref.write(p, refMat, quad[i], section);
                    check(next == p + 16, "0.5.3 encoder advances 16");
                    p = next;
                }
                for (int b = 0; b < 64; b++) {
                    byte x = MemoryUtil.memGetByte(pm + b), y = MemoryUtil.memGetByte(pt + b);
                    if (x != y) {
                        check(false, "quad " + q + " byte " + b + " (vertex " + (b >> 4) + ", offset " + (b & 15) + "): LJ "
                                + (x & 0xFF) + " != 0.5.3 " + (y & 0xFF));
                        break;
                    }
                    checks++;
                }
            }

            //Decode the way vertex_format.glsl / SodiumResultCompatibility do
            for (int i = 0; i < 4; i++) {
                long base = pm + i * 16L;
                var v = quad[i];
                float x = Short.toUnsignedInt(MemoryUtil.memGetShort(base)) * (1f / 2048f) - 8f;
                float y = Short.toUnsignedInt(MemoryUtil.memGetShort(base + 2)) * (1f / 2048f) - 8f;
                float z = Short.toUnsignedInt(MemoryUtil.memGetShort(base + 4)) * (1f / 2048f) - 8f;
                check(Math.abs(x - v.x) <= 1f / 2048f && Math.abs(y - v.y) <= 1f / 2048f && Math.abs(z - v.z) <= 1f / 2048f,
                        "position decode q" + q + " v" + i + " (" + v.x + "," + v.y + "," + v.z + ") -> (" + x + "," + y + "," + z + ")");
                check((MemoryUtil.memGetByte(base + 6) & 0xFF) == (mat.bits() & 0xFF), "material byte");
                check((MemoryUtil.memGetByte(base + 7) & 0xFF) == (section & 0xFF), "section byte");
                int light = MemoryUtil.memGetByte(base + 11) & 0xFF;
                check((light & 0xF) == ((v.light >> 4) & 0xF) && (light >> 4) == ((v.light >> 20) & 0xF), "light nibbles");
                float u = Short.toUnsignedInt(MemoryUtil.memGetShort(base + 12)) / 65536f;
                float vv = Short.toUnsignedInt(MemoryUtil.memGetShort(base + 14)) / 65536f;
                float eu = Math.min(v.u, 0.99999994f), ev = Math.min(v.v, 0.99999994f);
                check(eu - u >= 0 && eu - u < 1f / 65536f + 1e-7f && ev - vv >= 0 && ev - vv < 1f / 65536f + 1e-7f,
                        "uv decode " + v.u + "," + v.v + " -> " + u + "," + vv);
                int a = (v.color >>> 24) & 0xFF;
                for (int c = 0; c < 3; c++) {
                    int src = (v.color >>> (c * 8)) & 0xFF;
                    int got = MemoryUtil.memGetByte(base + 8 + c) & 0xFF;
                    check(Math.abs(got - src * a / 255f) <= 1.01f, "AO premultiply channel " + c);
                }
            }
        }

        MemoryUtil.memFree(mine);
        MemoryUtil.memFree(theirs);
        System.out.println(failures == 0 ? "OK: " + checks + " checks over " + quads + " quads" : "FAILED: " + failures + "/" + checks);
        if (failures != 0) System.exit(1);
    }
}
