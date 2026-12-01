#version 460
// LeatherJacket: shadow occlusion culling, section box test fragment stage (see test_mesh.glsl).
#extension GL_ARB_shading_language_include : enable
#pragma optionNV(unroll all)
#define UNROLL_LOOP
#extension GL_NV_gpu_shader5 : require
#extension GL_NV_bindless_texture : require
#extension GL_NV_shader_buffer_load : require

#import <leatherjacket:occlusion/scene.glsl>
layout(early_fragment_tests) in;

void main() {
    //gl_PrimitiveID = (sectionId << 8) | ((history << 1) & 0xFF) | 1
    sectionVisibility[uint(gl_PrimitiveID)>>8] = uint8_t(gl_PrimitiveID);
}
