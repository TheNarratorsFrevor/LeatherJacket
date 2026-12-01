#version 460
// LeatherJacket: shadow occlusion culling, step 3 of 3 - section box test against the dilated occluder depth.
// Mesh-only program, one workgroup (8 invocations = 8 box corners) per section (multi-draw-indirect over the shadow
// region command list). Depth test LEQUAL, no depth/colour writes, GL_REPRESENTATIVE_FRAGMENT_TEST_NV; the fragment
// stage sets the section's shadow visibility bit0. Writes ONLY the private shadow visibility buffer (scene offset 144
// of ShadowOcclusion's scene copy), never any main-camera buffer.
//   - The box is the section's tight geometry box expanded by NVD_SO_SLACK blocks on every side (covers waving /
//     displacement in the pack shadow vertex shader, for occluders and occludees alike).
//   - A box with any corner outside the occlusion clip volume (outside the undistorted shadow square in x/y, or the
//     depth range) is marked visible directly: nothing is known about the part we cannot see.
//   - Empty / hidden sections get bit0 = 0 (they draw nothing anyway).
// Visibility byte: (history << 1) | visibleThisFrame, like the main camera's section visibility.

#extension GL_ARB_shading_language_include : enable
#pragma optionNV(unroll all)
#define UNROLL_LOOP
#extension GL_NV_mesh_shader : require
#extension GL_NV_gpu_shader5 : require
#extension GL_NV_bindless_texture : require

#import <leatherjacket:occlusion/scene.glsl>

#ifndef NVD_SO_SLACK
#define NVD_SO_SLACK 2.0
#endif

layout(local_size_x = 8) in;
layout(triangles, max_vertices=8, max_primitives=12) out;

const uint PILUTA[] = {0, 3, 6, 0, 1, 7, 4, 5};
const uint PILUTB[] = {1, 2, 6, 4, 0, 7, 6, 4};
const uint PILUTC[] = {2, 0, 4, 5, 1, 3, 7, 2};
const uint PILUTD[] = {1, 2, 0, 5, 5, 1, 7, 7};
const uint PILUTE[] = {6, 2, 3, 7};

shared uint nvd_outside;

void main() {
    uint sectionId = gl_WorkGroupID.x;
    uint lid = gl_LocalInvocationID.x;
    //Read before the first barrier: invocation 0 rewrites this byte after it
    uint lastData = uint(sectionVisibility[sectionId]);
    ivec4 header = sectionData[sectionId].header;
    if (lid == 0u) {
        nvd_outside = 0u;
    }
    barrier();

    if (sectionEmpty(header) || (header.y&(1<<17)) != 0) {
        if (lid == 0u) {
            sectionVisibility[sectionId] = uint8_t(lastData<<1);
            gl_PrimitiveCountNV = 0;
        }
        return;
    }

    vec3 mins = vec3(header.xyz&0xF) - NVD_SO_SLACK;
    vec3 maxs = vec3(header.xyz&0xF) + vec3((header.xyz>>4)&0xF) + 1.0 + NVD_SO_SLACK;
    ivec3 chunk = ivec3(header.xyz)>>8;
    chunk.y &= 0x1ff;
    chunk.y <<= 32-9;
    chunk.y >>= 32-9;
    vec3 base = vec3((chunk - chunkPosition.xyz)<<4);

    vec3 corner = base + vec3((lid&1u)==0u?mins.x:maxs.x, (lid&4u)==0u?mins.y:maxs.y, (lid&2u)==0u?mins.z:maxs.z);
    vec4 p = MVP*vec4(corner, 1.0);
    gl_MeshVerticesNV[lid].gl_Position = p;
    //Outside the occlusion target (x/y beyond the shadow square or z beyond the depth range): unknown -> visible
    if (!(all(lessThanEqual(abs(p.xyz), vec3(p.w))) && p.w > 0.0)) {
        atomicOr(nvd_outside, 1u);
    }
    barrier();

    if (nvd_outside != 0u) {
        if (lid == 0u) {
            sectionVisibility[sectionId] = uint8_t((lastData<<1)|1u);
            gl_PrimitiveCountNV = 0;
        }
        return;
    }

    int prim = int((sectionId<<8) | ((lastData<<1)&0xFFu) | 1u);
    gl_PrimitiveIndicesNV[(lid<<2)|0u] = PILUTA[lid];
    gl_PrimitiveIndicesNV[(lid<<2)|1u] = PILUTB[lid];
    gl_PrimitiveIndicesNV[(lid<<2)|2u] = PILUTC[lid];
    gl_PrimitiveIndicesNV[(lid<<2)|3u] = PILUTD[lid];
    gl_MeshPrimitivesNV[lid].gl_PrimitiveID = prim;
    if (lid < 4u) {
        gl_PrimitiveIndicesNV[(8u*4u)+lid] = PILUTE[lid];
        gl_MeshPrimitivesNV[lid+8u].gl_PrimitiveID = prim;
    }
    if (lid == 0u) {
        //Cleared here, set by the fragment stage if any box fragment passes the depth test
        sectionVisibility[sectionId] = uint8_t(lastData<<1);
        gl_PrimitiveCountNV = 12;
    }
}
