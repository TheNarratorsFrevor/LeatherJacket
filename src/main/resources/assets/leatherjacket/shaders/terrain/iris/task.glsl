#version 460
// Nvidium x Iris: opaque (solid + cutout) task shader for the Iris gbuffer / shadow programs.
// Paired with terrain/iris/mesh_wrapper.glsl (opaque payload). Standalone program: no pack code here.
//
// Defines: NVD_QUADS_PER_MESHLET (required; MUST equal the mesh stage's value)
//          NVD_SHADOW_CLIP_TEST (optional, see nvd_sectionOutsideClip)
//          STATISTICS_SECTIONS / STATISTICS_QUADS (as the vanilla task)
// Uniform: nvd_taskMode  bits 0-1 = mode:
//                          0 = primary  (nvd_tscene.sectionVisibility bit0, per-face culling)
//                          1 = temporal ((nvd_tscene.sectionVisibility & 3) == 1, per-face culling)
//                          2 = shadow   (no visibility, skip hidden/empty, all 7 facings in one bin; the opt-in
//                                        light-face cull, cull block flag bit2, drops light-facing axis facings)
//                        bits 2-3 = quad filter (solid/cutout split, docs/IRIS_CONTRACTS.md "Solid/cutout split"):
//                          0 = all opaque quads (the pre-split behaviour, code path unchanged)
//                          1 = solid quads only (Sodium SOLID pass)  -> drawn with the Iris SOLID / SHADOW_SOLID program
//                          2 = cutout quads only (Sodium CUTOUT pass) -> drawn with the Iris cutout program
//                        The split class lives in section header.y bits 26-27 (0 none/legacy, 1 all solid,
//                        2 all cutout, 3 mixed); mixed sections have a 16 B record (per-facing solid counts, packed
//                        like renderRanges, magic 0x5C17 in .w>>16) in the quad slot after their last opaque quad.
//                        Within each facing the solid quads always precede the cutout quads.
//                        bit 4 = no statistics (depth prepass draw: the colour draw that follows counts the section)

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

    //Upstream e6e438f (mirrors terrain/task_common.glsl): empty facing bins are not emitted
    uint delta = ranges.x&0xFFFF;
    if (relChunkPos.x <= 0 && delta > 0) {
        putBinData(idx, lastIndex, fr, fr + delta);
    }
    fr += delta;

    delta = (ranges.x>>16)&0xFFFF;
    if (relChunkPos.y <= 0 && delta > 0) {
        putBinData(idx, lastIndex, fr, fr + delta);
    }
    fr += delta;

    delta = ranges.y&0xFFFF;
    if (relChunkPos.z <= 0 && delta > 0) {
        putBinData(idx, lastIndex, fr, fr + delta);
    }
    fr += delta;

    delta = (ranges.y>>16)&0xFFFF;
    if (relChunkPos.x >= 0 && delta > 0) {
        putBinData(idx, lastIndex, fr, fr + delta);
    }
    fr += delta;

    delta = ranges.z&0xFFFF;
    if (relChunkPos.y >= 0 && delta > 0) {
        putBinData(idx, lastIndex, fr, fr + delta);
    }
    fr += delta;

    delta = (ranges.z>>16)&0xFFFF;
    if (relChunkPos.z >= 0 && delta > 0) {
        putBinData(idx, lastIndex, fr, fr + delta);
    }
    fr += delta;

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

// ---- solid/cutout split -------------------------------------------------------------------------------------------
#define NVD_FILTER_ALL 0u
#define NVD_FILTER_SOLID 1u
#define NVD_FILTER_CUTOUT 2u
#define NVD_SPLIT_RECORD_MAGIC 0x5C17u

//One facing of a filtered section: solid quads are [fr, fr + solid), cutout quads [fr + solid, fr + count)
void nvd_putFacing(inout uint idx, inout uint lastIndex, uint fr, uint count, uint solid, uint qfilter) {
    solid = min(solid, count);
    uint start = qfilter == NVD_FILTER_SOLID ? fr : fr + solid;
    uint len = qfilter == NVD_FILTER_SOLID ? solid : count - solid;
    if (len != 0u) {
        putBinData(idx, lastIndex, start, start + len);
    }
}

