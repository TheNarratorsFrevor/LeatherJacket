package me.cortex.nvidium;

import com.mojang.blaze3d.systems.RenderSystem;
import me.cortex.nvidium.managers.RegionManager;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import me.jellysquid.mods.sodium.client.render.viewport.Viewport;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector3i;
import org.joml.Vector4f;
import org.joml.Vector4i;
import org.lwjgl.system.MemoryUtil;

import static org.lwjgl.opengl.GL15C.GL_READ_ONLY;
import static org.lwjgl.opengl.GL15C.glDeleteBuffers;
import static org.lwjgl.opengl.GL44C.GL_DYNAMIC_STORAGE_BIT;
import static org.lwjgl.opengl.GL45C.*;
import static org.lwjgl.opengl.NVShaderBufferLoad.*;

/**
 * Iris shadow-pass state (synthesis §3). Owns a private copy of the scene UBO and a private region command list,
 * both written with glNamedBufferSubData (never through the main upload stream). It never touches any
 * main-camera state of RenderPipeline (prevRegionCount, visibility buffers, command buffers, frameId, sorting).
 *
 * Contains no Iris references.
 */
final class ShadowPass {
    private final int sceneSize;
    private final int maxRegions;

    private final int sceneBuffer;
    private final long sceneAddress;
    private final int commandBuffer;
    private final long commandAddress;

    //CPU staging memory
    private final long sceneScratch;
    private final long commandScratch;

    private boolean deleted;

    ShadowPass(int sceneSize, int maxRegions) {
        this.sceneSize = sceneSize;
        this.maxRegions = maxRegions;

        long sceneBytes = sceneSize + maxRegions * 2L;
        long commandBytes = maxRegions * 8L;

        this.sceneBuffer = glCreateBuffers();
        glNamedBufferStorage(this.sceneBuffer, sceneBytes, GL_DYNAMIC_STORAGE_BIT);
        this.sceneAddress = makeResident(this.sceneBuffer);

        this.commandBuffer = glCreateBuffers();
        glNamedBufferStorage(this.commandBuffer, commandBytes, GL_DYNAMIC_STORAGE_BIT);
        this.commandAddress = makeResident(this.commandBuffer);

        this.sceneScratch = MemoryUtil.nmemCalloc(1, sceneBytes);
        this.commandScratch = MemoryUtil.nmemCalloc(1, commandBytes);
    }

    private static long makeResident(int id) {
        long[] holder = new long[1];
        glGetNamedBufferParameterui64vNV(id, GL_BUFFER_GPU_ADDRESS_NV, holder);
        glMakeNamedBufferResidentNV(id, GL_READ_ONLY);
        if (holder[0] == 0) {
            throw new IllegalStateException("Could not get gpu address of shadow buffer");
        }
        return holder[0];
    }

    long sceneAddress() {
        return this.sceneAddress;
    }

    long commandAddress() {
        return this.commandAddress;
    }

    /**
     * Pointers that the shadow scene copies from the main scene (everything except the command buffers, which
     * point at this pass's command list, and the region index list, which points at this pass's UBO tail).
     */
    record MainSceneRefs(long regionData, long sectionData, long regionVisibility, long sectionVisibility,
                         long sortingRegionList, long terrainData, long statistics, int lastFrameId) {}

