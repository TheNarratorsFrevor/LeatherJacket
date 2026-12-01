package me.cortex.nvidium;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import it.unimi.dsi.fastutil.ints.*;
import me.cortex.nvidium.config.StatisticsLoggingLevel;
import me.cortex.nvidium.config.TranslucencySortingLevel;
import me.cortex.nvidium.gl.RenderDevice;
import me.cortex.nvidium.gl.buffers.IDeviceMappedBuffer;
import me.cortex.nvidium.iris.IrisMode;
import me.cortex.nvidium.iris.IrisTerrainProgram;
import me.cortex.nvidium.iris.IrisTerrainPrograms;
import me.cortex.nvidium.managers.RegionVisibilityTracker;
import me.cortex.nvidium.managers.SectionManager;
import me.cortex.nvidium.renderers.*;
import me.cortex.nvidium.util.DownloadTaskStream;
import me.cortex.nvidium.util.NvProfiler;
import me.cortex.nvidium.util.TickableManager;
import me.cortex.nvidium.util.UploadingBufferStream;
import me.jellysquid.mods.sodium.client.SodiumClientMod;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import me.jellysquid.mods.sodium.client.render.viewport.Viewport;
import org.joml.*;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.system.MemoryUtil;

import java.lang.Math;
import java.util.BitSet;
import java.util.List;

import static me.cortex.nvidium.gl.buffers.PersistentSparseAddressableBuffer.alignUp;
import static org.lwjgl.opengl.ARBDirectStateAccess.glClearNamedBufferSubData;
import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL30C.GL_R8UI;
import static org.lwjgl.opengl.GL30C.GL_RED_INTEGER;
import static org.lwjgl.opengl.GL42.*;
import static org.lwjgl.opengl.GL43C.GL_SHADER_STORAGE_BARRIER_BIT;
import static org.lwjgl.opengl.NVRepresentativeFragmentTest.GL_REPRESENTATIVE_FRAGMENT_TEST_NV;
import static org.lwjgl.opengl.NVShaderBufferStore.GL_SHADER_GLOBAL_ACCESS_BARRIER_BIT_NV;
import static org.lwjgl.opengl.NVUniformBufferUnifiedMemory.GL_UNIFORM_BUFFER_ADDRESS_NV;
import static org.lwjgl.opengl.NVUniformBufferUnifiedMemory.GL_UNIFORM_BUFFER_UNIFIED_NV;
import static org.lwjgl.opengl.NVVertexBufferUnifiedMemory.*;


//TODO: extract out sectionManager, uploadStream, downloadStream and other funky things to an auxiliary parent NvidiumWorldRenderer class
public class RenderPipeline {
    public static final int GL_DRAW_INDIRECT_UNIFIED_NV = 0x8F40;
    public static final int GL_DRAW_INDIRECT_ADDRESS_NV = 0x8F41;

    private final RenderDevice device;
    private final UploadingBufferStream uploadStream;
    private final DownloadTaskStream downloadStream;

    private final SectionManager sectionManager;

    public final RegionVisibilityTracker regionVisibilityTracking;

    private PrimaryTerrainRasterizer terrainRasterizer;
    private RegionRasterizer regionRasterizer;
    private SectionRasterizer sectionRasterizer;
    private TemporalTerrainRasterizer temporalRasterizer;
    private TranslucentTerrainRasterizer translucencyTerrainRasterizer;
    private SortRegionSectionPhase regionSectionSorter;

    //Iris mode only (lazily created, never touched on the vanilla path)
    private IrisTerrainRasterizer irisTerrainRasterizer;
    private ShadowPass shadowPass;
    private ShadowOcclusion shadowOcclusion;//opt-in shadow_occlusion_cull; created lazily, frees itself when off
    private ShadowLightReach shadowLightReach;//opt-in shadow_light_reach_cull; exists (thread + buffer) only while on
    private boolean shadowLightReachFailed;
    private it.unimi.dsi.fastutil.longs.Long2ReferenceMap<me.jellysquid.mods.sodium.client.render.chunk.RenderSection> sodiumSections;

    private final IDeviceMappedBuffer sceneUniform;
    static final int SCENE_SIZE = (int) alignUp(4*4*4+4*4+4*4+4+4*4+4*4+8*7+3*4+3+4, 2);

    private final IDeviceMappedBuffer regionVisibility;
    private final IDeviceMappedBuffer sectionVisibility;
    private final IDeviceMappedBuffer terrainCommandBuffer;
    private final IDeviceMappedBuffer translucencyCommandBuffer;
    private final IDeviceMappedBuffer regionSortingList;
    private final IDeviceMappedBuffer statisticsBuffer;

    private final BitSet regionVisibilityTracker;

    //Set of regions that need to be sorted
    private final IntSet regionsToSort = new IntOpenHashSet();

    private static final class Statistics {
        public int frustumCount;
        public int regionCount;
        public int sectionCount;
        public int quadCount;
    }

    private final Statistics stats;

