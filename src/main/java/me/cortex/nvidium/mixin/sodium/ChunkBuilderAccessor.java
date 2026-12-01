package me.cortex.nvidium.mixin.sodium;

import me.jellysquid.mods.sodium.client.render.chunk.compile.ChunkBuildContext;
import me.jellysquid.mods.sodium.client.render.chunk.compile.executor.ChunkBuilder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** ChunkBuilder's own build context, used at RSM init to verify the vertex type the builder ended up with. */
@Mixin(value = ChunkBuilder.class, remap = false)
public interface ChunkBuilderAccessor {
    @Accessor("localContext")
    ChunkBuildContext nvidium$getLocalContext();
}
