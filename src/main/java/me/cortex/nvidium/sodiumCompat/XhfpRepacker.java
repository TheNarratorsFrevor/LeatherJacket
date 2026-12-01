package me.cortex.nvidium.sodiumCompat;

import it.unimi.dsi.fastutil.longs.LongArrays;
import org.joml.Vector3i;
import org.lwjgl.system.MemoryUtil;

/**
 * Iris-mode geometry repack (synthesis §5.1, contract "A → B"): converts Iris's 40 byte XHFP terrain vertices
 * (Iris 1.7.6 {@code XHFPModelVertexType}/{@code XHFPTerrainVertex}) into Nvidium's 16 byte/vertex record.
 *
 * <p>This class deliberately depends only on LWJGL {@link MemoryUtil}, fastutil and JOML (no Minecraft / Sodium / Iris
 * classes) so it can be exercised offline with synthetic buffers. {@link SodiumResultCompatibility} extracts the
 * per-facing ranges from Sodium's {@code ChunkBuildOutput} and calls {@link #packageSection}.
 *
 * <p>The XHFP layout is 40 B per vertex in every Iris version, so the stride alone cannot tell 1.6.x and 1.7.x apart.
 * IrisCompat verifies the layout at world-renderer init (version range, the {@code XHFPModelVertexType} constants and
 * an encode/decode round trip through Iris's real encoder, see {@link #checkEncodedQuad}) and records the verdict with
 * {@link #setFormatOk}; Iris mode only runs while {@link #formatOk()} is true.
 *
 * <h2>Source: XHFP vertex (40 B), verified against Iris 1.7.6 source (XHFPTerrainVertex.write)</h2>
 * <pre>
 *  0..3  u32 positionHi  bits 0-9 / 10-19 / 20-29 = bits 10-19 of x / y / z
 *  4..7  u32 positionLo  bits 0-9 / 10-19 / 20-29 = bits 0-9 of x / y / z
 *                        p20 = ((int)((8 + v) / 32 * 2^20)) &amp; 0xFFFFF  (truncation; 1 unit = 1/32768 block)
 *  8..11 u32 color ABGR  raw vertex.color: R@8 G@9 B@10, A@11 = brightness (AO * shade), NOT premultiplied
 * 12..15 u16 u,v         (round(uv * 32768) + bias) &amp; 0x7FFF | (bias &lt; 0) &lt;&lt; 15, bias = uv &lt; quad centroid ? +1 : -1
 * 16     u8  block light clamp(vertex.light &amp; 0xFF, 8, 248)
 * 17     u8  sky light   clamp((vertex.light &gt;&gt; 16) &amp; 0xFF, 8, 248)
 * 18     u8  material    Sodium Material.bits(): bit0 = mip, bits1-2 = AlphaCutoffParameter ordinal
 * 19     u8  section     section index (unused by Nvidium)
 * 20..23 u16 midTex u,v  round(centroid * 32768) &amp; 0xFFFF (per quad; recomputed on the GPU)
 * 24..27 i8x4 tangent    (recomputed on the GPU)
 * 28..31 i8x3 normal     (recomputed on the GPU)
 * 32..33 i16 blockId     block.properties id, -1 unmapped
 * 34..35 i16 renderType  -1 block, 0 voxelized light block, 1 fluid
 * 36..38 i8x3 midBlock   (int)((worldBlock + 0.5 - v) * 64) &amp; 0xFF per axis (0 when ignoreMidBlock)
 * 39     u8  lightValue  block light emission 0..15 (at_midBlock.w)
 * </pre>
 *
 * <h2>Destination: Nvidium Iris-mode vertex (16 B, uvec4 V)</h2>
 * <pre>
 * V.x  = x u16 | y u16 &lt;&lt; 16                 u16 = min(0xFFFF, (p20 + 8) &gt;&gt; 4), i.e. (8 + v) * 2048 rounded
 * V.y  = z u16 | B6 &lt;&lt; 16 | Q.byte[k] &lt;&lt; 24   (k = vertex index within the quad, 0..3)
 *        B6 = !separateAo ? (blockLight8 &amp; 15) | (skyLight8 &amp; 15) &lt;&lt; 4 : AO byte (colour alpha)
 * V.z  = RGB (premultiplied by alpha, rounded, when !separateAo; raw when separateAo)
 *        | L4(blockLight8) &lt;&lt; 24 | L4(skyLight8) &lt;&lt; 28
 *        L4 = !separateAo ? L &gt;&gt; 4 : {@link #encodeLight4} (decoded with {@link #decodeLight4})
 * V.w  = raw XHFP u u16 | raw v u16 &lt;&lt; 16    (15 bit coordinate + bias sign bit, copied verbatim)
 * Q    = blockId u16 | (renderType+1) &lt;&lt; 16 | lightValue &lt;&lt; 18 | dx &lt;&lt; 22 | dy &lt;&lt; 24 | dz &lt;&lt; 26 (bits 28-31 = 0)
 *        d = (anchor(p0) - local) &amp; 3 per axis, anchor(p) = ceil(p + 1.5) - 1 of vertex 0's record position p:
 *        the section-local block is local = anchor(p0) - d, exact whenever vertex 0 lies in (local - 1.5, local + 2.5],
 *        the range Iris's 8 bit midBlock can express at all ({@link #localAnchor}, {@link #decodeLocal}).
 * </pre>
 */
