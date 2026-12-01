# Built-in profiler

Start the game with `-Dnvidium.profile=true` (Prism: Edit instance > Settings > Java arguments).
Without the flag nothing extra runs: the profiler hooks are not applied and no GL object is created.

## Output
- F3 (Nvidium section): means of the last 120 frames, updated every 120 frames.
- Log: one `[LJ prof 10s]` line every 10 seconds (the lines of the F3 block joined with ` || `).
  Prefer the log line for measurements, because F3 itself costs fps.

Line 1: `wall` = frame time (fps), `gpuLag` = how far the GPU is behind the CPU at the end of a frame.
About a frame or more means GPU-bound; near 0 means CPU/driver-bound. `drop` = GPU samples not
ready in time (never blocks), `bad` = non-monotonic samples (ignored).

GPU ms (GL_TIMESTAMP deltas; they include GPU idle time if the CPU submitted late):
| name | interval |
|---|---|
| frame | buffer swap to next swap (GPU side) |
| pre | frame start to WorldRenderer.render (GUI of the previous frame excluded; ticks, lightmap) |
| w>main | world start to main terrain start (sky, Iris shadow pass incl. shadow entities) |
| shOp / shTr | shadow terrain draw, opaque / translucent |
| shEnt | between the two shadow draws (Iris shadow cutout/entities/block entities) |
| prim / tmp | main terrain draw, primary / temporal |
| occR / occS / vis / sort | Nvidium occlusion, visibility tracking, sort compute |
| mid | main terrain end to translucent start (entities, block entities, Iris deferred passes) |
| tr | translucent terrain draw |
| late | translucent end to end of world (particles, weather, Iris composites + final) |
| post | hand, GUI |

CPU ms: `busy` (frame without swap), `swap`, and per pass `cm` commit, `pp` prepare, `bg` Iris begin,
`dr` draw + end; `main` has `loop` (region loop), `up` (uploads/commit/tick).

`cnt`: mean visible main regions, resident regions, shadow region commands, shadow sections drawn/culled
(opaque shadow pass, per section, from a GPU counter read back about 8 frames late without stalling; regions
culled on the CPU are not included, see the `LJ shadow regions` F3 line for those). Sections dropped by the opt-in
shadow light-reach cull count as culled; the `LJ shadow light reach` F3 line has its own CPU-side numbers.

## A/B toggles (profiling only)
System properties `-Dnvidium.ab.skipShadowTerrain=true`, `-Dnvidium.ab.skipMainTerrain=true`,
`-Dnvidium.ab.skipTranslucent=true`, `-Dnvidium.ab.skipBarrier=true`. They can be changed live, without a restart, in
`config/leatherjacket-profile.properties` (checked every 120 frames; deleting the file falls back to the
system properties):

```
skipShadowTerrain=true
skipMainTerrain=false
skipTranslucent=false
skipBarrier=false
```

The windows are reset whenever a toggle changes. The skips change the picture on purpose: they give the
upper bound of what each terrain pass costs.

`skipBarrier` is different: it does not change the picture (if it does, report it). It drops the
`glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT)` after the main primary terrain draw, which is believed redundant
(the region occlusion raster that follows only uses fixed-function depth testing, which GL already orders).
Compare `prim`, `occR` and `frame` with it on and off; if `occR`/`frame` drop by a measurable amount and nothing
flickers (missing terrain behind fresh geometry would be the symptom), the barrier can be removed for good.

`-Dnvidium.profile.legacyReadback=true` reads queries with glGetQueryObject instead of a query buffer.
