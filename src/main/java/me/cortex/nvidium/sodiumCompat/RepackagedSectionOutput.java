package me.cortex.nvidium.sodiumCompat;

import me.jellysquid.mods.sodium.client.util.NativeBuffer;
import org.joml.Vector3i;

//Computed on the build thread instead of the render thread saving alot of 1% lows
public record RepackagedSectionOutput(int quads,
                                      NativeBuffer geometry,
                                      short[] offsets,
                                      Vector3i min,
                                      Vector3i size,
                                      int splitClass) {
    /** Vanilla (non-Iris) layout: no solid/cutout split metadata (XhfpRepacker.SPLIT_NONE). */
    public RepackagedSectionOutput(int quads, NativeBuffer geometry, short[] offsets, Vector3i min, Vector3i size) {
        this(quads, geometry, offsets, min, size, 0);
    }

    public void delete() {
        geometry.free();
    }
}