public final class XhfpRepacker {
    public static final int SRC_STRIDE = 40;
    public static final int DST_STRIDE = 16;
    public static final int SRC_QUAD = SRC_STRIDE * 4;
    public static final int DST_QUAD = DST_STRIDE * 4;

    /** Iris 1.7.x {@code XHFPModelVertexType.POSITION_MAX_VALUE} / {@code TEXTURE_MAX_VALUE} this decoder is built for. */
    public static final int POSITION_MAX_VALUE = 1 << 20;
    public static final int TEXTURE_MAX_VALUE = 1 << 15;

    // XHFP byte offsets (Iris 1.7.6)
    public static final int OFF_POS_HI = 0;
    public static final int OFF_POS_LO = 4;
    public static final int OFF_COLOR = 8;
    public static final int OFF_TEXTURE = 12;
    public static final int OFF_LIGHT_BLOCK = 16;
    public static final int OFF_LIGHT_SKY = 17;
    public static final int OFF_MATERIAL = 18;
    public static final int OFF_SECTION = 19;
    public static final int OFF_MID_TEX = 20;
    public static final int OFF_BLOCK_ID = 32;
    public static final int OFF_RENDER_TYPE = 34;
    public static final int OFF_MID_BLOCK = 36;
    public static final int OFF_LIGHT_VALUE = 39;

    // Q word layout
    public static final int Q_BLOCK_ID_MASK = 0xFFFF;
    public static final int Q_RENDER_TYPE_SHIFT = 16;
    public static final int Q_LIGHT_VALUE_SHIFT = 18;
    public static final int Q_LOCAL_DX_SHIFT = 22;
    public static final int Q_LOCAL_DY_SHIFT = 24;
    public static final int Q_LOCAL_DZ_SHIFT = 26;

    // Solid/cutout split (perf plan §3.4, docs/IRIS_CONTRACTS.md "Solid/cutout split"). Per facing, the opaque quads are
    // always laid out solid (Sodium SOLID pass) first, then cutout (Sodium CUTOUT pass). The class goes into section
    // header.y bits 26-27; only MIXED sections carry a trailing 64 B split record (one extra quad slot after the last
    // opaque quad) holding the per-facing solid quad counts.
    /** No information (legacy / no opaque quads): split draws treat every opaque quad as cutout. */
    public static final int SPLIT_NONE = 0;
    /** Every opaque quad of the section is solid. */
    public static final int SPLIT_ALL_SOLID = 1;
    /** Every opaque quad of the section is cutout. */
    public static final int SPLIT_ALL_CUTOUT = 2;
    /** Both kinds present: a split record follows the opaque quads. */
    public static final int SPLIT_MIXED = 3;
    /** Bit position of the 2 bit split class in section header.y. */
    public static final int SPLIT_HEADER_SHIFT = 26;
    /** High 16 bits of the record's 4th u32 (the task shader rejects records without it). */
    public static final int SPLIT_RECORD_MAGIC = 0x5C17;

