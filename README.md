# LeatherJacket

Nvidium, but it works with Iris shaders.

Fork of [Nvidium](https://github.com/MCRcortex/nvidium) by Cortex. Stock Nvidium turns itself off as soon as you load a shaderpack. This one doesn't. The pack's terrain shaders get converted to run on Nvidium's mesh shader pipeline, shadow pass included.

Named after Jensen's jacket.

Mod id is `leatherjacket`. It also declares itself as `nvidium`, so don't install both.

In my testing 0.2.5 got around 160 fps with shaders, against 110 on plain Iris + Sodium.

## Requirements

- Minecraft 1.20.1 (Fabric)
- Sodium 0.5.3
- Iris 1.6.11 (optional)
- NVIDIA GTX 16xx / RTX 20xx or newer

## Notes

- Tested with BSL, Complementary Reimagined and Sildur's Vibrant.
- Packs that use geometry shaders on terrain fall back to regular Iris + Sodium.
- Translucent sorting is per section, not per quad, when a shaderpack is on.
- With shaders on, region keep distance is locked to vanilla. Packs break with terrain past the far plane.
- Launch with `-Dnvidium.isDebug=TRUE` and failed shader conversions get dumped to `leatherjacket-debug/`.

## Shader Perf options

There's a Shader Perf page in Sodium's video settings.

On by default, no visual change:
- Shadow terrain is culled per section against Iris's shadow frustum, same as Iris does with Sodium.
- Solid blocks use the pack's solid program instead of the cutout one. Skipped automatically when the pack's solid shader discards anyway.

Off by default, these can change how shadows look:
- Clip shadows to the shadow map, with a slack slider.
- Shadow distance cap.
- Cull shadow faces pointing at the sun.
- Shadow occlusion culling (experimental).
- Skip sections sunlight can't reach (experimental).
- Depth prepass (experimental).
- Matrix reassociation in converted shaders.

Packs that write voxel data from the shadow pass (Complementary colored lighting, BSL multicolored blocklight) get the shadow ones forced off. The reason shows on F3.

## Profiling

Launch with `-Dnvidium.profile=true` for per-pass GPU/CPU timings on F3. See `docs/PROFILER.md`.

## Building

JDK 17, then `./gradlew build`. The jar ends up in `build/libs/`.

## License

LGPL-3.0, same as upstream.
