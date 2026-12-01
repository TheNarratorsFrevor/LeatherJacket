package me.cortex.nvidium.mixin.sodium;

import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.iris.IrisMode;
import me.cortex.nvidium.sodiumCompat.IRepackagedResult;
import me.cortex.nvidium.sodiumCompat.SodiumResultCompatibility;
import me.jellysquid.mods.sodium.client.render.chunk.compile.ChunkBuildContext;
import me.jellysquid.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import me.jellysquid.mods.sodium.client.render.chunk.compile.tasks.ChunkBuilderMeshingTask;
import me.jellysquid.mods.sodium.client.util.task.CancellationToken;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = ChunkBuilderMeshingTask.class, remap = false)
public class MixinChunkBuilderMeshingTask {
    @Inject(method = "execute(Lme/jellysquid/mods/sodium/client/render/chunk/compile/ChunkBuildContext;Lme/jellysquid/mods/sodium/client/util/task/CancellationToken;)Lme/jellysquid/mods/sodium/client/render/chunk/compile/ChunkBuildOutput;", at = @At("TAIL"))
    private void repackageResults(ChunkBuildContext buildContext, CancellationToken cancellationToken, CallbackInfoReturnable<ChunkBuildOutput> cir) {
        if (Nvidium.IS_ENABLED) {
            var result = cir.getReturnValue();
            if (result == null) {
                return;
            }
            //Never throw from a builder thread: a format mismatch or repack failure is reported to the render thread,
            // which falls back to plain Sodium(+Iris) (MixinRenderSectionManager#nvidium$handleBuildFailure)
            try {
                String problem = SodiumResultCompatibility.checkVertexType(
                        ((ChunkBuildBuffersAccessor) buildContext.buffers).nvidium$getVertexType(), IrisMode.extendedFormat);
                if (problem != null) {
                    SodiumResultCompatibility.reportBuildFailure(problem, null);
                    return;
                }
                ((IRepackagedResult) result).set(SodiumResultCompatibility.repackage(result));
            } catch (Throwable t) {
                SodiumResultCompatibility.reportBuildFailure("repacking section " + result.render + " failed: " + t, t);
            }

            //TODO: here, delete the old sodium data to save on memory
        }
    }
}
