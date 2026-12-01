package me.cortex.nvidium.managers;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.NvidiumWorldRenderer;
import me.cortex.nvidium.gl.RenderDevice;
import me.cortex.nvidium.sodiumCompat.IRepackagedResult;
import me.cortex.nvidium.util.BufferArena;
import me.cortex.nvidium.util.SegmentedManager;
import me.cortex.nvidium.util.UploadingBufferStream;
import me.jellysquid.mods.sodium.client.render.chunk.RenderSection;
import me.jellysquid.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import net.minecraft.util.math.ChunkSectionPos;
import org.joml.Vector3i;
import org.joml.Vector4i;
import org.lwjgl.system.MemoryUtil;

public class SectionManager {
    public static final int SECTION_SIZE = 32;

    //Sections should be grouped and batched into sizes of the count of sections in a region
    private final RegionManager regionManager;

    private final Long2IntOpenHashMap section2id = new Long2IntOpenHashMap();
    private final Long2IntOpenHashMap section2terrain = new Long2IntOpenHashMap();

    public final UploadingBufferStream uploadStream;
    public final BufferArena terrainAreana;

    private final RenderDevice device;

    private final LongSet hiddenSectionKeys = new LongOpenHashSet();
    private boolean loggedOutOfMemory;

    /** Opt-in shadow light-reach cull only (null otherwise): told when resident geometry disappears without a Sodium
     *  rebuild (region eviction, hide bit), so light may pass where Sodium's connectivity still says opaque. */
    private java.util.function.LongConsumer geometryRemovedListener;

    public SectionManager(RenderDevice device, long fallbackMemorySize, UploadingBufferStream uploadStream, int quadVertexSize, NvidiumWorldRenderer worldRenderer) {
        int maxRegions = 50_000;

        this.device = device;
        this.uploadStream = uploadStream;

        this.terrainAreana = new BufferArena(device, fallbackMemorySize, quadVertexSize);
        this.regionManager = new RegionManager(device, maxRegions, maxRegions * 200, uploadStream, worldRenderer::enqueueRegionSort);

        this.section2id.defaultReturnValue(-1);
        this.section2terrain.defaultReturnValue(-1);
    }

    public void uploadChunkBuildResult(ChunkBuildOutput result) {
        var output = ((IRepackagedResult)result).getOutput();

        RenderSection section = result.render;
        long sectionKey = ChunkSectionPos.asLong(section.getChunkX(), section.getChunkY(), section.getChunkZ());

        if (output == null || output.quads() == 0) {
            deleteSection(sectionKey);
            return;
        }

        int terrainAddress;
        {
            //Attempt to reuse the same memory
            terrainAddress = this.section2terrain.get(sectionKey);
            if (terrainAddress != -1 && !this.terrainAreana.canReuse(terrainAddress, output.quads())) {
                this.section2terrain.remove(sectionKey);
                this.terrainAreana.free(terrainAddress);
                terrainAddress = -1;
            }
            if (terrainAddress == -1) {
                terrainAddress = this.terrainAreana.allocQuads(output.quads());
            }

            //Upstream 0304b9a: terrain arena full (fixed-size fallback buffer) -> drop the section instead of corrupting
            if (terrainAddress == (int) SegmentedManager.SIZE_LIMIT) {
                if (!loggedOutOfMemory) {
                    loggedOutOfMemory = true;
                    Nvidium.LOGGER.error("LeatherJacket terrain arena is out of memory, some sections will not render (lower the render distance or raise the geometry memory limit)");
                }
                deleteSection(sectionKey);
                return;
            }

            this.section2terrain.put(sectionKey, terrainAddress);

            long geometryUpload = terrainAreana.upload(uploadStream, terrainAddress);
            MemoryUtil.memCopy(MemoryUtil.memAddress(output.geometry().getDirectBuffer()), geometryUpload, output.geometry().getLength());
        }

        //Get the section id or allocate a new instance for it (after the terrain, so a failed allocation leaves no id)
        int sectionIdx = this.section2id.computeIfAbsent(
                sectionKey,
                key -> this.regionManager.allocateSection(ChunkSectionPos.unpackX(key), ChunkSectionPos.unpackY(key), ChunkSectionPos.unpackZ(key))
        );

        long metadata = regionManager.setSectionData(sectionIdx);
        boolean hideSectionBitSet = this.hiddenSectionKeys.contains(sectionKey);
        Vector3i min  = output.min();
        Vector3i size = output.size();

        //NOTE:TODO: The y encoded height position only has a range of like 6 bits max, that gives 18 bits free/spare for something
        // realistically it would only be 16 free bits cause ee but still thats 2 bytes free
        //bits 18->26 taken by section id (used for translucency sorting/rendering)
        int px = section.getChunkX()<<8 | size.x<<4 | min.x;
        //bits 26-27: Iris-mode solid/cutout split class (XhfpRepacker.SPLIT_*, always 0 on the vanilla path)
        int py = (section.getChunkY()&0x1FF)<<8 | size.y<<4 | min.y | (hideSectionBitSet?1<<17:0) | ((sectionIdx&0xFF)<<18)
                | ((output.splitClass()&3)<<26);
        int pz = section.getChunkZ()<<8 | size.z<<4 | min.z;
        int pw = terrainAddress;
        new Vector4i(px, py, pz, pw).getToAddress(metadata);
        metadata += 4*4;

        //Write the geometry offsets, packed into ints
        for (int i = 0; i < 4; i++) {
            int geo = Short.toUnsignedInt(output.offsets()[i*2])|(Short.toUnsignedInt(output.offsets()[i*2+1])<<16);
            MemoryUtil.memPutInt(metadata, geo);
            metadata += 4;
        }
    }

