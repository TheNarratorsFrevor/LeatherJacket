// Nvidium x Iris: per-section culling for the shadow task mode (nvd_taskMode == 2).
// Imported by terrain/iris/task.glsl and terrain/iris/translucent_task.glsl after terrain/iris/task_scene.glsl.
// The hook both task shaders call is nvd_sectionOutsideClip(header, relChunk); it is only evaluated in shadow mode.
//
// 1. Runtime culling (always compiled; driven by the shadow cull block, nvd_tscene.shadowCull, written every shadow
//    frame by ShadowPass.java; no program rebuild when a config option changes). Layout (frozen perf contract):
//      [0] h0 = { float boxHalf (blocks, +inf = none); uint planeCount; uint flags; float xySlack }
//      [1] h1 = { vec3 lightDir (unit, world axes, terrain -> light); float distanceCapBlocks (+inf = none) }
//      [2..14] planes[13] (a, b, c, w): inside iff dot(abc, p) + w >= 0, p relative to the camera
//      [15] h2 = { float keepHalf (Iris reversed voxel keep box, blocks; read only with bit6); 0, 0, 0 reserved }
//      [16] h3 = { int originX, originY, originZ (absolute section coords); uint size x | y<<8 | z<<16 } (light-reach
//                grid, read only with bit7)
//      flags: bit0 Iris frustum cull, bit1 XY clip, bit2 light-face cull (nvd_shadowLightFaceDropMask, opaque
//             task only), bit3 distance cap, bit4 shadow occlusion results valid (nvd_shadowOccluded: scene
//             offset 144 then points at ShadowOcclusion's private shadow visibility buffer, bit0 = visible),
//             bit5 profiler section counters (extension; set only with -Dnvidium.profile: statistics_buffer at
//             scene offset 184 then points at ShadowPass's u32 {drawn, culled} slot; shadow mode never uses it otherwise),
//             bit6 Iris reversed frustum (only together with bit0), bit7 light-reach results valid
//             (nvd_shadowLightUnreached: scene offset 136 then points at ShadowLightReach's byte grid; ShadowPass never
//             sets bits 1-4/7 for packs that voxelize in the shadow pass)
//    All tests use the FULL 16^3 section box (+NVD_SHADOW_CULL_MARGIN blocks), never the tight geometry box, so
//    waving / displacement in the pack's shadow vertex shader stays covered.
//    - Iris frustum (bit0): exactly Iris's Sodium-side test (MixinAdvancedShadowCullingFrustum.testAab):
//      BoxCuller.isCulledSodium (symmetric +-boxHalf box around the camera) || p-vertex test failing for any plane
//      (AdvancedShadowCullingFrustum.checkCornerVisibility: plane.x < 0 ? min : max ...; outside if dot < -w).
//      With bit6 (ReversedAdvancedShadowCullingFrustum.testAab): boxHalf is Iris's distanceCuller (culls), then a box
//      touching the voxel keep cube (+-keepHalf, Iris boxCuller) is kept without the plane test, else the planes.
//    - Distance cap (bit3): the same box test against +-distanceCapBlocks.
//    - XY clip (bit1): light-space test with the scene MVP; culled only if all 8 corners are outside the
//      same x or y clip plane, |c| <= xySlack * w. Z is never tested (packs squash shadow depth). Opt-in: shadow
//      distortion can pull geometry outside the undistorted square back into the map (see IRIS_CONTRACTS.md).
//
// 2. Legacy compile-time test NVD_SHADOW_CLIP_TEST (never defined by Java; kept for experiments): full MVP clip of
//    the tight geometry box, NVD_SHADOW_CLIP_SLACK widens the planes, NVD_SHADOW_CLIP_XY_ONLY skips near/far.

#define NVD_SC_FLAG_IRIS      1u
#define NVD_SC_FLAG_XY        2u
#define NVD_SC_FLAG_LIGHTFACE 4u
#define NVD_SC_FLAG_DISTCAP   8u
#define NVD_SC_FLAG_OCCLUSION 16u
#define NVD_SC_FLAG_PROFILE   32u
#define NVD_SC_FLAG_REVERSED  64u
#define NVD_SC_FLAG_LIGHTREACH 128u
#define NVD_SC_MAX_PLANES     13u
#define NVD_SHADOW_CULL_MARGIN 0.5
// Boxes at or above this half size count as "no box" (robust against +inf handling)
#define NVD_SC_NO_BOX 1.0e30

// true if the box [lo, hi] lies completely outside the camera-centred cube of half size h
bool nvd_scOutsideCube(vec3 lo, vec3 hi, float h) {
    return h < NVD_SC_NO_BOX && (any(greaterThan(lo, vec3(h))) || any(lessThan(hi, vec3(-h))));
}