    private XhfpRepacker() {}

    // ---- format gate (set by IrisCompat at world-renderer init) ----

    private static volatile boolean formatOk = false;
    private static volatile String formatProblem = "the Iris XHFP layout has not been verified yet";

    /** True when the running Iris writes the XHFP layout this class decodes (verified by IrisCompat at init). */
    public static boolean formatOk() {
        return formatOk;
    }

    /** Why {@link #formatOk()} is false (null while it is true). */
    public static String formatProblem() {
        return formatOk ? null : formatProblem;
    }

    /** Records the layout verdict; {@code problem == null} means verified. */
    public static void setFormatOk(String problem) {
        formatProblem = problem;
        formatOk = problem == null;
    }

    // ---- decoding helpers ----

    /** The 20 bit XHFP position of {@code axis} (0 x, 1 y, 2 z) of the vertex at {@code vertex}. */
    public static int decodePosition20(long vertex, int axis) {
        int hi = MemoryUtil.memGetInt(vertex + OFF_POS_HI);
        int lo = MemoryUtil.memGetInt(vertex + OFF_POS_LO);
        int s = axis * 10;
        return (((hi >>> s) & 0x3FF) << 10) | ((lo >>> s) & 0x3FF);
    }

    /** Section-relative float position of a 20 bit XHFP value, exactly like Iris's {@code _vert_init} ({@code p * 32/2^20 - 8}). */
    public static float decodePosition20(int p20) {
        return p20 * (32.0f / POSITION_MAX_VALUE) - 8.0f;
    }

    /** The 16 bit record position (1/2048 block) for a 20 bit XHFP position: rounded, so the record has no bias. */
    public static int recordPosition(int p20) {
        return Math.min(0xFFFF, (p20 + 8) >> 4);
    }

    /** Decodes a 16 bit record position exactly like vertex_format.glsl / mesh_wrapper.glsl ({@code p * 32/65536 - 8}). */
    public static float decodeRecordPosition(int p16) {
        return p16 * (1f / 2048.0f) - 8.0f;
    }

    /**
     * {@code ceil(p + 1.5) - 1} for the record position {@code p = p16 / 2048 - 8}, in exact integer arithmetic. The GPU
     * computes the same value in float, where it is exact too (every term is a multiple of 1/2048 below 2^5).
     */
    public static int localAnchor(int p16) {
        // p + 1.5 = (p16 - 13312) / 2048; ceil(n / 2048) = floorDiv(n + 2047, 2048)
        return Math.floorDiv(p16 - 13312 + 2047, 2048) - 1;
    }

    /**
     * Recovers the section-local block coordinate along {@code axis}, exact modulo 4 (the result is an int 0..15 whose
     * low 2 bits are exact), from a vertex position and its midBlock byte. Iris writes
     * mid = trunc((worldBlock + 0.5 - v) * 64) &amp; 0xFF, i.e. exact modulo 4 blocks (section origins are multiples of
     * 16), so v + mid/64 - 0.5 = worldBlock (mod 4, up to the 1/64 truncation, which the rounding absorbs). For
     * ignoreMidBlock (light blocks, mid = 0, vertex at local+0.25) this yields round(local - 0.25) = local too.
     */
    public static int recoverLocal(long vertex, int axis) {
        float v = decodePosition20(decodePosition20(vertex, axis));
        float mid = MemoryUtil.memGetByte(vertex + OFF_MID_BLOCK + axis) * (1f / 64f);
        return Math.round(v + mid - 0.5f) & 15;
    }

    /** Builds the per-quad word Q from the first vertex of the XHFP quad at {@code quadSrc}. */
    public static int computeQuadWord(long quadSrc) {
        int blockId = MemoryUtil.memGetShort(quadSrc + OFF_BLOCK_ID) & 0xFFFF;
        short renderType = MemoryUtil.memGetShort(quadSrc + OFF_RENDER_TYPE);
        int rt;
        if (renderType == 0) {
            rt = 1;
        } else if (renderType == 1) {
            rt = 2;
        } else {
            rt = 0;//-1 (normal block) and anything unexpected
        }
        int lightValue = MemoryUtil.memGetByte(quadSrc + OFF_LIGHT_VALUE) & 15;

        int q = blockId | (rt << Q_RENDER_TYPE_SHIFT) | (lightValue << Q_LIGHT_VALUE_SHIFT);
        for (int axis = 0; axis < 3; axis++) {
            int anchor = localAnchor(recordPosition(decodePosition20(quadSrc, axis)));
            int d = (anchor - recoverLocal(quadSrc, axis)) & 3;
            q |= d << (Q_LOCAL_DX_SHIFT + 2 * axis);
        }
        return q;
    }

