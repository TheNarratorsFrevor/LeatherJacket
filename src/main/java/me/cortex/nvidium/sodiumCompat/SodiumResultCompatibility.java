package me.cortex.nvidium.sodiumCompat;

import it.unimi.dsi.fastutil.ints.IntArrays;
import it.unimi.dsi.fastutil.longs.LongArrays;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.iris.IrisMode;
import me.jellysquid.mods.sodium.client.model.quad.properties.ModelQuadFacing;
import me.jellysquid.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import me.jellysquid.mods.sodium.client.render.chunk.vertex.format.ChunkVertexType;
import me.jellysquid.mods.sodium.client.util.NativeBuffer;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.math.Vec3d;
import org.joml.Vector3f;
import org.joml.Vector3i;
import org.lwjgl.system.MemoryUtil;

public class SodiumResultCompatibility {

    /**
     * Per-build format guard (port-plan I5): null if the chunk builder's vertex type is the one the current mode
     * consumes, else a reason. Vanilla path: exactly {@link LjCompactChunkVertex#INSTANCE}. Iris path: Iris's XHFP
     * stride ({@link XhfpRepacker#SRC_STRIDE}) plus the Iris version/layout verdict IrisCompat records at init
     * ({@link XhfpRepacker#formatOk()}).
     */
    public static String checkVertexType(ChunkVertexType type, boolean extendedFormat) {
        if (type == null) {
            return "chunk builder has no vertex type";
        }
        if (extendedFormat) {
            int stride;
            try {
                stride = type.getVertexFormat().getStride();
            } catch (Throwable t) {
                return "could not read the stride of chunk vertex type " + type + ": " + t;
            }
            if (stride != XhfpRepacker.SRC_STRIDE) {
                return "Iris mode expects Iris's " + XhfpRepacker.SRC_STRIDE + " B XHFP chunk vertices but the chunk builder uses "
                        + type.getClass().getName() + " (" + stride + " B)";
            }
            //Same stride in every Iris version: the layout itself is verified once at init (IrisCompat format gate)
            if (!XhfpRepacker.formatOk()) {
                return "Iris's XHFP vertex layout is not the one this LeatherJacket build decodes: " + XhfpRepacker.formatProblem();
            }
            return null;
        }
        if (type != LjCompactChunkVertex.INSTANCE) {
            return "the chunk builder does not use LeatherJacket's vertex format (got " + type.getClass().getName() + ")";
        }
        return null;
    }

    private static volatile String buildFailure;
    private static volatile Throwable buildFailureCause;

    /** Builder threads: record the first failure (log once); the render thread picks it up via {@link #takeBuildFailure}. */
    public static void reportBuildFailure(String reason, Throwable cause) {
        synchronized (SodiumResultCompatibility.class) {
            if (buildFailure != null) {
                return;
            }
            buildFailureCause = cause;
            buildFailure = reason;
        }
        Nvidium.LOGGER.error("LeatherJacket: chunk geometry could not be repacked, falling back: " + reason, cause);
    }

    /** Render thread: the pending failure reason (once), or null. */
    public static String takeBuildFailure() {
        if (buildFailure == null) {
            return null;
        }
        synchronized (SodiumResultCompatibility.class) {
            String r = buildFailure;
            buildFailure = null;
            return r;
        }
    }

    public static Throwable lastBuildFailureCause() {
        return buildFailureCause;
    }

    public static RepackagedSectionOutput repackage(ChunkBuildOutput result) {
        if (IrisMode.extendedFormat) {
            return repackageXhfp(result, IrisMode.separateAo);
        }
        int formatSize = LjCompactChunkVertex.STRIDE;
        validateVanillaMeshes(result, formatSize);
        int geometryBytes = result.meshes.values().stream().mapToInt(a->a.getVertexData().getLength()).sum();
        var output = new NativeBuffer(geometryBytes);
        var offsets = new short[8];
        var min = new Vector3i(2000);
        var max = new Vector3i(-2000);
        packageSectionGeometry(formatSize, output, offsets, result, min, max);

        Vector3i size;
        {
            min.x = Math.max(min.x, 0);
            min.y = Math.max(min.y, 0);
            min.z = Math.max(min.z, 0);
            min.x = Math.min(min.x, 15);
            min.y = Math.min(min.y, 15);
            min.z = Math.min(min.z, 15);

            max.x = Math.min(max.x, 16);
            max.y = Math.min(max.y, 16);
            max.z = Math.min(max.z, 16);
            max.x = Math.max(max.x, 0);
            max.y = Math.max(max.y, 0);
            max.z = Math.max(max.z, 0);

            size =  new Vector3i(max.x - min.x - 1, max.y - min.y - 1, max.z - min.z - 1);

            size.x = Math.min(15, Math.max(size.x, 0));
            size.y = Math.min(15, Math.max(size.y, 0));
            size.z = Math.min(15, Math.max(size.z, 0));
        }
        var repackagedGeometry = new RepackagedSectionOutput((geometryBytes/formatSize)/4, output, offsets, min, size);
        //NvidiumGeometryReencoder.transpileGeometry(repackagedGeometry);
        return repackagedGeometry;
    }


