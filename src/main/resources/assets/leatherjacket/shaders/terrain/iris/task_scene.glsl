// Nvidium x Iris: scene UBO for the Iris task shaders (terrain/iris/task.glsl, translucent_task.glsl).
//
// Byte-identical std140 layout to `SceneData` in occlusion/scene.glsl (binding 0, resolved through
// glBufferAddressRangeNV(GL_UNIFORM_BUFFER_ADDRESS_NV, 0, ...)), but declared with an instance name.
// The task stage is linked into the same program as the shader pack's fragment shader, so an
// anonymous block would turn MVP, fogStart, fogEnd, chunkPosition, ... into program-global uniform
// names and collide with pack uniforms of the same name (Iris's fogStart/fogEnd, for example),
// which fails the link. Access everything through nvd_tscene.<member>.
//
// Offset 160 is retyped (vs SceneData.translucencyCommandBuffer): no Iris task/mesh shader reads it in modes 0/1;
// in the shadow scene ShadowPass points it at the shadow cull block. Offset 136 is renamed (vs regionVisibility, which
// no Iris shader reads): in the shadow scene it is the light-reach grid while cull flag bit7 is set.

struct nvd_Section {
    ivec4 header;
    ivec4 renderRanges;
};

struct nvd_Region {
    uint64_t a;
    uint64_t b;
};

layout(std140, binding = 0) uniform NvdTaskScene {
    mat4 MVP;                                          //   0
    ivec4 chunkPosition;                               //  64 (.w = flags, see occlusion/scene.glsl / nvd_useBlockFaceCulling)
    vec4 subchunkOffset;                               //  80
    vec4 fogColour;                                    //  96

    readonly restrict uint16_t *regionIndicies;        // 112
    readonly restrict nvd_Region *regionData;          // 120
    readonly restrict nvd_Section *sectionData;        // 128
    // 136: main scene = region visibility (never read by an Iris task/mesh shader). SHADOW scene with cull flag bit7 =
    //      the light-reach byte grid (ShadowLightReach, see task_shadow_cull.glsl nvd_shadowLightUnreached).
    readonly restrict uint8_t *shadowLightReach;       // 136
    readonly restrict uint8_t *sectionVisibility;      // 144
    readonly restrict uvec2 *terrainCommandBuffer;     // 152
    // 160: SHADOW scene only = shadow cull block (ShadowPass, 272 B, see terrain/iris/task_shadow_cull.glsl).
    //      Main scene: the (unused here) translucency command buffer; never read outside shadow mode.
    readonly restrict vec4 *shadowCull;                // 160
    readonly restrict uint16_t *sortingRegionList;     // 168
    readonly restrict uvec4 *terrainData;              // 176
    uint32_t *statistics_buffer;                       // 184

    float fogStart;                                    // 192
    float fogEnd;                                      // 196
    bool isCylindricalFog;                             // 200
    uint16_t regionCount;                              // 204
    uint8_t frameId;                                   // 206
} nvd_tscene;

//Sodium's "block face culling" option (main scene flags bit1 set = option off; see occlusion/scene.glsl useBlockFaceCulling).
// The shadow scene writes w = 0, so this is always true there (the shadow path never face-culls by camera anyway).
bool nvd_useBlockFaceCulling() {
    return (nvd_tscene.chunkPosition.w & 2) == 0;
}