bool nvd_sectionOutsideShadowCull(ivec3 relChunk) {
    vec4 h0 = nvd_tscene.shadowCull[0];
    uint flags = floatBitsToUint(h0.z);
    if ((flags & (NVD_SC_FLAG_IRIS | NVD_SC_FLAG_XY | NVD_SC_FLAG_DISTCAP)) == 0u) {
        return false;
    }

    // Section box relative to the chunk the scene MVP is built around (task 'origin' space) ...
    vec3 clo = vec3(relChunk << 4) - NVD_SHADOW_CULL_MARGIN;
    vec3 chi = clo + (16.0 + 2.0 * NVD_SHADOW_CULL_MARGIN);
    // ... and relative to the camera (subchunkOffset = -(camera - cameraChunk*16))
    vec3 lo = clo + nvd_tscene.subchunkOffset.xyz;
    vec3 hi = chi + nvd_tscene.subchunkOffset.xyz;

    if ((flags & NVD_SC_FLAG_IRIS) != 0u) {
        if (nvd_scOutsideCube(lo, hi, h0.x)) {
            return true;
        }
        // Reversed: anything touching the voxel keep cube is drawn regardless of the planes (Iris returns true there;
        // the distance cap / XY clip below are forced off for such packs by the voxelization guard)
        bool keep = (flags & NVD_SC_FLAG_REVERSED) != 0u && !nvd_scOutsideCube(lo, hi, nvd_tscene.shadowCull[15].x);
        uint planeCount = keep ? 0u : min(floatBitsToUint(h0.y), NVD_SC_MAX_PLANES);
        for (uint i = 0u; i < planeCount; i++) {
            vec4 plane = nvd_tscene.shadowCull[2u + i];
            // p-vertex: the corner furthest along the plane normal (JOML / Iris: plane.x < 0 ? min : max)
            vec3 pv = mix(lo, hi, greaterThanEqual(plane.xyz, vec3(0.0)));
            if (dot(plane.xyz, pv) < -plane.w) {
                return true;
            }
        }
    }

    if ((flags & NVD_SC_FLAG_DISTCAP) != 0u) {
        if (nvd_scOutsideCube(lo, hi, nvd_tscene.shadowCull[1].w)) {
            return true;
        }
    }

    if ((flags & NVD_SC_FLAG_XY) != 0u) {
        float slack = max(h0.w, 1.0);
        // bit i set = every corner so far is outside xy plane i
        uint outside = 0xFu;
        for (int i = 0; i < 8; i++) {
            vec3 c = vec3((i & 1) != 0 ? chi.x : clo.x, (i & 2) != 0 ? chi.y : clo.y, (i & 4) != 0 ? chi.z : clo.z);
            vec4 p = nvd_tscene.MVP * vec4(c, 1.0);
            float w = p.w * slack;
            uint o = 0u;
            o |= (p.x < -w) ? 1u : 0u;
            o |= (p.x >  w) ? 2u : 0u;
            o |= (p.y < -w) ? 4u : 0u;
            o |= (p.y >  w) ? 8u : 0u;
            outside &= o;
        }
        if (outside != 0u) {
            return true;
        }
    }
    return false;
}

#ifdef NVD_SHADOW_CLIP_TEST
#ifndef NVD_SHADOW_CLIP_SLACK
#define NVD_SHADOW_CLIP_SLACK 1.0
#endif

bool nvd_sectionOutsideClipLegacy(ivec4 header, ivec3 relChunk) {
    //header.xyz bits 0-3 = min block, bits 4-7 = size-1 (block space inside the section)
    ivec3 minB = ivec3(header.x & 15, header.y & 15, header.z & 15);
    ivec3 sizeB = ivec3((header.x >> 4) & 15, (header.y >> 4) & 15, (header.z >> 4) & 15);
    vec3 lo = vec3((relChunk << 4) + minB);
    vec3 hi = lo + vec3(sizeB + 1);
    //Slightly enlarge the box to stay conservative against float error
    lo -= 0.0625;
    hi += 0.0625;

    //bit i set = every corner so far is outside plane i
    uint outside = 0x3Fu;
    for (int i = 0; i < 8; i++) {
        vec3 c = vec3((i & 1) != 0 ? hi.x : lo.x, (i & 2) != 0 ? hi.y : lo.y, (i & 4) != 0 ? hi.z : lo.z);
        vec4 p = nvd_tscene.MVP * vec4(c, 1.0);
        float w = p.w * NVD_SHADOW_CLIP_SLACK;
        uint o = 0u;
        o |= (p.x < -w) ? 1u : 0u;
        o |= (p.x >  w) ? 2u : 0u;
        o |= (p.y < -w) ? 4u : 0u;
        o |= (p.y >  w) ? 8u : 0u;
        #ifndef NVD_SHADOW_CLIP_XY_ONLY
        o |= (p.z < -w) ? 16u : 0u;
        o |= (p.z >  w) ? 32u : 0u;
        #endif
        outside &= o;
    }
    return outside != 0u;
}
#else
bool nvd_sectionOutsideClipLegacy(ivec4 header, ivec3 relChunk) {
    return false;
}
#endif