    /** Section-local block coordinate the GPU reconstructs from Q and vertex 0's record position (mesh_wrapper.glsl). */
    public static int decodeLocal(int q, int axis, int vertex0RecordPos) {
        return localAnchor(vertex0RecordPos) - ((q >>> (Q_LOCAL_DX_SHIFT + 2 * axis)) & 3);
    }

    /** RGB premultiplied by alpha (rounded; Iris computes {@code rgb * a} in float in the shader); returns 0x00BBGGRR. */
    public static int premultiplyColor(int color) {
        int a = color >>> 24;
        int r = (((color) & 0xFF) * a + 127) / 255;
        int g = (((color >>> 8) & 0xFF) * a + 127) / 255;
        int b = (((color >>> 16) & 0xFF) * a + 127) / 255;
        return r | (g << 8) | (b << 16);
    }

    /**
     * 4 bit light level for the separateAo record (the low nibble slot holds AO there). Iris clamps light bytes to
     * [8, 248]; 8 (= dark) gets its own code 0 so it is not brightened, other values round to the nearest level.
     */
    public static int encodeLight4(int light8) {
        return light8 <= 8 ? 0 : Math.min(15, (light8 + 8) >> 4);
    }

    /** Inverse of {@link #encodeLight4} (what mesh_wrapper.glsl feeds into _vert_tex_light_coord). */
    public static int decodeLight4(int n) {
        return n == 0 ? 8 : n << 4;
    }

    /** Repacks one XHFP vertex at {@code src} into a 16 byte Nvidium vertex at {@code dst}. */
    public static void repackVertex(long src, long dst, int qByte, boolean separateAo) {
        int x = recordPosition(decodePosition20(src, 0));
        int y = recordPosition(decodePosition20(src, 1));
        int z = recordPosition(decodePosition20(src, 2));
        int color = MemoryUtil.memGetInt(src + OFF_COLOR);
        int uv = MemoryUtil.memGetInt(src + OFF_TEXTURE);
        int block8 = MemoryUtil.memGetByte(src + OFF_LIGHT_BLOCK) & 0xFF;
        int sky8 = MemoryUtil.memGetByte(src + OFF_LIGHT_SKY) & 0xFF;

        int byte6;
        int rgb;
        int block4, sky4;
        if (separateAo) {
            byte6 = color >>> 24;
            rgb = color & 0xFFFFFF;
            block4 = encodeLight4(block8);
            sky4 = encodeLight4(sky8);
        } else {
            byte6 = (block8 & 15) | ((sky8 & 15) << 4);
            rgb = premultiplyColor(color);
            block4 = block8 >> 4;
            sky4 = sky8 >> 4;
        }

        MemoryUtil.memPutInt(dst, x | (y << 16));
        MemoryUtil.memPutInt(dst + 4, z | (byte6 << 16) | ((qByte & 0xFF) << 24));
        MemoryUtil.memPutInt(dst + 8, rgb | (block4 << 24) | (sky4 << 28));
        MemoryUtil.memPutInt(dst + 12, uv);
    }

    /** Repacks one XHFP quad (160 B at {@code src}) into 64 B at {@code dst}. */
    public static void repackQuad(long src, long dst, boolean separateAo) {
        int q = computeQuadWord(src);
        for (int k = 0; k < 4; k++) {
            repackVertex(src + (long) k * SRC_STRIDE, dst + (long) k * DST_STRIDE, q >>> (k * 8), separateAo);
        }
    }

