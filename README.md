# LeatherJacket

Nvidium, but it works with Iris shaders.

Fork of [Nvidium](https://github.com/MCRcortex/nvidium) by Cortex. Stock Nvidium turns itself off as soon as you load a shaderpack. This one doesn't. The pack's terrain shaders get converted to run on Nvidium's mesh shader pipeline, shadow pass included.

Named after Jensen's jacket.

Mod id is `leatherjacket`. It also declares itself as `nvidium`, so don't install both.

In my testing it gets around 160 fps with shaders, against 110 on plain Iris + Sodium.

## Requirements

- Minecraft 1.20.1 (Fabric)
- Sodium 0.5.3
- Iris 1.6.11 (optional)
- NVIDIA GTX 16xx / RTX 20xx or newer

## Notes

- Tested with BSL, Complementary Reimagined and Sildur's Vibrant.
- Packs that use geometry shaders on terrain fall back to regular Iris + Sodium.
- Solid and cutout blocks share the cutout shader for now, and translucent sorting is per section, not per quad.
- Launch with `-Dnvidium.isDebug=TRUE` and failed shader conversions get dumped to `leatherjacket-debug/`.

## Building

JDK 17, then `./gradlew build`. The jar ends up in `build/libs/`.

## License

LGPL-3.0, same as upstream.