    public RenderPipeline(RenderDevice device, UploadingBufferStream uploadStream, DownloadTaskStream downloadStream, SectionManager sectionManager) {
        this.device = device;
        this.uploadStream = uploadStream;
        this.downloadStream = downloadStream;
        this.sectionManager = sectionManager;

        terrainRasterizer = new PrimaryTerrainRasterizer();
        regionRasterizer = new RegionRasterizer();
        sectionRasterizer = new SectionRasterizer();
        temporalRasterizer = new TemporalTerrainRasterizer();
        translucencyTerrainRasterizer = new TranslucentTerrainRasterizer();
        regionSectionSorter = new SortRegionSectionPhase();

        int maxRegions = sectionManager.getRegionManager().maxRegions();

        sceneUniform = device.createDeviceOnlyMappedBuffer(SCENE_SIZE + maxRegions*2L);
        regionVisibility = device.createDeviceOnlyMappedBuffer(maxRegions);
        sectionVisibility = device.createDeviceOnlyMappedBuffer(maxRegions * 256L);
        terrainCommandBuffer = device.createDeviceOnlyMappedBuffer(maxRegions*8L);
        translucencyCommandBuffer = device.createDeviceOnlyMappedBuffer(maxRegions*8L);
        regionSortingList = device.createDeviceOnlyMappedBuffer(maxRegions*2L);

        regionVisibilityTracker = new BitSet(maxRegions);
        regionVisibilityTracking = new RegionVisibilityTracker(downloadStream, maxRegions);

        statisticsBuffer = device.createDeviceOnlyMappedBuffer(4*4);
        stats = new Statistics();
    }

    private int prevRegionCount;
    private int frameId;

    //ISSUE TODO: regions that where in frustum but are now out of frustum must have the visibility data cleared
    // this is due to funny issue of pain where the section was "visible" last frame cause it didnt get ticked
    public void renderFrame(Viewport frustum, ChunkRenderMatrices crm, double px, double py, double pz) {//NOTE: can use any of the command list rendering commands to basicly draw X indirects using the same shader, thus allowing for terrain to be rendered very efficently
        if (!NvProfiler.ENABLED) {
            renderFrame0(frustum, crm, px, py, pz, null, null);
            return;
        }
        NvProfiler.mark(NvProfiler.MAIN_ENTER);
        try {
            renderFrame0(frustum, crm, px, py, pz, null, null);
        } finally {
            NvProfiler.mark(NvProfiler.MAIN_EXIT);
        }
    }

    /**
     * Iris-mode main (gbuffer) opaque pass: identical CPU work, uploads, occlusion, temporal and sorting as
     * renderFrame, but the terrain draws use the Iris pack program (synthesis §2.1). If no program is available
     * (transient / blacklisted) the terrain draws are skipped while uploads and visibility still run.
     */
    public void renderFrameIris(Viewport frustum, ChunkRenderMatrices crm, TerrainRenderPass pass, double px, double py, double pz) {
        if (!NvProfiler.ENABLED) {
            renderFrameIris0(frustum, crm, pass, px, py, pz);
            return;
        }
        NvProfiler.mark(NvProfiler.MAIN_ENTER);
        try {
            renderFrameIris0(frustum, crm, pass, px, py, pz);
        } finally {
            NvProfiler.mark(NvProfiler.MAIN_EXIT);
        }
    }

    private void renderFrameIris0(Viewport frustum, ChunkRenderMatrices crm, TerrainRenderPass pass, double px, double py, double pz) {
        IrisGlState.drainErrors();
        IrisTerrainProgram opaque = IrisTerrainRasterizer.resolve(IrisTerrainRasterizer.Kind.OPAQUE);
        if (opaque == null && IrisTerrainRasterizer.isCurrentBlacklisted()) {
            //Pack is (now) unsupported; the reload to Sodium+Iris runs before the next frame. Draw nothing until then.
            return;
        }
        renderFrame0(frustum, crm, px, py, pz, pass, opaque);
    }

    private IrisTerrainRasterizer irisRasterizer() {
        if (irisTerrainRasterizer == null) {
            irisTerrainRasterizer = new IrisTerrainRasterizer();
        }
        return irisTerrainRasterizer;
    }