    /** Record-space (what the GPU draws) section-relative position of one XHFP vertex axis. */
    private static float recordFloat(long vertex, int axis) {
        return decodeRecordPosition(recordPosition(decodePosition20(vertex, axis)));
    }

    // ---- layout self test (format gate) ----

    /**
     * Checks that the XHFP quad at {@code src} is what Iris 1.7.6's encoder writes for the given input (the layout this
     * class decodes). IrisCompat runs it at init on a quad encoded by the running Iris. Returns null when it matches,
     * else the first mismatch.
     *
     * @param xyz   12 floats: x, y, z of vertices 0..3 (section relative)
     * @param uv    8 floats: u, v of vertices 0..3
     * @param light 4 packed Sodium light values (block in bits 0-7, sky in bits 16-23)
     * @param color 4 ABGR colours
     */
    public static String checkEncodedQuad(long src, float[] xyz, float[] uv, int[] light, int[] color, int materialBits,
                                          short blockId, short renderType, int lightValue) {
        float cu = (uv[0] + uv[2] + uv[4] + uv[6]) * 0.25f;
        float cv = (uv[1] + uv[3] + uv[5] + uv[7]) * 0.25f;
        for (int k = 0; k < 4; k++) {
            long v = src + (long) k * SRC_STRIDE;
            for (int a = 0; a < 3; a++) {
                float exp = xyz[k * 3 + a];
                float got = decodePosition20(decodePosition20(v, a));
                if (Math.abs(got - exp) > 1.5f / 32768f) {
                    return "vertex " + k + " axis " + a + " position decodes to " + got + ", expected " + exp;
                }
            }
            if (MemoryUtil.memGetInt(v + OFF_COLOR) != color[k]) {
                return "vertex " + k + " colour mismatch (offset " + OFF_COLOR + ")";
            }
            int rawUv = MemoryUtil.memGetInt(v + OFF_TEXTURE);
            for (int a = 0; a < 2; a++) {
                int raw = (rawUv >>> (16 * a)) & 0xFFFF;
                float t = uv[k * 2 + a];
                float c = a == 0 ? cu : cv;
                int shaderBias = (raw >>> 15) != 0 ? 1 : -1;
                int expBias = t < c ? 1 : -1;
                if (shaderBias != -expBias || (raw & 0x7FFF) != ((Math.round(t * TEXTURE_MAX_VALUE) + expBias) & 0x7FFF)) {
                    return "vertex " + k + " texture coordinate " + a + " raw 0x" + Integer.toHexString(raw) + " does not match the 15 bit + bias encoding";
                }
            }
            int bl = MemoryUtil.memGetByte(v + OFF_LIGHT_BLOCK) & 0xFF;
            int sl = MemoryUtil.memGetByte(v + OFF_LIGHT_SKY) & 0xFF;
            int expBl = Math.max(8, Math.min(248, light[k] & 0xFF));
            int expSl = Math.max(8, Math.min(248, (light[k] >>> 16) & 0xFF));
            if (bl != expBl || sl != expSl) {
                return "vertex " + k + " light bytes " + bl + "/" + sl + ", expected " + expBl + "/" + expSl;
            }
            if ((MemoryUtil.memGetByte(v + OFF_MATERIAL) & 0xFF) != (materialBits & 0xFF)) {
                return "vertex " + k + " material byte mismatch (offset " + OFF_MATERIAL + ")";
            }
            int midTex = MemoryUtil.memGetInt(v + OFF_MID_TEX);
            if ((midTex & 0xFFFF) != (Math.round(cu * TEXTURE_MAX_VALUE) & 0xFFFF) || (midTex >>> 16) != (Math.round(cv * TEXTURE_MAX_VALUE) & 0xFFFF)) {
                return "vertex " + k + " midTexCoord mismatch (offset " + OFF_MID_TEX + ")";
            }
            if (MemoryUtil.memGetShort(v + OFF_BLOCK_ID) != blockId || MemoryUtil.memGetShort(v + OFF_RENDER_TYPE) != renderType) {
                return "vertex " + k + " block id / render type mismatch";
            }
            if ((MemoryUtil.memGetByte(v + OFF_LIGHT_VALUE) & 0xFF) != (lightValue & 0xFF)) {
                return "vertex " + k + " light value byte mismatch (offset " + OFF_LIGHT_VALUE + ")";
            }
        }
        return null;
    }

