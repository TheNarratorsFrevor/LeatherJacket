// ============================================================================================
// Nvidium x Iris: mesh-stage wrapper (composition step 5, see docs/IRIS_CONTRACTS.md "B <-> C").
//
// Appended LAST, after `#version` + extensions + NVD_* defines + mesh_layout.glsl + the converted
// pack vertex shader (converter body). It defines `void main()`.
//
// Rules this file follows (pack code precedes it and owns the global namespace):
//  * every global this file declares starts with `nvd_` / `NVD_` (plus the block names
//    `NvdMeshScene` and `Task`, which the contract reserves);
//  * every local variable also starts with `nvd_`, so that leftover pack #defines cannot rewrite it;
//  * the frozen names (nvd_in_*, nvd_attr_*, iris_VertexID, iris_vs_Position, iris_vs_PointSize,
//    nvd_assignAttributes, nvd_copyOut, iris_vertMain) are declared by the converter body, NOT here;
//  * no #import lines: the file is self-contained, so the composer only has to append its text.
//
// Defines read here:
//  NVD_QUADS_PER_MESHLET  (required, 8 or 4; must equal the value the task shader was built with)
//  NVD_TRANSLUCENT        translucent payload (terrain/iris/translucent_task.glsl), else opaque payload
//  NVD_SEPARATE_AO        Iris pack directive separateAo=true (vertex byte 6 holds AO instead of the
//                         low light nibbles, light is 4 bit per channel); must match IrisMode.separateAo of the
//                         loaded geometry
//  NVD_SHADOW             accepted, currently unused in the mesh stage
//  NVD_INVARIANT_POSITION depth prepass pair only (Kind.DEPTH_PREPASS / SOLID_INVARIANT): gl_Position is invariant,
//                         so the depth-only and the colour program produce identical depth for the same vertex
//  NVD_PRECISE_POSITION   with NVD_INVARIANT_POSITION: iris_vs_Position is also re-qualified precise (no FMA
//                         contraction differences between the two compiles)
//
// Vertex record (A -> B contract, 16 B per vertex, 4 vertices per quad; repacked from Iris 1.7 XHFP by XhfpRepacker):
//  V.x  = x u16 | y u16<<16            V.y 0-15 = z u16          (u16 = (8 + pos) * 2048, rounded from Iris's 20 bit)
//  V.y 16-23 = !separateAo: (blockLight8&15) | (skyLight8&15)<<4 ; separateAo: AO byte
//  V.y 24-31 = byte k of the per-quad word Q (k = vertex index in quad)
//  V.z 0-23 = RGB, 24-27 = block light hi nibble, 28-31 = sky light hi nibble
//             (separateAo: 4 bit code n, light = n == 0 ? 8 : n << 4)
//  V.w  = raw XHFP u u16 | v u16<<16   (15 bit coordinate in 1/32768 units | bias sign bit 15, Sodium 0.5.11+ encoding)
//  Q: 0-15 blockId (i16), 16-17 renderType+1, 18-21 lightValue (block emission, at_midBlock.w),
//     22-23/24-25/26-27 dx/dy/dz: section-local block = anchor(vertex 0 position) - d, anchor(p) = ceil(p + 1.5) - 1
// ============================================================================================

#ifndef NVD_QUADS_PER_MESHLET
#error NVD_QUADS_PER_MESHLET must be defined (8 or 4)
#endif

// Protect the (contract-fixed) payload member names from any pack macro that survived preprocessing.
#undef Task
#undef origin
#undef baseOffset
#undef quadCount
#undef binIa
#undef binIb
#undef binVa
#undef binVb
#undef originAndBaseData

// --------------------------------------------------------------------------------------------
// Scene UBO: byte-identical std140 layout to `SceneData` in occlusion/scene.glsl (binding 0,
// resolved through glBufferAddressRangeNV(GL_UNIFORM_BUFFER_ADDRESS_NV, 0, ...)).
// --------------------------------------------------------------------------------------------
struct nvd_Section {
    ivec4 header;
    ivec4 renderRanges;
};

struct nvd_Region {
    uint64_t a;
    uint64_t b;
};

