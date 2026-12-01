#version 460
// Nvidium x Iris: translucent task shader for the Iris gbuffer-translucent / shadow-translucent programs.
// Paired with terrain/iris/mesh_wrapper.glsl compiled with NVD_TRANSLUCENT. Standalone program.
//
// Defines: NVD_QUADS_PER_MESHLET (required; MUST equal the mesh stage's value)
//          TRANSLUCENCY_SORTING_SECTIONS (section order redirect, modes 0/1 only)
//          TRANSLUCENCY_SORTING_QUADS is IGNORED here: the Iris mesh wrapper never swaps quads on the GPU,
//          quad order comes from the build-time CPU sort.
//          NVD_SHADOW_CLIP_TEST (optional, see task_shadow_cull.glsl)
// Uniform: nvd_taskMode  0 = primary  (nvd_tscene.sectionVisibility bit0)
//                        1 = temporal ((nvd_tscene.sectionVisibility & 3) == 1)
//                        2 = shadow   (no visibility, no sort redirect, skip hidden/empty)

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

// Must stay identical (block name + members) to the NVD_TRANSLUCENT payload in terrain/iris/mesh_wrapper.glsl
taskNV out Task {
    vec4 originAndBaseData;
    uint quadCount;
};

bool shouldRenderVisible(uint sectionId) {
    uint vis = uint(nvd_tscene.sectionVisibility[sectionId]);
    if (nvd_taskMode == 1u) {
        return (vis & 3u) == 1u;
    }
    return (vis & 1u) != 0u;
}

void main() {
    uint sectionId = gl_WorkGroupID.x;
    bool shadow = nvd_taskMode == 2u;

    #ifdef TRANSLUCENCY_SORTING_SECTIONS
    if (!shadow) {
        //Compute indirection for translucency sorting (far -> near within the region)
        ivec4 sortHeader = nvd_tscene.sectionData[sectionId].header;
        sectionId &= ~0xFFu;
        sectionId |= uint((sortHeader.y>>18)&0xFF);
    }
    #endif

    if (!shadow && !shouldRenderVisible(sectionId)) {
        gl_TaskCountNV = 0;
        return;
    }

    ivec4 header = nvd_tscene.sectionData[sectionId].header;
    uint baseDataOffset = uint(header.w);
    ivec3 chunk = ivec3(header.xyz)>>8;
    chunk.y &= 0x1ff;
    chunk.y <<= 32-9;
    chunk.y >>= 32-9;
    chunk -= nvd_tscene.chunkPosition.xyz;

    originAndBaseData.xyz = vec3(chunk<<4);
    originAndBaseData.w = uintBitsToFloat(baseDataOffset);

    quadCount = uint((nvd_tscene.sectionData[sectionId].renderRanges.w>>16)&0xFFFF);

    if (shadow && (((header.y >> 17) & 1) != 0 || quadCount == 0u || nvd_sectionOutsideClip(header, chunk) || nvd_shadowOccluded(sectionId))) {
        quadCount = 0;
        gl_TaskCountNV = 0;
        return;
    }

    //Emit enough mesh shaders such that every quad is covered by one meshlet slot
    gl_TaskCountNV = (quadCount + uint(NVD_QUADS_PER_MESHLET) - 1u) / uint(NVD_QUADS_PER_MESHLET);

    #ifdef STATISTICS_QUADS
    if (!shadow) {
        atomicAdd(nvd_tscene.statistics_buffer+2, quadCount);
    }
    #endif
}
