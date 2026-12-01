// Nvidium x Iris: optional per-section clip test for the shadow task mode (nvd_taskMode == 2).
// Imported by terrain/iris/task.glsl and terrain/iris/translucent_task.glsl after terrain/iris/task_scene.glsl.
//
// The test transforms the 8 corners of the section's block AABB by the scene MVP (for the shadow
// pass: shadowProjection * shadowModelView * translate(subchunk delta)) and rejects the section only
// if all corners lie outside the same clip plane (homogeneous plane test, valid for any w sign).
//
// It is OFF unless NVD_SHADOW_CLIP_TEST is defined, because shader packs post-process the shadow
// gl_Position in their shadow vertex shader (shadow distortion, z squashing). Those transforms can
// pull geometry that lies outside the undistorted clip volume back inside the shadow map, so a test
// against the plain MVP is not conservative for them. Region-level culling against Iris's own shadow
// frustum still happens on the CPU. NVD_SHADOW_CLIP_SLACK (default 1.0) widens the x/y/z planes
// (|c| <= slack * w); defining NVD_SHADOW_CLIP_XY_ONLY skips the near/far planes.

#ifdef NVD_SHADOW_CLIP_TEST
#ifndef NVD_SHADOW_CLIP_SLACK
#define NVD_SHADOW_CLIP_SLACK 1.0
#endif

bool nvd_sectionOutsideClip(ivec4 header, ivec3 relChunk) {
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
bool nvd_sectionOutsideClip(ivec4 header, ivec3 relChunk) {
    return false;
}
#endif