layout(std140, binding = 0) uniform NvdMeshScene {
    mat4 nvd_MVP;                 //   0
    ivec4 nvd_chunkPosition;      //  64
    vec4 nvd_subchunkOffset;      //  80
    vec4 nvd_fogColour;           //  96

    readonly restrict uint16_t *nvd_regionIndicies;           // 112
    readonly restrict nvd_Region *nvd_regionData;             // 120
    readonly restrict nvd_Section *nvd_sectionData;           // 128
    readonly restrict uint8_t *nvd_regionVisibility;          // 136
    readonly restrict uint8_t *nvd_sectionVisibility;         // 144
    readonly restrict uvec2 *nvd_terrainCommandBuffer;        // 152
    readonly restrict uvec2 *nvd_translucencyCommandBuffer;   // 160
    readonly restrict uint16_t *nvd_sortingRegionList;        // 168
    readonly restrict uvec4 *nvd_terrainData;                 // 176
    uint32_t *nvd_statistics_buffer;                          // 184

    float nvd_fogStart;           // 192
    float nvd_fogEnd;             // 196
    bool nvd_isCylindricalFog;    // 200
    uint16_t nvd_regionCount;     // 204
    uint8_t nvd_frameId;          // 206
} nvd_scene;

// --------------------------------------------------------------------------------------------
// Task payload: block name and member list identical to terrain/iris/{task,translucent_task}.glsl.
// --------------------------------------------------------------------------------------------
#ifdef NVD_TRANSLUCENT
taskNV in Task {
    vec4 originAndBaseData;   // xyz = section origin relative to the camera section corner, w = uintBitsToFloat(quad offset)
    uint quadCount;
} nvd_task;
#else
taskNV in Task {
    vec3 origin;              // section origin relative to the camera section corner
    uint baseOffset;          // quad offset of the section in terrainData
    uint quadCount;           // number of quads emitted for this section (sum of the bins)

    // Binary search indices (cumulative bin ends) and bin start offsets
    uvec4 binIa;
    uvec4 binIb;
    uvec4 binVa;
    uvec4 binVb;
} nvd_task;
#endif

// --------------------------------------------------------------------------------------------
// Helpers
// --------------------------------------------------------------------------------------------

// Absolute quad index (into terrainData, in quads) of the nvd_i-th quad of this task, or 0xFFFFFFFF.
// Same bin search as terrain/mesh.glsl getOffset(), but with an explicit index.
uint nvd_quadIndex(uint nvd_i) {
#ifdef NVD_TRANSLUCENT
    if (nvd_i < nvd_task.quadCount) {
        return floatBitsToUint(nvd_task.originAndBaseData.w) + nvd_i;
    }
    return 0xFFFFFFFFu;
#else
    uint nvd_base = nvd_task.baseOffset;
    if (nvd_i < nvd_task.binIa.x) {
        return nvd_task.binVa.x + nvd_i + nvd_base;
    } else if (nvd_i < nvd_task.binIa.y) {
        return nvd_task.binVa.y + (nvd_i - nvd_task.binIa.x) + nvd_base;
    } else if (nvd_i < nvd_task.binIa.z) {
        return nvd_task.binVa.z + (nvd_i - nvd_task.binIa.y) + nvd_base;
    } else if (nvd_i < nvd_task.binIa.w) {
        return nvd_task.binVa.w + (nvd_i - nvd_task.binIa.z) + nvd_base;
    } else if (nvd_i < nvd_task.binIb.x) {
        return nvd_task.binVb.x + (nvd_i - nvd_task.binIa.w) + nvd_base;
    } else if (nvd_i < nvd_task.binIb.y) {
        return nvd_task.binVb.y + (nvd_i - nvd_task.binIb.x) + nvd_base;
    } else if (nvd_i < nvd_task.binIb.z) {
        return nvd_task.binVb.z + (nvd_i - nvd_task.binIb.y) + nvd_base;
    } else if (nvd_i < nvd_task.binIb.w) {
        return nvd_task.binVb.w + (nvd_i - nvd_task.binIb.z) + nvd_base;
    }
    return 0xFFFFFFFFu;
#endif
}

vec3 nvd_sectionOrigin() {
#ifdef NVD_TRANSLUCENT
    return nvd_task.originAndBaseData.xyz;
#else
    return nvd_task.origin;
#endif
}

// Section-relative position, identical to XHFPModelVertexType.decodePosition / vertex_format.glsl.
vec3 nvd_decodePosition(uvec4 nvd_v) {
    uvec3 nvd_p = uvec3(nvd_v.x & 0xFFFFu, nvd_v.x >> 16, nvd_v.y & 0xFFFFu);
    return vec3(nvd_p) * (32.0 / 65536.0) - 8.0;
}

