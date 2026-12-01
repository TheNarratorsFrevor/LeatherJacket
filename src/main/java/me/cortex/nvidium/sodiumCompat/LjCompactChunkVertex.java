package me.cortex.nvidium.sodiumCompat;

import me.jellysquid.mods.sodium.client.gl.attribute.GlVertexAttribute;
import me.jellysquid.mods.sodium.client.gl.attribute.GlVertexFormat;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.material.Material;
import me.jellysquid.mods.sodium.client.render.chunk.vertex.format.ChunkMeshAttribute;
import me.jellysquid.mods.sodium.client.render.chunk.vertex.format.ChunkVertexEncoder;
import me.jellysquid.mods.sodium.client.render.chunk.vertex.format.ChunkVertexType;
import net.caffeinemc.mods.sodium.api.util.ColorABGR;
import net.caffeinemc.mods.sodium.api.util.ColorU8;
import org.lwjgl.system.MemoryUtil;

import java.util.EnumMap;

/**
 * LeatherJacket's own 16-byte terrain vertex type for the vanilla (non-Iris) path.
 *
 * <p>Sodium 0.5.7+ changed its {@code CompactChunkVertex} to a 20-byte layout (20-bit positions, 15-bit biased UVs,
 * 8-bit light). LeatherJacket's GPU record, {@code terrain/vertex_format.glsl}, the CPU translucent sort and the
 * shadow occluder shaders all consume the Sodium 0.5.3 16-byte layout, so (like upstream Nvidium 9cfc18d) LJ swaps
 * this type into Sodium's {@code ChunkBuilder} while LJ renders without an Iris shaderpack
 * ({@code MixinRenderSectionManager#nvidium$chooseBuilderVertexType}).</p>
 *
 * <p>The encoder is a byte-for-byte clone of Sodium 0.5.3's {@code CompactChunkVertex} encoder (verified against its
 * bytecode; {@code LjCompactChunkVertexTest} pins the bytes), adapted to the 0.5.13 per-quad API:</p>
 * <pre>
 *  0 u16 x = (int)((8+x)*2048)   2 u16 y   4 u16 z
 *  6 u8  material.bits()         7 u8  sectionIndex
 *  8 u8x3 RGB premultiplied by the vertex alpha (AO/shade), via ColorU8 float math
 * 11 u8  light: (blockLight&gt;&gt;4) | (skyLight&gt;&gt;4)&lt;&lt;4   (overwrites the alpha byte, which is 0)
 * 12 u16 u = (int)(min(u, 0.99999994)*65536)   14 u16 v
 * </pre>
 *
 * <p>The vertex format carries an empty attribute map: Sodium never draws these meshes (LJ redirects the region
 * uploads and cancels {@code renderLayer}; Sodium's {@code DefaultChunkRenderer} keeps {@code COMPACT}). Only
 * {@link GlVertexFormat#getStride()} is read, by {@code ChunkMeshBufferBuilder} / {@code ChunkBuildBuffers}.</p>
 */
public final class LjCompactChunkVertex implements ChunkVertexType {
    public static final int STRIDE = 16;
    public static final int QUAD_STRIDE = STRIDE * 4;

    public static final GlVertexFormat<ChunkMeshAttribute> VERTEX_FORMAT =
            new GlVertexFormat<>(ChunkMeshAttribute.class, new EnumMap<ChunkMeshAttribute, GlVertexAttribute>(ChunkMeshAttribute.class), STRIDE);

    public static final LjCompactChunkVertex INSTANCE = new LjCompactChunkVertex();

    private static final float MODEL_ORIGIN = 8.0f;
    private static final float POSITION_SCALE = 2048.0f;//65536 / 32 blocks
    private static final float TEXTURE_SCALE = 65536.0f;
    private static final float TEXTURE_MAX = 0.99999994f;

    private final ChunkVertexEncoder encoder = LjCompactChunkVertex::writeQuad;

    private LjCompactChunkVertex() {}

    @Override
    public GlVertexFormat<ChunkMeshAttribute> getVertexFormat() {
        return VERTEX_FORMAT;
    }

    @Override
    public ChunkVertexEncoder getEncoder() {
        return this.encoder;
    }

    /** Writes the 4 vertices of {@code quad} at {@code ptr}; returns {@code ptr + 64}. */
    public static long writeQuad(long ptr, Material material, ChunkVertexEncoder.Vertex[] quad, int sectionIndex) {
        int drawParameters = encodeDrawParameters(material.bits(), sectionIndex);
        for (int i = 0; i < 4; i++) {
            writeVertex(ptr + (long) i * STRIDE, quad[i], drawParameters);
        }
        return ptr + QUAD_STRIDE;
    }

    private static void writeVertex(long ptr, ChunkVertexEncoder.Vertex vertex, int drawParameters) {
        MemoryUtil.memPutInt(ptr, (encodePosition(vertex.x)) | (encodePosition(vertex.y) << 16));
        MemoryUtil.memPutInt(ptr + 4L, (encodePosition(vertex.z)) | (drawParameters << 16));
        MemoryUtil.memPutInt(ptr + 8L, (encodeColor(vertex.color)) | (encodeLight(vertex.light) << 24));
        MemoryUtil.memPutInt(ptr + 12L, (encodeTexture(vertex.u)) | (encodeTexture(vertex.v) << 16));
    }

    // ---- Sodium 0.5.3 CompactChunkVertex helpers (bytecode-identical semantics) ----

    static int encodePosition(float v) {
        return (int) ((MODEL_ORIGIN + v) * POSITION_SCALE);
    }

    static int encodeDrawParameters(int materialBits, int sectionIndex) {
        return ((sectionIndex & 0xFF) << 8) | (materialBits & 0xFF);
    }

    static int encodeColor(int color) {
        float alpha = ColorU8.byteToNormalizedFloat(ColorABGR.unpackAlpha(color));
        int r = ColorU8.normalizedFloatToByte(ColorU8.byteToNormalizedFloat(ColorABGR.unpackRed(color)) * alpha);
        int g = ColorU8.normalizedFloatToByte(ColorU8.byteToNormalizedFloat(ColorABGR.unpackGreen(color)) * alpha);
        int b = ColorU8.normalizedFloatToByte(ColorU8.byteToNormalizedFloat(ColorABGR.unpackBlue(color)) * alpha);
        return ColorABGR.pack(r, g, b, 0);
    }

    static int encodeLight(int light) {
        int block = (light >> 4) & 0xF;
        int sky = (light >> 20) & 0xF;
        return block | (sky << 4);
    }

    static int encodeTexture(float value) {
        return (int) (Math.min(TEXTURE_MAX, value) * TEXTURE_SCALE);
    }
}
