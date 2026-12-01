package me.cortex.nvidium.iris;

import me.cortex.nvidium.Nvidium;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;

/**
 * Reads the per-frame culling parameters out of the Iris shadow frustum object (perf plan §3.1) so the shadow task
 * shader can repeat Iris's own per-section test on the GPU.
 *
 * <p>No compile-time Iris references: the Iris classes are looked up by name through the frustum's class loader and
 * their private fields are read through {@link MethodHandle}s that are resolved once. Any failure (class renamed,
 * field missing, unexpected value) logs a single warning and permanently degrades that frustum class to
 * {@link #KIND_UNSUPPORTED}, which makes the caller fall back to region-only culling (the v0.2.5 behaviour).</p>
 *
 * <p>Iris semantics replicated (Iris 1.6.11, unchanged in 1.7.6 apart from the package (net.irisshaders.iris.shadows.frustum), sodiumCompatibility MixinAdvancedShadowCullingFrustum /
 * MixinBoxCullingFrustum / MixinNonCullingFrustum / MixinCullEverythingFrustum), all in the camera-relative space of the
 * Viewport's CameraTransform:</p>
 * <ul>
 *   <li>{@code AdvancedShadowCullingFrustum}: visible iff (boxCuller == null || !boxCuller.isCulledSodium(box))
 *       && checkCornerVisibility(box) &gt; 0, i.e. symmetric ±maxDistance box test + JOML p-vertex test over
 *       planes[0..planeCount).</li>
 *   <li>{@code BoxCullingFrustum}: box test only.</li>
 *   <li>{@code NonCullingFrustum}: always visible.</li>
 *   <li>{@code CullEverythingFrustum}: never visible.</li>
 *   <li>{@code ReversedAdvancedShadowCullingFrustum} (packs with {@code shadow.culling=reversed}, e.g. Complementary
 *       COLORED_LIGHTING / BSL MCBL; Iris {@code ReversedAdvancedShadowCullingFrustum.testAab}): culled if
 *       distanceCuller.isCulledSodium(box); else visible if boxCuller (the VOXEL box) != null and
 *       !boxCuller.isCulledSodium(box); else checkCornerVisibility(box) &gt; 0. Mapped to {@link #KIND_REVERSED}:
 *       {@link #boxHalf} = distanceCuller.maxDistance (the cull box, +inf if null), {@link #keepHalf} =
 *       boxCuller.maxDistance (the keep box, -1 = none, i.e. plain planes after the box), same planes as Advanced.</li>
 *   <li>Any unknown class: unsupported.</li>
 * </ul>
 *
 * Render thread only.
 */
public final class IrisShadowCullData {
    public static final int MAX_PLANES = 13;

    public static final int KIND_UNSUPPORTED = 0;
    public static final int KIND_ADVANCED = 1;
    public static final int KIND_BOX = 2;
    public static final int KIND_NONE = 3;
    public static final int KIND_CULL_EVERYTHING = 4;
    /** Iris ReversedAdvancedShadowCullingFrustum: cull box ({@link #boxHalf}), then keep box ({@link #keepHalf}), then planes. */
    public static final int KIND_REVERSED = 5;

    private static final String P = "net.irisshaders.iris.shadows.frustum.";
    private static final String N_ADVANCED = P + "advanced.AdvancedShadowCullingFrustum";
    private static final String N_REVERSED = P + "advanced.ReversedAdvancedShadowCullingFrustum";
    private static final String N_BOX_FRUSTUM = P + "fallback.BoxCullingFrustum";
    private static final String N_NON_CULLING = P + "fallback.NonCullingFrustum";
    private static final String N_CULL_EVERYTHING = P + "CullEverythingFrustum";
    private static final String N_BOX_CULLER = P + "BoxCuller";

