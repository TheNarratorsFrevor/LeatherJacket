package me.cortex.nvidium;

import me.cortex.nvidium.gl.RenderDevice;
import me.cortex.nvidium.iris.IrisTerrainPrograms;
import me.cortex.nvidium.managers.AsyncOcclusionTracker;
import me.cortex.nvidium.managers.SectionManager;
import me.cortex.nvidium.util.DownloadTaskStream;
import me.cortex.nvidium.sodiumCompat.IrisCheck;
import me.cortex.nvidium.sodiumCompat.LjCompactChunkVertex;
import me.cortex.nvidium.sodiumCompat.XhfpRepacker;
import me.cortex.nvidium.util.UploadingBufferStream;
import me.jellysquid.mods.sodium.client.SodiumClientMod;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import me.jellysquid.mods.sodium.client.render.chunk.RenderSection;
import me.jellysquid.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import me.jellysquid.mods.sodium.client.render.viewport.Viewport;
import net.minecraft.client.render.Camera;
import net.minecraft.client.texture.Sprite;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.lwjgl.opengl.GL11.glGetInteger;
import static org.lwjgl.opengl.GL11.glNewList;
import static org.lwjgl.opengl.NVXGPUMemoryInfo.GL_GPU_MEMORY_INFO_CURRENT_AVAILABLE_VIDMEM_NVX;

public class NvidiumWorldRenderer {
    private static final RenderDevice device = new RenderDevice();

    static {
        //Both paths upload into one terrain arena sized by this stride
        if (XhfpRepacker.DST_STRIDE != LjCompactChunkVertex.STRIDE) {
            throw new IllegalStateException("LeatherJacket: Iris-mode GPU vertex stride (" + XhfpRepacker.DST_STRIDE
                    + ") != vanilla stride (" + LjCompactChunkVertex.STRIDE + ")");
        }
    }

    private final UploadingBufferStream uploadStream;
    private final DownloadTaskStream downloadStream;

    private final SectionManager sectionManager;
    private final RenderPipeline renderPipeline;

    private final AsyncOcclusionTracker asyncChunkTracker;

    //Max memory that the gpu can use to store geometry in mb
    private long max_geometry_memory;
    private long last_sample_time;

    //Note: the reason that asyncChunkTracker is passed in as an already constructed object is cause of the amount of argmuents it takes to construct it
    public NvidiumWorldRenderer(AsyncOcclusionTracker asyncChunkTracker) {
        int frames = SodiumClientMod.options().advanced.cpuRenderAheadLimit+1;
        //32 mb upload buffer
        this.uploadStream = new UploadingBufferStream(device, 32000000);
        //8 mb download buffer
        this.downloadStream = new DownloadTaskStream(device, frames, 8000000);

        update_allowed_memory();
        //GPU record size: LJ's own 16 B vertex (never Sodium's CompactChunkVertex.STRIDE, which is 20 B since Sodium 0.5.7).
        // The Iris path repacks XHFP into the same 16 B record.
        this.sectionManager = new SectionManager(device, max_geometry_memory*1024*1024, uploadStream, LjCompactChunkVertex.STRIDE, this);
        this.renderPipeline = new RenderPipeline(device, uploadStream, downloadStream, sectionManager);


        this.asyncChunkTracker = asyncChunkTracker;
    }

    //TODO: cleanup this spagetti
    public void enqueueRegionSort(int regionId) {
        this.renderPipeline.enqueueRegionSort(regionId);
    }

    public void delete() {
        uploadStream.delete();
        downloadStream.delete();
        renderPipeline.delete();
        if (asyncChunkTracker != null) {
            asyncChunkTracker.delete();
        }

        sectionManager.destroy();

        if (IrisCheck.IRIS_LOADED) {
            try {
                IrisTerrainPrograms.deleteAll();
            } catch (Throwable t) {
                Nvidium.LOGGER.error("Failed to delete Iris terrain programs", t);
            }
        }
    }

    public void reloadShaders() {
        renderPipeline.reloadShaders();
        if (IrisCheck.IRIS_LOADED) {
            //The Iris programs bake in config-dependent defines (STATISTICS_*, ...), rebuild them lazily on next use
            try {
                IrisTerrainPrograms.deleteAll();
            } catch (Throwable t) {
                Nvidium.LOGGER.error("Failed to delete Iris terrain programs", t);
            }
        }
    }

    public void renderFrame(Viewport viewport, ChunkRenderMatrices matrices, double x, double y, double z) {
        renderPipeline.renderFrame(viewport, matrices, x, y, z);

        evictUntilUnderLimit();

        if (Nvidium.SUPPORTS_PERSISTENT_SPARSE_ADDRESSABLE_BUFFER && (System.currentTimeMillis() - last_sample_time) > 60000) {
            last_sample_time = System.currentTimeMillis();
            update_allowed_memory();
        }
    }

    /** Upstream a4df472/0304b9a: evict regions until terrain memory is 100 MB under the limit (bounded, never spins). */
    private void evictUntilUnderLimit() {
        for (int i = 0; i < 64 && sectionManager.terrainAreana.getUsedMB() > (max_geometry_memory - 100); i++) {
            if (!renderPipeline.removeARegion()) {
                break;
            }
        }
    }