// ---- opt-in light-face cull (perf plan §4.2) ----
// Axis facings (Sodium ModelQuadFacing order: +X, +Y, +Z, -X, -Y, -Z, unassigned) whose normal points towards the
// light are dropped from the shadow pass; the shadow map then stores the far (away-from-light) side of solid
// geometry. The unassigned facing (foliage, cross quads, non axis-aligned) is always kept.
// Returns a mask of facings to drop (bit i = facing i), 0 when the flag is off.
#define NVD_SC_LIGHTFACE_EPS 1.0e-3
uint nvd_shadowLightFaceDropMask() {
    vec4 h0 = nvd_tscene.shadowCull[0];
    if ((floatBitsToUint(h0.z) & NVD_SC_FLAG_LIGHTFACE) == 0u) {
        return 0u;
    }
    vec3 l = nvd_tscene.shadowCull[1].xyz;
    uint m = 0u;
    m |= l.x >  NVD_SC_LIGHTFACE_EPS ? 1u  : 0u;
    m |= l.y >  NVD_SC_LIGHTFACE_EPS ? 2u  : 0u;
    m |= l.z >  NVD_SC_LIGHTFACE_EPS ? 4u  : 0u;
    m |= l.x < -NVD_SC_LIGHTFACE_EPS ? 8u  : 0u;
    m |= l.y < -NVD_SC_LIGHTFACE_EPS ? 16u : 0u;
    m |= l.z < -NVD_SC_LIGHTFACE_EPS ? 32u : 0u;
    return m;
}

// ---- profiler-only shadow section counters (cull block flag bit5) ----
bool nvd_shadowProfileEnabled() {
    return (floatBitsToUint(nvd_tscene.shadowCull[0].z) & NVD_SC_FLAG_PROFILE) != 0u;
}

void nvd_shadowProfileCount(bool culled) {
    if (culled) {
        atomicAdd(nvd_tscene.statistics_buffer+1, 1);
    } else {
        atomicAdd(nvd_tscene.statistics_buffer, 1);
    }
}

// ---- opt-in shadow occlusion cull (perf plan §4.3, config shadow_occlusion_cull, cull block flag bit4) ----
// Only when ShadowOcclusion ran successfully for this shadow frame's command list: nvd_tscene.sectionVisibility is then
// the PRIVATE shadow visibility buffer (never the main camera's), bit0 = the section box passed the light-space depth
// test against last frame's visible solid occluders. With bit4 clear nothing is read (strict no-op).
bool nvd_shadowOccluded(uint sectionId) {
    if ((floatBitsToUint(nvd_tscene.shadowCull[0].z) & NVD_SC_FLAG_OCCLUSION) == 0u) {
        return false;
    }
    return (uint(nvd_tscene.sectionVisibility[sectionId]) & 1u) == 0u;
}

// ---- opt-in light-reach cull (plan2 §1.1 W1, config shadow_light_reach_cull, cull block flag bit7) ----
// ShadowLightReach (CPU worker, Sodium section connectivity) marks the sections no light ray within the current cone can
// reach through non-opaque blocks: their geometry is always behind a drawn opaque face along the light, so it can never
// win the shadow depth test. Byte grid (1 = unreached) at scene offset 136, origin/size in h3; anything outside the grid
// is drawn. With bit7 clear nothing is read (strict no-op).
bool nvd_shadowLightUnreached(ivec3 relChunk) {
    if ((floatBitsToUint(nvd_tscene.shadowCull[0].z) & NVD_SC_FLAG_LIGHTREACH) == 0u) {
        return false;
    }
    ivec4 g = floatBitsToInt(nvd_tscene.shadowCull[16]);
    ivec3 dims = (ivec3(g.w) >> ivec3(0, 8, 16)) & 0xFF;
    ivec3 p = relChunk + nvd_tscene.chunkPosition.xyz - g.xyz;
    if (any(lessThan(p, ivec3(0))) || any(greaterThanEqual(p, dims))) {
        return false;
    }
    return uint(nvd_tscene.shadowLightReach[p.x + dims.x * (p.z + dims.z * p.y)]) != 0u;
}

// Hook called by both task shaders in shadow mode only (nvd_tscene.shadowCull is only valid in the shadow scene).
bool nvd_sectionOutsideClip(ivec4 header, ivec3 relChunk) {
    return nvd_sectionOutsideShadowCull(relChunk) || nvd_shadowLightUnreached(relChunk)
        || nvd_sectionOutsideClipLegacy(header, relChunk);
}
