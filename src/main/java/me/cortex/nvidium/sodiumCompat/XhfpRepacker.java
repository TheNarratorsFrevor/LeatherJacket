package me.cortex.nvidium.sodiumCompat;

import it.unimi.dsi.fastutil.longs.LongArrays;
import org.joml.Vector3i;
import org.lwjgl.system.MemoryUtil;

/**
 * Iris-mode geometry repack (synthesis §5.1, contract "A → B"): converts Iris's 40 byte XHFP terrain vertices
 * (Iris 1.6.11 {@code XHFPModelVertexType}/{@code XHFPTerrainVertex}) into Nvidium's 16 byte/vertex record.
 *
 * <p>This class deliberately depends only on LWJGL {@link MemoryUtil}, fastutil and JOML (no Minecraft / Sodium / Iris
 * classes) so it can be exercised offline with synthetic buffers. {@link SodiumResultCompatibility} extracts the
 * per-facing ranges from Sodium's {@code ChunkBuildOutput} and calls {@link #packageSection}.
 *
 * <h2>Source: XHFP vertex (40 B), verified against Iris 1.6.11 source</h2>
 * <pre>
 *  0..5  u16 x,y,z       (8+v)*2048, identical to Sodium Compact
 *  6     u8  material    Sodium 0.5.3 Material.bits(): bit0 = mip, bits1-2 = AlphaCutoffParameter ordinal (ZERO, ONE_TENTH, HALF, ONE)
 *  7     u8  chunkId     (section index, unused by Nvidium)
 *  8..11 u32 color ABGR  raw vertex.color: R@8 G@9 B@10, A@11 = AO*shade (NOT premultiplied)
 * 12..15 u16 u,v         min(0.99999997,uv)*65536
 * 16..19 u32 light       raw vertex.light: block (8 bit, fractional low nibble) in bits 0-15, sky in bits 16-31
 * 20..23 u16 midTex u,v  (per-quad; recomputed on the GPU)
 * 24..27 i8x4 tangent    (recomputed on the GPU)
 * 28..31 i8x3 normal     (recomputed on the GPU)
 * 32..33 i16 blockId     block.properties id, -1 unmapped
 * 34..35 i16 renderType  -1 block, 0 voxelized light block, 1 fluid
 * 36..38 i8x3 midBlock   (int)((worldPos + 0.5 - v) * 64) &amp; 0xFF per axis (0 when ignoreMidBlock); byte 39 = 0
 * </pre>
 *
 * <h2>Destination: Nvidium Iris-mode vertex (16 B, uvec4 V)</h2>
 * <pre>
 * V.x  = x u16 | y u16 &lt;&lt; 16
 * V.y  = z u16 | B6 &lt;&lt; 16 | Q.byte[k] &lt;&lt; 24          (k = vertex index within the quad, 0..3)
 *        B6 = !separateAo ? (blockLight8 &amp; 15) | (skyLight8 &amp; 15) &lt;&lt; 4 : AO byte
 * V.z  = RGB (premultiplied by AO exactly like Sodium Compact when !separateAo, raw when separateAo)
 *        | (blockLight8 &gt;&gt; 4) &lt;&lt; 24 | (skyLight8 &gt;&gt; 4) &lt;&lt; 28
 * V.w  = u u16 | v u16 &lt;&lt; 16
 * Q    = blockId u16 | (renderType+1) &lt;&lt; 16 | mip &lt;&lt; 18 | (cutoff != 0) &lt;&lt; 19 | lx &lt;&lt; 20 | ly &lt;&lt; 24 | lz &lt;&lt; 28
 * </pre>
 */
public final class XhfpRepacker {
    public static final int SRC_STRIDE = 40;
    public static final int DST_STRIDE = 16;
    public static final int SRC_QUAD = SRC_STRIDE * 4;
    public static final int DST_QUAD = DST_STRIDE * 4;

    // XHFP byte offsets
    public static final int OFF_POS = 0;
    public static final int OFF_MATERIAL = 6;
    public static final int OFF_COLOR = 8;
    public static final int OFF_TEXTURE = 12;
    public static final int OFF_LIGHT = 16;
    public static final int OFF_BLOCK_ID = 32;
    public static final int OFF_RENDER_TYPE = 34;
    public static final int OFF_MID_BLOCK = 36;

    // Q word layout
    public static final int Q_BLOCK_ID_MASK = 0xFFFF;
    public static final int Q_RENDER_TYPE_SHIFT = 16;
    public static final int Q_MIP_BIT = 1 << 18;
    public static final int Q_CUTOUT_BIT = 1 << 19;
    public static final int Q_LOCAL_X_SHIFT = 20;
    public static final int Q_LOCAL_Y_SHIFT = 24;
    public static final int Q_LOCAL_Z_SHIFT = 28;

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

    // Same constant Sodium's ColorU8.byteToNormalizedFloat uses (1/255 rounded to float)
    private static final float COMPONENT_RANGE_INVERSE = 0.003921569f;

    private XhfpRepacker() {}