    // ---- section packaging ----

    /**
     * Mirrors the vanilla {@code SodiumResultCompatibility.packageSectionGeometry} layout with the XHFP source:
     * translucent quads first (sorted far to near from the given camera position, section-relative and already clamped),
     * then per facing 0..6 the solid quads followed by the cutout quads. Ranges are given per facing as an absolute source
     * pointer to the first vertex and a vertex count (0 / unused pointer for absent ranges); any array may be null.
     * Bounds and sort distances use the record positions (what the GPU draws).
     *
     * @return number of quads written ({@code outOffsets[7]} = translucent count, {@code outOffsets[0..6]} = opaque per facing)
     */
    public static int packageSection(long outPtr, long outBytes, short[] outOffsets,
                                     long[] trPtr, int[] trCount,
                                     long[] solidPtr, int[] solidCount,
                                     long[] cutoutPtr, int[] cutoutCount,
                                     float cpx, float cpy, float cpz,
                                     boolean separateAo, Vector3i min, Vector3i max) {
        return packageSection(outPtr, outBytes, outOffsets, trPtr, trCount, solidPtr, solidCount, cutoutPtr, cutoutCount,
                cpx, cpy, cpz, separateAo, min, max, false);
    }

    /**
     * Split class of a section from its per-facing SOLID / CUTOUT vertex counts (either array may be null).
     * @return one of {@link #SPLIT_NONE} (no opaque quads), {@link #SPLIT_ALL_SOLID}, {@link #SPLIT_ALL_CUTOUT}, {@link #SPLIT_MIXED}
     */
    public static int splitClass(int[] solidCount, int[] cutoutCount) {
        boolean hasSolid = false, hasCutout = false;
        for (int i = 0; i < 7; i++) {
            if (solidCount != null && solidCount[i] >= 4) hasSolid = true;
            if (cutoutCount != null && cutoutCount[i] >= 4) hasCutout = true;
        }
        if (hasSolid && hasCutout) return SPLIT_MIXED;
        if (hasSolid) return SPLIT_ALL_SOLID;
        if (hasCutout) return SPLIT_ALL_CUTOUT;
        return SPLIT_NONE;
    }

    /** Extra quad slots the given split class appends after the opaque quads (1 for {@link #SPLIT_MIXED}, else 0). */
    public static int splitRecordQuads(int splitClass) {
        return splitClass == SPLIT_MIXED ? 1 : 0;
    }

    /**
     * Writes the 64 B split record at {@code dst}: u32[0..3] = solid quad count per facing as u16 pairs, packed exactly
     * like the section's renderRanges (facing 0 low / 1 high, 2 / 3, 4 / 5, 6 / {@link #SPLIT_RECORD_MAGIC}); the remaining
     * 48 bytes are zero.
     */
    public static void writeSplitRecord(long dst, int[] solidQuads) {
        int[] w = new int[4];
        for (int i = 0; i < 7; i++) {
            int c = solidQuads[i];
            if (c < 0 || c > 0xFFFF) {
                throw new IllegalStateException("Nvidium: solid quad count " + c + " for facing " + i + " does not fit the split record");
            }
            w[i >> 1] |= c << ((i & 1) * 16);
        }
        w[3] |= SPLIT_RECORD_MAGIC << 16;
        for (int i = 0; i < 4; i++) {
            MemoryUtil.memPutInt(dst + i * 4L, w[i]);
        }
        MemoryUtil.memSet(dst + 16, 0, DST_QUAD - 16);
    }