// Raw u16 texture coordinates (Iris 1.7 XHFP / Sodium 0.5.11+: 15 bit coordinate | bias sign << 15).
uvec2 nvd_decodeRawUV(uvec4 nvd_v) {
    return uvec2(nvd_v.w & 0xFFFFu, nvd_v.w >> 16);
}

// Iris's _get_texcoord(): the stored (shrunk) coordinate.
vec2 nvd_texCoord(uvec2 nvd_raw) {
    return vec2(nvd_raw & 0x7FFFu) * (1.0 / 32768.0);
}

// Iris's _get_texcoord_bias(): +1 where the encoder shrank the coordinate down (sign bit set), else -1.
vec2 nvd_texCoordBias(uvec2 nvd_raw) {
    return mix(vec2(-1.0), vec2(1.0), bvec2(nvd_raw >> 15u));
}

// round(uv * 32768) of the unquantized coordinate, i.e. the stored value with the encoder's one-step shrink undone.
ivec2 nvd_texCoordUnits(uvec2 nvd_raw) {
    return ivec2(nvd_raw & 0x7FFFu) + ivec2(nvd_texCoordBias(nvd_raw));
}

// Light value of a separateAo record nibble (XhfpRepacker.decodeLight4).
int nvd_light4(uint nvd_n) {
    return nvd_n == 0u ? 8 : int(nvd_n << 4);
}

// What a GL_BYTE normalized attribute delivers for a value Iris packed with NormI8.pack():
// Java `(int)(x * 127)` (truncation towards zero), then GL snorm decode max(c / 127, -1).
// Java's sqrt/division are correctly rounded, so an axis-aligned component is exactly +-1 there and packs to +-127.
// GPU sqrt/division/inversesqrt are approximate (a few ulp), which can give 0.99999994 -> 126. Values within a few
// ulp of +-1 are therefore snapped to +-1 first. (A true component in [0.9999995, 1) would need a face tilted by
// less than ~0.06 degrees off an axis; block models don't produce those.)
const float NVD_SNORM_SNAP = 0.9999995;
float nvd_snorm8(float nvd_x) {
    nvd_x = abs(nvd_x) >= NVD_SNORM_SNAP ? sign(nvd_x) : nvd_x;
    return trunc(clamp(nvd_x, -1.0, 1.0) * 127.0) * (1.0 / 127.0);
}
vec3 nvd_snorm8(vec3 nvd_x) {
    nvd_x = mix(nvd_x, sign(nvd_x), greaterThanEqual(abs(nvd_x), vec3(NVD_SNORM_SNAP)));
    return trunc(clamp(nvd_x, -1.0, 1.0) * 127.0) * (1.0 / 127.0);
}

// Port of Iris NormalHelper.rsqrt: 1/sqrt(x), but 1 for x == 0 (keeps zero vectors zero).
float nvd_rsqrt(float nvd_x) {
    return nvd_x == 0.0 ? 1.0 : inversesqrt(nvd_x);
}

// Port of Iris NormalHelper.computeFaceNormal (unquantized).
vec3 nvd_faceNormal(vec3 nvd_p0, vec3 nvd_p1, vec3 nvd_p2, vec3 nvd_p3) {
    vec3 nvd_d0 = nvd_p2 - nvd_p0;
    vec3 nvd_d1 = nvd_p3 - nvd_p1;
    vec3 nvd_n = vec3(nvd_d0.y * nvd_d1.z - nvd_d0.z * nvd_d1.y,
                      nvd_d0.z * nvd_d1.x - nvd_d0.x * nvd_d1.z,
                      nvd_d0.x * nvd_d1.y - nvd_d0.y * nvd_d1.x);
    float nvd_l = sqrt(dot(nvd_n, nvd_n));
    if (nvd_l != 0.0) {
        nvd_n /= nvd_l;
    }
    return nvd_n;
}