    // ---- per-frame output ----
    /** One of KIND_*. */
    public int kind = KIND_UNSUPPORTED;
    /** Half size of the camera-centred Iris box in blocks, +inf when there is none. */
    public float boxHalf = Float.POSITIVE_INFINITY;
    /** {@link #KIND_REVERSED} only: half size of the camera-centred voxel "keep" box (sections touching it skip the
     *  plane test); negative = no keep box (Iris boxCuller == null). Always -1 for the other kinds. */
    public float keepHalf = -1.0f;
    public int planeCount;
    /** planeCount * 4 floats (a, b, c, w): inside iff a*x + b*y + c*z + w &gt;= 0 (camera-relative). */
    public final float[] planes = new float[MAX_PLANES * 4];
    /** Iris's normalized shadowLightVectorFromOrigin (world axes, towards the light); only valid if hasLightVector. */
    public float lightX, lightY, lightZ;
    public boolean hasLightVector;
    /** True when the frustum is Iris's ReversedAdvancedShadowCullingFrustum (shadow.culling=reversed), even when its
     *  internals could not be read (kind then stays unsupported). The voxelization guard treats it as voxelizing. */
    public boolean reversedClass;

    // ---- reflection state (resolved once per frustum class) ----
    private static Class<?> cAdvanced, cReversed, cBoxFrustum, cNonCulling, cCullEverything;
    private static ClassLoader resolvedFor;
    private static boolean classesResolved;

    private static MethodHandle hAdvPlanes, hAdvPlaneCount, hAdvBoxCuller, hAdvLight;
    private static MethodHandle hBoxFrustumCuller;
    private static MethodHandle hBoxCullerMaxDistance;
    private static MethodHandle hRevDistanceCuller;
    private static boolean advancedBroken, boxBroken, reversedBroken;
    private static boolean warnedUnknown, warnedReversed, warnedResolve;

    private static Class<?> classOrNull(String name, ClassLoader cl) {
        try {
            return Class.forName(name, false, cl);
        } catch (Throwable t) {
            return null;
        }
    }

    private static MethodHandle getter(Class<?> owner, String name, Class<?> expectedType) throws ReflectiveOperationException {
        Field f = owner.getDeclaredField(name);
        if (expectedType != null && !expectedType.isAssignableFrom(f.getType())) {
            throw new NoSuchFieldException(owner.getName() + "." + name + " has type " + f.getType().getName());
        }
        f.setAccessible(true);
        //Erase to (Object)Object so the hot path can use invokeExact without per-call adaption
        return MethodHandles.lookup().unreflectGetter(f).asType(MethodType.methodType(Object.class, Object.class));
    }

    private static void resolveClasses(ClassLoader cl) {
        if (classesResolved && resolvedFor == cl) return;
        classesResolved = true;
        resolvedFor = cl;
        cAdvanced = classOrNull(N_ADVANCED, cl);
        cReversed = classOrNull(N_REVERSED, cl);
        cBoxFrustum = classOrNull(N_BOX_FRUSTUM, cl);
        cNonCulling = classOrNull(N_NON_CULLING, cl);
        cCullEverything = classOrNull(N_CULL_EVERYTHING, cl);
        Class<?> cBoxCuller = classOrNull(N_BOX_CULLER, cl);

        advancedBroken = boxBroken = reversedBroken = false;
        hAdvPlanes = hAdvPlaneCount = hAdvBoxCuller = hAdvLight = hBoxFrustumCuller = hBoxCullerMaxDistance = hRevDistanceCuller = null;
        try {
            if (cBoxCuller == null) throw new ClassNotFoundException(N_BOX_CULLER);
            hBoxCullerMaxDistance = getter(cBoxCuller, "maxDistance", double.class);
        } catch (Throwable t) {
            advancedBroken = boxBroken = reversedBroken = true;
            warnResolve("BoxCuller.maxDistance", t);
            return;
        }
        try {
            if (cAdvanced == null) throw new ClassNotFoundException(N_ADVANCED);
            hAdvPlanes = getter(cAdvanced, "planes", Object[].class);
            hAdvPlaneCount = getter(cAdvanced, "planeCount", int.class);
            hAdvBoxCuller = getter(cAdvanced, "boxCuller", cBoxCuller);
            try {
                hAdvLight = getter(cAdvanced, "shadowLightVectorFromOrigin", null);
            } catch (Throwable t) {
                hAdvLight = null;//optional, only a fallback for the light direction
            }
        } catch (Throwable t) {
            advancedBroken = true;
            warnResolve("AdvancedShadowCullingFrustum", t);
        }
        //Reversed extends Advanced (planes / planeCount / boxCuller are inherited) and adds the private distanceCuller
        try {
            if (advancedBroken) throw new IllegalStateException("AdvancedShadowCullingFrustum handles unavailable");
            if (cReversed == null) throw new ClassNotFoundException(N_REVERSED);
            if (!cAdvanced.isAssignableFrom(cReversed)) throw new IllegalStateException(N_REVERSED + " no longer extends " + N_ADVANCED);
            hRevDistanceCuller = getter(cReversed, "distanceCuller", cBoxCuller);
        } catch (Throwable t) {
            reversedBroken = true;
            warnResolve("ReversedAdvancedShadowCullingFrustum", t);
        }
        try {
            if (cBoxFrustum == null) throw new ClassNotFoundException(N_BOX_FRUSTUM);
            hBoxFrustumCuller = getter(cBoxFrustum, "boxCuller", cBoxCuller);
        } catch (Throwable t) {
            boxBroken = true;
            warnResolve("BoxCullingFrustum", t);
        }
    }

