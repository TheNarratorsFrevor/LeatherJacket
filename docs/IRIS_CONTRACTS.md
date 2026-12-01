# Nvidium × Iris — frozen contracts

Stack: MC 1.20.1 (yarn 1.20.1+build.10), Sodium 0.5.3, Iris 1.6.11+1.20.1 (compileOnly), Java 17.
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

## Java contracts
See the stub javadocs in `iris/*.java` — signatures are frozen. Summary:
- `IrisMode.extendedFormat / separateAo / isActive()` — set by `IrisCompat.updateModeAtInit()` which E calls at RSM `<init>` TAIL before creating the renderer.
- `IrisCompat`: `updateModeAtInit, isCurrentPipelineBlacklisted, blacklistCurrent(reason, cause), lastBlacklistReason, isShadowPassActive, hasShadowPass`.
- `IrisTerrainPrograms.current()` → null (no pipeline yet: skip terrain draws this frame) | programs | throws `UnsupportedPackException` (E catches → `IrisCompat.blacklistCurrent`, skip draw).
- `IrisTerrainProgram.begin(matrices, pass) / rebind() / setTaskMode(mode) / end(pass) / quadsPerMeshlet()`; modes `MODE_PRIMARY=0, MODE_TEMPORAL=1, MODE_SHADOW=2`.
  `begin` binds the framebuffer for its kind (opaque→terrain solid FB, translucent→translucent FB, shadow*→shadow FB), so E does not bind FBs.
  For shadow programs `begin` also `RenderSystem.disableCull()`.
- E sequence per draw: `begin` → enable NV client states + bind scene UBO address → draws (`rebind()` after any Nvidium occlusion program use) → disable NV client states → `end`.

## GPU data contracts

### A → B: vertex record in Iris mode — 16 B/vertex (`uvec4 V`), 4 vertices per quad, unchanged quad layout/ordering
- `V.x` = x u16 | y u16<<16 ; `V.y` bits 0-15 = z u16 ; (positions decode exactly as today: `p*(32/65536) - 8`)
- `V.y` bits 16-23 = `!separateAo`: `(blockLight8 & 15) | (skyLight8 & 15)<<4` ; `separateAo`: AO byte (0..255)
- `V.y` bits 24-31 = byte k (k = vertex index in quad 0..3, LSB first) of the 32-bit per-quad word **Q**
- `V.z` bits 0-23 = RGB (`!separateAo`: premultiplied by AO like Sodium Compact; `separateAo`: raw RGB) ; bits 24-27 = `blockLight8>>4` ; bits 28-31 = `skyLight8>>4` (`separateAo`: rounded, `min(15, (light8+8)>>4)`, since the low nibbles are not stored)
- `V.w` = u u16 | v u16<<16 (normalized /65536, same as today)
- **Q**: bits 0-15 blockId (u16, 0xFFFF = -1) ; 16-17 renderType+1 (0 = none/-1, 1 = 0, 2 = 1) ; 18 mip enable ; 19 alpha-cutoff≠0 ; 20-23 / 24-27 / 28-31 block-local x / y / z (0..15) within the section.
- In Iris mode the vanilla bits that used to live in `V.y` 16-18 (cutoff idx, mip) are gone: Q bit 18 = mip, Q bit 19 = cutout (0.1 cutoff semantics; the pack FS does its own alpha test anyway).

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
vec2  nvd_in_uv;       // normalized atlas uv (u16/65536)
ivec2 nvd_in_light;    // block,sky light 0..255 (Sodium a_LightCoord semantics)
vec4  nvd_in_color;    // what Sodium _vert_init puts in _vert_color (rgb, a = ao when separateAo else 1)
vec4  nvd_attr_iris_Normal;      // xyz normalized face normal, w 0
vec4  nvd_attr_at_tangent;       // xyz tangent, w = ±1
vec4  nvd_attr_mc_midTexCoord;   // xy = EXACT value the GL attribute mc_midTexCoord delivers for Iris's XHFP format, zw = 0,1
vec4  nvd_attr_mc_Entity;        // (blockId, renderType, 0, 1) as the short2 attribute delivers it (non-normalized ints → float)
vec4  nvd_attr_at_midBlock;      // xyz as the byte attribute delivers it (signed, non-normalized; 0 only for voxelized light blocks, i.e. real renderType 0 = Q field 1, matching Iris ignoreMidBlock), w 1 (3-component attribute, GL default)
int   iris_VertexID;   // (quadIdx<<2)+corner
vec4  iris_vs_Position; // written by converted VS (former gl_Position)
float iris_vs_PointSize;
```
The converter replaces `_vert_init()`'s body to read `nvd_in_*` (and `_draw_id = 0u`), replaces `u_RegionOffset` with `vec3(0)`,
and `nvd_assignAttributes()` assigns every former `in` attribute from the matching `nvd_attr_*` (or `nvd_in_*` for `a_Color/a_TexCoord/a_LightCoord`;
`a_PosId` → `uvec4(0)`), converting from canonical vec4 to the declared type; unknown attributes get `vec4(0,0,0,1)` converted + a logged warning.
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
- Names the converter body additionally declares (wrapper must not use): `nvd_blk_<Block>`, `nvd_ob_<Block>`, `nvd_slot`.
- `nvd_attr_mc_midTexCoord.xy` = raw u16 quad-average uv (XHFP attribute is UNSIGNED_SHORT, not normalized); `mc_Entity.y` = real signed renderType.
- Shadow pass: E commits pending section/geometry uploads (`sectionManager.commitChanges()` + `uploadStream.commit()`) before drawing so
  the GPU metadata never points at decommitted geometry; no other main-camera state is touched.
- Task shaders: shadow-mode clip test is opt-in (`NVD_SHADOW_CLIP_TEST`); culling in shadow relies on E's CPU region test against the shadow viewport.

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