    /** Vanilla path: every consumed mesh must be whole 16 B quads whose ranges lie in its buffer. */
    private static void validateVanillaMeshes(ChunkBuildOutput result, int formatSize) {
        for (var entry : result.meshes.entrySet()) {
            var mesh = entry.getValue();
            if (mesh == null) continue;
            long bytes = mesh.getVertexData().getLength();
            long vertices = 0;
            var ranges = mesh.getVertexRanges();
            for (int i = 0; i < ranges.length; i++) {
                var part = ranges[i];
                if (part == null) continue;
                if (i >= 7 || part.vertexCount() < 0 || part.vertexStart() < 0 || (part.vertexCount() & 3) != 0
                        || ((long) part.vertexStart() + part.vertexCount()) * formatSize > bytes) {
                    throw new IllegalStateException("invalid vertex range in chunk mesh (pass " + entry.getKey() + ", facing " + i
                            + ", start " + part.vertexStart() + ", count " + part.vertexCount() + ", buffer " + bytes + " B)");
                }
                vertices += part.vertexCount();
            }
            if (vertices * formatSize != bytes) {
                throw new IllegalStateException("chunk mesh (pass " + entry.getKey() + ") has " + bytes + " B for " + vertices
                        + " vertices, expected " + formatSize + " B/vertex (LeatherJacket vertex format)");
            }
        }
    }

    private static void copyQuad(long from, long too) {
        //Quads are 64 bytes big (LjCompactChunkVertex.QUAD_STRIDE)
        for (long i = 0; i < LjCompactChunkVertex.QUAD_STRIDE; i+=8) {
            MemoryUtil.memPutLong(too + i, MemoryUtil.memGetLong(from + i));
        }
    }

