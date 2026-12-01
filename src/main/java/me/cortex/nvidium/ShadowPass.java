package me.cortex.nvidium;

import com.mojang.blaze3d.systems.RenderSystem;
import me.cortex.nvidium.config.NvidiumConfig;
import me.cortex.nvidium.iris.IrisShadowCullData;
import me.cortex.nvidium.managers.RegionManager;
import me.cortex.nvidium.sodiumCompat.IViewportTest;
import me.cortex.nvidium.util.NvProfiler;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import me.jellysquid.mods.sodium.client.render.viewport.Viewport;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector3i;
import org.joml.Vector4f;
import org.joml.Vector4i;
import org.lwjgl.system.MemoryUtil;

import java.util.List;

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
 * Culling (perf plan §3.1 / §4.1 / distance cap): regions are tested on the CPU (Iris frustum through the Sodium viewport,
 * plus the optional distance cap and light-space XY clip on the region box); sections of surviving regions are tested
 * on the GPU in terrain/iris/task_shadow_cull.glsl against the "shadow cull block" written here (layout below, frozen
 * perf contract), whose address is stored at scene offset 160 of the SHADOW scene only.
 *
 * <pre>
 * cull block (272 B, 16 B aligned, directly after the scene data; region index list follows it):
 *   +0   vec4 h0 = { float boxHalf (blocks, +inf = none); uint planeCount; uint flags; float xySlack }
 *   +16  vec4 h1 = { vec3 lightDir (world axes, unit, terrain -> light); float distanceCapBlocks (+inf = none) }
 *   +32  vec4 planes[13]  (a,b,c,w; inside iff dot(abc, p) + w >= 0, p camera-relative to the renderLayer camera)
 *   +240 vec4 h2 = { float keepHalf (Iris reversed voxel keep box, blocks; read only with bit6); 0; 0; 0 (reserved) }
 *   +256 ivec4 h3 = { int originX, originY, originZ (absolute section coords of light-reach grid cell 0); uint size
 *                    (x | y<<8 | z<<16) } (read only with bit7; zero otherwise)
 *   flags: bit0 Iris frustum cull, bit1 XY clip, bit2 light-face cull, bit3 distance cap, bit4 shadow occlusion valid
 *          (set only by {@link #setOcclusionValid} after ShadowOcclusion ran for this command list; scene offset 144
 *          then points at ShadowOcclusion's private shadow visibility buffer instead of the main one),
 *          bit5 profiler section counters (extension, only with -Dnvidium.profile; scene offset 184 then points at a
 *          u32 {drawn, culled} slot of {@link ProfileCounters} instead of the main statistics buffer, which no
 *          shadow-mode task path uses),
 *          bit6 Iris reversed frustum (with bit0: sections whose box touches the h2.x keep cube skip the plane test),
 *          bit7 light-reach cull results valid ({@link ShadowLightReach}; SHADOW scene offset 136 then points at its
 *          byte grid, 1 = no light ray reaches the section, indexed x + sx*(z + sz*y) relative to h3's origin)
 *   Voxelization guard (plan2 §1.3): while {@link #voxelGuardReason()} is non-null the effective flags never carry
 *   {@link #VOXEL_GUARDED_FLAGS} (XY clip, light-face cull, distance cap, occlusion, light reach); the config is untouched.
 * </pre>
 *
 * The command list + scene are built once per shadow frame (the opaque call always rebuilds, see
 * {@link #beginShadowFrame}) and reused for the translucent shadow call (§3.2 frame cache, keyed on every input). No compile-time Iris references (IrisShadowCullData uses name-based reflection).
 */
final class ShadowPass {
    // ---- shadow cull block contract (see class javadoc) ----
    static final int CULL_BLOCK_SIZE = 32 + IrisShadowCullData.MAX_PLANES * 16 + 16 + 16;//272
    /** Byte offset of h2 (keep box) inside the cull block. */
    static final int CULL_H2_OFFSET = 32 + IrisShadowCullData.MAX_PLANES * 16;//240
    /** Byte offset of h3 (light-reach grid origin + size) inside the cull block. */
    static final int CULL_H3_OFFSET = CULL_H2_OFFSET + 16;//256
    static final int FLAG_IRIS_CULL = 1;
    static final int FLAG_XY_CLIP = 1 << 1;
    static final int FLAG_LIGHT_FACE_CULL = 1 << 2;
    static final int FLAG_DISTANCE_CAP = 1 << 3;
    static final int FLAG_SHADOW_OCCLUSION_VALID = 1 << 4;
    static final int FLAG_PROFILE_COUNTERS = 1 << 5;
    static final int FLAG_IRIS_REVERSED = 1 << 6;
    /** Light-reach cull (plan2 §1.1 W1, {@link ShadowLightReach}) results valid for this build. Masked by the voxel guard. */
    static final int FLAG_LIGHT_REACH_VALID = 1 << 7;
    /** Opt-ins that drop shadow geometry Iris+Sodium would draw: forced off while the voxelization guard fires. */
    static final int VOXEL_GUARDED_FLAGS = FLAG_XY_CLIP | FLAG_LIGHT_FACE_CULL | FLAG_DISTANCE_CAP
            | FLAG_SHADOW_OCCLUSION_VALID | FLAG_LIGHT_REACH_VALID;
    /** Extra margin (blocks) the GPU test adds around the full 16^3 section box; CPU region tests use the same. */
    static final float CULL_MARGIN = 0.5f;

    private final int sceneSize;
    private final int maxRegions;
    private final int cullOffset;
    private final int regionListOffset;

    private final int sceneBuffer;
    private final long sceneAddress;
    private final int commandBuffer;
    private final long commandAddress;

    //CPU staging memory
    private final long sceneScratch;
    private final long commandScratch;

    private final IrisShadowCullData cullData = new IrisShadowCullData();
    private final Matrix4f mvp = new Matrix4f();
    private final Vector3f lightDir = new Vector3f();

    // ---- §3.2 frame cache: inputs of the last successful prepare ----
    private boolean cacheValid;
    private int cachedCount;
    private int keyFrameId;
    private Viewport keyViewport;
    private int keyMutations;
    private double keyX, keyY, keyZ;
    private final Matrix4f keyProjection = new Matrix4f();
    private final Matrix4f keyModelView = new Matrix4f();
    private MainSceneRefs keyRefs;
    private int keyCfgFlags;
    private float keyCfgSlack;
    private int keyCfgCap;
    private long keyOccVis;
    private ShadowLightReach keyReach;
    private int keyReachSerial;
    /** Scene offset 144 override actually written by the last build (0 when occlusion was not requested or guarded). */
    private long builtOccVis;
    private float keyFogStart, keyFogEnd, keyFogR, keyFogG, keyFogB, keyFogA;
    private int keyFogShape;

    // ---- debug counters (last built frame) ----
    private int statKind = IrisShadowCullData.KIND_UNSUPPORTED;
    private int statFlags;
    private int statRegionsTested, statRegionsDrawn, statCulledFrustum, statCulledCap, statCulledXY;
    private long statCacheHits, statBuilds;
    /** Voxelization guard reason of the last build (null = not active). */
    private String statGuard;
    /** Config flags of the last build that the guard removed. */
    private int statGuardedOff;

    private boolean deleted;

    // ---- shadow occlusion (opt-in) ----
    /** Flags word as currently uploaded to the GPU cull block (bit4 patched in place by setOcclusionValid). */
    private int gpuFlags;
    /** Camera-relative union box of the regions in the last built command list (valid when lastCount > 0). */
    private final float[] relBounds = new float[6];

    /** Profiler-only GPU section counters; null unless -Dnvidium.profile (or after a failure). */
    private ProfileCounters profileCounters;
    private boolean profileCountersFailed;

    ShadowPass(int sceneSize, int maxRegions) {
        this.sceneSize = sceneSize;
        this.maxRegions = maxRegions;
        this.cullOffset = (sceneSize + 15) & ~15;
        this.regionListOffset = this.cullOffset + CULL_BLOCK_SIZE;

        long sceneBytes = this.regionListOffset + maxRegions * 2L;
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

    private static int configFlags(NvidiumConfig cfg) {
        int f = 0;
        if (cfg.shadow_section_cull) f |= FLAG_IRIS_CULL;
        if (cfg.shadow_clip_xy) f |= FLAG_XY_CLIP;
        if (cfg.shadow_light_face_cull) f |= FLAG_LIGHT_FACE_CULL;
        if (cfg.shadow_distance_cap > 0) f |= FLAG_DISTANCE_CAP;
        //Here bit4 means "occlusion requested" (cache key + kind read); the uploaded flags never carry it, only
        // setOcclusionValid(true) sets it on the GPU after ShadowOcclusion ran for the command list
        if (cfg.shadow_occlusion_cull) f |= FLAG_SHADOW_OCCLUSION_VALID;
        //Likewise bit7 means "light reach requested" here; the uploaded flags carry it only while the result is valid
        if (cfg.shadow_light_reach_cull) f |= FLAG_LIGHT_REACH_VALID;
        return f;
    }

    private static float sanitizedSlack(NvidiumConfig cfg) {
        float s = cfg.shadow_clip_slack;
        //Never shrink the clip square (slack < 1 would cull visible casters); clamp absurd values
        if (!(s >= 1.0f)) return 1.0f;//also catches NaN
        return Math.min(s, 16.0f);
    }

    private boolean cacheHit(RegionManager rm, Viewport vp, ChunkRenderMatrices crm, double px, double py, double pz,
                             MainSceneRefs refs, int cfgFlags, float slack, int cap, float[] fogColor, long occVis, ShadowLightReach reach) {
        return this.cacheValid
                && this.keyOccVis == occVis
                && this.keyReach == reach && (reach == null || this.keyReachSerial == reach.changeSerial())
                && this.keyFrameId == refs.lastFrameId()
                && this.keyViewport == vp
                && this.keyMutations == rm.mutationCount()
                && this.keyX == px && this.keyY == py && this.keyZ == pz
                && this.keyCfgFlags == cfgFlags && this.keyCfgSlack == slack && this.keyCfgCap == cap
                && this.keyRefs.equals(refs)
                && this.keyProjection.equals(crm.projection())
                && this.keyModelView.equals(crm.modelView())
                && this.keyFogStart == RenderSystem.getShaderFogStart()
                && this.keyFogEnd == RenderSystem.getShaderFogEnd()
                && this.keyFogShape == RenderSystem.getShaderFogShape().getId()
                && this.keyFogR == fogColor[0] && this.keyFogG == fogColor[1] && this.keyFogB == fogColor[2] && this.keyFogA == fogColor[3];
    }

    private void storeKey(RegionManager rm, Viewport vp, ChunkRenderMatrices crm, double px, double py, double pz,
                          MainSceneRefs refs, int cfgFlags, float slack, int cap, float[] fogColor, long occVis, int count,
                          ShadowLightReach reach) {
        this.cacheValid = true;
        this.keyOccVis = occVis;
        this.keyReach = reach;
        this.keyReachSerial = reach == null ? 0 : reach.changeSerial();
        this.cachedCount = count;
        this.keyFrameId = refs.lastFrameId();
        this.keyViewport = vp;
        this.keyMutations = rm.mutationCount();
        this.keyX = px; this.keyY = py; this.keyZ = pz;
        this.keyCfgFlags = cfgFlags; this.keyCfgSlack = slack; this.keyCfgCap = cap;
        this.keyRefs = refs;
        this.keyProjection.set(crm.projection());
        this.keyModelView.set(crm.modelView());
        this.keyFogStart = RenderSystem.getShaderFogStart();
        this.keyFogEnd = RenderSystem.getShaderFogEnd();
        this.keyFogShape = RenderSystem.getShaderFogShape().getId();
        this.keyFogR = fogColor[0]; this.keyFogG = fogColor[1]; this.keyFogB = fogColor[2]; this.keyFogA = fogColor[3];
    }

    /**
     * Light-space XY clip of a camera-relative box against the shadow projection square (perf plan §4.1). Homogeneous
     * test (valid for ortho and the legacy perspective shadow projection): culled only if all 8 corners are outside the
     * same x or y plane, |c| <= slack * w. Z is never tested (packs squash depth to keep sun-side casters).
     */
    private static boolean outsideXY(Matrix4fc m, float slack, float lx, float ly, float lz, float hx, float hy, float hz) {
        int outside = 0xF;
        for (int i = 0; i < 8 && outside != 0; i++) {
            float x = (i & 1) != 0 ? hx : lx;
            float y = (i & 2) != 0 ? hy : ly;
            float z = (i & 4) != 0 ? hz : lz;
            float cx = m.m00() * x + m.m10() * y + m.m20() * z + m.m30();
            float cy = m.m01() * x + m.m11() * y + m.m21() * z + m.m31();
            float cw = m.m03() * x + m.m13() * y + m.m23() * z + m.m33();
            float w = cw * slack;
            int o = 0;
            if (cx < -w) o |= 1;
            if (cx > w) o |= 2;
            if (cy < -w) o |= 4;
            if (cy > w) o |= 8;
            outside &= o;
        }
        return outside != 0;
    }

    /**
     * Builds the shadow command list (CPU test of every live region against the shadow viewport, plus the optional
     * distance cap / XY clip) and the shadow scene UBO + cull block, and uploads them. Reuses the previous result
     * without any upload when every input is unchanged (opaque -> translucent call of the same shadow frame).
     * The caller must have committed pending region/section/geometry uploads so the CPU region state matches the GPU.
     * @return number of region commands written (0 = nothing to draw)
     */
    int prepare(RegionManager rm, Viewport shadowViewport, ChunkRenderMatrices crm, double px, double py, double pz, MainSceneRefs refs) {
        return prepare(rm, shadowViewport, crm, px, py, pz, null, refs, 0);
    }

    /**
     * @param occlusionVisibility GPU address of ShadowOcclusion's private shadow visibility buffer, or 0. Only used
     *        while shadow_occlusion_cull is on: it then replaces the (unused in shadow mode) main section visibility
     *        pointer at scene offset 144. The flags never carry bit4 after a build; see {@link #setOcclusionValid}.
     * @param lightReach the light-reach cull state while shadow_light_reach_cull is on, else null
     */
    int prepare(RegionManager rm, Viewport shadowViewport, ChunkRenderMatrices crm, double px, double py, double pz,
                ShadowLightReach lightReach, MainSceneRefs refs, long occlusionVisibility) {
        if (this.deleted) return 0;

        NvidiumConfig cfg = Nvidium.config;
        int cfgFlags = configFlags(cfg);
        float slack = sanitizedSlack(cfg);
        int cap = Math.max(0, cfg.shadow_distance_cap);
        float[] fogColor = RenderSystem.getShaderFogColor();

        //Shadow occlusion visibility buffer for scene offset 144 (0 = occlusion not requested / not available)
        long occVis = (cfgFlags & FLAG_SHADOW_OCCLUSION_VALID) != 0 ? occlusionVisibility : 0;
        if ((cfgFlags & FLAG_LIGHT_REACH_VALID) == 0) {
            lightReach = null;
        }
        if (cacheHit(rm, shadowViewport, crm, px, py, pz, refs, cfgFlags, slack, cap, fogColor, occVis, lightReach)) {
            this.statCacheHits++;
            return this.cachedCount;
        }
        this.statBuilds++;

        // ---- gather culling inputs ----
        int kind = IrisShadowCullData.KIND_UNSUPPORTED;
        boolean reversedFrustum = false;
        //The kind is also read when only an opt-in is requested: occlusion is gated on Iris's default frustum, and the
        // reversed frustum (shadow.culling=reversed) arms the voxelization guard
        if ((cfgFlags & (FLAG_IRIS_CULL | VOXEL_GUARDED_FLAGS)) != 0) {
            kind = this.cullData.read(((IViewportTest) (Object) shadowViewport).nvidium$getFrustum());
            reversedFrustum = this.cullData.reversedClass;
        }
        this.statKind = kind;

        // ---- voxelization guard (plan2 §1.3): effective flags only, the config is never changed ----
        String guard = voxelGuard(reversedFrustum);
        this.statGuard = guard;
        this.statGuardedOff = guard != null ? (cfgFlags & VOXEL_GUARDED_FLAGS) : 0;
        long occVisKey = occVis;
        if (guard != null) {
            occVis = 0;//scene offset 144 keeps the main pointer; ShadowOcclusion refuses through its own blocker
        }
        if (kind == IrisShadowCullData.KIND_CULL_EVERYTHING && (cfgFlags & FLAG_IRIS_CULL) != 0) {
            //Iris renders no terrain at all with this frustum
            this.statFlags = cfgFlags;
            this.statRegionsTested = this.statRegionsDrawn = this.statCulledFrustum = this.statCulledCap = this.statCulledXY = 0;
            this.gpuFlags = 0;
            this.builtOccVis = 0;
            storeKey(rm, shadowViewport, crm, px, py, pz, refs, cfgFlags, slack, cap, fogColor, occVisKey, 0, lightReach);
            return 0;
        }

        int flags = cfgFlags & ~(FLAG_IRIS_CULL | FLAG_SHADOW_OCCLUSION_VALID | FLAG_LIGHT_REACH_VALID);
        if (guard != null) {
            flags &= ~VOXEL_GUARDED_FLAGS;
        }
        if ((cfgFlags & FLAG_IRIS_CULL) != 0 && (kind == IrisShadowCullData.KIND_ADVANCED || kind == IrisShadowCullData.KIND_BOX
                || kind == IrisShadowCullData.KIND_REVERSED)) {
            flags |= FLAG_IRIS_CULL;
            //Reversed: cull box (h0.x) -> keep box (h2.x, only if Iris has one) -> planes
            if (kind == IrisShadowCullData.KIND_REVERSED && this.cullData.keepHalf >= 0.0f) {
                flags |= FLAG_IRIS_REVERSED;
            }
        }
        float capBlocks = cap > 0 ? cap * 16.0f : Float.POSITIVE_INFINITY;
        computeLightDir(crm);

        // ---- opt-in light-reach cull (bit7): only while its result is valid for this camera / light ----
        long reachGrid = 0;
        int[] reachHeader = null;
        if (lightReach != null) {
            String block = lightReachBlocker(guard, kind, flags, crm);
            if (block == null) {
                double half = reachDomainHalf(shadowViewport, kind, flags, px, py, pz, capBlocks);
                int[] ys = worldSectionRows();
                if (ys == null) {
                    block = "no world";
                } else if (lightReach.update(px, py, pz, this.lightDir, half, ys[0], ys[1])) {
                    flags |= FLAG_LIGHT_REACH_VALID;
                    reachGrid = lightReach.gridAddress();
                    reachHeader = lightReach.gridHeader();
                }
            }
            if (block != null) {
                lightReach.blocked(block);
            }
        }
        this.statFlags = flags;

        this.mvp.set(crm.projection()).mul(crm.modelView());

        Vector3i blockPos = new Vector3i(((int)Math.floor(px)), ((int)Math.floor(py)), ((int)Math.floor(pz)));
        Vector3i chunkPos = new Vector3i(blockPos.x>>4,blockPos.y>>4,blockPos.z>>4);

        //Region command list + region index list (after the cull block)
        int count = 0;
        int tested = 0, culledFrustum = 0, culledCap = 0, culledXY = 0;
        int maxIdx = Math.min(rm.maxRegionIndex(), this.maxRegions);
        final boolean trackBounds = occVis != 0;
        float bMinX = Float.POSITIVE_INFINITY, bMinY = Float.POSITIVE_INFINITY, bMinZ = Float.POSITIVE_INFINITY;
        float bMaxX = Float.NEGATIVE_INFINITY, bMaxY = Float.NEGATIVE_INFINITY, bMaxZ = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < maxIdx; i++) {
            if (!rm.regionExists(i)) continue;
            int sections = rm.regionCommandCount(i);
            if (sections == 0) continue;
            tested++;
            if (!rm.isRegionVisible(shadowViewport, i)) {
                culledFrustum++;
                continue;
            }
            if ((flags & (FLAG_DISTANCE_CAP | FLAG_XY_CLIP)) != 0) {
                //Camera-relative region box with the same margin the GPU uses for sections
                float lx = (float) (rm.regionBlockX(i) - px) - CULL_MARGIN;
                float ly = (float) (rm.regionBlockY(i) - py) - CULL_MARGIN;
                float lz = (float) (rm.regionBlockZ(i) - pz) - CULL_MARGIN;
                float hx = lx + 128 + 2 * CULL_MARGIN;
                float hy = ly + 64 + 2 * CULL_MARGIN;
                float hz = lz + 128 + 2 * CULL_MARGIN;
                if ((flags & FLAG_DISTANCE_CAP) != 0
                        && (lx > capBlocks || ly > capBlocks || lz > capBlocks || hx < -capBlocks || hy < -capBlocks || hz < -capBlocks)) {
                    culledCap++;
                    continue;
                }
                if ((flags & FLAG_XY_CLIP) != 0 && outsideXY(this.mvp, slack, lx, ly, lz, hx, hy, hz)) {
                    culledXY++;
                    continue;
                }
            }
            if (trackBounds) {
                float rx = (float) (rm.regionBlockX(i) - px), ry = (float) (rm.regionBlockY(i) - py), rz = (float) (rm.regionBlockZ(i) - pz);
                bMinX = Math.min(bMinX, rx); bMinY = Math.min(bMinY, ry); bMinZ = Math.min(bMinZ, rz);
                bMaxX = Math.max(bMaxX, rx + 128); bMaxY = Math.max(bMaxY, ry + 64); bMaxZ = Math.max(bMaxZ, rz + 128);
            }
            long cmd = this.commandScratch + count * 8L;
            MemoryUtil.memPutInt(cmd, sections);
            MemoryUtil.memPutInt(cmd + 4, i << 8);
            MemoryUtil.memPutShort(this.sceneScratch + this.regionListOffset + count * 2L, (short) i);
            count++;
        }
        this.statRegionsTested = tested;
        this.statRegionsDrawn = count;
        this.statCulledFrustum = culledFrustum;
        this.statCulledCap = culledCap;
        this.statCulledXY = culledXY;
        this.relBounds[0] = bMinX; this.relBounds[1] = bMinY; this.relBounds[2] = bMinZ;
        this.relBounds[3] = bMaxX; this.relBounds[4] = bMaxY; this.relBounds[5] = bMaxZ;

        if (count == 0) {
            this.gpuFlags = 0;
            this.builtOccVis = 0;
            storeKey(rm, shadowViewport, crm, px, py, pz, refs, cfgFlags, slack, cap, fogColor, occVisKey, 0, lightReach);
            return 0;
        }

        //Profiler-only: point scene offset 184 at this frame's counter slot and set cull flag bit5
        long statisticsPtr = refs.statistics();
        if (NvProfiler.ENABLED) {
            long slot = profileSlot();
            if (slot != 0) {
                statisticsPtr = slot;
                flags |= FLAG_PROFILE_COUNTERS;
            }
        }

        //Scene data, byte-identical layout to RenderPipeline.renderFrame / occlusion/scene.glsl SceneData
        {
            Vector3f delta = new Vector3f((float) (px-(chunkPos.x<<4)), (float) (py-(chunkPos.y<<4)), (float) (pz-(chunkPos.z<<4)));
            delta.negate();
            long addr = this.sceneScratch;
            MemoryUtil.memSet(addr, 0, this.sceneSize);
            new Matrix4f(this.mvp)
                    .translate(delta)
                    .getToAddress(addr);
            addr += 4*4*4;
            new Vector4i(chunkPos.x, chunkPos.y, chunkPos.z, 0).getToAddress(addr);
            addr += 16;
            new Vector4f(delta,0).getToAddress(addr);
            addr += 16;
            new Vector4f(fogColor).getToAddress(addr);
            addr += 16;
            MemoryUtil.memPutLong(addr, this.sceneAddress + this.regionListOffset);//regionIndicies -> our own list
            addr += 8;
            MemoryUtil.memPutLong(addr, refs.regionData());
            addr += 8;
            MemoryUtil.memPutLong(addr, refs.sectionData());
            addr += 8;
            //136: main region visibility (no Iris task/mesh shader reads it), or with flag bit7 the light-reach byte grid
            MemoryUtil.memPutLong(addr, reachGrid != 0 ? reachGrid : refs.regionVisibility());
            addr += 8;
            //144: main section visibility (unused by every shadow-mode task path), or with occlusion requested the
            // private shadow visibility buffer (read by nvd_shadowOccluded only while flag bit4 is set)
            MemoryUtil.memPutLong(addr, occVis != 0 ? occVis : refs.sectionVisibility());
            addr += 8;
            MemoryUtil.memPutLong(addr, this.commandAddress);//terrainCommandBuffer -> shadow command list
            addr += 8;
            MemoryUtil.memPutLong(addr, this.sceneAddress + this.cullOffset);//160: shadow scene only -> shadow cull block
            addr += 8;
            MemoryUtil.memPutLong(addr, refs.sortingRegionList());
            addr += 8;
            MemoryUtil.memPutLong(addr, refs.terrainData());
            addr += 8;
            MemoryUtil.memPutLong(addr, statisticsPtr);//184 (shadow mode: only the profiler counters use it)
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

        writeCullBlock(shadowViewport, crm, px, py, pz, flags, slack, capBlocks, reachHeader);

        nglNamedBufferSubData(this.commandBuffer, 0, count * 8L, this.commandScratch);
        nglNamedBufferSubData(this.sceneBuffer, 0, this.regionListOffset + count * 2L, this.sceneScratch);
        this.gpuFlags = flags;
        this.builtOccVis = occVis;
        storeKey(rm, shadowViewport, crm, px, py, pz, refs, cfgFlags, slack, cap, fogColor, occVisKey, count, lightReach);
        return count;
    }

    private void writeCullBlock(Viewport vp, ChunkRenderMatrices crm, double px, double py, double pz, int flags, float slack, float capBlocks,
                                int[] reachHeader) {
        long cb = this.sceneScratch + this.cullOffset;
        MemoryUtil.memSet(cb, 0, CULL_BLOCK_SIZE);

        //The Iris planes/box are relative to the viewport's camera; our section boxes are relative to the renderLayer
        // camera (px,py,pz). Iris passes the same position to both, but stay exact if they ever differ:
        // p_viewport = p_ours + d.
        var t = vp.getTransform();
        double dx = px - t.x, dy = py - t.y, dz = pz - t.z;

        float boxHalf = Float.POSITIVE_INFINITY;
        float keepHalf = 0.0f;
        int planeCount = 0;
        if ((flags & FLAG_IRIS_CULL) != 0) {
            IrisShadowCullData cd = this.cullData;
            float widen = (float) Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz)));
            if (Float.isFinite(cd.boxHalf)) {
                //Box is centred on the viewport camera; widen conservatively by the offset
                boxHalf = cd.boxHalf + widen;
            }
            if ((flags & FLAG_IRIS_REVERSED) != 0) {
                //Keep box: a larger keep box only skips more plane tests (keeps more), so widening stays conservative.
                // +inf (or huge) = keep everything that survived the cull box, which the shader handles (>= 1e30 = "no box").
                keepHalf = Float.isFinite(cd.keepHalf) ? cd.keepHalf + widen : Float.POSITIVE_INFINITY;
            }
            planeCount = cd.planeCount;
            for (int i = 0; i < planeCount; i++) {
                float a = cd.planes[i * 4], b = cd.planes[i * 4 + 1], c = cd.planes[i * 4 + 2], w = cd.planes[i * 4 + 3];
                long pa = cb + 32 + i * 16L;
                MemoryUtil.memPutFloat(pa, a);
                MemoryUtil.memPutFloat(pa + 4, b);
                MemoryUtil.memPutFloat(pa + 8, c);
                MemoryUtil.memPutFloat(pa + 12, (float) (w + a * dx + b * dy + c * dz));
            }
        }

        Vector3f l = this.lightDir;//computeLightDir ran earlier in this build
        MemoryUtil.memPutFloat(cb, boxHalf);
        MemoryUtil.memPutInt(cb + 4, planeCount);
        MemoryUtil.memPutInt(cb + 8, flags);
        MemoryUtil.memPutFloat(cb + 12, slack);
        MemoryUtil.memPutFloat(cb + 16, l.x);
        MemoryUtil.memPutFloat(cb + 20, l.y);
        MemoryUtil.memPutFloat(cb + 24, l.z);
        MemoryUtil.memPutFloat(cb + 28, capBlocks);
        MemoryUtil.memPutFloat(cb + CULL_H2_OFFSET, keepHalf);//h2.yzw stay 0 (reserved)
        if ((flags & FLAG_LIGHT_REACH_VALID) != 0 && reachHeader != null) {
            for (int i = 0; i < 4; i++) {
                MemoryUtil.memPutInt(cb + CULL_H3_OFFSET + i * 4L, reachHeader[i]);
            }
        }
    }

    /**
     * Light direction (terrain -> light, world axes, unit) into {@link #lightDir}: the shadow camera's +Z axis, i.e.
     * exactly the direction the shadow map is rendered along (Iris ShadowMatrices: the ortho camera sits at the light
     * looking down -Z). Fallback: Iris's own shadowLightVectorFromOrigin (CelestialUniforms.getShadowLightPositionInWorldSpace).
     */
    private void computeLightDir(ChunkRenderMatrices crm) {
        Vector3f l = crm.modelView().positiveZ(this.lightDir);
        float len = l.length();
        if (!(len > 1e-6f) || !Float.isFinite(len)) {
            if (this.cullData.hasLightVector) {
                l.set(this.cullData.lightX, this.cullData.lightY, this.cullData.lightZ);
            } else {
                l.set(0, 1, 0);
            }
            len = l.length();
            if (!(len > 1e-6f)) { l.set(0, 1, 0); len = 1; }
        }
        l.div(len);
    }

    /**
     * Why the light-reach cull cannot run for this build, null if it may. Its correctness needs every section inside
     * the domain that Iris draws to be drawn by us (known Iris frustum kinds only), the light-facing faces to be drawn
     * (light-face cull stores back faces, which culled sections would provide), parallel light rays (orthographic
     * shadow projection), no pack that writes images/voxels from the shadow pass (voxelization guard), and no pack that
     * moves shadow terrain by a position-dependent amount (world curvature, {@code IrisTerrainPrograms.shadowDisplacement}).
     */
    private static String lightReachBlocker(String guard, int kind, int flags, ChunkRenderMatrices crm) {
        if (guard != null) return "voxelization guard";
        if (kind != IrisShadowCullData.KIND_ADVANCED && kind != IrisShadowCullData.KIND_BOX && kind != IrisShadowCullData.KIND_NONE) {
            return "Iris shadow frustum " + IrisShadowCullData.kindName(kind);
        }
        if ((flags & FLAG_LIGHT_FACE_CULL) != 0) return "light-face cull is on";
        Matrix4fc p = crm.projection();
        if (p.m03() != 0.0f || p.m13() != 0.0f || p.m23() != 0.0f || p.m33() != 1.0f) return "perspective shadow projection";
        //The solver traces straight rays through undisplaced block positions: a pack that moves shadow terrain by a
        //position-dependent amount (BSL WORLD_CURVATURE) can light a section the solver proved dark
        String disp = me.cortex.nvidium.iris.IrisTerrainPrograms.currentShadowDisplacement();
        if (disp != null) return disp;
        return null;
    }

    /**
     * Half size (blocks) of the camera-centred cube inside which every section is drawn this frame: Iris's box (centred
     * on the viewport camera, so shrunk by its offset from ours; +inf for NonCulling) and the distance cap when on.
     */
    private double reachDomainHalf(Viewport vp, int kind, int flags, double px, double py, double pz, float capBlocks) {
        double half = Double.POSITIVE_INFINITY;
        if (kind == IrisShadowCullData.KIND_ADVANCED || kind == IrisShadowCullData.KIND_BOX) {
            var t = vp.getTransform();
            double off = Math.max(Math.abs(px - t.x), Math.max(Math.abs(py - t.y), Math.abs(pz - t.z)));
            float b = this.cullData.boxHalf;
            half = Float.isNaN(b) ? 0.0 : (Float.isFinite(b) ? b - off : Double.POSITIVE_INFINITY);//NaN: nothing culled
        }
        if ((flags & FLAG_DISTANCE_CAP) != 0) {
            half = Math.min(half, capBlocks);
        }
        return half;
    }

    /** {bottom section row, top section row (inclusive)} of the client world, null if none. */
    private static int[] worldSectionRows() {
        var world = net.minecraft.client.MinecraftClient.getInstance().world;
        if (world == null) return null;
        return new int[]{world.getBottomSectionCoord(), world.getTopSectionCoord() - 1};
    }

    /**
     * Voxelization guard reason for this build, null if inactive: the Iris reversed frustum (shadow.culling=reversed),
     * or {@link me.cortex.nvidium.iris.IrisTerrainPrograms#currentShadowWritesImages()} (Iris packHasVoxelization,
     * reversed directive, image/SSBO/atomic writes in a shadow stage). Never throws.
     */
    private static String voxelGuard(boolean reversedFrustum) {
        if (reversedFrustum) {
            return "the pack uses reversed shadow culling (shadow.culling=reversed, voxel volume)";
        }
        try {
            return me.cortex.nvidium.iris.IrisTerrainPrograms.currentShadowWritesImages();
        } catch (Throwable t) {
            return null;
        }
    }

    /** Voxelization guard reason of the last build (null = inactive). For the light-reach cull and debug output. */
    String voxelGuardReason() {
        return this.statGuard;
    }

    /**
     * Called at the start of every opaque shadow call: the opaque call always rebuilds, only the translucent call of the
     * same shadow frame may reuse its result (§3.2). Without this, a frame in which the main pass did not advance its
     * frameId (no visible main region) could reuse last frame's build for the opaque call too; harmless for the image,
     * but it would re-fill the profiler counter slot that was already fenced, and skip the per-frame bit4 reset.
     */
    void beginShadowFrame() {
        this.cacheValid = false;
    }

    // ---- shadow occlusion support (ShadowOcclusion) ----

    /** CPU copy of the shadow scene as last built (first sceneSize bytes = SceneData layout). */
    long sceneScratch() {
        return this.sceneScratch;
    }

    /** Iris frustum kind of the last build (read when section cull or occlusion is requested). */
    int lastKind() {
        return this.statKind;
    }

    /** Camera-relative union box {minX, minY, minZ, maxX, maxY, maxZ} of the last built command list's regions. */
    float[] regionBounds() {
        return this.relBounds;
    }

    /**
     * Sets or clears cull block flag bit4 (shadow occlusion results valid) in the uploaded cull block, in place
     * (4-byte update, no rebuild). Only ShadowOcclusion's opaque-shadow run calls this with true, after it rewrote the
     * private visibility buffer for exactly the current command list; the translucent shadow call of the same frame
     * reuses the command list (frame cache) and therefore the result. Any rebuild uploads the flags without bit4.
     */
    void setOcclusionValid(boolean valid) {
        if (this.deleted || !this.cacheValid || this.cachedCount == 0) return;
        int want = valid ? (this.gpuFlags | FLAG_SHADOW_OCCLUSION_VALID) : (this.gpuFlags & ~FLAG_SHADOW_OCCLUSION_VALID);
        if (want == this.gpuFlags) return;
        if (valid && (this.builtOccVis == 0 || this.statGuard != null)) return;//offset 144 is not the shadow visibility buffer / voxel guard
        long word = this.sceneScratch + this.cullOffset + 8;
        MemoryUtil.memPutInt(word, want);
        nglNamedBufferSubData(this.sceneBuffer, this.cullOffset + 8, 4, word);
        this.gpuFlags = want;
    }

    boolean occlusionValid() {
        return (this.gpuFlags & FLAG_SHADOW_OCCLUSION_VALID) != 0;
    }

    // ---- profiler-only shadow section counters ----

    private long profileSlot() {
        if (this.profileCountersFailed) return 0;
        try {
            if (this.profileCounters == null) {
                this.profileCounters = new ProfileCounters();
            }
            return this.profileCounters.acquire();
        } catch (RuntimeException | LinkageError e) {
            this.profileCountersFailed = true;
            me.cortex.nvidium.renderers.IrisGlState.warnOnce("shadowProfileCounters",
                    "LeatherJacket profiler: shadow section counters disabled: " + e);
            if (this.profileCounters != null) {
                try { this.profileCounters.delete(); } catch (Throwable ignored) {}
                this.profileCounters = null;
            }
            return 0;
        }
    }

    /** Profiler only: call after the opaque shadow draw of a frame (fences the slot armed by prepare). Never throws. */
    void afterOpaqueShadowDraw() {
        if (this.profileCounters == null || this.profileCountersFailed) return;
        try {
            this.profileCounters.fenceArmed();
        } catch (RuntimeException | LinkageError e) {
            this.profileCountersFailed = true;
            me.cortex.nvidium.renderers.IrisGlState.warnOnce("shadowProfileCounters",
                    "LeatherJacket profiler: shadow section counters disabled: " + e);
        }
    }

    /**
     * Ring of 8 u32 {drawn, culled} slots in a persistent, coherent, mapped buffer. A slot is reused only after the
     * fence placed behind the draw that filled it has signalled (polled with timeout 0, never blocks); its value is then
     * reported to NvProfiler and the slot is cleared. If the oldest slot is not ready this frame is simply not counted.
     */
    private static final class ProfileCounters {
        private static final int SLOTS = 8;
        private static final int SLOT_BYTES = 16;
        private final int buffer;
        private final long mapped;
        private final long gpuAddress;
        private final long[] fences = new long[SLOTS];
        private int next;
        private int armed = -1;

        ProfileCounters() {
            int flags = org.lwjgl.opengl.GL30C.GL_MAP_READ_BIT | org.lwjgl.opengl.GL30C.GL_MAP_WRITE_BIT
                    | org.lwjgl.opengl.GL44C.GL_MAP_PERSISTENT_BIT | org.lwjgl.opengl.GL44C.GL_MAP_COHERENT_BIT;
            this.buffer = glCreateBuffers();
            glNamedBufferStorage(this.buffer, (long) SLOTS * SLOT_BYTES, flags);
            this.mapped = nglMapNamedBufferRange(this.buffer, 0, (long) SLOTS * SLOT_BYTES, flags);
            if (this.mapped == 0) {
                glDeleteBuffers(this.buffer);
                throw new IllegalStateException("could not map the shadow profile counter buffer");
            }
            MemoryUtil.memSet(this.mapped, 0, (long) SLOTS * SLOT_BYTES);
            long[] holder = new long[1];
            glGetNamedBufferParameterui64vNV(this.buffer, GL_BUFFER_GPU_ADDRESS_NV, holder);
            glMakeNamedBufferResidentNV(this.buffer, org.lwjgl.opengl.GL15C.GL_READ_WRITE);
            if (holder[0] == 0) {
                throw new IllegalStateException("no GPU address for the shadow profile counter buffer");
            }
            this.gpuAddress = holder[0];
        }

        /** Slot GPU address for the frame being built, or 0 when no slot is free (not counted this frame). */
        long acquire() {
            if (this.armed >= 0 && this.fences[this.armed] == 0) {
                //prepare built twice without a draw in between (e.g. nothing drawn): reuse the same slot
                MemoryUtil.memSet(this.mapped + (long) this.armed * SLOT_BYTES, 0, SLOT_BYTES);
                return this.gpuAddress + (long) this.armed * SLOT_BYTES;
            }
            int slot = this.next;
            long fence = this.fences[slot];
            if (fence != 0) {
                int r = org.lwjgl.opengl.GL32C.glClientWaitSync(fence, 0, 0);
                if (r != org.lwjgl.opengl.GL32C.GL_ALREADY_SIGNALED && r != org.lwjgl.opengl.GL32C.GL_CONDITION_SATISFIED) {
                    if (r == org.lwjgl.opengl.GL32C.GL_WAIT_FAILED) {
                        throw new IllegalStateException("glClientWaitSync failed");
                    }
                    this.armed = -1;
                    return 0;
                }
                org.lwjgl.opengl.GL32C.glDeleteSync(fence);
                this.fences[slot] = 0;
                long a = this.mapped + (long) slot * SLOT_BYTES;
                NvProfiler.setShadowSectionCounts(Integer.toUnsignedLong(MemoryUtil.memGetInt(a)),
                        Integer.toUnsignedLong(MemoryUtil.memGetInt(a + 4)));
            }
            MemoryUtil.memSet(this.mapped + (long) slot * SLOT_BYTES, 0, SLOT_BYTES);
            this.next = (slot + 1) % SLOTS;
            this.armed = slot;
            return this.gpuAddress + (long) slot * SLOT_BYTES;
        }

        void fenceArmed() {
            if (this.armed < 0 || this.fences[this.armed] != 0) return;
            //shader atomics -> client-mapped (coherent) memory: barrier before the fence makes them visible to the CPU
            glMemoryBarrier(org.lwjgl.opengl.GL44C.GL_CLIENT_MAPPED_BUFFER_BARRIER_BIT);
            this.fences[this.armed] = org.lwjgl.opengl.GL32C.glFenceSync(org.lwjgl.opengl.GL32C.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            this.armed = -1;
        }

        void delete() {
            for (int i = 0; i < SLOTS; i++) {
                if (this.fences[i] != 0) {
                    org.lwjgl.opengl.GL32C.glDeleteSync(this.fences[i]);
                    this.fences[i] = 0;
                }
            }
            glMakeNamedBufferNonResidentNV(this.buffer);
            glUnmapNamedBuffer(this.buffer);
            glDeleteBuffers(this.buffer);
        }
    }

    /** F3 lines (integrator: call from RenderPipeline.addDebugInfo when Iris mode is active). */
    void addDebugInfo(List<String> info) {
        info.add("LJ shadow cull: " + IrisShadowCullData.kindName(this.statKind)
                + ((this.statFlags & FLAG_IRIS_REVERSED) != 0 ? " +keep" : "")
                + ((this.statFlags & FLAG_XY_CLIP) != 0 ? " +xy" : "")
                + ((this.statFlags & FLAG_DISTANCE_CAP) != 0 ? " +cap" : "")
                + ((this.statFlags & FLAG_LIGHT_FACE_CULL) != 0 ? " +face" : "")
                + ((this.gpuFlags & FLAG_SHADOW_OCCLUSION_VALID) != 0 ? " +occlusion" : "")
                + ((this.statFlags & FLAG_LIGHT_REACH_VALID) != 0 ? " +reach" : ""));
        info.add("LJ shadow regions: " + this.statRegionsDrawn + "/" + this.statRegionsTested
                + " (frustum -" + this.statCulledFrustum + ", cap -" + this.statCulledCap + ", xy -" + this.statCulledXY
                + ") builds " + this.statBuilds + " reuse " + this.statCacheHits);
        if (this.statGuard != null) {
            info.add("LJ shadow voxel guard: " + (this.statGuardedOff != 0 ? "forced off" + guardedNames(this.statGuardedOff) : "active")
                    + " (" + this.statGuard + ")");
        }
    }

    private static String guardedNames(int f) {
        return ((f & FLAG_XY_CLIP) != 0 ? " xy" : "")
                + ((f & FLAG_DISTANCE_CAP) != 0 ? " cap" : "")
                + ((f & FLAG_LIGHT_FACE_CULL) != 0 ? " face" : "")
                + ((f & FLAG_SHADOW_OCCLUSION_VALID) != 0 ? " occlusion" : "")
                + ((f & FLAG_LIGHT_REACH_VALID) != 0 ? " light-reach" : "");
    }

    void delete() {
        if (this.deleted) return;
        this.deleted = true;
        this.cacheValid = false;
        this.keyViewport = null;
        glMakeNamedBufferNonResidentNV(this.sceneBuffer);
        glMakeNamedBufferNonResidentNV(this.commandBuffer);
        glDeleteBuffers(this.sceneBuffer);
        glDeleteBuffers(this.commandBuffer);
        if (this.profileCounters != null) {
            try { this.profileCounters.delete(); } catch (Throwable ignored) {}
            this.profileCounters = null;
        }
        MemoryUtil.nmemFree(this.sceneScratch);
        MemoryUtil.nmemFree(this.commandScratch);
    }
}