//Filtered variant of populateTasksCulled (cull = true) / populateTasksAllFaces (cull = false). At most 7 bins.
// dropMask (cull = false only): bit i set = skip axis facing i entirely (shadow light-face cull); 0 = keep all.
// qfilter NVD_FILTER_ALL with solid = uvec4(0) emits whole facings.
void nvd_populateTasksFiltered(ivec3 relChunkPos, uvec4 ranges, uvec4 solid, uint qfilter, bool cull, uint dropMask) {
    uint idx = 0;
    uint lastIndex = 0;

    binIa = uvec4(0);
    binIb = uvec4(0);
    binVa = uvec4(0);
    binVb = uvec4(0);

    uint fr = (ranges.w>>16)&0xFFFF;
    uint c;

    c = ranges.x&0xFFFF;
    if (cull ? relChunkPos.x <= 0 : (dropMask & 1u) == 0u) nvd_putFacing(idx, lastIndex, fr, c, solid.x&0xFFFF, qfilter);
    fr += c;
    c = (ranges.x>>16)&0xFFFF;
    if (cull ? relChunkPos.y <= 0 : (dropMask & 2u) == 0u) nvd_putFacing(idx, lastIndex, fr, c, (solid.x>>16)&0xFFFF, qfilter);
    fr += c;
    c = ranges.y&0xFFFF;
    if (cull ? relChunkPos.z <= 0 : (dropMask & 4u) == 0u) nvd_putFacing(idx, lastIndex, fr, c, solid.y&0xFFFF, qfilter);
    fr += c;
    c = (ranges.y>>16)&0xFFFF;
    if (cull ? relChunkPos.x >= 0 : (dropMask & 8u) == 0u) nvd_putFacing(idx, lastIndex, fr, c, (solid.y>>16)&0xFFFF, qfilter);
    fr += c;
    c = ranges.z&0xFFFF;
    if (cull ? relChunkPos.y >= 0 : (dropMask & 16u) == 0u) nvd_putFacing(idx, lastIndex, fr, c, solid.z&0xFFFF, qfilter);
    fr += c;
    c = (ranges.z>>16)&0xFFFF;
    if (cull ? relChunkPos.z >= 0 : (dropMask & 32u) == 0u) nvd_putFacing(idx, lastIndex, fr, c, (solid.z>>16)&0xFFFF, qfilter);
    fr += c;
    c = ranges.w&0xFFFF;
    nvd_putFacing(idx, lastIndex, fr, c, solid.w&0xFFFF, qfilter);

    emitMeshlets(lastIndex);
}

uint nvd_opaqueTotal(uvec4 ranges) {
    return (ranges.x&0xFFFF) + ((ranges.x>>16)&0xFFFF)
         + (ranges.y&0xFFFF) + ((ranges.y>>16)&0xFFFF)
         + (ranges.z&0xFFFF) + ((ranges.z>>16)&0xFFFF)
         + (ranges.w&0xFFFF);
}

//Per-facing solid quad counts of a MIXED section from its split record, or uvec4(0) (= everything is cutout) if the
// record is missing/invalid. Only called for split class 3, whose geometry always has the record slot.
uvec4 nvd_loadSolidCounts(ivec4 header, uvec4 ranges) {
    uint total = (ranges.x&0xFFFF) + ((ranges.x>>16)&0xFFFF)
               + (ranges.y&0xFFFF) + ((ranges.y>>16)&0xFFFF)
               + (ranges.z&0xFFFF) + ((ranges.z>>16)&0xFFFF)
               + (ranges.w&0xFFFF);
    uint recordQuad = uint(header.w) + ((ranges.w>>16)&0xFFFF) + total;
    uvec4 rec = nvd_tscene.terrainData[recordQuad << 2];
    return (rec.w >> 16) == NVD_SPLIT_RECORD_MAGIC ? rec : uvec4(0);
}

bool shouldRenderVisible(uint sectionId) {
    uint vis = uint(nvd_tscene.sectionVisibility[sectionId]);
    if ((nvd_taskMode & 3u) == 1u) {
        //If the section was not visible last frame but is visible this frame, render it
        return (vis & 3u) == 1u;
    }
    return (vis & 1u) != 0u;
}