    /** Decodes a u16 position exactly like Sodium/Iris ({@code raw * 32/65536 - 8}). */
    public static float decodePosition(short raw) {
        return Short.toUnsignedInt(raw) * (1f / 2048.0f) - 8.0f;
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
        int material = MemoryUtil.memGetByte(quadSrc + OFF_MATERIAL) & 0xFF;
        boolean mip = (material & 1) != 0;
        boolean cutout = ((material >> 1) & 3) != 0;

        int q = blockId | (rt << Q_RENDER_TYPE_SHIFT);
        if (mip) q |= Q_MIP_BIT;
        if (cutout) q |= Q_CUTOUT_BIT;
        q |= recoverLocal(quadSrc, 0) << Q_LOCAL_X_SHIFT;
        q |= recoverLocal(quadSrc, 1) << Q_LOCAL_Y_SHIFT;
        q |= recoverLocal(quadSrc, 2) << Q_LOCAL_Z_SHIFT;
        return q;
    }

    /**
     * Recovers the section-local block coordinate (0..15) along {@code axis} from a vertex position and its midBlock byte.
     * Iris writes mid = trunc((worldBlock + 0.5 - v) * 64) &amp; 0xFF, i.e. exact modulo 4 blocks (section origins are
     * multiples of 16), so v + mid/64 - 0.5 = worldBlock (mod 4) and the low 4 bits equal the section-local coordinate
     * whenever the vertex lies within ±2 blocks of its block's centre. For ignoreMidBlock (light blocks, mid = 0, vertex
     * at local+0.25) this yields round(local - 0.25) = local too.
     */
    public static int recoverLocal(long vertex, int axis) {
        float v = decodePosition(MemoryUtil.memGetShort(vertex + OFF_POS + axis * 2L));
        float mid = MemoryUtil.memGetByte(vertex + OFF_MID_BLOCK + axis) * (1f / 64f);
        return Math.round(v + mid - 0.5f) & 15;
    }

    /** Same AO premultiply as Sodium 0.5.3 {@code CompactChunkVertex.encodeColor}; returns 0x00BBGGRR. */
    public static int premultiplyColor(int color) {
        float a = (color >>> 24) * COMPONENT_RANGE_INVERSE;
        int r = ((int) (((color) & 0xFF) * COMPONENT_RANGE_INVERSE * a * 255.0f)) & 0xFF;
        int g = ((int) (((color >>> 8) & 0xFF) * COMPONENT_RANGE_INVERSE * a * 255.0f)) & 0xFF;
        int b = ((int) (((color >>> 16) & 0xFF) * COMPONENT_RANGE_INVERSE * a * 255.0f)) & 0xFF;
        return r | (g << 8) | (b << 16);
    }

    /** Repacks one XHFP vertex at {@code src} into a 16 byte Nvidium vertex at {@code dst}. */
    public static void repackVertex(long src, long dst, int qByte, boolean separateAo) {
        int xy = MemoryUtil.memGetInt(src + OFF_POS);
        int z = MemoryUtil.memGetShort(src + OFF_POS + 4) & 0xFFFF;
        int color = MemoryUtil.memGetInt(src + OFF_COLOR);
        int light = MemoryUtil.memGetInt(src + OFF_LIGHT);
        int uv = MemoryUtil.memGetInt(src + OFF_TEXTURE);

        int block8 = light & 0xFF;
        int sky8 = (light >>> 16) & 0xFF;

        int byte6;
        int rgb;
        int block4, sky4;
        if (separateAo) {
            byte6 = color >>> 24;
            rgb = color & 0xFFFFFF;
            //Only the high nibble is stored in this mode. Smooth lighting averages 4 corners, so the low nibble often
            // carries quarter levels: round to the nearest level instead of truncating (halves the error, no darkening bias)
            block4 = Math.min(15, (block8 + 8) >> 4);
            sky4 = Math.min(15, (sky8 + 8) >> 4);
        } else {
            byte6 = (block8 & 15) | ((sky8 & 15) << 4);
            rgb = premultiplyColor(color);
            block4 = block8 >> 4;
            sky4 = sky8 >> 4;
        }

        MemoryUtil.memPutInt(dst, xy);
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

    /**
     * Mirrors the vanilla {@code SodiumResultCompatibility.packageSectionGeometry} layout with the XHFP source:
     * translucent quads first (sorted far to near from the given camera position, section-relative and already clamped),
     * then per facing 0..6 the solid quads followed by the cutout quads. Ranges are given per facing as an absolute source
     * pointer to the first vertex and a vertex count (0 / unused pointer for absent ranges); any array may be null.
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
                        float x = decodePosition(MemoryUtil.memGetShort(base));
                        float y = decodePosition(MemoryUtil.memGetShort(base + 2));
                        float z = decodePosition(MemoryUtil.memGetShort(base + 4));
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
                updateSectionBounds(min, max,
                        decodePosition(MemoryUtil.memGetShort(base)),
                        decodePosition(MemoryUtil.memGetShort(base + 2)),
                        decodePosition(MemoryUtil.memGetShort(base + 4)));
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
