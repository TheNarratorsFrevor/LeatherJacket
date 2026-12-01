#version 460
// LeatherJacket: shadow occlusion culling (opt-in shadow_occlusion_cull), step 1 of 3 - occluder depth.
// One workgroup per section (multi-draw-indirect over the shadow region command list, gl_WorkGroupID.x = section id).
// Draws the SOLID quads (split class 1 = whole section, class 3 = the solid part of each facing from the split
// record; classes 0/2 contribute nothing) of every section that
//   - was shadow-visible in the previous shadow frame (private shadow visibility byte bit0, never the main camera's), and
//   - passes this frame's shadow cull (the exact test the pack shadow draw uses: nvd_sectionOutsideClip).
// So every occluder is geometry the pack also draws into its shadow map this frame (see ShadowOcclusion.java for the
// correctness argument). Scene UBO: ShadowOcclusion's copy of the shadow scene with MVP = the undistorted occlusion
// ortho matrix (same x/y/w rows as the shadow MVP, own z range) and offset 144 = the shadow visibility buffer.

#extension GL_ARB_shading_language_include : enable
#pragma optionNV(unroll all)
#define UNROLL_LOOP
#extension GL_NV_mesh_shader : require
#extension GL_NV_gpu_shader5 : require
#extension GL_NV_bindless_texture : require

#extension GL_KHR_shader_subgroup_basic : require
#extension GL_KHR_shader_subgroup_ballot : require
#extension GL_KHR_shader_subgroup_vote : require

#import <leatherjacket:terrain/iris/task_scene.glsl>
#import <leatherjacket:terrain/iris/task_shadow_cull.glsl>

#define NVD_SO_QUADS_PER_MESHLET 16u
#define NVD_SO_SPLIT_RECORD_MAGIC 0x5C17u

layout(local_size_x=1) in;

// Must stay identical to occlusion/shadow/occluder_mesh.glsl
taskNV out Task {
    vec3 origin;
    uint baseOffset;
    uint quadCount;

    uvec4 binIa;
    uvec4 binIb;
    uvec4 binVa;
    uvec4 binVb;
};

void putBin(inout uint idx, inout uint lastIndex, uint offset, uint len) {
    if (len == 0u) return;
    uint id = idx++;
    if (id < 4u) {
        binIa[id] = lastIndex + len;
        binVa[id] = offset;
    } else {
        binIb[id - 4u] = lastIndex + len;
        binVb[id - 4u] = offset;
    }
    lastIndex += len;
}

void main() {
    uint sectionId = gl_WorkGroupID.x;
    quadCount = 0u;
    binIa = uvec4(0);
    binIb = uvec4(0);
    binVa = uvec4(0);
    binVb = uvec4(0);

    //Not shadow-visible last shadow frame: not an occluder this frame (conservative: fewer occluders, never more)
    if ((uint(nvd_tscene.sectionVisibility[sectionId]) & 1u) == 0u) {
        gl_TaskCountNV = 0;
        return;
    }

    ivec4 header = nvd_tscene.sectionData[sectionId].header;
    uvec4 ranges = uvec4(nvd_tscene.sectionData[sectionId].renderRanges);
    uint splitClass = (uint(header.y) >> 26) & 3u;
    //Hidden, or no solid quads known (legacy/unknown split class 0, all-cutout class 2)
    if (((header.y >> 17) & 1) != 0 || splitClass == 0u || splitClass == 2u) {
        gl_TaskCountNV = 0;
        return;
    }

    ivec3 chunk = ivec3(header.xyz)>>8;
    chunk.y &= 0x1ff;
    chunk.y <<= 32-9;
    chunk.y >>= 32-9;
    chunk -= nvd_tscene.chunkPosition.xyz;

    //Only geometry the pack shadow draw also draws this frame
    if (nvd_sectionOutsideClip(header, chunk)) {
        gl_TaskCountNV = 0;
        return;
    }

    uint c0 = ranges.x&0xFFFFu, c1 = (ranges.x>>16)&0xFFFFu, c2 = ranges.y&0xFFFFu, c3 = (ranges.y>>16)&0xFFFFu;
    uint c4 = ranges.z&0xFFFFu, c5 = (ranges.z>>16)&0xFFFFu, c6 = ranges.w&0xFFFFu;
    uint total = c0 + c1 + c2 + c3 + c4 + c5 + c6;
    uint fr = (ranges.w>>16)&0xFFFFu;
    if (total == 0u) {
        gl_TaskCountNV = 0;
        return;
    }

    uint idx = 0u;
    uint lastIndex = 0u;
    if (splitClass == 1u) {
        //All opaque quads are solid: the 7 facings are contiguous
        putBin(idx, lastIndex, fr, total);
    } else {
        //Mixed: per-facing solid counts from the split record (solid quads precede cutout quads within a facing).
        // Missing/invalid record -> no occluders from this section.
        uvec4 rec = nvd_tscene.terrainData[(uint(header.w) + fr + total) << 2];
        if ((rec.w >> 16) != NVD_SO_SPLIT_RECORD_MAGIC) {
            gl_TaskCountNV = 0;
            return;
        }
        putBin(idx, lastIndex, fr, min(rec.x&0xFFFFu, c0));       fr += c0;
        putBin(idx, lastIndex, fr, min((rec.x>>16)&0xFFFFu, c1)); fr += c1;
        putBin(idx, lastIndex, fr, min(rec.y&0xFFFFu, c2));       fr += c2;
        putBin(idx, lastIndex, fr, min((rec.y>>16)&0xFFFFu, c3)); fr += c3;
        putBin(idx, lastIndex, fr, min(rec.z&0xFFFFu, c4));       fr += c4;
        putBin(idx, lastIndex, fr, min((rec.z>>16)&0xFFFFu, c5)); fr += c5;
        putBin(idx, lastIndex, fr, min(rec.w&0xFFFFu, c6));
    }

    origin = vec3(chunk<<4);
    baseOffset = uint(header.w);
    quadCount = lastIndex;
    gl_TaskCountNV = (lastIndex + NVD_SO_QUADS_PER_MESHLET - 1u) / NVD_SO_QUADS_PER_MESHLET;
}