void main() {
    uint sectionId = gl_WorkGroupID.x;
    bool shadow = (nvd_taskMode & 3u) == 2u;
    uint reqFilter = (nvd_taskMode >> 2) & 3u;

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

    if (shadow) {
        origin = vec3(chunk<<4);
        baseOffset = uint(header.w);
        //Hidden (NvidiumAPI.hideSection) or empty (no opaque quads): nothing to cull, count or draw
        if (((header.y >> 17) & 1) != 0 || nvd_opaqueTotal(ranges) == 0u) {
            quadCount = 0;
            gl_TaskCountNV = 0;
            return;
        }
        //Solid/cutout split: pure sections are drawn whole by one of the two draws (same rule as below)
        uint shSplitClass = (uint(header.y) >> 26) & 3u;
        bool shNone = reqFilter != NVD_FILTER_ALL
                && (reqFilter == NVD_FILTER_SOLID ? (shSplitClass == 0u || shSplitClass == 2u) : shSplitClass == 1u);
        //Profiler-only section counter (cull block flag bit5): counted once per section, by the unfiltered or solid draw
        bool shCount = reqFilter != NVD_FILTER_CUTOUT && nvd_shadowProfileEnabled();
        if (shNone && !shCount) {
            quadCount = 0;
            gl_TaskCountNV = 0;
            return;
        }
        //Runtime shadow cull block (Iris frustum / distance cap / XY clip / opt-in occlusion) or the legacy compile-time clip test
        bool shCulled = nvd_sectionOutsideClip(header, chunk) || nvd_shadowOccluded(sectionId);
        if (shCount) {
            nvd_shadowProfileCount(shCulled);
        }
        if (shNone || shCulled) {
            quadCount = 0;
            gl_TaskCountNV = 0;
            return;
        }
        uint shFilter = shSplitClass == 3u ? reqFilter : NVD_FILTER_ALL;
        uint dropMask = nvd_shadowLightFaceDropMask();
        if (shFilter == NVD_FILTER_ALL && dropMask == 0u) {
            populateTasksAllFaces(ranges);
        } else {
            nvd_populateTasksFiltered(chunk, ranges, shFilter == NVD_FILTER_ALL ? uvec4(0) : nvd_loadSolidCounts(header, ranges),
                                      shFilter, false, dropMask);
        }
        return;
    }

    //Solid/cutout split: resolve the qfilter for this section's class. Pure sections need no record:
    // all-solid sections are drawn whole by the solid draw, legacy/all-cutout ones whole by the cutout draw.
    uint qfilter = reqFilter;
    if (qfilter != NVD_FILTER_ALL) {
        uint splitClass = (uint(header.y) >> 26) & 3u;
        bool none = qfilter == NVD_FILTER_SOLID ? (splitClass == 0u || splitClass == 2u) : splitClass == 1u;
        if (none) {
            quadCount = 0;
            gl_TaskCountNV = 0;
            return;
        }
        if (splitClass != 3u) {
            qfilter = NVD_FILTER_ALL;
        }
    }

    origin = vec3(chunk<<4);
    baseOffset = uint(header.w);

    #ifdef STATISTICS_SECTIONS
    //With the split, a section is counted by its first draw only (solid draw for classes 1/3, cutout draw otherwise)
    if ((nvd_taskMode & 19u) == 0u && (reqFilter != NVD_FILTER_CUTOUT || ((uint(header.y) >> 26) & 3u) == 2u || ((uint(header.y) >> 26) & 3u) == 0u)) {
        atomicAdd(nvd_tscene.statistics_buffer+1, 1);
    }
    #endif

    //Sodium's "block face culling" option off (scene flags bit1, port-plan I6): every facing bin is drawn
    ivec3 cullPos = nvd_useBlockFaceCulling() ? chunk : ivec3(0);
    if (qfilter == NVD_FILTER_ALL) {
        populateTasksCulled(cullPos, ranges);
    } else {
        nvd_populateTasksFiltered(cullPos, ranges, nvd_loadSolidCounts(header, ranges), qfilter, true, 0u);
    }

    #ifdef STATISTICS_QUADS
    if ((nvd_taskMode & 16u) == 0u) {
        atomicAdd(nvd_tscene.statistics_buffer+2, quadCount);
    }
    #endif
}