    /**
     * As above; with {@code splitRecord} a split record (see {@link #writeSplitRecord}) is appended after the opaque quads,
     * and {@code outBytes} must include its 64 B slot. The returned quad count includes the record slot.
     */
    public static int packageSection(long outPtr, long outBytes, short[] outOffsets,
                                     long[] trPtr, int[] trCount,
                                     long[] solidPtr, int[] solidCount,
                                     long[] cutoutPtr, int[] cutoutCount,
                                     float cpx, float cpy, float cpz,
                                     boolean separateAo, Vector3i min, Vector3i max, boolean splitRecord) {
        int offset = 0;

        if (trPtr != null) {
            int quadCount = 0;
            for (int i = 0; i < 7; i++) {
                quadCount += trCount[i] / 4;
            }
            long[] sortingData = new long[quadCount];
            int quadId = 0;
            for (int i = 0; i < 7; i++) {
                int quads = trCount[i] / 4;
                for (int j = 0; j < quads; j++) {
                    long quad = trPtr[i] + (long) j * SRC_QUAD;
                    float cx = 0, cy = 0, cz = 0;
                    for (int k = 0; k < 4; k++) {
                        long base = quad + (long) k * SRC_STRIDE;
                        float x = recordFloat(base, 0);
                        float y = recordFloat(base, 1);
                        float z = recordFloat(base, 2);
                        updateSectionBounds(min, max, x, y, z);
                        cx += x;
                        cy += y;
                        cz += z;
                    }
                    cx *= 1 / 4f;
                    cy *= 1 / 4f;
                    cz *= 1 / 4f;
                    float dx = cx - cpx;
                    float dy = cy - cpy;
                    float dz = cz - cpz;
                    float dist = dx * dx + dy * dy + dz * dz;
                    int sortDistance = (int) (dist * (1 << 12));
                    sortingData[quadId++] = (((long) sortDistance) << 32) | (((long) j) << 3) | i;
                }
            }
            if (quadId != quadCount) {
                throw new IllegalStateException();
            }

            LongArrays.radixSort(sortingData);

            for (int i = 0; i < quadCount; i++) {
                long data = sortingData[i];
                long src = trPtr[(int) (data & 7)] + ((data >> 3) & ((1L << 29) - 1)) * SRC_QUAD;
                repackQuad(src, outPtr + (long) ((quadCount - 1) - i) * DST_QUAD, separateAo);
            }
            offset += quadCount;
        }

        outOffsets[7] = (short) offset;

        int[] solidQuads = new int[7];
        for (int i = 0; i < 7; i++) {
            int poff = offset;
            if (solidPtr != null) {
                offset = copyRange(solidPtr[i], solidCount[i] / 4, outPtr, offset, separateAo, min, max);
            }
            solidQuads[i] = offset - poff;
            if (cutoutPtr != null) {
                offset = copyRange(cutoutPtr[i], cutoutCount[i] / 4, outPtr, offset, separateAo, min, max);
            }
            outOffsets[i] = (short) (offset - poff);
        }

        if (splitRecord) {
            if ((long) (offset + 1) * DST_QUAD > outBytes) {
                throw new IllegalStateException("Nvidium: Iris repack has no room for the split record (" + offset + " quads, " + outBytes + " bytes)");
            }
            writeSplitRecord(outPtr + (long) offset * DST_QUAD, solidQuads);
            offset++;
        }

        if ((long) offset * DST_QUAD != outBytes) {
            throw new IllegalStateException("Nvidium: Iris repack wrote " + offset + " quads but buffer holds " + outBytes + " bytes");
        }
        return offset;
    }

    private static int copyRange(long src, int quads, long outPtr, int offset, boolean separateAo, Vector3i min, Vector3i max) {
        for (int j = 0; j < quads; j++) {
            long quad = src + (long) j * SRC_QUAD;
            for (int k = 0; k < 4; k++) {
                long base = quad + (long) k * SRC_STRIDE;
                updateSectionBounds(min, max, recordFloat(base, 0), recordFloat(base, 1), recordFloat(base, 2));
            }
            repackQuad(quad, outPtr + (long) offset * DST_QUAD, separateAo);
            offset++;
        }
        return offset;
    }

    private static void updateSectionBounds(Vector3i min, Vector3i max, float x, float y, float z) {
        min.x = (int) Math.min(min.x, Math.floor(x));
        min.y = (int) Math.min(min.y, Math.floor(y));
        min.z = (int) Math.min(min.z, Math.floor(z));

        max.x = (int) Math.max(max.x, Math.ceil(x));
        max.y = (int) Math.max(max.y, Math.ceil(y));
        max.z = (int) Math.max(max.z, Math.ceil(z));
    }
}