    /**
     * Builds the shadow command list (CPU frustum test of every live region against the shadow viewport) and the
     * shadow scene UBO, and uploads both. The caller must have committed pending region/section/geometry uploads
     * so the CPU region state matches the GPU copy.
     * @return number of region commands written (0 = nothing to draw)
     */
    int prepare(RegionManager rm, Viewport shadowViewport, ChunkRenderMatrices crm, double px, double py, double pz, MainSceneRefs refs) {
        if (this.deleted) return 0;

        Vector3i blockPos = new Vector3i(((int)Math.floor(px)), ((int)Math.floor(py)), ((int)Math.floor(pz)));
        Vector3i chunkPos = new Vector3i(blockPos.x>>4,blockPos.y>>4,blockPos.z>>4);

        //Region command list + region index list (UBO tail)
        int count = 0;
        int maxIdx = Math.min(rm.maxRegionIndex(), this.maxRegions);
        for (int i = 0; i < maxIdx; i++) {
            if (!rm.regionExists(i)) continue;
            int sections = rm.regionCommandCount(i);
            if (sections == 0) continue;
            if (!rm.isRegionVisible(shadowViewport, i)) continue;
            long cmd = this.commandScratch + count * 8L;
            MemoryUtil.memPutInt(cmd, sections);
            MemoryUtil.memPutInt(cmd + 4, i << 8);
            MemoryUtil.memPutShort(this.sceneScratch + this.sceneSize + count * 2L, (short) i);
            count++;
        }

        if (count == 0) {
            return 0;
        }

        //Scene data, byte-identical layout to RenderPipeline.renderFrame / occlusion/scene.glsl SceneData
        {
            Vector3f delta = new Vector3f((float) (px-(chunkPos.x<<4)), (float) (py-(chunkPos.y<<4)), (float) (pz-(chunkPos.z<<4)));
            delta.negate();
            long addr = this.sceneScratch;
            MemoryUtil.memSet(addr, 0, this.sceneSize);
            new Matrix4f(crm.projection())
                    .mul(crm.modelView())
                    .translate(delta)
                    .getToAddress(addr);
            addr += 4*4*4;
            new Vector4i(chunkPos.x, chunkPos.y, chunkPos.z, 0).getToAddress(addr);
            addr += 16;
            new Vector4f(delta,0).getToAddress(addr);
            addr += 16;
            new Vector4f(RenderSystem.getShaderFogColor()).getToAddress(addr);
            addr += 16;
            MemoryUtil.memPutLong(addr, this.sceneAddress + this.sceneSize);//regionIndicies -> our own list
            addr += 8;
            MemoryUtil.memPutLong(addr, refs.regionData());
            addr += 8;
            MemoryUtil.memPutLong(addr, refs.sectionData());
            addr += 8;
            MemoryUtil.memPutLong(addr, refs.regionVisibility());
            addr += 8;
            MemoryUtil.memPutLong(addr, refs.sectionVisibility());
            addr += 8;
            MemoryUtil.memPutLong(addr, this.commandAddress);//terrainCommandBuffer -> shadow command list
            addr += 8;
            MemoryUtil.memPutLong(addr, this.commandAddress);//translucencyCommandBuffer -> shadow command list
            addr += 8;
            MemoryUtil.memPutLong(addr, refs.sortingRegionList());
            addr += 8;
            MemoryUtil.memPutLong(addr, refs.terrainData());
            addr += 8;
            MemoryUtil.memPutLong(addr, refs.statistics());
            addr += 8;
            MemoryUtil.memPutFloat(addr, RenderSystem.getShaderFogStart());
            addr += 4;
            MemoryUtil.memPutFloat(addr, RenderSystem.getShaderFogEnd());
            addr += 4;
            MemoryUtil.memPutInt(addr, RenderSystem.getShaderFogShape().getId());
            addr += 4;
            MemoryUtil.memPutShort(addr, (short) count);
            addr += 2;
            MemoryUtil.memPutByte(addr, (byte) refs.lastFrameId());
        }

        nglNamedBufferSubData(this.commandBuffer, 0, count * 8L, this.commandScratch);
        nglNamedBufferSubData(this.sceneBuffer, 0, this.sceneSize + count * 2L, this.sceneScratch);
        return count;
    }

    void delete() {
        if (this.deleted) return;
        this.deleted = true;
        glMakeNamedBufferNonResidentNV(this.sceneBuffer);
        glMakeNamedBufferNonResidentNV(this.commandBuffer);
        glDeleteBuffers(this.sceneBuffer);
        glDeleteBuffers(this.commandBuffer);
        MemoryUtil.nmemFree(this.sceneScratch);
        MemoryUtil.nmemFree(this.commandScratch);
    }
}