// Port of Iris NormalHelper.computeTangent(normal, TriView) on vertices 0,1,2 (unquantized).
// Returns xyz = tangent, w = handedness (+1/-1).
vec4 nvd_tangent(vec3 nvd_n, vec3 nvd_p0, vec3 nvd_p1, vec3 nvd_p2, vec2 nvd_uv0, vec2 nvd_uv1, vec2 nvd_uv2) {
    vec3 nvd_e1 = nvd_p1 - nvd_p0;
    vec3 nvd_e2 = nvd_p2 - nvd_p0;

    float nvd_du1 = nvd_uv1.x - nvd_uv0.x;
    float nvd_dv1 = nvd_uv1.y - nvd_uv0.y;
    float nvd_du2 = nvd_uv2.x - nvd_uv0.x;
    float nvd_dv2 = nvd_uv2.y - nvd_uv0.y;

    float nvd_fdenom = nvd_du1 * nvd_dv2 - nvd_du2 * nvd_dv1;
    float nvd_f = nvd_fdenom == 0.0 ? 1.0 : 1.0 / nvd_fdenom;

    vec3 nvd_t = nvd_f * (nvd_dv2 * nvd_e1 - nvd_dv1 * nvd_e2);
    nvd_t *= nvd_rsqrt(dot(nvd_t, nvd_t));

    vec3 nvd_b = nvd_f * (-nvd_du2 * nvd_e1 + nvd_du1 * nvd_e2);
    nvd_b *= nvd_rsqrt(dot(nvd_b, nvd_b));

    // predicted bitangent = tangent x normal
    vec3 nvd_pb = vec3(nvd_t.y * nvd_n.z - nvd_t.z * nvd_n.y,
                       nvd_t.z * nvd_n.x - nvd_t.x * nvd_n.z,
                       nvd_t.x * nvd_n.y - nvd_t.y * nvd_n.x);

    float nvd_w = dot(nvd_b, nvd_pb) < 0.0 ? -1.0 : 1.0;
    return vec4(nvd_t, nvd_w);
}

// Emulates the XHFP at_midBlock bytes: Iris computes Java `(int)((worldBlock + 0.5f - pos) * 64) & 0xFF` with the
// WORLD block coordinate and the section-relative vertex position, read back as a signed non-normalized GL_BYTE.
// The world coordinate matters: truncation towards zero rounds differently depending on the sign of the full value,
// so using the section-local block would be off by 1/64 on about half of all vertices.
vec3 nvd_midBlock(ivec3 nvd_worldBlock, vec3 nvd_pos) {
    precise vec3 nvd_d = (vec3(nvd_worldBlock) + 0.5) - nvd_pos;
    ivec3 nvd_m = ivec3(trunc(nvd_d * 64.0));
    nvd_m = (nvd_m << 24) >> 24;
    return vec3(nvd_m);
}

void nvd_emitQuadIndices(uint nvd_q) {
    uint nvd_prim = nvd_q * 6u;
    uint nvd_vtx = nvd_q << 2;
    // Sodium winding: (0,1,2), (2,3,0)
    gl_PrimitiveIndicesNV[nvd_prim + 0u] = nvd_vtx + 0u;
    gl_PrimitiveIndicesNV[nvd_prim + 1u] = nvd_vtx + 1u;
    gl_PrimitiveIndicesNV[nvd_prim + 2u] = nvd_vtx + 2u;
    gl_PrimitiveIndicesNV[nvd_prim + 3u] = nvd_vtx + 2u;
    gl_PrimitiveIndicesNV[nvd_prim + 4u] = nvd_vtx + 3u;
    gl_PrimitiveIndicesNV[nvd_prim + 5u] = nvd_vtx + 0u;
}

#ifdef NVD_INVARIANT_POSITION
// Only gl_Position is used by this wrapper (and never by converted pack code), so the redeclared block lists just it.
out gl_MeshPerVertexNV {
    invariant vec4 gl_Position;
} gl_MeshVerticesNV[];
#ifdef NVD_PRECISE_POSITION
precise iris_vs_Position;
#endif
#endif

