#version 460
// Nvidium x Iris: opaque (solid + cutout) task shader for the Iris gbuffer / shadow programs.
// Paired with terrain/iris/mesh_wrapper.glsl (opaque payload). Standalone program: no pack code here.
//
// Defines: NVD_QUADS_PER_MESHLET (required; MUST equal the mesh stage's value)
//          NVD_SHADOW_CLIP_TEST (optional, see nvd_sectionOutsideClip)
//          STATISTICS_SECTIONS / STATISTICS_QUADS (as the vanilla task)
// Uniform: nvd_taskMode  0 = primary  (nvd_tscene.sectionVisibility bit0, per-face culling)
//                        1 = temporal ((nvd_tscene.sectionVisibility & 3) == 1, per-face culling)
//                        2 = shadow   (no visibility, skip hidden/empty, all 7 facings in one bin)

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

#ifndef NVD_QUADS_PER_MESHLET
#error NVD_QUADS_PER_MESHLET must be defined (8 or 4) and match the mesh stage
#endif

#import <leatherjacket:terrain/iris/task_shadow_cull.glsl>

//This is 1 since each task shader workgroup -> multiple meshlets
layout(local_size_x=1) in;

uniform uint nvd_taskMode;

// Must stay identical (block name + members) to the payload in terrain/iris/mesh_wrapper.glsl
taskNV out Task {
    vec3 origin;
    uint baseOffset;
    uint quadCount;

    //Binary search indexs and data
    uvec4 binIa;
    uvec4 binIb;
    uvec4 binVa;
    uvec4 binVb;
};

void putBinData(inout uint idx, inout uint lastIndex, uint offset, uint nextOffset) {
    uint len = nextOffset - offset;
    uint id = idx++;
    if (id < 4) {
        binIa[id] = lastIndex + len;
        binVa[id] = offset;
    } else {
        binIb[id - 4] = lastIndex + len;
        binVb[id - 4] = offset;
    }
    lastIndex += len;
}

void emitMeshlets(uint quads) {
    quadCount = quads;
    //Emit enough mesh shaders such that every quad is covered by one meshlet slot
    gl_TaskCountNV = (quads + uint(NVD_QUADS_PER_MESHLET) - 1u) / uint(NVD_QUADS_PER_MESHLET);
}

//Populate the tasks with respect to the chunk face visibility (same culling as terrain/task_common.glsl)
void populateTasksCulled(ivec3 relChunkPos, uvec4 ranges) {
    uint idx = 0;
    uint lastIndex = 0;

    binIa = uvec4(0);
    binIb = uvec4(0);
    binVa = uvec4(0);
    binVb = uvec4(0);

    uint fr = (ranges.w>>16)&0xFFFF;

    if (relChunkPos.x <= 0) {
        putBinData(idx, lastIndex, fr, fr + (ranges.x&0xFFFF));
    }
    fr += ranges.x&0xFFFF;

    if (relChunkPos.y <= 0) {
        putBinData(idx, lastIndex, fr, fr + ((ranges.x>>16)&0xFFFF));
    }
    fr += (ranges.x>>16)&0xFFFF;

    if (relChunkPos.z <= 0) {
        putBinData(idx, lastIndex, fr, fr + (ranges.y&0xFFFF));
    }
    fr += ranges.y&0xFFFF;

    if (relChunkPos.x >= 0) {
        putBinData(idx, lastIndex, fr, fr + ((ranges.y>>16)&0xFFFF));
    }
    fr += (ranges.y>>16)&0xFFFF;

    if (relChunkPos.y >= 0) {
        putBinData(idx, lastIndex, fr, fr + (ranges.z&0xFFFF));
    }
    fr += ranges.z&0xFFFF;

    if (relChunkPos.z >= 0) {
        putBinData(idx, lastIndex, fr, fr + ((ranges.z>>16)&0xFFFF));
    }
    fr += (ranges.z>>16)&0xFFFF;

    putBinData(idx, lastIndex, fr, fr + (ranges.w&0xFFFF));

    emitMeshlets(lastIndex);
}

//Shadow: all 7 facings are contiguous after the translucent quads, so they form a single bin
void populateTasksAllFaces(uvec4 ranges) {
    uint idx = 0;
    uint lastIndex = 0;

    binIa = uvec4(0);
    binIb = uvec4(0);
    binVa = uvec4(0);
    binVb = uvec4(0);

    uint fr = (ranges.w>>16)&0xFFFF;
    uint total = (ranges.x&0xFFFF) + ((ranges.x>>16)&0xFFFF)
               + (ranges.y&0xFFFF) + ((ranges.y>>16)&0xFFFF)
               + (ranges.z&0xFFFF) + ((ranges.z>>16)&0xFFFF)
               + (ranges.w&0xFFFF);

    putBinData(idx, lastIndex, fr, fr + total);

    emitMeshlets(lastIndex);
}

bool shouldRenderVisible(uint sectionId) {
    uint vis = uint(nvd_tscene.sectionVisibility[sectionId]);
    if (nvd_taskMode == 1u) {
        //If the section was not visible last frame but is visible this frame, render it
        return (vis & 3u) == 1u;
    }
    return (vis & 1u) != 0u;
}

void main() {
    uint sectionId = gl_WorkGroupID.x;
    bool shadow = nvd_taskMode == 2u;

    if (!shadow && !shouldRenderVisible(sectionId)) {
        //Early exit if the section isnt visible
        gl_TaskCountNV = 0;
        return;
    }

    ivec4 header = nvd_tscene.sectionData[sectionId].header;
    uvec4 ranges = uvec4(nvd_tscene.sectionData[sectionId].renderRanges);

    ivec3 chunk = ivec3(header.xyz)>>8;
    chunk.y &= 0x1ff;
    chunk.y <<= 32-9;
    chunk.y >>= 32-9;
    chunk -= nvd_tscene.chunkPosition.xyz;

    origin = vec3(chunk<<4);
    baseOffset = uint(header.w);

    if (shadow) {
        //Hidden (NvidiumAPI.hideSection) or culled by the optional clip test: emit nothing.
        //Empty sections have all range counts at 0 and so emit no meshlets.
        if (((header.y >> 17) & 1) != 0 || nvd_sectionOutsideClip(header, chunk)) {
            quadCount = 0;
            gl_TaskCountNV = 0;
            return;
        }
        populateTasksAllFaces(ranges);
        return;
    }

    #ifdef STATISTICS_SECTIONS
    if (nvd_taskMode == 0u) {
        atomicAdd(nvd_tscene.statistics_buffer+1, 1);
    }
    #endif

    populateTasksCulled(chunk, ranges);

    #ifdef STATISTICS_QUADS
    atomicAdd(nvd_tscene.statistics_buffer+2, quadCount);
    #endif
}
