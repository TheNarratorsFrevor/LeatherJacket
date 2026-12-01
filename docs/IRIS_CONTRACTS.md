# Nvidium × Iris — frozen contracts

Stack: MC 1.20.1 (yarn 1.20.1+build.10), Sodium 0.5.13 (mc1.20.1-0.5.13-fabric), Iris 1.7.6+1.20.1 (compileOnly; runtime gate
`>=1.7.6 <1.8.0`, see "Iris 1.7 port"), glsl-transformer 2.0.1 / antlr 4.13.1 (compileOnly, Iris's JiJ versions), Java 17.
(Until v0.3.0: Sodium 0.5.3 + Iris 1.6.11; the 1.6.11 XHFP layout is no longer decoded.)
Build: `JAVA_HOME=~/.jdks/jdk-17.0.21.1+2 ./gradlew build --no-daemon -q` → `build/libs/`.

Iris-touching classes live ONLY in `me.cortex.nvidium.iris` and are only reached behind `IrisCheck.IRIS_LOADED`
(except `IrisMode` and `UnsupportedPackException`, which have no Iris imports and are safe everywhere).
The non-Iris (vanilla Sodium) path must stay byte-for-byte behaviourally identical.

## Ownership (one owner per file; do not edit files you don't own — if you need something, note it in your report)

| Agent | Owns |
|---|---|
| A geometry | `sodiumCompat/SodiumResultCompatibility.java`, new `sodiumCompat/XhfpRepacker.java` (+ offline test under `src/test` or a scratch harness) |
| B GLSL | everything under `shaders/terrain/iris/` |
| C converter | `iris/MeshShaderConverter.java` (+ helper classes `iris/convert/*`), `build.gradle` dependency lines for glsl-transformer/antlr (compileOnly) |
| D Iris glue | `iris/IrisTerrainProgram.java`, `iris/IrisTerrainPrograms.java`, `iris/IrisCompat.java`, new `iris/*` helpers not owned by C |
| E pipeline+shadow | `RenderPipeline.java`, `NvidiumWorldRenderer.java`, `renderers/*` (new `renderers/IrisTerrainRasterizer.java`, new `ShadowPass.java` or `renderers/ShadowPass.java`), `managers/*`, all `mixin/**`, `nvidium.mixins.json`, `config/*`, `sodiumCompat/IrisCheck.java`, `Nvidium.java` |
| lead | `iris/IrisMode.java`, `iris/UnsupportedPackException.java`, this doc |

Round 2 (perf2) crossed these lines on purpose: X edited `iris/IrisTerrainPrograms.java` (voxelization guard),
W edited `SectionManager`, `MixinRenderSectionManager`, `NvidiumWorldRenderer`, `RenderPipeline`, `ShadowPass` (light-reach hooks),
Y edited `RenderPipeline`, `AsyncOcclusionTracker`, `MixinRenderSectionManager`, `IrisTerrainProgram`, the converter and the
occlusion raster shaders. The sections below name the owner of each feature.

## Java contracts
See the stub javadocs in `iris/*.java` — signatures are frozen. Summary:
- `IrisMode.extendedFormat / separateAo / isActive()` — set by `IrisCompat.updateModeAtInit()`, called from the RSM constructor's
  ChunkBuilder `@ModifyArg` (before the renderer and `regions` exist). It also runs the Iris version / XHFP layout gate.
- `IrisCompat.shouldDisableTerrainGpuCulling()` (= `frustum.culling=false` OR `occlusion.culling=false`) feeds scene flags bit0.
- `IrisCompat`: `updateModeAtInit, isCurrentPipelineBlacklisted, blacklistCurrent(reason, cause), lastBlacklistReason, isShadowPassActive, hasShadowPass`.
- `IrisTerrainPrograms.current()` → null (no pipeline yet: skip terrain draws this frame) | programs | throws `UnsupportedPackException` (E catches → `IrisCompat.blacklistCurrent`, skip draw).
- `IrisTerrainProgram.begin(matrices, pass) / rebind() / setTaskMode(mode) / end(pass) / quadsPerMeshlet()`; modes `MODE_PRIMARY=0, MODE_TEMPORAL=1, MODE_SHADOW=2`.
  `begin` binds the framebuffer for its kind (opaque→terrain solid FB, translucent→translucent FB, shadow*→shadow FB), so E does not bind FBs.
  For shadow programs `begin` also `RenderSystem.disableCull()`.
- E sequence per draw: `begin` → enable NV client states + bind scene UBO address → draws (`rebind()` after any Nvidium occlusion program use) → disable NV client states → `end`.

## GPU data contracts

### A → B: vertex record in Iris mode — 16 B/vertex (`uvec4 V`), 4 vertices per quad, unchanged quad layout/ordering
Source: Iris 1.7.6 XHFP (40 B; 20 bit positions hi/lo at 0/4, colour 8, 15 bit + bias-sign uv 12, light block/sky bytes
16/17 clamped to [8,248], material 18, section 19, midTex 20, blockId 32, renderType 34, midBlock 36, lightValue 39), see the
`XhfpRepacker` class comment. Golden bytes from the real encoder: `src/test/.../GoldenData.java`.
- `V.x` = x u16 | y u16<<16 ; `V.y` bits 0-15 = z u16 ; u16 = `min(0xFFFF, (p20 + 8) >> 4)` (Iris's 20 bit value rounded to 1/2048
  block; decode `p*(32/65536) - 8`). Iris's own VS uses the full 20 bits: positions differ by at most 1/4096 block.
- `V.y` bits 16-23 = `!separateAo`: `(blockLight8 & 15) | (skyLight8 & 15)<<4` ; `separateAo`: AO byte (colour alpha, 0..255)
- `V.y` bits 24-31 = byte k (k = vertex index in quad 0..3, LSB first) of the 32-bit per-quad word **Q**
- `V.z` bits 0-23 = RGB (`!separateAo`: premultiplied by alpha, rounded; `separateAo`: raw RGB) ; bits 24-27 / 28-31 = block / sky
  light high nibble (`!separateAo`: `light8>>4`, exact 8 bit light with the byte 6 nibbles) or, with `separateAo`, a 4 bit code
  `n = light8 <= 8 ? 0 : min(15, (light8+8)>>4)` decoded as `n == 0 ? 8 : n<<4` (exact for Iris's dark value 8 and whole levels).
- `V.w` = raw XHFP u u16 | v u16<<16: 15 bit coordinate (1/32768 units) | bit 15 = bias sign, exactly Sodium 0.5.11+'s encoding
  (`_get_texcoord()` / `_get_texcoord_bias()`).
- **Q**: bits 0-15 blockId (u16, 0xFFFF = -1) ; 16-17 renderType+1 (0 = none/-1, 1 = 0, 2 = 1) ; 18-21 lightValue (block light
  emission 0..15, Iris 1.7 `at_midBlock.w`) ; 22-23 / 24-25 / 26-27 dx / dy / dz ; 28-31 zero. The section-local block is
  `anchor(p0) - d` per axis with `anchor(p) = ceil(p + 1.5) - 1` of vertex 0's decoded record position (exact in float); exact
  whenever vertex 0 lies in (L-1.5, L+2.5], the only range Iris's 8 bit midBlock can express (exhaustive test in XhfpRepackerTest).
- The material bits (mip, alpha cutoff) are not carried: no Iris-path shader reads them (the pack FS does its own alpha test,
  the solid/cutout split uses the pass layout + split record).

### B ↔ C: mesh shader composition
Final mesh source is composed by D in this order:
1. `#version 460 core`, `#extension GL_NV_mesh_shader : require`, `#extension GL_NV_gpu_shader5 : require`, `#extension GL_NV_shader_buffer_load : enable` (integration: the wrapper's scene UBO has NV pointer members), pack extension lines (`Result.extensions`)
2. `#define NVD_QUADS_PER_MESHLET <8|4>` (+ `#define NVD_TRANSLUCENT` for translucent/shadowTranslucent, `#define NVD_SHADOW` for shadow programs, `#define NVD_SEPARATE_AO` when `IrisMode.separateAo` — the wrapper decodes vertex byte 6 as AO with it, as light low nibbles without it)
3. B's `terrain/iris/mesh_layout.glsl` — exactly: `layout(local_size_x = NVD_QUADS_PER_MESHLET*4) in; layout(triangles, max_vertices = NVD_QUADS_PER_MESHLET*4, max_primitives = NVD_QUADS_PER_MESHLET*2) out;` (so unsized `out T x[];` arrays declared later are sized)
4. `Result.body` (converter output)
4b. Nvidium's generic defines (`DEBUG`, `STATISTICS_*`, `TRANSLUCENCY_SORTING_*` capped at SECTIONS) — placed after the pack code so they cannot rewrite pack identifiers
5. B's `terrain/iris/mesh_wrapper.glsl` (+ whatever it `#import`s; D resolves `#import <leatherjacket:...>` via Sodium `ShaderParser` like `ShaderLoader` does, with the same defines) — defines `void main()`.

Names the **converter body** declares (plain globals, no qualifiers) and the wrapper writes before calling `nvd_assignAttributes(); iris_vertMain();`:
```glsl
vec3  nvd_in_pos;      // camera-relative position (what Iris getVertexPosition().xyz yields for Sodium)
vec2  nvd_in_uv;       // Iris _get_texcoord(): (raw & 0x7FFF) / 32768 (still shrunk by one step towards the sprite centre)
vec2  nvd_in_uvBias;   // Iris _get_texcoord_bias(): +1 / -1 from bit 15; the patched VS adds bias * u_TexCoordShrink
ivec2 nvd_in_light;    // block,sky light 8..248 (Iris a_LightAndData.xy semantics; _vert_tex_light_coord = vec2(...))
vec4  nvd_in_color;    // what Sodium _vert_init puts in _vert_color (rgb, a = ao when separateAo else 1)
vec4  nvd_attr_iris_Normal;      // xyz normalized face normal, w 0
vec4  nvd_attr_at_tangent;       // xyz tangent, w = ±1
vec4  nvd_attr_mc_midTexCoord;   // xy = round(avg uv * 32768) as the u16 attribute delivers it (Iris 1.7 scales by 1/32768; ±1 unit), zw = 0,1
vec4  nvd_attr_mc_Entity;        // (blockId, renderType, 0, 1) as the short2 attribute delivers it (non-normalized ints → float)
vec4  nvd_attr_at_midBlock;      // xyz as the byte attribute delivers it (signed, non-normalized; 0 only for voxelized light blocks, i.e. real renderType 0 = Q field 1, matching Iris ignoreMidBlock), w = lightValue (Iris 1.7 4-component attribute, block light emission, also for light voxel quads)
int   iris_VertexID;   // (quadIdx<<2)+corner
vec4  iris_vs_Position; // written by converted VS (former gl_Position)
float iris_vs_PointSize;
```
The converter replaces `_vert_init()`'s body to read `nvd_in_*` (and `_draw_id = 0u`; `_vert_tex_diffuse_coord_bias = nvd_in_uvBias`
only when the shader declares it; `_vert_tex_light_coord` converted to its declared type), replaces `u_RegionOffset` with `vec3(0)`,
and `nvd_assignAttributes()` assigns every former `in` attribute from the matching `nvd_attr_*` (or `nvd_in_*` for `a_Color` /
`a_LightAndData`; Iris's other Sodium inputs `a_Position` / `a_TexCoord` (read only by the replaced `_vert_init` and its now dead
helpers) and the 1.6 names `a_PosId` / `a_LightCoord` get fixed values without a warning), converting from canonical vec4 to the
declared type; unknown attributes get `vec4(0,0,0,1)` converted + a logged warning. `uniform vec2 u_TexCoordShrink` stays a
uniform: `IrisTerrainProgram` uploads it (Iris/Sodium formula `1/32768 - (1/atlasSize)/2^subTexelBits`) in `begin`, `activateFrom`
and the split/prepass partners' `uploadPassUniforms`.
`nvd_copyOut(uint slot)` copies every former `out` varying into its mesh output array element `[slot]`.
The wrapper writes `gl_MeshVerticesNV[slot].gl_Position = iris_vs_Position;` itself, plus indices and `gl_PrimitiveCountNV`.
**Reserved prefix**: the wrapper only declares names starting with `nvd_` / `NVD_` (and the frozen names above are declared ONLY by the body).
The wrapper must not declare anything else at global scope that could collide with pack code (pack may use `origin`, `fogStart`, `Vertex`, ...):
use block name `NvdMeshScene` instance `nvd_scene` for the scene UBO (std140 binding 0, byte-identical to `occlusion/scene.glsl` SceneData), and payload
`taskNV in Task { ... } nvd_task;` (block name and member list identical to the task shader's `Task` block). If `#import`ed Nvidium files declare
non-`nvd_` globals, B must provide Iris-variant copies under `terrain/iris/` instead.

### B: task shaders
`terrain/iris/task.glsl` (opaque) and `terrain/iris/translucent_task.glsl`, full standalone programs (version + extensions + imports),
honouring `NVD_QUADS_PER_MESHLET` and `uniform uint nvd_taskMode;` (0 primary `vis&1` + face culling, 1 temporal `(vis&3)==1`, 2 shadow: ignore visibility,
skip empty/hidden, conservative clip test, all facings in one bin). Same command buffers / scene UBO as today (shadow uses a separate scene UBO whose
command-buffer pointers point at the shadow command list — E provides it with identical layout).
The task stage links into the same program as the pack fragment shader, so it must not declare non-`nvd_` globals either:
it imports `terrain/iris/task_scene.glsl` (block `NvdTaskScene`, instance `nvd_tscene`, same std140 layout/binding as SceneData),
never the anonymous `occlusion/scene.glsl` block (whose `fogStart`/`fogEnd`/`MVP`/... members would collide with pack uniforms at link).

### Fragment stage
Iris-patched pack FS with converter renames applied (`Result.fragment`). D compiles it unchanged otherwise.

## Debug
Dump of successful builds too when `-Dnvidium.isDebug=TRUE` (the existing flag parser requires uppercase `TRUE`).
On any compile/link/convert failure D dumps all stage sources + info logs to `<gameDir>/leatherjacket-debug/<pack>-<program>-*.{task,mesh,frag,log}`.

## Integration notes (merge of impl-A..E)
- Names the converter body additionally declares (wrapper must not use): `nvd_blk_<Block>`, `nvd_ob_<Block>`, `nvd_slot`,
  and (only with config `iris_reassociate_matrices`) `uniform mat4 nvd_ModelViewProjectionMatrix`.
- Matrix reassociation (opt-in `iris_reassociate_matrices`, default off, `convert/MatrixReassociation.java`): Iris's
  `(iris_ProjectionMatrix * iris_ModelViewMatrix)` becomes `nvd_ModelViewProjectionMatrix` (IrisTerrainProgram uploads
  projection*modelView next to the other matrices when the uniform is active), and `(U1*...*Uk)*X` with every Ui a global
  `uniform matN` (same N, not an array, name never used other than as a plain reference) becomes `(U1*(...*(Uk*(X))))`.
  Skipped for a VS containing `precise` or `invariant`. Baked into the programs: the option carries
  REQUIRES_SHADER_RELOAD, whose apply path calls `IrisTerrainPrograms.deleteAll()`. Every program built from one VS gets
  the same rewrite (prepass pair stays bit-identical to itself).
- `nvd_attr_mc_midTexCoord.xy` = raw u16 quad-average uv (XHFP attribute is UNSIGNED_SHORT, not normalized); `mc_Entity.y` = real signed renderType.
- Shadow pass: E commits pending section/geometry uploads (`sectionManager.commitChanges()` + `uploadStream.commit()`) before drawing so
  the GPU metadata never points at decommitted geometry; no other main-camera state is touched.
- Task shaders: shadow-mode culling is described in "Shadow culling (perf)" below; the legacy compile-time `NVD_SHADOW_CLIP_TEST` path is kept but never defined.

## Main scene `chunkPosition.w` flags (scene offset 76)
`SceneData.chunkPosition.w` (was always 0) carries flags in the MAIN scene only; the shadow and shadow-occlusion
scenes write 0 there. bit0 = the Iris pack set `frustum.culling=false` (`WorldRenderingPipeline.shouldDisableFrustumCulling()`,
e.g. BSL `WORLD_CURVATURE`); written per frame by `RenderPipeline.renderFrame0` in Iris mode. With bit0 set,
`occlusion/region_raster` marks every listed region visible and `occlusion/section_raster` marks every non-empty
section of a visible region visible (bit0 of its history), because the raster of flat boxes would hide terrain the pack
bends into view. The CPU region test already passes everything then (Iris's NonCullingFrustum viewport). Per-face
culling in the primary/temporal task modes is unchanged (Sodium+Iris does the same). Bits 1-31 are free; no Iris
task/mesh shader reads `.w`.

## Shadow culling (perf, owner: B — `ShadowPass.java`, `iris/IrisShadowCullData.java`, `terrain/iris/task_shadow_cull.glsl`, `task_scene.glsl` offset 160)

Two stages, both per shadow frame, both driven by runtime config (no program rebuild, no restart):

1. **CPU, per region** (`ShadowPass.prepare`): the region box (128×64×128) is tested against the Iris frustum through the Sodium
   viewport (`IViewportTest.isBoxVisible` → Iris `testAab`, unchanged from v0.2.5), then — only when enabled — against the
   distance cap cube and the light-space XY clip (same rules as the GPU, with the region box + 0.5 block margin).
2. **GPU, per section** (`nvd_sectionOutsideClip` hook in both task shaders, shadow mode only): full 16³ section box
   (+0.5 block margin, never the tight geometry box) tested against the shadow cull block.

### Scene pointer offsets that differ from the main scene (frozen)
| Offset | Main scene | SHADOW scene (`ShadowPass`) |
|---|---|---|
| 76 (`chunkPosition.w`) | flags, bit0 = Iris `frustum.culling=false` | 0 |
| 112 | region index list | shadow region index list (after the cull block) |
| 136 | region visibility | main region visibility, or with cull flag bit7 the light-reach byte grid (`shadowLightReach`) |
| 144 | section visibility | main section visibility, or with occlusion requested ShadowOcclusion's private buffer (read only with bit4) |
| 152 | terrain command buffer | shadow command list |
| 160 | translucency command buffer | shadow cull block |
| 184 | statistics buffer | main statistics, or with bit5 (profiler) the `{drawn, culled}` slot |

168 (`sortingRegionList`) and 176 (`terrainData`) are copied unchanged. `ShadowOcclusion`'s scene copies 136/160 from the
shadow scene. No other offset is overridden. 120/128/176 are read in shadow mode; 168 is only declared by the Iris task/mesh shaders
but stays reserved (main meaning). A new shadow-only address therefore goes into the cull block as a `uvec2` in a vec4 at
offset 272+, not into a scene pointer slot.

### Shadow cull block (frozen, 272 B, 16 B aligned; grown from 240 B by perf2-X (h2) and perf2-W (h3))
Lives in the shadow scene buffer directly after the scene data (`alignUp(SCENE_SIZE,16)`), followed by the shadow region
index list (scene offset 112 points there). Its address is stored at **scene offset 160 of the SHADOW scene only**
(`task_scene.glsl` declares it `readonly restrict vec4 *shadowCull`); the main scene keeps the translucency command buffer
there and no Iris task/mesh shader reads offset 160 outside shadow mode.

| Offset | Content |
|---|---|
| 0 | `vec4 h0 = { float boxHalf (blocks, +inf = none); uint planeCount; uint flags; float xySlack }` (uints as raw bits) |
| 16 | `vec4 h1 = { vec3 lightDir (unit, world axes, FROM terrain TO light); float distanceCapBlocks (+inf = none) }` |
| 32 | `vec4 planes[13]` — `(a,b,c,w)`, inside iff `a*x+b*y+c*z+w >= 0`, x/y/z relative to the renderLayer camera |
| 240 | `vec4 h2 = { float keepHalf (Iris reversed voxel keep box, blocks, +inf = keep all; read only with bit6); 0; 0; 0 }` (yzw reserved, written 0) |
| 256 | `ivec4 h3 = { int originX, originY, originZ (absolute section coords of light-reach grid cell 0); uint size = sx \| sy<<8 \| sz<<16 }` (raw int bits; written only with bit7, else 0) |

Flags: bit0 Iris frustum cull, bit1 XY clip, bit2 light-face cull (consumer: `nvd_shadowLightFaceDropMask`, opaque
shadow task only), bit3 distance cap, bit4 shadow occlusion results valid (set only by `ShadowPass.setOcclusionValid` after `ShadowOcclusion` ran for the current command list; consumer `nvd_shadowOccluded`, both shadow tasks; see "Shadow occlusion culling"), bit5 profiler section
counters (extension, only with `-Dnvidium.profile`: the SHADOW scene's offset 184 (`statistics_buffer`) then points at a
u32 `{drawn, culled}` slot owned by `ShadowPass.ProfileCounters`; no shadow-mode task path uses offset 184 otherwise). bit6 Iris reversed
frustum (only with bit0, see the dispatch table), bit7 light-reach cull results valid (allocated for the plan2 §1.1 W1
agent; consumer `nvd_shadowLightUnreached`, both shadow tasks and the shadow occluder task; set per build by `ShadowPass.prepare`
only while `ShadowLightReach.update` says its result is valid; masked by the voxelization guard; see "Shadow light-reach
culling"). Bits 8-31 free.
Extra cull-block data goes after `h3` (offset 272+), growing `ShadowPass.CULL_BLOCK_SIZE`; the region index list follows the block.
The shader treats `boxHalf`/cap ≥ 1e30 as "none".

### Iris frustum dispatch (`IrisShadowCullData`, name-based reflection, MethodHandles resolved once, warn-once)
| Iris frustum class (exact class) | GPU test | Source |
|---|---|---|
| `AdvancedShadowCullingFrustum` | box ±`boxCuller.maxDistance` (+inf if `boxCuller == null`) **and** p-vertex test over `planes[0..planeCount)` | Iris `MixinAdvancedShadowCullingFrustum.testAab` |
| `BoxCullingFrustum` | box only | `MixinBoxCullingFrustum.testAab` |
| `NonCullingFrustum` | none (bit0 clear) | |
| `CullEverythingFrustum` | `prepare` returns 0 (nothing drawn) | |
| `ReversedAdvancedShadowCullingFrustum` (`KIND_REVERSED`; `shadow.culling=reversed`) | box ±`distanceCuller.maxDistance` (h0.x, +inf if null) culls; else, with bit6 (set iff `boxCuller` ≠ null), a box touching the keep cube ±`boxCuller.maxDistance` (h2.x) is kept without the plane test; else the planes | `ReversedAdvancedShadowCullingFrustum.testAab` (Iris class itself, overrides the mixin's) |
| unknown classes, reflection failure, non-finite planes | bit0 clear → region-only culling (v0.2.5 behaviour) | |

Iris tests the section box centre ±8.0 (Sodium `OcclusionCuller`), with no margin; ours is a strict superset (+0.5 block),
so no section Iris+Sodium would draw is ever culled. (Every test is monotone in the box: a larger box is never
"outside" the cull box/planes more often and touches the keep box at least as often.) Offline check:
`verify2/X/src/ReversedCullTest.java` (1.2M random Sodium section boxes vs Iris's own `testAab`: 0 violations; the old
`CullTest` for Advanced still 0). Planes/box are relative to the viewport `CameraTransform`; if it differs
from the renderLayer camera (it does not in Iris 1.6.11 / 1.7.6) the planes' `w` is shifted exactly and the box widened conservatively.

`lightDir` = `positiveZ` of the shadow model-view (the shadow camera sits at the light looking down −Z, Iris `ShadowMatrices`);
fallback Iris's `shadowLightVectorFromOrigin` (= `CelestialUniforms.getShadowLightPositionInWorldSpace`, normalized), then +Y.

### Config (NvidiumConfig, owner D)
| Field | Default | Effect |
|---|---|---|
| `shadow_section_cull` | true | bit0 (per-section Iris frustum cull; with the Iris reversed frustum also bit6). Off = v0.2.5 region-only culling. Pack-invisible (Iris parity). |
| `shadow_clip_xy` / `shadow_clip_slack` | false / 1.10 | bit1: cull sections/regions whose box is outside the undistorted shadow ortho square ×slack in light-space **X/Y only, never Z**. Slack is clamped to [1, 16]. **May clip distant shadows** with radial distortion (casters outside the square whose receivers map inside along the diagonals) and **breaks cascaded/tiled shadow maps**. |
| `shadow_distance_cap` | 0 | chunks; bit3: camera-centred cube of ±cap×16 blocks (all 3 axes). Pack-visible (shadows end at the cap). |
| `shadow_light_reach_cull` | false | opt-in, experimental, meant to be invisible: bit7, see "Shadow light-reach culling". |
| `shadow_light_face_cull` | false | opt-in, visible: the opaque shadow task drops the axis facings (Sodium order +X,+Y,+Z,-X,-Y,-Z) whose normal points at the light (`dot(n, lightDir) > 1e-3`); the unassigned facing is always kept; translucent shadow is untouched. Changes acne / peter-panning / leaks (Iris disables back-face culling in shadow). |
| `shadow_occlusion_cull` | false | opt-in, experimental: bit4 + offset 144, see "Shadow occlusion culling". Voxel-guarded. |
| `iris_reassociate_matrices` | false | opt-in, experimental, converter only (no cull-block bits): see "Integration notes". Rebuilds the programs on apply. |

### Voxelization guard (plan2 §1.3, owner X: `IrisTerrainPrograms.shadowWritesImages`, `ShadowPass`, Shader Perf page)
Packs that write a voxel volume / images / buffers from the shadow pass (Complementary COLORED_LIGHTING > 0:
`imageStore` in the shadow VS + `shadow.culling=reversed`; BSL MULTICOLORED_BLOCKLIGHT: `imageStore` + reversed) need every
section Iris would draw, on the map or not. `IrisTerrainPrograms.shadowWritesImages()` (static `currentShadowWritesImages()`,
null = inactive, else a reason; once per pipeline, never throws) fires on: Iris `ShadowRenderer.packHasVoxelization`
(reflection, optional; shadow geometry shader (blacklisted anyway) or, in 1.7, images used in the shadow pass), Iris `packCullingState ==
REVERSED` (reflection), or `imageStore` / `imageAtomic*` / `atomicCounter*` / `atomic*(` / SSBO (`buffer X {`, `std430`) in
the Iris-patched shadow VS/GS/cutout FS/FS. `ShadowPass` additionally treats the Iris reversed frustum class itself as
voxelizing. While it fires, the EFFECTIVE flags drop `ShadowPass.VOXEL_GUARDED_FLAGS` = XY clip, light-face cull, distance cap,
occlusion (offset 144 keeps the main pointer, `setOcclusionValid(true)` is refused) and light-reach (bit7); the CPU region
tests follow the effective flags; the user's config is never written. Bit0 (Iris parity) and bit6 stay.
`shadowOcclusionBlocker()` = no shadow programs ?: `shadowWritesImages()` ?: `shadowDisplacement()` (world-curvature scan of the shadow VS/GS, one detector; the light-reach cull also refuses on it).
Visible: F3 `LJ shadow voxel guard: forced off <xy cap face occlusion light-reach> (<reason>)`, a greyed
"Shadow voxel guard: active" entry on the Shader Perf page and a line in each guarded option's tooltip. Light-reach agent:
read `ShadowPass.voxelGuardReason()` / rely on the mask; never set bit7 while it is non-null.
Offline (verify2/X/e2e, harness with pack options): Complementary defaults and profile HIGH: clean on all shadow
stages; COLORED_LIGHTING=192: shadow VS `imageStore(` fires; BSL MULTICOLORED_BLOCKLIGHT: shadow VS `imageStore(` fires.

### Frame cache (§3.2)
The translucent shadow call reuses the command list/scene/cull block built by the opaque call: `prepare` skips the region
loop and both uploads when every input is unchanged. The opaque call always rebuilds (`ShadowPass.beginShadowFrame()`), so
the cache can never carry a build (profiler counter slot, occlusion bit4) across shadow frames. Key (last main frameId, viewport identity, `RegionManager.mutationCount()`,
camera position, projection/model-view, scene refs, config, fog state). `RegionManager.mutationCount` is bumped on every
section allocate/remove.

### Debug
`ShadowPass.addDebugInfo(List<String>)` returns two F3 lines (cull kind + flags; regions drawn/tested and culled by
frustum/cap/xy; builds vs cache reuses). RenderPipeline (A) calls it from `addDebugInfo` in Iris mode.

## Solid/cutout split (perf plan §3.4, config `iris_split_solid`, default on)
Sodium+Iris draws the SOLID render pass with Iris's GBUFFER_SOLID / SHADOW program (`AlphaTest.ALWAYS`, no injected `discard`)
and only the CUTOUT pass with the cutout program. Nvidium now does the same with two draws over the same region command list.

**Geometry / section metadata (Iris mode only; the vanilla path writes class 0 and no record):**
- Per facing the opaque quads are laid out solid (Sodium SOLID pass) first, then cutout (CUTOUT pass) — unchanged.
- Section `header.y` bits **26-27** = split class (`XhfpRepacker.SPLIT_*`): 0 none/legacy (no opaque quads or no info),
  1 all opaque quads solid, 2 all cutout, 3 mixed. Written by `SectionManager.uploadChunkBuildResult` from
  `RepackagedSectionOutput.splitClass`. (`header.y` bit 17 = hide, 18-25 = section index, 26-27 = split class, 28-31 free.)
- Mixed sections (class 3) carry a **split record** in one extra 64 B quad slot directly after their last opaque quad
  (quad index `header.w + translucentCount + sum(opaque facing counts)`; included in `RepackagedSectionOutput.quads`).
  Its first 16 B are the per-facing solid quad counts packed like `renderRanges` (u32[0] = f0 | f1<<16, u32[1] = f2 | f3<<16,
  u32[2] = f4 | f5<<16, u32[3] = f6 | 0x5C17<<16); the remaining 48 B are zero. No task ever draws that slot.
- Classes 1/2 need no record (the matching draw takes the whole section, the other draw skips it).

**Task modes:** `nvd_taskMode` bits 0-1 = mode (0 primary, 1 temporal, 2 shadow) as before; bits 2-3 = quad filter
(`IrisTerrainProgram.FILTER_ALL/SOLID/CUTOUT` = 0, 1<<2, 2<<2), only for programs built from `terrain/iris/task.glsl`
(translucent programs mask the filter off). Filter 0 runs the original code path unchanged. With filter SOLID/CUTOUT the
task emits per facing the solid sub-range `[fr, fr+s)` or the cutout sub-range `[fr+s, fr+count)` (at most 7 bins).
A missing/invalid record (magic mismatch) means "everything is cutout", so a quad is never drawn twice or dropped.

**Programs:** `Kind.SOLID` (terrain solid VS/FS, solid blend + buffer overrides, terrain solid FB, alpha ref ALWAYS) pairs with
`OPAQUE`; `Kind.SHADOW_SOLID` (shadow VS + `getShadowFragmentShaderSource`, opaque task) pairs with `SHADOW_OPAQUE`.
Built lazily by `IrisTerrainPrograms.ensureSplit(shadow)` (called from `IrisTerrainRasterizer.resolve(OPAQUE / SHADOW_OPAQUE)`
while the config is on), once per pipeline. Auto-skipped (old single-draw path) when the Iris-patched partner FS contains
`discard` or `gl_FragDepth`, the solid program has a geometry shader, or the build fails — never a blacklist.
`begin()` of the cutout program latches the split for the pass (config read once per pass) and uploads the partner's
matrices/fog; `IrisTerrainRasterizer.raster()` then draws SOLID (filter solid) followed by the cutout program (filter cutout),
switching with `IrisTerrainProgram.activateFrom` (Iris restore + setupState equivalent). Afterwards the cutout program is
bound with its own state again, so callers (RenderPipeline, the shadow pass) are unchanged. `rasterShadow(program, n, addr)`
is the same as `raster(program, MODE_SHADOW, n, addr)`. Status string: `IrisTerrainPrograms.currentSplitStatus()`.

## Integrated shadow task path (perf integration)
Shadow mode in `terrain/iris/task.glsl` runs, per section: hidden or empty (opaque total 0) → exit before any cull
work; split-class "none" for this draw → exit (unless the profiler counter needs the cull result); runtime cull
(`nvd_sectionOutsideClip`) → profiler count (unfiltered or solid draw only, so each section counts once) → exit if
culled; then all faces in one bin (no split, no light-face cull: the original path) or up to 7 per-facing bins
(`nvd_populateTasksFiltered(..., cull = false, dropMask)`). Offline: verify2/INT/sim/sim2.py (160k cases: solid ∪ cutout
= unfiltered, no overlap, dropMask = exactly the dropped facings, counter = exactly once per live section).


## Depth prepass (perf plan §4.4, config `depth_prepass`, default off, gbuffer only)
Opt-in. With the option off nothing below is built or run (the two programs are not even compiled; `begin()` latches
nothing; `raster()` takes the unchanged split / single-draw path).

**Programs:** `Kind.DEPTH_PREPASS` and `Kind.SOLID_INVARIANT` (ordinals 6, 7 — appended after the split partners), built lazily
by `IrisTerrainPrograms.ensurePrepass()` from `IrisTerrainRasterizer.resolve(OPAQUE)` the first frame the option is on, once
per pipeline. Both are compiled from the Iris terrain **solid** VS/FS with the same converter output, the same opaque task and
the same composed mesh stage, plus `NVD_INVARIANT_POSITION` (mesh wrapper redeclares `gl_MeshPerVertexNV` with
`invariant vec4 gl_Position`) and `NVD_PRECISE_POSITION` (`precise iris_vs_Position;`; if the driver rejects that, both are
rebuilt without it). DEPTH_PREPASS links an empty fragment shader (`IrisTerrainPrograms.DEPTH_ONLY_FRAGMENT`), solid FB,
no blend overrides, alpha ref ALWAYS; SOLID_INVARIANT is configured exactly like `SOLID`. The default `SOLID` program is
never modified. Auto-off (status string, never a blacklist) under the same conditions as the gbuffer split (patched solid
FS has `discard` / `gl_FragDepth`, solid geometry shader, no solid FB/VS) or when the build fails. Independent of
`iris_split_solid`.

**Draw sequence** (`IrisTerrainRasterizer.rasterWithPrepass`, per `raster()` call on the gbuffer opaque program, primary and
temporal): (1) DEPTH_PREPASS, filter SOLID + `NO_STATS` (task-mode bit 4: skip STATISTICS_* counters), colour mask off,
`GL_POLYGON_OFFSET_FILL` (1, 1), depth func LEQUAL; (2) SOLID_INVARIANT, filter SOLID, colour mask restored, polygon offset
restored, depth func LEQUAL, **depth writes left on** (final depth is exact; the offset only adds overdraw on near-coplanar
surfaces); (3) cutout program, filter CUTOUT, depth func restored. Pre-state is read with glGet (colour mask, polygon offset,
depth func) and restored; skipped for the pass (warn-once) unless depth test + writes are on and the func is LEQUAL/LESS.
Iris depth state is otherwise never touched; `IrisGlState.capture/restore` still wraps the whole pass. Failures disable the
prepass for the pipeline (log once) and fall back to the normal path. Shadow passes never get a prepass.
Status: `IrisTerrainPrograms.currentPrepassStatus()`, F3 line `LJ depth prepass: …`.


## Shadow occlusion culling (perf plan §4.3, config `shadow_occlusion_cull`, default off, experimental)
Owner: G — `ShadowOcclusion.java`, `occlusion/shadow/*`, `nvd_shadowOccluded` in `task_shadow_cull.glsl`, the bit4/offset-144
plumbing in `ShadowPass`. With the option off: no `ShadowOcclusion` resources exist (freed when toggled off), `prepare` writes
the same scene/cull block as before (offset 144 = main section visibility, flags without bit4, the Iris kind is read only for
section cull), and `nvd_shadowOccluded` returns false after one flag test — a strict no-op.

**Data.** Private, never touching main-camera buffers: shadow section visibility buffer (`maxRegions*256` B, one byte per
section, `(history << 1) | visible`, zero-initialised), an occlusion scene UBO (copy of the shadow scene's first `SCENE_SIZE`
bytes with MVP replaced and offset 144 = the shadow visibility buffer), two `DEPTH_COMPONENT32F` targets (raw + dilated),
1024² (shadow half plane ≤ 192 blocks) or 2048². With the option on, the SHADOW scene's offset 144 points at the shadow
visibility buffer (part of the frame cache key); shadow tasks read it only while bit4 is set.

**Per shadow frame** (`RenderPipeline.renderShadowIris0`, opaque call only, after `prepare`, before the Iris `begin()`; GL
state captured and restored: FB bindings, viewport, scissor/cull/blend/polygon-offset enables, depth test/mask/func, colour
mask, program, representative test off):
1. Occluders (`occluder_task.glsl` + `occluder_mesh.glsl` + empty FS, MDI over the shadow command list): solid quads only
   (split class 1 whole; class 3 solid part per facing from the split record; classes 0/2 none) of sections with shadow
   visibility bit0 set (last shadow frame) that pass `nvd_sectionOutsideClip` this frame; depth LESS into the raw target,
   cleared to 1. Matrix: shadow projection rows x/y/w (orthographic only) and a private z row mapping the light-view z
   range of the command list's region union box ±32 blocks to [-1, 1]. Occluder fragments outside the unsquashed Iris
   shadow depth range (uniform `nvd_irisZRow` = row 2 of the Iris shadow MVP; |z| > 1 ⇒ discard) are dropped: an occluder
   the pack map would clip (e.g. a mountain more than ~100 blocks towards the sun) must not hide what the map still holds.
2. Dilation (`dilate_mesh.glsl` full-screen triangle + `dilate.frag`, bindless sampler of the raw target): 3×3 max into the
   dilated target (depth func ALWAYS).
3. Test (`test_mesh.glsl` + `test.frag`, MDI over the same command list, depth LEQUAL, no writes,
   `GL_REPRESENTATIVE_FRAGMENT_TEST_NV`, early fragment tests): tight section geometry box + 2 blocks; any corner outside the
   clip volume ⇒ visible; empty/hidden ⇒ 0; otherwise the mesh clears bit0 and any passing fragment writes
   `(history << 1) | 1`. Then `glMemoryBarrier(SHADER_STORAGE | SHADER_GLOBAL_ACCESS_NV)` and `setOcclusionValid(true)`
   (4-byte in-place update of the flags word). The translucent shadow call reuses the cached command list and the result.

**Auto-off** (status string, F3 `LJ shadow occlusion: …`; bit4 cleared): light-face cull on (the pack map then stores back
faces, which the culled sections would provide), Iris frustum kind ≠ `AdvancedShadowCullingFrustum`, non-orthographic shadow
projection, the voxelization guard (pack shadow VS/FS/GS with `imageStore`/`imageAtomic*`/`atomic*(`/`atomicCounter*`/SSBO (`buffer X {`, `std430`), reversed culling, Iris packHasVoxelization)
(`IrisTerrainPrograms.shadowOcclusionBlocker`, scanned once per pipeline), no region bounds. Any exception or GL error
(checked on the first run and on checked passes) disables it, frees everything and logs once; toggling the option off and
on retries.

**Known limits.** Occluders are solid quads the pack *should* draw: a pack that discards solid shadow fragments by material
(BSL "disable" blocks, Complementary's distance-fade dither near the shadow edge) can leak light into culled-away underground
areas there. Sub-texel gaps narrower than one texel centre can be missed by both rasterizations (the dilation keeps any
resolved gap open). Geometry outside the undistorted shadow square is never culled (its boxes are forced visible), so cascaded/tiled
layouts that draw beyond the square keep it; occlusion along the light direction does not depend on the x/y mapping.


## Shadow light-reach culling (plan2 §1.1 "W1", config `shadow_light_reach_cull`, default off, experimental)
Owner: W — `ShadowLightReach.java` (render thread + worker + GPU grid), `util/LightReachSolver.java` (pure search, offline
test `src/test/.../util/LightReachSolverTest.java`), the bit7 / offset-136 / h3 plumbing in `ShadowPass`,
`nvd_shadowLightUnreached` in `task_shadow_cull.glsl`, hooks in `MixinRenderSectionManager` (`updateSectionInfo` HEAD) and
`SectionManager` (eviction / hide listener). With the option off: no `ShadowLightReach` exists (no thread, no buffer; deleted on
the next shadow frame after toggling off), every hook is one null check, scene offset 136 keeps the main region visibility
pointer, h3 is zero, bit7 is never set, and `nvd_shadowLightUnreached` returns false after one flag test.

**Data.** A camera-centred grid of at most 33³ sections, one byte per section (1 = no ray of the light cone reaches it),
index `x + sx*(z + sz*y)` relative to h3's origin, in a private 36 KB GPU buffer (uploaded only when it changes). With bit7
the SHADOW scene's **offset 136** (`task_scene.glsl` renamed `regionVisibility` → `shadowLightReach`; no Iris task/mesh
shader ever read it; the main scene still holds region visibility there) points at it. Sections outside the grid are drawn.
`ShadowOcclusion`'s occlusion scene copies offsets 136/160, so its occluder task skips the same sections.

**Search** (`LightReachSolver`, worker thread, ~5-10 ms for 15-25k sections offline): per section with resident geometry, a
reverse depth-first search over states "section T emits light through face f", using Sodium's per-section face connectivity
(`RenderSection.getVisibilityData`, `VisibilityEncoding` bit `from*8+to`, faces in `GraphDirection` order; vanilla
`ChunkOcclusionDataBuilder` = connectivity through cells that are not `isOpaqueFullCube`, all-connected below 256 closed
blocks). Steps go only towards the light (travel faces: n·d > -sin 2°) and only through sections in the target's cone tube
(the target box swept towards the light, inflated by distance × 2°). No memo across targets (it would leak past the tube).
Budget 4096 states per target, then lit.

**Why the shadow map cannot change.** Every ray of the cone that reaches a culled section passes an opaque full cube
first (otherwise the cells it crosses form a connectivity chain from a seed to the section inside its tube). The first
solid point along the ray is a meshed face in a section the ray entered through such a chain, i.e. a drawn section, and it
is strictly closer to the light than the culled geometry, so the culled geometry never wins the shadow depth test (all three
packs' shadow z rewrites are monotonic scales). Offline: 3M random cone rays through 60 random block worlds (terrain, carved
caves, glass, overhangs, light from any elevation incl. exactly vertical and from below), 0 violations.

**Conservative rules (each only keeps more):**
- Domain = sections that stay inside Iris's shadow box (centred on the viewport camera; shrunk by its offset from the
  renderLayer camera; NonCulling = unbounded) and the distance cap (when on) for any camera within 16 blocks of the job
  camera, at most ±256 blocks; outside = lit seed. Above/below the world = seed.
- Near plane: a section that could be more than 92 blocks towards the light from the camera (Iris's ortho shadow camera sits
  100 blocks towards the light, near 0.05) is a seed (allows for the 16-block move and the 2° cone).
- Unbuilt / unloaded / empty sections, and sections where Sodium has geometry that Nvidium does not draw (evicted region,
  NvidiumAPI hidden) are all-connected.
- A result is used (bit7) only while the camera is within 16 blocks (L∞) and the light vector within 2° of the job's, the box
  is at least as large, and the world's section rows are the same. A new job starts after 6 blocks / 0.75° / box change,
  0.5 s after a connectivity gain or 2 s after a loss (at most one job in flight, launches ≥ 250 ms apart).
- Changes: `updateSectionInfo` (rebuild, load, unload) runs on the render thread before the next shadow draw. A section inside
  a live grid whose effective connectivity GAINED a connection (or whose geometry Nvidium dropped / hid) immediately clears
  every dark section whose cone tube contains it (`LightReachSolver.forceMarkLit`, the exact inverse of the tube test; checked
  offline against re-solves), also in the result of the job in flight. More than 64 gains between two shadow builds drop
  the result (bit7 off) until a fresh job finishes. Changes outside every grid are ignored (they are seeds anyway).
- ShadowPass frame cache key includes `ShadowLightReach.changeSerial()`.

**Auto-off** (F3 `LJ shadow light reach: off (<reason>)`, no jobs, bit7 clear): voxelization guard, Iris frustum kind other
than Advanced / Box / NonCulling, light-face cull on (the map then relies on back faces that culled sections would provide),
non-orthographic shadow projection, pack displaces shadow terrain (world curvature, e.g. BSL `WORLD_CURVATURE`: the same
`IrisTerrainPrograms.shadowDisplacement` scan of the preprocessed shadow vertex/geometry source that gates shadow occlusion;
no Iris terrain programs counts as a match), no client world. A worker error disables it until the option is toggled.

**Known limits.** Packs that discard or move opaque full-cube terrain in the shadow pass in a way the displacement scan
does not recognise. Of BSL / Complementary / Sildur's only BSL with `WORLD_CURVATURE` moves opaque terrain
(`position.y -= WorldCurvature(position.xz)` on every shadow vertex) and it is caught by the scan (auto-off); Complementary's
dithered discard is entity-only and its water lift / waving touch non-opaque blocks, BSL's plants are non-opaque. Block models that extend into a
neighbouring section, and sub-texel rasterisation differences at grazing edges (the same class Iris itself has) are not
covered. Profiler: culled sections count into the existing shadow `culled` GPU counter (bit5); the F3 line reports
unreached/target sections, job time, force-cleared sections.

## Iris 1.7 port (branch homestead: Sodium 0.5.13 + Iris 1.7.6)
- **Version / layout gate** (`IrisCompat.verifyXhfpLayout`, once per session, from `updateModeAtInit` when the extended format
  is on): Iris version in `>=1.7.6 <1.8.0` (FabricLoader `VersionPredicate`), `XHFPModelVertexType.STRIDE/POSITION_MAX_VALUE/
  TEXTURE_MAX_VALUE` read reflectively (40 / 2^20 / 2^15), and one quad encoded by Iris's real XHFP encoder checked field by field
  (`XhfpRepacker.checkEncodedQuad`) and through the repack (local block, light value). Verdict in `XhfpRepacker.formatOk()`.
  On failure: the current pipeline is blacklisted (no reload; `isCurrentPipelineBlacklisted()` is true for every pack while
  `IrisMode.extendedFormat`), log once, Sodium+Iris render the pack. `SodiumResultCompatibility.checkVertexType` (per build) and
  `repackageXhfp` refuse to decode while `formatOk()` is false. The vanilla (no shaderpack) path does not depend on it.
- **Tessellation** (new in Iris 1.7): a tess control/eval stage on the terrain cutout, water or shadow program blacklists the
  pack (`UnsupportedPackException`); one on the terrain solid program only turns the split / depth prepass off.
- **`occlusion.culling=false`** (new pack property): OR-ed into scene flags bit0 through `shouldDisableTerrainGpuCulling()`
  (the async BFS already follows `chunkCullingEnabled`, which Iris clears).
- **Scene flags bit1** (Sodium "block face culling" off): the Iris opaque task draws every facing bin (`nvd_useBlockFaceCulling()`
  in `task_scene.glsl`); empty facing bins are skipped like `terrain/task_common.glsl`. The shadow scene writes w = 0.
- **Block-entity shadows**: with async_bfs LJ cancels `SodiumWorldRenderer.renderBlockEntities`, which bypassed Iris's
  "lights only" shadow filter; `MixinSodiumWorldRenderer` now reads Iris's merged static `renderLightsOnly` reflectively (fail
  open, log once) and keeps only light emitters in the Iris shadow pass, and reports the count to Iris's `beList`.

