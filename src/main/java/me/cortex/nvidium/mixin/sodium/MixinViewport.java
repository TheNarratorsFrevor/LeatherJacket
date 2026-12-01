package me.cortex.nvidium.mixin.sodium;

import me.cortex.nvidium.sodiumCompat.IViewportTest;
import me.jellysquid.mods.sodium.client.render.viewport.CameraTransform;
import me.jellysquid.mods.sodium.client.render.viewport.Viewport;
import me.jellysquid.mods.sodium.client.render.viewport.frustum.Frustum;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(value = Viewport.class, remap = false)
public class MixinViewport implements IViewportTest {
    @Shadow @Final private CameraTransform transform;

    @Shadow @Final private Frustum frustum;

    //NOTE (Sodium 0.5.13): do NOT declare isBoxVisible(int,int,int,float,float,float) here. Sodium now has a public
    // method with that exact descriptor (centre + half extents); a same-descriptor mixin method silently overwrites it
    // and corrupts Sodium's/Iris's own culling even with LeatherJacket disabled. Callers use Sodium's method directly.

    @Override
    public Object nvidium$getFrustum() {
        return this.frustum;
    }
}