    public void setHideBit(int x, int y, int z, boolean hide) {
        long sectionKey = ChunkSectionPos.asLong(x, y, z);

        if (hide) {
            //Do a fast return if it was already hidden
            if (!this.hiddenSectionKeys.add(sectionKey)) {
                return;
            }
            if (this.geometryRemovedListener != null) {
                this.geometryRemovedListener.accept(sectionKey);
            }
        } else {
            //Do a fast return if the section was not hidden
            if (!this.hiddenSectionKeys.remove(sectionKey)) {
                return;
            }
        }

        int sectionId = this.section2id.get(sectionKey);
        //Only update the section if it is loaded
        if (sectionId != -1) {
            long metadata = this.regionManager.setSectionData(sectionId);
            MemoryUtil.memPutInt(metadata + 4, (MemoryUtil.memGetInt(metadata + 4)&~(1<<17))| (hide?1:0)<<17);
        }
    }

    public void deleteSection(RenderSection section) {
        deleteSection(ChunkSectionPos.asLong(section.getChunkX(), section.getChunkY(), section.getChunkZ()));
    }

    private void deleteSection(long sectionKey) {
        int sectionIdx = this.section2id.remove(sectionKey);
        int terrain = this.section2terrain.remove(sectionKey);
        if (terrain != -1) {
            this.terrainAreana.free(terrain);
        }
        if (sectionIdx != -1) {
            //Clear the segment
            this.regionManager.removeSection(sectionIdx);
        }
    }

    public void destroy() {
        this.regionManager.destroy();
        this.terrainAreana.delete();
    }

    public void commitChanges() {
        this.regionManager.commitChanges();
    }

    /** Nvidium section id of a section key ({@link ChunkSectionPos#asLong}), -1 if it has no resident geometry. */
    public int sectionIdOf(long sectionKey) {
        return this.section2id.get(sectionKey);
    }

    /** True if the section is hidden (NvidiumAPI), i.e. its geometry is never drawn. */
    public boolean isHiddenKey(long sectionKey) {
        return this.hiddenSectionKeys.contains(sectionKey);
    }

    public void setGeometryRemovedListener(java.util.function.LongConsumer listener) {
        this.geometryRemovedListener = listener;
    }

    public RegionManager getRegionManager() {
        return regionManager;
    }

    public void removeRegionById(int regionId) {
        if (!this.regionManager.regionExists(regionId)) return;
        long rk = this.regionManager.regionIdToKey(regionId);
        int X = ChunkSectionPos.unpackX(rk)<<3;
        int Y = ChunkSectionPos.unpackY(rk)<<2;
        int Z = ChunkSectionPos.unpackZ(rk)<<3;
        for (int x = X; x < X+8; x++) {
            for (int y = Y; y < Y+4; y++) {
                for (int z = Z; z < Z+8; z++) {
                    long key = ChunkSectionPos.asLong(x, y, z);
                    if (this.geometryRemovedListener != null && this.section2id.containsKey(key)) {
                        this.geometryRemovedListener.accept(key);
                    }
                    this.deleteSection(key);
                }
            }
        }
    }
}