    //irisPass != null <=> Iris mode. irisOpaque may be null in Iris mode (terrain draws skipped)
    private void renderFrame0(Viewport frustum, ChunkRenderMatrices crm, double px, double py, double pz, TerrainRenderPass irisPass, IrisTerrainProgram irisOpaque) {
        final boolean iris = irisPass != null;

        if (sectionManager.getRegionManager().regionCount() == 0) return;//Dont render anything if there is nothing to render
        Vector3i blockPos = new Vector3i(((int)Math.floor(px)), ((int)Math.floor(py)), ((int)Math.floor(pz)));
        Vector3i chunkPos = new Vector3i(blockPos.x>>4,blockPos.y>>4,blockPos.z>>4);
        //  /tp @p 0.0 -1.62 0.0 0 0
        //Clear the first gl error, not our fault. Vanilla mode needs it (the pre-draw check below throws); in Iris mode
        // renderFrameIris already drained the error queue just before (when this pass is checked), so this only runs
        // when IrisGlState decided this pass is checked (debug_gl_errors on, or the periodic heartbeat window); each
        // glGetError is a driver sync point with NVIDIA threaded optimization
        // Vanilla mode drains the whole queue: in Iris mode most passes skip the drain (heartbeat), so errors raised by
        // other code can still be queued when the renderer switches back to vanilla without a reload.
        if (!iris) {
            IrisGlState.drainErrorsNow();
        } else if (IrisGlState.checksActive()) {
            glGetError();
        }
        int err;

        int visibleRegions = 0;

        long queryAddr = 0;
        var rm = sectionManager.getRegionManager();
        short[] regionMap;
        //Enqueue all the visible regions
        {

            //The region data indicies is located at the end of the sceneUniform
            IntSortedSet regions = new IntAVLTreeSet();
            final int keepDistance = Nvidium.config.effectiveRegionKeepDistance();//region_keep_distance, forced to 32 in Iris mode
            for (int i = 0; i < rm.maxRegionIndex(); i++) {
                if (!rm.regionExists(i)) continue;
                if ((keepDistance != 256 && keepDistance != 32) && !rm.withinSquare(keepDistance+4, i, chunkPos.x, chunkPos.y, chunkPos.z)) {
                    removeRegion(i);
                    continue;
                }
                //TODO: fog culling/region removal cause with bobby the removal distance is huge and people run out of vram very fast


                if (rm.isRegionVisible(frustum, i)) {
                    //Note, its sorted like this because of overdraw, also the translucency command buffer is written to
                    // in a reverse order to this in the section_raster/task.glsl shader
                    regions.add(((rm.distance(i, chunkPos.x, chunkPos.y, chunkPos.z))<<16)|i);
                    visibleRegions++;
                    regionVisibilityTracker.set(i);

                    if (rm.isRegionInACameraAxis(i, px, py, pz)) {
                        regionsToSort.add(i);
                    }

                } else {
                    if (regionVisibilityTracker.get(i)) {//Going from visible to non visible
                        //Clear the visibility bits
                        if (Nvidium.config.enable_temporal_coherence) {
                            glClearNamedBufferSubData(sectionVisibility.getId(), GL_R8UI, (long) i << 8, 255, GL_RED_INTEGER, GL_UNSIGNED_BYTE, new int[]{0});
                        }
                    }
                    regionVisibilityTracker.clear(i);
                }

            }

            regionMap = new short[regions.size()];
            if (visibleRegions == 0) return;
            long addr = uploadStream.upload(sceneUniform, SCENE_SIZE, visibleRegions*2);
            queryAddr = addr;//This is ungodly hacky
            int j = 0;
            for (int i : regions) {
                regionMap[j] = (short) i;
                MemoryUtil.memPutShort(addr+((long) j <<1), (short) i);
                j++;
            }

            if (Nvidium.config.statistics_level != StatisticsLoggingLevel.NONE) {
                stats.frustumCount = regions.size();
            }
        }
        if (NvProfiler.ENABLED) {
            NvProfiler.mark(NvProfiler.MAIN_LOOP);
            NvProfiler.counter(NvProfiler.C_MAIN_REGIONS, visibleRegions);
            NvProfiler.counter(NvProfiler.C_REGIONS_TOTAL, rm.regionCount());
        }

        {
            //TODO: maybe segment the uniform buffer into 2 parts, always updating and static where static holds pointers
            Vector3f delta = new Vector3f((float) (px-(chunkPos.x<<4)), (float) (py-(chunkPos.y<<4)), (float) (pz-(chunkPos.z<<4)));
            delta.negate();
            long addr = uploadStream.upload(sceneUniform, 0, SCENE_SIZE);
            var mvp =new Matrix4f(crm.projection())
                    .mul(crm.modelView())
                    .translate(delta)//Translate the subchunk position
                    .getToAddress(addr);
            addr += 4*4*4;
            //Chunk the camera is in; w = flags (see occlusion/scene.glsl): bit0 Iris pack disabled frustum culling,
            // bit1 Sodium's "block face culling" option is off (upstream 94508e3)
            int sceneFlags = (iris && irisNoFrustumCull() ? 1 : 0)
                    | (SodiumClientMod.options().performance.useBlockFaceCulling ? 0 : 2);
            new Vector4i(chunkPos.x, chunkPos.y, chunkPos.z, sceneFlags).getToAddress(addr);
            addr += 16;
            new Vector4f(delta,0).getToAddress(addr);//Subchunk offset (note, delta is already negated)
            addr += 16;
            new Vector4f(RenderSystem.getShaderFogColor()).getToAddress(addr);
            addr += 16;
            MemoryUtil.memPutLong(addr, sceneUniform.getDeviceAddress() + SCENE_SIZE);//Put in the location of the region indexs
            addr += 8;
            MemoryUtil.memPutLong(addr, sectionManager.getRegionManager().getRegionBufferAddress());
            addr += 8;
            MemoryUtil.memPutLong(addr, sectionManager.getRegionManager().getSectionBufferAddress());
            addr += 8;
            MemoryUtil.memPutLong(addr, regionVisibility.getDeviceAddress());
            addr += 8;
            MemoryUtil.memPutLong(addr, sectionVisibility.getDeviceAddress());
            addr += 8;
            MemoryUtil.memPutLong(addr, terrainCommandBuffer.getDeviceAddress());
            addr += 8;
            MemoryUtil.memPutLong(addr, translucencyCommandBuffer.getDeviceAddress());
            addr += 8;
            MemoryUtil.memPutLong(addr, regionSortingList.getDeviceAddress());
            addr += 8;
            MemoryUtil.memPutLong(addr, sectionManager.terrainAreana.buffer.getDeviceAddress());
            addr += 8;
            MemoryUtil.memPutLong(addr, statisticsBuffer == null?0:statisticsBuffer.getDeviceAddress());//Logging buffer
            addr += 8;
            MemoryUtil.memPutFloat(addr, RenderSystem.getShaderFogStart());//FogStart
            addr += 4;
            MemoryUtil.memPutFloat(addr, RenderSystem.getShaderFogEnd());//FogEnd
            addr += 4;
            MemoryUtil.memPutInt(addr, RenderSystem.getShaderFogShape().getId());//IsSphericalFog
            addr += 4;
            MemoryUtil.memPutShort(addr, (short) visibleRegions);
            addr += 2;
            MemoryUtil.memPutByte(addr, (byte) (frameId++));
        }

        if (Nvidium.config.effectiveTranslucencySorting() == TranslucencySortingLevel.NONE) {
            regionsToSort.clear();
        }

        int regionSortSize = this.regionsToSort.size();

        if (regionSortSize != 0){
            long regionSortUpload = uploadStream.upload(regionSortingList, 0, regionSortSize * 2);
            for (int region : regionsToSort) {
                MemoryUtil.memPutShort(regionSortUpload, (short) region);
                regionSortUpload += 2;
            }
            regionsToSort.clear();
        }

        sectionManager.commitChanges();//Commit all uploads done to the terrain and meta data
        uploadStream.commit();

        TickableManager.TickAll();
        if (NvProfiler.ENABLED) NvProfiler.mark(NvProfiler.MAIN_COMMITTED);

        if (iris) {
            IrisGlState.checkErrorsLogOnce("renderFrame/pre-draw");
        } else if ((err = glGetError()) != 0) {
            throw new IllegalStateException("GLERROR: "+err);
        }

        //Iris mode: all Iris setup (FB bind, pass.startDrawing, program, uniforms) happens BEFORE the NV client states
        // are enabled, and the GL state it established is snapshotted so Nvidium's raw GL calls can be undone before end()
        boolean irisBegan = false;
        IrisGlState irisState = null;
        if (iris) {
            if (irisOpaque != null) {
                irisBegan = IrisTerrainRasterizer.begin(irisOpaque, crm, irisPass);
                if (!irisBegan) {
                    //begin() failed and blacklisted the pack (it already undid itself); skip occlusion/draws this frame
                    return;
                }
            }
            irisState = IrisGlState.capture();
        }
        if (NvProfiler.ENABLED) NvProfiler.mark(NvProfiler.MAIN_BEGAN);//after capture: no GL query before it
        try {

        glEnableClientState(GL_UNIFORM_BUFFER_UNIFIED_NV);
        glEnableClientState(GL_VERTEX_ATTRIB_ARRAY_UNIFIED_NV);
        glEnableClientState(GL_ELEMENT_ARRAY_UNIFIED_NV);
        glEnableClientState(GL_DRAW_INDIRECT_UNIFIED_NV);
        //Bind the uniform, it doesnt get wiped between shader changes
        glBufferAddressRangeNV(GL_UNIFORM_BUFFER_ADDRESS_NV, 0, sceneUniform.getDeviceAddress(), SCENE_SIZE);
        if (NvProfiler.ENABLED) NvProfiler.mark(NvProfiler.MAIN_DRAW_BEGIN);
        final boolean abSkipMain = NvProfiler.ENABLED && NvProfiler.abSkipMainTerrain;

        if (prevRegionCount != 0) {
            glEnable(GL_DEPTH_TEST);
            if (abSkipMain) {
                //profiler A/B: no terrain draw, occlusion below still runs
            } else if (iris) {
                if (irisBegan) {
                    irisRasterizer().raster(irisOpaque, IrisTerrainProgram.MODE_PRIMARY, prevRegionCount, terrainCommandBuffer.getDeviceAddress());
                }
            } else {
                terrainRasterizer.raster(prevRegionCount, terrainCommandBuffer.getDeviceAddress());
            }
            //Probably redundant (plan2 §2.2): the next consumer is the region raster's fixed-function depth test, which GL
            // already orders after the primary draw. Kept by default; -Dnvidium.ab.skipBarrier (profiler only) drops it
            if (!(NvProfiler.ENABLED && NvProfiler.abSkipBarrier)) {
                glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT);
            }
        }
        if (NvProfiler.ENABLED) NvProfiler.mark(NvProfiler.MAIN_PRIMARY);

        //NOTE: For GL_REPRESENTATIVE_FRAGMENT_TEST_NV to work, depth testing must be disabled, or depthMask = false
        glEnable(GL_DEPTH_TEST);
        glDepthFunc(GL_LEQUAL);
        glDepthMask(false);
        glColorMask(false, false, false, false);
        glEnable(GL_REPRESENTATIVE_FRAGMENT_TEST_NV);
        regionRasterizer.raster(visibleRegions);
        if (NvProfiler.ENABLED) NvProfiler.mark(NvProfiler.MAIN_OCC_REGION);

        //glMemoryBarrier(GL_SHADER_GLOBAL_ACCESS_BARRIER_BIT_NV);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);

        //glColorMask(true, true, true, true);
        sectionRasterizer.raster(visibleRegions);
        if (NvProfiler.ENABLED) NvProfiler.mark(NvProfiler.MAIN_OCC_SECTION);
        glDisable(GL_REPRESENTATIVE_FRAGMENT_TEST_NV);
        glDepthMask(true);
        glColorMask(true, true, true, true);

        //glMemoryBarrier(GL_SHADER_GLOBAL_ACCESS_BARRIER_BIT_NV);
        //One barrier for both consumers: the SSBO writes of the section raster feed the temporal pass (command buffer
        // read as indirect commands) and the visibility tracking below
        final boolean temporal = Nvidium.config.enable_temporal_coherence;
        glMemoryBarrier(temporal ? (GL_SHADER_STORAGE_BARRIER_BIT | GL_COMMAND_BARRIER_BIT) : GL_SHADER_STORAGE_BARRIER_BIT);

        prevRegionCount = visibleRegions;

        //Do temporal rasterization
        if (temporal) {
            if (abSkipMain) {
                //profiler A/B: no terrain draw
            } else if (iris) {
                if (irisBegan) {
                    //The occlusion passes bound Nvidium's own programs, rebind the Iris program (uniform state persists per program)
                    irisOpaque.rebind();
                    irisRasterizer().raster(irisOpaque, IrisTerrainProgram.MODE_TEMPORAL, visibleRegions, terrainCommandBuffer.getDeviceAddress());
                }
            } else {
                temporalRasterizer.raster(visibleRegions, terrainCommandBuffer.getDeviceAddress());
            }
        }
        if (NvProfiler.ENABLED) NvProfiler.mark(NvProfiler.MAIN_TEMPORAL);

        //Download statistics
        if (Nvidium.config.statistics_level.ordinal() > StatisticsLoggingLevel.FRUSTUM.ordinal()){
            downloadStream.download(statisticsBuffer, 0, 4*4, (addr)-> {
                stats.regionCount = MemoryUtil.memGetInt(addr);
                stats.sectionCount = MemoryUtil.memGetInt(addr+4);
                stats.quadCount = MemoryUtil.memGetInt(addr+8);
            });
        }

        {//Do proper visibility tracking
            glDepthMask(false);
            glColorMask(false, false, false, false);
            glEnable(GL_REPRESENTATIVE_FRAGMENT_TEST_NV);

            regionVisibilityTracking.computeVisibility(visibleRegions, regionVisibility, regionMap);

            glDisable(GL_REPRESENTATIVE_FRAGMENT_TEST_NV);
            glDepthMask(true);
            glColorMask(true, true, true, true);
        }
        if (NvProfiler.ENABLED) NvProfiler.mark(NvProfiler.MAIN_VIS);


        if (regionSortSize != 0) {
            glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
            regionSectionSorter.dispatch(regionSortSize);
            glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
        }
        if (NvProfiler.ENABLED) NvProfiler.mark(NvProfiler.MAIN_DRAW_END);

        glDisableClientState(GL_UNIFORM_BUFFER_UNIFIED_NV);
        glDisableClientState(GL_VERTEX_ATTRIB_ARRAY_UNIFIED_NV);
        glDisableClientState(GL_ELEMENT_ARRAY_UNIFIED_NV);
        glDisableClientState(GL_DRAW_INDIRECT_UNIFIED_NV);
        glDepthFunc(GL11C.GL_LEQUAL);
        glDisable(GL_DEPTH_TEST);
        if (!iris) {
            //Vanilla path: LJ binds its programs raw; leave program 0 through GlStateManager so state trackers
            // (Flywheel/Colorwheel, vanilla) agree with the real GL state. The Iris path restores its snapshot instead.
            GlStateManager._glUseProgram(0);
        }

        } finally {
            if (iris) {
                //Runs on both the normal and the exceptional path: NV states off, GL back in sync with GlStateManager, then end()
                IrisGlState.disableNvClientStates();
                irisState.restore();
                if (irisBegan) {
                    IrisTerrainRasterizer.end(irisOpaque, irisPass);
                }
            }
        }

