#version 460
// LeatherJacket: shadow occlusion culling, step 2 of 3 - conservative depth dilation.
// Writes max(depth) over the 3x3 texel neighbourhood of the raw occluder depth, so a hole in the occluders that is
// at least one texel centre wide counts as open for every texel touching it (thin cave entrances / gaps that the
// rasterizer only partly resolved never cull what is behind them). Depth func ALWAYS, depth writes on.
#extension GL_ARB_bindless_texture : require

layout(bindless_sampler) uniform sampler2D nvd_rawDepth;
uniform int nvd_size;

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    int hi = nvd_size - 1;
    float m = 0.0;
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            m = max(m, texelFetch(nvd_rawDepth, clamp(p + ivec2(x, y), ivec2(0), ivec2(hi)), 0).r);
        }
    }
    gl_FragDepth = m;
}
