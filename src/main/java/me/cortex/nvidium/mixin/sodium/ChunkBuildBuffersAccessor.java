package me.cortex.nvidium.mixin.sodium;

import me.jellysquid.mods.sodium.client.render.chunk.compile.ChunkBuildBuffers;
import me.jellysquid.mods.sodium.client.render.chunk.vertex.format.ChunkVertexType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The vertex type a chunk build context encodes with (per-build format guard, port-plan I5). */
@Mixin(value = ChunkBuildBuffers.class, remap = false)
public interface ChunkBuildBuffersAccessor {
    @Accessor("vertexType")
    ChunkVertexType nvidium$getVertexType();
}