// --------------------------------------------------------------------------------------------
// Entry point: one thread per output vertex, thread lid = 4*q + corner.
// --------------------------------------------------------------------------------------------
void main() {
    uint nvd_lid = gl_LocalInvocationID.x;
    uint nvd_q = nvd_lid >> 2;
    uint nvd_corner = nvd_lid & 3u;
    uint nvd_firstQuad = gl_WorkGroupID.x * uint(NVD_QUADS_PER_MESHLET);

    if (nvd_lid == 0u) {
        // The task launches ceil(quadCount / NVD_QUADS_PER_MESHLET) meshlets, so this is >= 1 here.
        // Valid quads are always a prefix of the meshlet, so primitives [0, 2*n) only reference written vertices.
        int nvd_remaining = int(nvd_task.quadCount) - int(nvd_firstQuad);
        gl_PrimitiveCountNV = uint(clamp(nvd_remaining, 0, NVD_QUADS_PER_MESHLET)) * 2u;
    }

    uint nvd_quad = nvd_quadIndex(nvd_firstQuad + nvd_q);
    if (nvd_quad == 0xFFFFFFFFu) {
        return;
    }

    if (nvd_corner == 0u) {
        nvd_emitQuadIndices(nvd_q);
    }

    // Each thread loads all 4 vertices of its quad (the 4 threads of a quad hit the same 64 B).
    uint nvd_vbase = nvd_quad << 2;
    uvec4 nvd_v0 = nvd_scene.nvd_terrainData[nvd_vbase + 0u];
    uvec4 nvd_v1 = nvd_scene.nvd_terrainData[nvd_vbase + 1u];
    uvec4 nvd_v2 = nvd_scene.nvd_terrainData[nvd_vbase + 2u];
    uvec4 nvd_v3 = nvd_scene.nvd_terrainData[nvd_vbase + 3u];
    uvec4 nvd_vs = nvd_corner == 0u ? nvd_v0 : (nvd_corner == 1u ? nvd_v1 : (nvd_corner == 2u ? nvd_v2 : nvd_v3));

    // ---- per-quad word Q (byte k lives in vertex k, bits 24-31 of .y)
    uint nvd_Q = (nvd_v0.y >> 24) | ((nvd_v1.y >> 24) << 8) | ((nvd_v2.y >> 24) << 16) | ((nvd_v3.y >> 24) << 24);
    int nvd_blockId = int(nvd_Q << 16) >> 16;            // i16, 0xFFFF -> -1
    int nvd_renderType = int((nvd_Q >> 16) & 3u) - 1;    // -1 block, 0 light voxel, 1 fluid
    int nvd_lightValue = int((nvd_Q >> 18) & 15u);
    uvec3 nvd_localDelta = uvec3(nvd_Q >> 22, nvd_Q >> 24, nvd_Q >> 26) & 3u;

    // ---- positions (section relative, the space Iris computes normals/tangents/midBlock in)
    vec3 nvd_p0 = nvd_decodePosition(nvd_v0);
    vec3 nvd_p1 = nvd_decodePosition(nvd_v1);
    vec3 nvd_p2 = nvd_decodePosition(nvd_v2);
    vec3 nvd_p3 = nvd_decodePosition(nvd_v3);
    vec3 nvd_ps = nvd_decodePosition(nvd_vs);
    // Section-local block of this quad (XhfpRepacker.decodeLocal): exact, every term is a multiple of 1/2048
    ivec3 nvd_local = ivec3(ceil(nvd_p0 + 1.5)) - 1 - ivec3(nvd_localDelta);

    // ---- texture coordinates
    uvec2 nvd_r0 = nvd_decodeRawUV(nvd_v0);
    uvec2 nvd_r1 = nvd_decodeRawUV(nvd_v1);
    uvec2 nvd_r2 = nvd_decodeRawUV(nvd_v2);
    uvec2 nvd_r3 = nvd_decodeRawUV(nvd_v3);
    ivec2 nvd_t0 = nvd_texCoordUnits(nvd_r0);
    ivec2 nvd_t1 = nvd_texCoordUnits(nvd_r1);
    ivec2 nvd_t2 = nvd_texCoordUnits(nvd_r2);
    ivec2 nvd_t3 = nvd_texCoordUnits(nvd_r3);
    const float nvd_texScale = 1.0 / 32768.0;

    // ---- per-quad derived attributes (identical on all 4 corners, as in XHFPTerrainVertex)
    vec3 nvd_normal = nvd_faceNormal(nvd_p0, nvd_p1, nvd_p2, nvd_p3);
    // Iris derives the tangent from the unquantized uvs: use round(uv * 32768) / 32768
    vec4 nvd_tan = nvd_tangent(nvd_normal, nvd_p0, nvd_p1, nvd_p2,
                               vec2(nvd_t0) * nvd_texScale, vec2(nvd_t1) * nvd_texScale, vec2(nvd_t2) * nvd_texScale);
    // mc_midTexCoord: Iris 1.7 XHFP stores round(quad-average uv * 32768) as u16 (UNSIGNED_SHORT, not normalized), so
    // GL delivers the raw value; Iris's injected iris_MidTex multiplies by 1/32768. Rebuilt as the rounded average.
    ivec2 nvd_midTexRaw = (nvd_t0 + nvd_t1 + nvd_t2 + nvd_t3 + 2) >> 2;
    // The 15 bit shrunk coordinate wraps when u == centroid == 0 (bias -1: round(0) - 1 = -1 -> raw 0x7FFF | sign):
    // undoing the shrink then gives 32768 instead of 0. A raw 0xFFFF on all four corners is such a degenerate axis
    // (Iris's voxelizeLightBlocks quads, uv = 0); Iris's midTex is 0 there. (u == 1.0 on all four corners would be the
    // other reading of 0xFFFF, which no block quad produces.) The texcoord itself wraps the same way in Iris's shader.
    nvd_midTexRaw = mix(nvd_midTexRaw, ivec2(0),
                        equal(nvd_r0 & nvd_r1 & nvd_r2 & nvd_r3, uvec2(0xFFFFu)));

    // ---- this vertex
    nvd_in_pos = nvd_ps + nvd_sectionOrigin() + nvd_scene.nvd_subchunkOffset.xyz;
    uvec2 nvd_rs = nvd_decodeRawUV(nvd_vs);
    nvd_in_uv = nvd_texCoord(nvd_rs);
    nvd_in_uvBias = nvd_texCoordBias(nvd_rs);

    uint nvd_byte6 = (nvd_vs.y >> 16) & 0xFFu;
    uvec3 nvd_rgb = (uvec3(nvd_vs.z) >> uvec3(0u, 8u, 16u)) & 0xFFu;
    uint nvd_bl4 = (nvd_vs.z >> 24) & 15u;
    uint nvd_sl4 = (nvd_vs.z >> 28) & 15u;
#ifdef NVD_SEPARATE_AO
    // Light low nibbles are not stored in this mode (byte 6 is the AO byte): 4 bit codes, 0 = Iris's clamped dark 8.
    nvd_in_light = ivec2(nvd_light4(nvd_bl4), nvd_light4(nvd_sl4));
    nvd_in_color = vec4(vec3(nvd_rgb) * (1.0 / 255.0), float(nvd_byte6) * (1.0 / 255.0));
#else
    nvd_in_light = ivec2(int((nvd_bl4 << 4) | (nvd_byte6 & 15u)), int((nvd_sl4 << 4) | (nvd_byte6 >> 4)));
    nvd_in_color = vec4(vec3(nvd_rgb) * (1.0 / 255.0), 1.0);   // RGB already premultiplied by AO
#endif

    nvd_attr_iris_Normal = vec4(nvd_snorm8(nvd_normal), 0.0);
    nvd_attr_at_tangent = vec4(nvd_snorm8(nvd_tan.xyz), nvd_snorm8(nvd_tan.w));
    nvd_attr_mc_midTexCoord = vec4(vec2(nvd_midTexRaw), 0.0, 1.0);
    nvd_attr_mc_Entity = vec4(float(nvd_blockId), float(nvd_renderType), 0.0, 1.0);
    // ignoreMidBlock is only set for voxelized light blocks (renderType 0): the xyz bytes are 0 there.
    // Iris 1.7: 4-component BYTE attribute, w = the block's light emission (BLOCK_EMISSION_ATTRIBUTE), for every quad.
    // World block = camera chunk * 16 + section origin (relative to the camera chunk) + section-local block.
    ivec3 nvd_worldBlock = (nvd_scene.nvd_chunkPosition.xyz << 4) + ivec3(nvd_sectionOrigin()) + nvd_local;
    nvd_attr_at_midBlock = vec4(nvd_renderType == 0 ? vec3(0.0) : nvd_midBlock(nvd_worldBlock, nvd_ps), float(nvd_lightValue));

    // gl_VertexID % 4 == corner, like Sodium's non-indexed quads
    iris_VertexID = int(nvd_vbase + nvd_corner);
    iris_vs_Position = vec4(0.0);
    iris_vs_PointSize = 1.0;

    nvd_assignAttributes();
    iris_vertMain();

    gl_MeshVerticesNV[nvd_lid].gl_Position = iris_vs_Position;
    nvd_copyOut(nvd_lid);
}