    //Everything is /6*4 cause its in indices and we want verticies
    private static void packageSectionGeometry(int formatSize, NativeBuffer output, short[] outOffsets, ChunkBuildOutput result, Vector3i min, Vector3i max) {
        int offset = 0;

        long outPtr = MemoryUtil.memAddress(output.getDirectBuffer());
        //NOTE: mutates the input translucent geometry

        var cameraPos = MinecraftClient.getInstance().gameRenderer.getCamera().getPos();

        float cpx = (float) (cameraPos.x - (result.render.getChunkX()<<4));
        float cpy = (float) (cameraPos.y - (result.render.getChunkY()<<4));
        float cpz = (float) (cameraPos.z - (result.render.getChunkZ()<<4));

        {//Project the camera pos onto the bounding outline of the chunk (-8 -> 24 for each axis)
            float len = (float) Math.sqrt(cpx*cpx + cpy*cpy + cpz*cpz);
            cpx *= 1/len;
            cpy *= 1/len;
            cpz *= 1/len;

            //The max range of the camera can be is like 32 blocks away so just use that
            len = Math.min(len, 32);

            cpx *= len;
            cpy *= len;
            cpz *= len;
        }

        //Do translucent first
        var translucentData  = result.meshes.get(DefaultTerrainRenderPasses.TRANSLUCENT);
        if (translucentData != null) {
            int quadCount = 0;
            for (int i = 0; i < 7; i++) {
                var part = translucentData.getVertexRanges()[i];
                quadCount += part != null?part.vertexCount()/4:0;
            }
            int quadId = 0;
            long[] sortingData = new long[quadCount];
            long[] srcs = new long[7];
            for (int i = 0; i < 7; i++) {
                var part = translucentData.getVertexRanges()[i];
                if (part != null) {
                    long src = MemoryUtil.memAddress(translucentData.getVertexData().getDirectBuffer()) + (long) part.vertexStart() * formatSize;
                    srcs[i] = src;

                    float cx = 0;
                    float cy = 0;
                    float cz = 0;
                    //Update the meta bits of the model format
                    for (int j = 0; j < part.vertexCount(); j++) {
                        long base = src + (long) j * formatSize;
                        short flags = (short) 0b100;//Mipping, No alpha cut
                        MemoryUtil.memPutShort(base + 6L, flags);//Note: the 6 here is the offset into the vertex format

                        float x = decodePosition(MemoryUtil.memGetShort(base));
                        float y = decodePosition(MemoryUtil.memGetShort(base + 2));
                        float z = decodePosition(MemoryUtil.memGetShort(base + 4));
                        updateSectionBounds(min, max, x, y, z);

                        cx += x;
                        cy += y;
                        cz += z;

                        if ((j&3) == 3) {
                            //Compute the center point of the vertex
                            cx *= 1 / 4f;
                            cy *= 1 / 4f;
                            cz *= 1 / 4f;

                            //Distance to camera
                            float dx = cx-cpx;
                            float dy = cy-cpy;
                            float dz = cz-cpz;

                            float dist = dx*dx + dy*dy + dz*dz;

                            int sortDistance = (int) (dist*(1<<12));

                            //We pack the sorting data
                            long packedSortingData = (((long)sortDistance)<<32)|((((long) j>>2)<<3)|i);
                            sortingData[quadId++] = packedSortingData;

                            cx = 0;
                            cy = 0;
                            cz = 0;
                        }
                    }
                }
            }

            if (quadId != sortingData.length) {
                throw new IllegalStateException();
            }

            LongArrays.radixSort(sortingData);

            for (int i = 0; i < sortingData.length; i++) {
                long data = sortingData[i];
                copyQuad(srcs[(int) (data&7)] + ((data>>3)&((1L<<29)-1))*4*formatSize, outPtr + ((sortingData.length-1)-i) * 4L * formatSize);
            }


            offset += quadCount;
        }

        outOffsets[7] = (short) offset;


        var solid  = result.meshes.get(DefaultTerrainRenderPasses.SOLID);
        var cutout = result.meshes.get(DefaultTerrainRenderPasses.CUTOUT);

        //Do all but translucent
        for (int i = 0; i < 7; i++) {
            int poff = offset;
            if (solid != null) {
                var part = solid.getVertexRanges()[i];
                if (part != null) {
                    long src = MemoryUtil.memAddress(solid.getVertexData().getDirectBuffer()) + (long) part.vertexStart() * formatSize;
                    long dst = outPtr + offset * 4L * formatSize;
                    MemoryUtil.memCopy(src, dst, (long) part.vertexCount() * formatSize);

                    //Update the meta bits of the model format
                    for (int j = 0; j < part.vertexCount(); j++) {
                        long base = dst+ (long) j * formatSize;
                        short flags = (short) 0b100;//Mipping, No alpha cut
                        MemoryUtil.memPutShort(base + 6L, flags);//Note: the 6 here is the offset into the vertex format

                        updateSectionBounds(min, max, base);
                    }

                    offset += part.vertexCount()/4;
                }
            }
            if (cutout != null) {
                var part = cutout.getVertexRanges()[i];
                if (part != null) {
                    long src = MemoryUtil.memAddress(cutout.getVertexData().getDirectBuffer()) + (long) part.vertexStart() * formatSize;
                    long dst = outPtr + offset * 4L * formatSize;
                    MemoryUtil.memCopy(src, dst, (long) part.vertexCount() * formatSize);

                    //Update the meta bits of the model format
                    for (int j = 0; j < part.vertexCount(); j++) {
                        long base = dst + (long) j * formatSize;
                        short sflags = MemoryUtil.memGetShort(base + 6L);
                        short mipbits = (short) ((sflags&(3<<1))>>1);
                        //mipping, remap 0.5 cut to 0.1 when iris is loaded
                        if (mipbits == 0b10 && IrisCheck.IRIS_LOADED) {
                            mipbits = 0b01;
                        }
                        short flags = (short) (((sflags&1)<<2) | mipbits);
                        MemoryUtil.memPutShort(base + 6L, flags);//Note: the 6 here is the offset into the vertex format

                        updateSectionBounds(min, max, base);
                    }

                    offset += part.vertexCount()/4;
                }
            }
            outOffsets[i] = (short) (offset - poff);
        }

        if (offset*4*formatSize != output.getLength()) {
            throw new IllegalStateException();
        }
    }


    private static float decodePosition(short v) {
        return Short.toUnsignedInt(v)*(1f/2048.0f)-8.0f;
    }