    private static void warnResolve(String what, Throwable t) {
        if (warnedResolve) return;
        warnedResolve = true;
        Nvidium.LOGGER.warn("[LeatherJacket/Iris] Could not access Iris shadow frustum internals (" + what + "): " + t
                + ". Per-section shadow culling falls back to region-only culling.");
    }

    private void runtimeFailure(String what, Throwable t, int kind) {
        if (kind == KIND_ADVANCED) advancedBroken = true;
        else if (kind == KIND_REVERSED) reversedBroken = true;
        else boxBroken = true;
        Nvidium.LOGGER.warn("[LeatherJacket/Iris] Reading the Iris shadow frustum failed (" + what + "): " + t
                + ". Per-section shadow culling disabled for this frustum type; region-only culling continues.");
        this.kind = KIND_UNSUPPORTED;
    }

    private static float readMaxDistance(Object boxCuller) throws Throwable {
        double d = (double) (Object) hBoxCullerMaxDistance.invokeExact(boxCuller);
        if (Double.isNaN(d) || d < 0) {
            throw new IllegalStateException("BoxCuller.maxDistance = " + d);
        }
        return (float) d;
    }

    /**
     * Fill this object from the given frustum (the Sodium Frustum of the shadow viewport).
     * @return {@link #kind}
     */
    public int read(Object frustum) {
        this.kind = KIND_UNSUPPORTED;
        this.boxHalf = Float.POSITIVE_INFINITY;
        this.keepHalf = -1.0f;
        this.planeCount = 0;
        this.hasLightVector = false;
        this.reversedClass = false;
        if (frustum == null) return this.kind;

        Class<?> c = frustum.getClass();
        resolveClasses(c.getClassLoader());

        if (c == cAdvanced) {
            if (advancedBroken) return this.kind;
            try {
                Object box = (Object) hAdvBoxCuller.invokeExact(frustum);
                if (!readPlanesAndLight(frustum)) return this.kind;//degenerate frame: region-only
                this.boxHalf = box == null ? Float.POSITIVE_INFINITY : readMaxDistance(box);
                this.kind = KIND_ADVANCED;
            } catch (Throwable t) {
                runtimeFailure("AdvancedShadowCullingFrustum", t, KIND_ADVANCED);
            }
            return this.kind;
        }
        if (c == cReversed) {
            this.reversedClass = true;
            if (reversedBroken || advancedBroken) {
                if (!warnedReversed) {
                    warnedReversed = true;
                    Nvidium.LOGGER.info("[LeatherJacket/Iris] Pack uses reversed shadow culling but its Iris internals are not accessible; per-section shadow culling is not applied (region-only culling)");
                }
                return this.kind;
            }
            try {
                Object voxelBox = (Object) hAdvBoxCuller.invokeExact(frustum);
                Object distanceBox = (Object) hRevDistanceCuller.invokeExact(frustum);
                if (!readPlanesAndLight(frustum)) return this.kind;
                this.boxHalf = distanceBox == null ? Float.POSITIVE_INFINITY : readMaxDistance(distanceBox);
                this.keepHalf = voxelBox == null ? -1.0f : readMaxDistance(voxelBox);
                this.kind = KIND_REVERSED;
            } catch (Throwable t) {
                this.keepHalf = -1.0f;
                runtimeFailure("ReversedAdvancedShadowCullingFrustum", t, KIND_REVERSED);
            }
            return this.kind;
        }
        if (c == cBoxFrustum) {
            if (boxBroken) return this.kind;
            try {
                Object box = (Object) hBoxFrustumCuller.invokeExact(frustum);
                if (box == null) throw new IllegalStateException("boxCuller is null");
                this.boxHalf = readMaxDistance(box);
                this.kind = KIND_BOX;
            } catch (Throwable t) {
                runtimeFailure("BoxCullingFrustum", t, KIND_BOX);
            }
            return this.kind;
        }
        if (c == cNonCulling) {
            this.kind = KIND_NONE;
            return this.kind;
        }
        if (c == cCullEverything) {
            this.kind = KIND_CULL_EVERYTHING;
            return this.kind;
        }
        if (!warnedUnknown) {
            warnedUnknown = true;
            Nvidium.LOGGER.info("[LeatherJacket/Iris] Unknown shadow frustum class " + c.getName() + "; per-section shadow culling is not applied (region-only culling)");
        }
        return this.kind;
    }

