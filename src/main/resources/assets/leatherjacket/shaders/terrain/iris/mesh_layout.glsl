// Nvidium x Iris: mesh-stage layout (composition step 3, see docs/IRIS_CONTRACTS.md "B <-> C").
// Must come after the NVD_* defines and BEFORE the converter body, so that the unsized
// `out T name[];` per-vertex arrays the body declares get their size from max_vertices.
// One thread per vertex, NVD_QUADS_PER_MESHLET quads (4 vertices, 2 triangles each) per meshlet.
// This file contains no #import lines.
#ifndef NVD_QUADS_PER_MESHLET
#error NVD_QUADS_PER_MESHLET must be defined (8 or 4)
#endif
layout(local_size_x = NVD_QUADS_PER_MESHLET*4) in;
layout(triangles, max_vertices = NVD_QUADS_PER_MESHLET*4, max_primitives = NVD_QUADS_PER_MESHLET*2) out;
