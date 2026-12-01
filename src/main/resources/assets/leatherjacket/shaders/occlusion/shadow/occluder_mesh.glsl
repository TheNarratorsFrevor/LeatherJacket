#version 460
// LeatherJacket: shadow occlusion culling, occluder depth mesh stage (positions only, no pack code).
// 16 quads per meshlet, one quad per invocation. Payload identical to occlusion/shadow/occluder_task.glsl.
// nvd_irisZRow = row 2 (z) of the UNSQUASHED Iris shadow MVP (projection * modelView * subchunk translation): the fragment
// stage drops occluder fragments outside Iris's own near/far range, so an occluder never hides anything the pack's
// shadow map would still contain because the occluder itself is clipped there (pack z squashing only widens that range).

#extension GL_ARB_shading_language_include : enable
#pragma optionNV(unroll all)
#define UNROLL_LOOP
#extension GL_NV_mesh_shader : require
#extension GL_NV_gpu_shader5 : require
#extension GL_NV_bindless_texture : require

#import <leatherjacket:terrain/iris/task_scene.glsl>
#define Vertex uvec4
#import <leatherjacket:terrain/vertex_format.glsl>

layout(local_size_x = 16) in;
layout(triangles, max_vertices=64, max_primitives=32) out;

uniform vec4 nvd_irisZRow;
layout(location = 0) out float nvd_irisZ[];

taskNV in Task {
    vec3 origin;
    uint baseOffset;
    uint quadCount;

    uvec4 binIa;
    uvec4 binIb;
    uvec4 binVa;
    uvec4 binVb;
};

uint getOffset() {
    uint gii = gl_GlobalInvocationID.x;
    if (gii < binIa.x) {
        return binVa.x + gii + baseOffset;
    } else if (gii < binIa.y) {
        return binVa.y + (gii - binIa.x) + baseOffset;
    } else if (gii < binIa.z) {
        return binVa.z + (gii - binIa.y) + baseOffset;
    } else if (gii < binIa.w) {
        return binVa.w + (gii - binIa.z) + baseOffset;
    } else if (gii < binIb.x) {
        return binVb.x + (gii - binIa.w) + baseOffset;
    } else if (gii < binIb.y) {
        return binVb.y + (gii - binIb.x) + baseOffset;
    } else if (gii < binIb.z) {
        return binVb.z + (gii - binIb.y) + baseOffset;
    } else if (gii < binIb.w) {
        return binVb.w + (gii - binIb.z) + baseOffset;
    }
    return uint(-1);
}

void main() {
    if (gl_LocalInvocationID.x == 0) {
        gl_PrimitiveCountNV = min(uint(int(quadCount)-int(gl_WorkGroupID.x<<4))<<1, 32u);//2 triangles per quad
    }
    uint id = getOffset();
    if (id == uint(-1)) {
        return;
    }
    uint primBase = gl_LocalInvocationID.x * 6;
    uint vertexBase = gl_LocalInvocationID.x<<2;
    gl_PrimitiveIndicesNV[primBase+0] = vertexBase+0;
    gl_PrimitiveIndicesNV[primBase+1] = vertexBase+1;
    gl_PrimitiveIndicesNV[primBase+2] = vertexBase+2;
    gl_PrimitiveIndicesNV[primBase+3] = vertexBase+2;
    gl_PrimitiveIndicesNV[primBase+4] = vertexBase+3;
    gl_PrimitiveIndicesNV[primBase+5] = vertexBase+0;
    for (uint i = 0u; i < 4u; i++) {
        Vertex V = nvd_tscene.terrainData[(id<<2) + i];
        vec3 pos = decodeVertexPosition(V) + origin;
        gl_MeshVerticesNV[vertexBase + i].gl_Position = nvd_tscene.MVP*vec4(pos, 1.0);
        nvd_irisZ[vertexBase + i] = dot(nvd_irisZRow, vec4(pos, 1.0));
    }
}