    /**
     * Reads planes[0..planeCount) and the optional light vector of an Advanced (or Reversed) frustum into this object.
     * @return false if a plane is not finite (degenerate frame, e.g. light exactly parallel to a view plane): the caller
     *         keeps {@link #KIND_UNSUPPORTED} for this frame (region-only, never a wrong cull)
     */
    private boolean readPlanesAndLight(Object frustum) throws Throwable {
        Object[] arr = (Object[]) (Object) hAdvPlanes.invokeExact(frustum);
        int count = (int) (Object) hAdvPlaneCount.invokeExact(frustum);
        if (arr == null || count < 0 || count > MAX_PLANES || count > arr.length) {
            throw new IllegalStateException("planeCount = " + count);
        }
        for (int i = 0; i < count; i++) {
            org.joml.Vector4f p = (org.joml.Vector4f) arr[i];
            if (p == null) throw new IllegalStateException("plane " + i + " is null");
            if (!Float.isFinite(p.x) || !Float.isFinite(p.y) || !Float.isFinite(p.z) || !Float.isFinite(p.w)) {
                this.planeCount = 0;
                return false;
            }
            this.planes[i * 4] = p.x;
            this.planes[i * 4 + 1] = p.y;
            this.planes[i * 4 + 2] = p.z;
            this.planes[i * 4 + 3] = p.w;
        }
        this.planeCount = count;
        if (hAdvLight != null) {
            Object v = (Object) hAdvLight.invokeExact(frustum);
            if (v instanceof org.joml.Vector3f lv && Float.isFinite(lv.x) && Float.isFinite(lv.y) && Float.isFinite(lv.z)) {
                this.lightX = lv.x;
                this.lightY = lv.y;
                this.lightZ = lv.z;
                this.hasLightVector = true;
            }
        }
        return true;
    }

    public static String kindName(int kind) {
        return switch (kind) {
            case KIND_ADVANCED -> "advanced";
            case KIND_BOX -> "box";
            case KIND_NONE -> "none";
            case KIND_CULL_EVERYTHING -> "cull-everything";
            case KIND_REVERSED -> "reversed";
            default -> "region-only";
        };
    }
}