    public int getAsyncBfsVisibilityCount() {
        return asyncChunkTracker != null ? asyncChunkTracker.getLastVisibilityCount() : -1;
    }

    public void renderTranslucent() {
        this.renderPipeline.renderTranslucent();
    }

    //Iris mode (IrisMode.isActive()) entry points, see RenderPipeline

    public void renderFrameIris(Viewport viewport, ChunkRenderMatrices matrices, TerrainRenderPass pass, double x, double y, double z) {
        renderPipeline.renderFrameIris(viewport, matrices, pass, x, y, z);

        evictUntilUnderLimit();

        if (Nvidium.SUPPORTS_PERSISTENT_SPARSE_ADDRESSABLE_BUFFER && (System.currentTimeMillis() - last_sample_time) > 60000) {
            last_sample_time = System.currentTimeMillis();
            update_allowed_memory();
        }
    }

    public void renderTranslucentIris(ChunkRenderMatrices matrices, TerrainRenderPass pass) {
        this.renderPipeline.renderTranslucentIris(matrices, pass);
    }

    public void renderShadowIris(Viewport shadowViewport, ChunkRenderMatrices matrices, TerrainRenderPass pass, boolean translucent, double x, double y, double z) {
        this.renderPipeline.renderShadowIris(shadowViewport, matrices, pass, translucent, x, y, z);
    }

    public void deleteSection(RenderSection section) {
        this.sectionManager.deleteSection(section);
    }

    public void uploadBuildResult(ChunkBuildOutput buildOutput) {
        this.sectionManager.uploadChunkBuildResult(buildOutput);
    }

    /** Sodium's section map (render thread only), for the opt-in shadow light-reach cull. */
    public void setSodiumSectionMap(it.unimi.dsi.fastutil.longs.Long2ReferenceMap<RenderSection> map) {
        this.renderPipeline.setSodiumSectionMap(map);
    }

    /** Sodium RenderSectionManager.updateSectionInfo HEAD (render thread); no-op unless the light-reach cull is live. */
    public void onSectionInfoUpdate(RenderSection render, me.jellysquid.mods.sodium.client.render.chunk.data.BuiltSectionInfo info) {
        this.renderPipeline.onSectionInfoUpdate(render, info);
    }

    public void addDebugInfo(ArrayList<String> debugInfo) {
        debugInfo.add("Using nvidium renderer: "+ Nvidium.MOD_VERSION);
        debugInfo.add("Memory limit: " + max_geometry_memory + " mb");
        debugInfo.add("Terrain Memory MB: " + sectionManager.terrainAreana.getAllocatedMB()+(Nvidium.SUPPORTS_PERSISTENT_SPARSE_ADDRESSABLE_BUFFER?"":" (fallback mode)"));
        debugInfo.add(String.format("Fragmentation: %.2f", sectionManager.terrainAreana.getFragmentation()*100));
        debugInfo.add("Regions: " + sectionManager.getRegionManager().regionCount() + "/" + sectionManager.getRegionManager().maxRegions());
        if (asyncChunkTracker != null) {
            debugInfo.add("Async BFS iteration time: " + asyncChunkTracker.getIterationTime());
            debugInfo.add("Build queue sizes: " + Arrays.toString(this.asyncChunkTracker.getBuildQueueSizes()));
        }
        renderPipeline.addDebugInfo(debugInfo);
    }


    private void update_allowed_memory() {
        if (Nvidium.config.automatic_memory) {
            max_geometry_memory = (glGetInteger(GL_GPU_MEMORY_INFO_CURRENT_AVAILABLE_VIDMEM_NVX) / 1024) + (sectionManager==null?0:sectionManager.terrainAreana.getMemoryUsed()/(1024*1024));
            max_geometry_memory -= 1024;//Minus 1gb of vram
            max_geometry_memory = Math.max(2048, max_geometry_memory);//Minimum 2 gb of vram
        } else {
            max_geometry_memory = Nvidium.config.max_geometry_memory;
        }
    }

    public void update(Camera camera, Viewport viewport, int frame, boolean spectator) {
        if (asyncChunkTracker != null) {
            asyncChunkTracker.update(viewport, camera, spectator);
        }
    }

    public int getAsyncFrameId() {
        if (asyncChunkTracker != null) {
            return asyncChunkTracker.getFrame();
        } else {
            return -1;
        }
    }

    public List<RenderSection> getSectionsWithEntities() {
        if (asyncChunkTracker != null) {
            return asyncChunkTracker.getLatestSectionsWithEntities();
        } else {
            return List.of();
        }
    }

    public SectionManager getSectionManager() {
        return sectionManager;
    }

    @Nullable
    public Sprite[] getAnimatedSpriteSet() {
        if (asyncChunkTracker != null) {
            return asyncChunkTracker.getVisibleAnimatedSprites();
        } else {
            return new Sprite[0];
        }
    }
}
