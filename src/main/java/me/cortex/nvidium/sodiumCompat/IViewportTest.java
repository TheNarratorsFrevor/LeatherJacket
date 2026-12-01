package me.cortex.nvidium.sodiumCompat;

public interface IViewportTest {
    /** The Sodium {@code Frustum} this viewport tests against. For an Iris shadow viewport this is the Iris frustum
     *  object itself (Iris's frustum mixins return {@code new Viewport(this, pos)}). Typed Object on purpose. */
    Object nvidium$getFrustum();
}