    private static void updateSectionBounds(Vector3i min, Vector3i max, long vertex) {
        float x = decodePosition(MemoryUtil.memGetShort(vertex));
        float y = decodePosition(MemoryUtil.memGetShort(vertex + 2));
        float z = decodePosition(MemoryUtil.memGetShort(vertex + 4));
        updateSectionBounds(min, max, x, y, z);
    }

    private static void updateSectionBounds(Vector3i min, Vector3i max, float x, float y, float z) {
        min.x = (int) Math.min(min.x, Math.floor(x));
        min.y = (int) Math.min(min.y, Math.floor(y));
        min.z = (int) Math.min(min.z, Math.floor(z));

        max.x = (int) Math.max(max.x, Math.ceil(x));
        max.y = (int) Math.max(max.y, Math.ceil(y));
        max.z = (int) Math.max(max.z, Math.ceil(z));
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Iris mode (synthesis §5.1): source is Iris's 40 byte XHFP format, output is the 16 byte "A -> B" contract record.
    // The vanilla path above is intentionally left untouched.
    // ---------------------------------------------------------------------------------------------------------------

    private static volatile boolean loggedXhfp = false;

    public static RepackagedSectionOutput repackageXhfp(ChunkBuildOutput result, boolean separateAo) {
        //The 40 B stride is the same for every Iris version; never decode a layout the init gate did not verify
        if (!XhfpRepacker.formatOk()) {
            throw new IllegalStateException("Nvidium: Iris XHFP layout not verified: " + XhfpRepacker.formatProblem());
        }
        if (!loggedXhfp) {
            loggedXhfp = true;
            Nvidium.LOGGER.info("Nvidium: repacking Iris 1.7 XHFP (40 B) chunk geometry into the Iris-mode 16 B format (separateAo=" + separateAo + ")");
        }

        var translucent = result.meshes.get(DefaultTerrainRenderPasses.TRANSLUCENT);
        var solid = result.meshes.get(DefaultTerrainRenderPasses.SOLID);
        var cutout = result.meshes.get(DefaultTerrainRenderPasses.CUTOUT);

        //Validate every mesh (including any pass we don't consume, which would otherwise be silently dropped)
        long totalQuads = 0;
        for (var entry : result.meshes.entrySet()) {
            var mesh = entry.getValue();
            if (mesh == null) continue;
            long quads = validateXhfpMesh(entry.getKey(), mesh);
            if (mesh == translucent || mesh == solid || mesh == cutout) {
                totalQuads += quads;
            }
        }
        if (totalQuads * XhfpRepacker.DST_QUAD > Integer.MAX_VALUE) {
            throw new IllegalStateException("Nvidium: Iris section geometry too large (" + totalQuads + " quads)");
        }

        long[] trPtr = null, solidPtr = null, cutoutPtr = null;
        int[] trCount = null, solidCount = null, cutoutCount = null;
        if (translucent != null) { trPtr = new long[7]; trCount = new int[7]; fillRanges(translucent, trPtr, trCount); }
        if (solid != null) { solidPtr = new long[7]; solidCount = new int[7]; fillRanges(solid, solidPtr, solidCount); }
        if (cutout != null) { cutoutPtr = new long[7]; cutoutCount = new int[7]; fillRanges(cutout, cutoutPtr, cutoutCount); }

        var cameraPos = MinecraftClient.getInstance().gameRenderer.getCamera().getPos();
        float cpx = (float) (cameraPos.x - (result.render.getChunkX()<<4));
        float cpy = (float) (cameraPos.y - (result.render.getChunkY()<<4));
        float cpz = (float) (cameraPos.z - (result.render.getChunkZ()<<4));
        {//Same projection as the vanilla path
            float len = (float) Math.sqrt(cpx*cpx + cpy*cpy + cpz*cpz);
            cpx *= 1/len;
            cpy *= 1/len;
            cpz *= 1/len;
            len = Math.min(len, 32);
            cpx *= len;
            cpy *= len;
            cpz *= len;
        }

        //Solid/cutout split metadata (header.y bits 26-27 + trailing record for mixed sections), see XhfpRepacker.SPLIT_*
        int splitClass = XhfpRepacker.splitClass(solidCount, cutoutCount);
        totalQuads += XhfpRepacker.splitRecordQuads(splitClass);
        if (totalQuads * XhfpRepacker.DST_QUAD > Integer.MAX_VALUE) {
            throw new IllegalStateException("Nvidium: Iris section geometry too large (" + totalQuads + " quads)");
        }

        int outBytes = (int) (totalQuads * XhfpRepacker.DST_QUAD);
        var output = new NativeBuffer(outBytes);
        var offsets = new short[8];
        var min = new Vector3i(2000);
        var max = new Vector3i(-2000);
        try {
            XhfpRepacker.packageSection(MemoryUtil.memAddress(output.getDirectBuffer()), outBytes, offsets,
                    trPtr, trCount, solidPtr, solidCount, cutoutPtr, cutoutCount,
                    cpx, cpy, cpz, separateAo, min, max, splitClass == XhfpRepacker.SPLIT_MIXED);
        } catch (RuntimeException e) {
            output.free();
            throw e;
        }

        Vector3i size = clampBounds(min, max);
        return new RepackagedSectionOutput((int) totalQuads, output, offsets, min, size, splitClass);
    }

    /** Checks the mesh really is XHFP (40 B stride) and that its ranges lie in the buffer. Returns its quad count. */
    private static long validateXhfpMesh(Object pass, me.jellysquid.mods.sodium.client.render.chunk.data.BuiltSectionMeshParts mesh) {
        long bytes = mesh.getVertexData().getLength();
        long vertices = 0;
        var ranges = mesh.getVertexRanges();
        for (int i = 0; i < ranges.length; i++) {
            var part = ranges[i];
            if (part == null) continue;
            if (part.vertexCount() < 0 || part.vertexStart() < 0 || (part.vertexCount() & 3) != 0) {
                throw new IllegalStateException("Nvidium: invalid vertex range in Iris chunk mesh (pass " + pass + ", facing " + i
                        + ", start " + part.vertexStart() + ", count " + part.vertexCount() + ")");
            }
            if (((long) part.vertexStart() + part.vertexCount()) * XhfpRepacker.SRC_STRIDE > bytes) {
                throw new IllegalStateException("Nvidium: Iris chunk mesh vertex range exceeds its buffer (pass " + pass + ", facing " + i
                        + ", start " + part.vertexStart() + ", count " + part.vertexCount() + ", buffer " + bytes + " B)");
            }
            if (i >= 7 && part.vertexCount() != 0) {
                throw new IllegalStateException("Nvidium: unexpected vertex range for facing index " + i + " in Iris chunk mesh");
            }
            vertices += part.vertexCount();
        }
        if (vertices * XhfpRepacker.SRC_STRIDE != bytes) {
            String stride = vertices == 0 ? "n/a (0 vertices)" : String.valueOf((double) bytes / vertices);
            throw new IllegalStateException("Nvidium: Iris mode expects Iris's XHFP chunk vertex format (" + XhfpRepacker.SRC_STRIDE
                    + " B/vertex) but a section mesh (pass " + pass + ") has " + bytes + " B for " + vertices + " vertices (stride "
                    + stride + "). IrisMode.extendedFormat does not match the format Sodium's chunk builder was created with.");
        }
        return vertices / 4;
    }

    private static void fillRanges(me.jellysquid.mods.sodium.client.render.chunk.data.BuiltSectionMeshParts mesh, long[] ptrs, int[] counts) {
        long base = MemoryUtil.memAddress(mesh.getVertexData().getDirectBuffer());
        var ranges = mesh.getVertexRanges();
        for (int i = 0; i < 7 && i < ranges.length; i++) {
            var part = ranges[i];
            if (part != null) {
                ptrs[i] = base + (long) part.vertexStart() * XhfpRepacker.SRC_STRIDE;
                counts[i] = part.vertexCount();
            }
        }
    }

    //Same clamping as the vanilla repackage()
    private static Vector3i clampBounds(Vector3i min, Vector3i max) {
        min.x = Math.max(min.x, 0);
        min.y = Math.max(min.y, 0);
        min.z = Math.max(min.z, 0);
        min.x = Math.min(min.x, 15);
        min.y = Math.min(min.y, 15);
        min.z = Math.min(min.z, 15);

        max.x = Math.min(max.x, 16);
        max.y = Math.min(max.y, 16);
        max.z = Math.min(max.z, 16);
        max.x = Math.max(max.x, 0);
        max.y = Math.max(max.y, 0);
        max.z = Math.max(max.z, 0);

        Vector3i size = new Vector3i(max.x - min.x - 1, max.y - min.y - 1, max.z - min.z - 1);

        size.x = Math.min(15, Math.max(size.x, 0));
        size.y = Math.min(15, Math.max(size.y, 0));
        size.z = Math.min(15, Math.max(size.z, 0));
        return size;
    }
}