        if (iris) {
            IrisGlState.checkErrorsLogOnce("renderFrame/post-draw");
        } else if ((err = glGetError()) != 0) {
            throw new IllegalStateException("GLERROR: "+err);
        }

        if (Nvidium.config.statistics_level.ordinal() > StatisticsLoggingLevel.FRUSTUM.ordinal()) {
            //glMemoryBarrier(GL_ALL_BARRIER_BITS);
            //Stupid bloody nvidia not following spec forcing me to use a upload stream
            long upload = this.uploadStream.upload(statisticsBuffer, 0, 4*4);
            MemoryUtil.memSet(upload, 0, 4*4);
            //glClearNamedBufferSubData(statisticsBuffer.getId(), GL_R32UI, 0, 4 * 4, GL_RED_INTEGER, GL_UNSIGNED_INT, new int[]{0});
        }
    }

    private boolean lastNoFrustumCull;

    /**
     * plan2 §1.5 / port-plan I7: the pack set {@code frustum.culling=false} or (Iris 1.7+) {@code occlusion.culling=false} (Iris then culls nothing on the CPU side, so the region
     * frustum test already passes everything). Nvidium's region/section box raster is itself an implicit frustum and
     * occlusion test on uncurved boxes, so terrain a pack bends into view (world curvature) would vanish; with this set
     * the occlusion shaders mark every non-empty section of every listed region visible. Costs the occlusion cull's
     * savings, only for such packs. Only called in Iris mode.
     */
    private boolean irisNoFrustumCull() {
        boolean v = me.cortex.nvidium.iris.IrisCompat.shouldDisableTerrainGpuCulling();
        if (v != lastNoFrustumCull) {
            lastNoFrustumCull = v;
            Nvidium.LOGGER.info(v
                    ? "[Nvidium/Iris] Shaderpack disables frustum or occlusion culling (frustum.culling=false / occlusion.culling=false); GPU culling of main terrain is off for it"
                    : "[Nvidium/Iris] Shaderpack frustum/occlusion culling back on; main terrain GPU culling restored");
        }
        return v;
    }

    void enqueueRegionSort(int regionId) {
        this.regionsToSort.add(regionId);
    }

    //TODO: refactor to different location
    private void removeRegion(int id) {
        sectionManager.removeRegionById(id);
        regionVisibilityTracking.resetRegion(id);
    }

    //TODO: refactor out of the render pipeline along with regionVisibilityTracking and removeRegion and statistics
    /** Evicts the least-seen region; false if no region is eligible yet. */
    public boolean removeARegion() {
        int id = regionVisibilityTracking.findMostLikelyLeastSeenRegion(sectionManager.getRegionManager().maxRegionIndex());
        if (id < 0) {
            //No region has enough visibility history yet (e.g. right after joining/teleporting); try again next frame
            return false;
        }
        removeRegion(id);
        return true;
    }

    /*
    private void setRegionVisible(long rid) {
        glClearNamedBufferSubData(regionVisibility.getId(), GL_R8UI, rid, 1, GL_RED_INTEGER, GL_UNSIGNED_BYTE, new int[]{(byte)(1)});
    }*/

    //Translucency is rendered in a very cursed and incorrect way
    // it hijacks the unassigned indirect command dispatch and uses that to dispatch the translucent chunks as well
    public void renderTranslucent() {
        if (!NvProfiler.ENABLED) {
            renderTranslucent0();
            return;
        }
        NvProfiler.mark(NvProfiler.TR_ENTER);
        try {
            renderTranslucent0();
        } finally {
            NvProfiler.mark(NvProfiler.TR_EXIT);
        }
    }

    private void renderTranslucent0() {
        glEnableClientState(GL_UNIFORM_BUFFER_UNIFIED_NV);
        glEnableClientState(GL_VERTEX_ATTRIB_ARRAY_UNIFIED_NV);
        glEnableClientState(GL_ELEMENT_ARRAY_UNIFIED_NV);
        glEnableClientState(GL_DRAW_INDIRECT_UNIFIED_NV);
        //Need to rebind the uniform since it might have been wiped
        glBufferAddressRangeNV(GL_UNIFORM_BUFFER_ADDRESS_NV, 0, sceneUniform.getDeviceAddress(), SCENE_SIZE);

        //Translucency sorting
        {
            glEnable(GL_DEPTH_TEST);
            RenderSystem.enableBlend();
            RenderSystem.blendFuncSeparate(GlStateManager.SrcFactor.SRC_ALPHA, GlStateManager.DstFactor.ONE_MINUS_SRC_ALPHA, GlStateManager.SrcFactor.ONE, GlStateManager.DstFactor.ONE_MINUS_SRC_ALPHA);
            if (NvProfiler.ENABLED) NvProfiler.mark(NvProfiler.TR_DRAW_BEGIN);
            if (!(NvProfiler.ENABLED && NvProfiler.abSkipTranslucent)) {
                translucencyTerrainRasterizer.raster(prevRegionCount, translucencyCommandBuffer.getDeviceAddress());
            }
            if (NvProfiler.ENABLED) NvProfiler.mark(NvProfiler.TR_DRAW_END);
            RenderSystem.disableBlend();
            RenderSystem.defaultBlendFunc();
            glDisable(GL_DEPTH_TEST);
        }

        glDisableClientState(GL_UNIFORM_BUFFER_UNIFIED_NV);
        glDisableClientState(GL_VERTEX_ATTRIB_ARRAY_UNIFIED_NV);
        glDisableClientState(GL_ELEMENT_ARRAY_UNIFIED_NV);
        glDisableClientState(GL_DRAW_INDIRECT_UNIFIED_NV);
        GlStateManager._glUseProgram(0);//see renderFrame0
    }

    /**
     * Iris-mode translucent pass (synthesis §2.2): Iris translucent program + framebuffer, blending set up by
     * pass.startDrawing() and the Iris blend override inside begin(); Nvidium's own blendFunc is NOT used.
     */
    public void renderTranslucentIris(ChunkRenderMatrices crm, TerrainRenderPass pass) {
        if (!NvProfiler.ENABLED) {
            renderTranslucentIris0(crm, pass);
            return;
        }
        NvProfiler.mark(NvProfiler.TR_ENTER);
        try {
            renderTranslucentIris0(crm, pass);
        } finally {
            NvProfiler.mark(NvProfiler.TR_EXIT);
        }
    }

    private void renderTranslucentIris0(ChunkRenderMatrices crm, TerrainRenderPass pass) {
        IrisGlState.drainErrors();
        if (prevRegionCount == 0) return;
        //profiler A/B: behave exactly like the existing "no program" path (no begin/end at all)
        if (NvProfiler.ENABLED && NvProfiler.abSkipTranslucent) return;
        IrisTerrainProgram program = IrisTerrainRasterizer.resolve(IrisTerrainRasterizer.Kind.TRANSLUCENT);
        if (program == null) return;
        if (!IrisTerrainRasterizer.begin(program, crm, pass)) return;
        IrisGlState state = IrisGlState.capture();
        if (NvProfiler.ENABLED) NvProfiler.mark(NvProfiler.TR_BEGAN);
        try {
            glEnableClientState(GL_UNIFORM_BUFFER_UNIFIED_NV);
            glEnableClientState(GL_VERTEX_ATTRIB_ARRAY_UNIFIED_NV);
            glEnableClientState(GL_ELEMENT_ARRAY_UNIFIED_NV);
            glEnableClientState(GL_DRAW_INDIRECT_UNIFIED_NV);
            //Need to rebind the uniform since it might have been wiped (or replaced by the shadow scene)
            glBufferAddressRangeNV(GL_UNIFORM_BUFFER_ADDRESS_NV, 0, sceneUniform.getDeviceAddress(), SCENE_SIZE);
            glEnable(GL_DEPTH_TEST);
            if (NvProfiler.ENABLED) NvProfiler.mark(NvProfiler.TR_DRAW_BEGIN);
            irisRasterizer().raster(program, IrisTerrainProgram.MODE_PRIMARY, prevRegionCount, translucencyCommandBuffer.getDeviceAddress());
            if (NvProfiler.ENABLED) NvProfiler.mark(NvProfiler.TR_DRAW_END);
        } finally {
            IrisGlState.disableNvClientStates();
            state.restore();
            IrisTerrainRasterizer.end(program, pass);
        }
        IrisGlState.checkErrorsLogOnce("renderTranslucentIris");
    }

    /**
     * Iris shadow pass (synthesis §3), called for the SOLID (translucent=false) and TRANSLUCENT (translucent=true)
     * shadow renderLayer calls. Uses a private scene UBO + command list (ShadowPass); never touches main-camera state.
     */
    public void renderShadowIris(Viewport shadowViewport, ChunkRenderMatrices crm, TerrainRenderPass pass, boolean translucent, double px, double py, double pz) {
        if (!NvProfiler.ENABLED) {
            renderShadowIris0(shadowViewport, crm, pass, translucent, px, py, pz);
            return;
        }
        NvProfiler.shadowMark(NvProfiler.SH_OP_ENTER, translucent);
        try {
            renderShadowIris0(shadowViewport, crm, pass, translucent, px, py, pz);
        } finally {
            if (!translucent && shadowPass != null) {
                shadowPass.afterOpaqueShadowDraw();//fences this frame's shadow section counter slot (profile only)
            }
            NvProfiler.shadowMark(NvProfiler.SH_OP_EXIT, translucent);
        }
    }

    private void renderShadowIris0(Viewport shadowViewport, ChunkRenderMatrices crm, TerrainRenderPass pass, boolean translucent, double px, double py, double pz) {
        IrisGlState.drainErrors();
        if (shadowViewport == null) return;
        var rm = sectionManager.getRegionManager();
        if (rm.regionCount() == 0) return;

        IrisTerrainProgram program = IrisTerrainRasterizer.resolve(translucent ? IrisTerrainRasterizer.Kind.SHADOW_TRANSLUCENT : IrisTerrainRasterizer.Kind.SHADOW_OPAQUE);
        if (program == null) return;

        //The shadow pass runs after this frame's chunk uploads were queued (main setupTerrain) but before the main
        // renderFrame commits them. Freed terrain allocations are decommitted immediately on the CPU side, so the GPU
        // region/section metadata from last frame may point at decommitted or reused geometry. Committing the pending
        // metadata + upload copies here keeps CPU and GPU state consistent. This is the same work renderFrame would do
        // later this frame (it is idempotent); no frame/tick/sort/visibility state is touched.
        sectionManager.commitChanges();
        uploadStream.commit();
        if (NvProfiler.ENABLED) NvProfiler.shadowMark(NvProfiler.SH_OP_COMMITTED, translucent);

        if (shadowPass == null) {
            shadowPass = new ShadowPass(SCENE_SIZE, rm.maxRegions());
        }
        if (!translucent) {
            shadowPass.beginShadowFrame();//the frame cache only serves the translucent call of the same shadow frame
        }
        int commandCount = shadowPass.prepare(rm, shadowViewport, crm, px, py, pz, shadowLightReachForFrame(), new ShadowPass.MainSceneRefs(
                rm.getRegionBufferAddress(),
                rm.getSectionBufferAddress(),
                regionVisibility.getDeviceAddress(),
                sectionVisibility.getDeviceAddress(),
                regionSortingList.getDeviceAddress(),
                sectionManager.terrainAreana.buffer.getDeviceAddress(),
                statisticsBuffer == null ? 0 : statisticsBuffer.getDeviceAddress(),
                frameId - 1), shadowOcclusionVisibility(rm.maxRegions()));
        if (NvProfiler.ENABLED) {
            NvProfiler.shadowMark(NvProfiler.SH_OP_PREPARED, translucent);
            NvProfiler.counter(translucent ? NvProfiler.C_SH_TR_CMDS : NvProfiler.C_SH_OP_CMDS, commandCount);
            //profiler A/B: behave exactly like the existing "nothing to draw" path (no begin/end at all)
            if (NvProfiler.abSkipShadowTerrain) return;
        }
        if (commandCount == 0) return;

        //Opt-in shadow occlusion (cull flag bit4): opaque call only, before the Iris program's begin() (profiler: part of
        // the PREPARED -> BEGAN segment); the translucent call of the same shadow frame reuses the result through the
        // frame cache. Leaves the GL state as it found it; never throws.
        if (!translucent && shadowOcclusion != null && Nvidium.config.shadow_occlusion_cull) {
            shadowOcclusion.run(shadowPass, commandCount, crm);
        }

        if (!IrisTerrainRasterizer.begin(program, crm, pass)) return;
        IrisGlState state = IrisGlState.capture();
        if (NvProfiler.ENABLED) NvProfiler.shadowMark(NvProfiler.SH_OP_BEGAN, translucent);
        try {
            glEnableClientState(GL_UNIFORM_BUFFER_UNIFIED_NV);
            glEnableClientState(GL_VERTEX_ATTRIB_ARRAY_UNIFIED_NV);
            glEnableClientState(GL_ELEMENT_ARRAY_UNIFIED_NV);
            glEnableClientState(GL_DRAW_INDIRECT_UNIFIED_NV);
            glBufferAddressRangeNV(GL_UNIFORM_BUFFER_ADDRESS_NV, 0, shadowPass.sceneAddress(), SCENE_SIZE);
            if (NvProfiler.ENABLED) NvProfiler.shadowMark(NvProfiler.SH_OP_DRAW_BEGIN, translucent);
            //SHADOW_OPAQUE: shadow-solid + shadow-cutout split draws when active (perf §3.4); SHADOW_TRANSLUCENT: one draw
            irisRasterizer().rasterShadow(program, commandCount, shadowPass.commandAddress());
            if (NvProfiler.ENABLED) NvProfiler.shadowMark(NvProfiler.SH_OP_DRAW_END, translucent);
        } finally {
            IrisGlState.disableNvClientStates();
            state.restore();
            IrisTerrainRasterizer.end(program, pass);
        }
        IrisGlState.checkErrorsLogOnce(translucent ? "renderShadowIris/translucent" : "renderShadowIris/opaque");
    }

    void setSodiumSectionMap(it.unimi.dsi.fastutil.longs.Long2ReferenceMap<me.jellysquid.mods.sodium.client.render.chunk.RenderSection> map) {
        this.sodiumSections = map;
    }

    /** Sodium updateSectionInfo HEAD (render thread). A null check while shadow_light_reach_cull is off. */
    void onSectionInfoUpdate(me.jellysquid.mods.sodium.client.render.chunk.RenderSection render,
                             me.jellysquid.mods.sodium.client.render.chunk.data.BuiltSectionInfo info) {
        if (shadowLightReach != null) {
            shadowLightReach.onSectionInfo(render, info);
        }
    }

    /**
     * The light-reach cull state for this shadow build: created when shadow_light_reach_cull is on (worker thread +
     * 36 KB GPU grid), deleted as soon as it is off, so the off path holds no thread, no buffer and no hook work.
     */
    private ShadowLightReach shadowLightReachForFrame() {
        boolean on = Nvidium.config != null && Nvidium.config.shadow_light_reach_cull && sodiumSections != null;
        if (!on) {
            shadowLightReachFailed = false;//toggling the option off and on retries after a failure
            deleteShadowLightReach();
            return null;
        }
        if (shadowLightReach == null && !shadowLightReachFailed) {
            try {
                final var map = sodiumSections;
                shadowLightReach = new ShadowLightReach(sectionManager, () -> map);
                sectionManager.setGeometryRemovedListener(shadowLightReach::onGeometryRemoved);
            } catch (RuntimeException | LinkageError e) {
                shadowLightReachFailed = true;
                IrisGlState.warnOnce("shadowLightReachInit", "LeatherJacket: shadow light-reach cull unavailable: " + e);
                deleteShadowLightReach();
            }
        }
        return shadowLightReach;
    }

    private void deleteShadowLightReach() {
        if (shadowLightReach != null) {
            sectionManager.setGeometryRemovedListener(null);
            shadowLightReach.delete();
            shadowLightReach = null;
        }
    }

    /** Private shadow visibility buffer address for ShadowPass.prepare (0 unless shadow_occlusion_cull is on and usable). */
    private long shadowOcclusionVisibility(int maxRegions) {
        if (shadowOcclusion == null) {
            if (Nvidium.config == null || !Nvidium.config.shadow_occlusion_cull) return 0;
            shadowOcclusion = new ShadowOcclusion(SCENE_SIZE, maxRegions);
        }
        return shadowOcclusion.visibilityAddressForFrame();
    }

    public void delete() {
        regionVisibilityTracking.delete();

        if (shadowOcclusion != null) {
            shadowOcclusion.delete();
            shadowOcclusion = null;
        }

        deleteShadowLightReach();

        if (shadowPass != null) {
            shadowPass.delete();
            shadowPass = null;
        }
        if (irisTerrainRasterizer != null) {
            irisTerrainRasterizer.delete();
            irisTerrainRasterizer = null;
        }

        sceneUniform.delete();
        regionVisibility.delete();
        sectionVisibility.delete();
        terrainCommandBuffer.delete();
        translucencyCommandBuffer.delete();
        regionSortingList.delete();

        terrainRasterizer.delete();
        regionRasterizer.delete();
        sectionRasterizer.delete();
        temporalRasterizer.delete();
        translucencyTerrainRasterizer.delete();
        regionSectionSorter.delete();

        if (statisticsBuffer != null) {
            statisticsBuffer.delete();
        }
    }

    public void addDebugInfo(List<String> info) {
        if (Nvidium.config.statistics_level != StatisticsLoggingLevel.NONE) {
            StringBuilder builder = new StringBuilder();
            builder.append("Statistics: \n");
            if (Nvidium.config.statistics_level.ordinal() >=  StatisticsLoggingLevel.FRUSTUM.ordinal()) {
                builder.append("Frustum: ").append(stats.frustumCount).append("\n");
            }
            if (Nvidium.config.statistics_level.ordinal() >=  StatisticsLoggingLevel.REGIONS.ordinal()) {
                builder.append("Regions: ").append(stats.regionCount).append("\n");
            }
            if (Nvidium.config.statistics_level.ordinal() >=  StatisticsLoggingLevel.SECTIONS.ordinal()) {
                builder.append("Sections: ").append(stats.sectionCount).append("\n");
            }
            if (Nvidium.config.statistics_level.ordinal() >=  StatisticsLoggingLevel.QUADS.ordinal()) {
                builder.append("Quads: ").append(stats.quadCount).append("\n");
            }
            info.addAll(List.of(builder.toString().split("\n")));
        }
        if (IrisMode.isActive()) {
            try {
                if (shadowPass != null) {
                    shadowPass.addDebugInfo(info);
                }
                if (shadowOcclusion != null) {
                    shadowOcclusion.addDebugInfo(info);
                }
                if (shadowLightReach != null) {
                    shadowLightReach.addDebugInfo(info);
                }
                String split = IrisTerrainPrograms.currentSplitStatus();
                if (split != null) {
                    info.add("LJ solid split: " + split);
                }
                String prepass = IrisTerrainPrograms.currentPrepassStatus();
                if (prepass != null) {
                    info.add("LJ depth prepass: " + prepass);
                }
            } catch (RuntimeException | LinkageError e) {
                IrisGlState.warnOnce("debugInfo", "LeatherJacket: failed to build Iris debug lines: " + e);
            }
        }
        if (NvProfiler.ENABLED) {
            NvProfiler.addDebugInfo(info);
        }
    }

    public void reloadShaders() {
        terrainRasterizer.delete();
        regionRasterizer.delete();
        sectionRasterizer.delete();
        temporalRasterizer.delete();
        translucencyTerrainRasterizer.delete();
        regionSectionSorter.delete();

        terrainRasterizer = new PrimaryTerrainRasterizer();
        regionRasterizer = new RegionRasterizer();
        sectionRasterizer = new SectionRasterizer();
        temporalRasterizer = new TemporalTerrainRasterizer();
        translucencyTerrainRasterizer = new TranslucentTerrainRasterizer();
        regionSectionSorter = new SortRegionSectionPhase();
    }
}