#version 460
// LeatherJacket: shadow occlusion culling, occluder depth fragment stage (depth-only target, no colour outputs).
// Drops fragments outside the unsquashed Iris shadow depth range (see occluder_mesh.glsl): orthographic, so the
// interpolated Iris clip z is exact and w = 1.
layout(location = 0) in float nvd_irisZ;

void main() {
    if (abs(nvd_irisZ) > 1.0) {
        discard;
    }
}
