package me.cortex.nvidium.mixin.sodium;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.NvidiumWorldRenderer;
import me.cortex.nvidium.iris.IrisCompat;
import me.cortex.nvidium.sodiumCompat.INvidiumWorldRendererGetter;
import me.cortex.nvidium.sodiumCompat.IrisCheck;
import me.jellysquid.mods.sodium.client.render.SodiumWorldRenderer;
import me.jellysquid.mods.sodium.client.render.chunk.RenderSectionManager;
import me.jellysquid.mods.sodium.client.render.viewport.Viewport;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.client.render.BlockBreakingInfo;
import net.minecraft.client.render.BufferBuilderStorage;
import net.minecraft.client.render.Camera;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.block.entity.BlockEntityRenderDispatcher;
import net.minecraft.client.util.math.MatrixStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.SortedSet;

@Mixin(value = SodiumWorldRenderer.class, remap = false)
public abstract class MixinSodiumWorldRenderer implements INvidiumWorldRendererGetter {
    @Shadow private RenderSectionManager renderSectionManager;

    @Shadow
    protected static void renderBlockEntity(MatrixStack matrices, BufferBuilderStorage bufferBuilders, Long2ObjectMap<SortedSet<BlockBreakingInfo>> blockBreakingProgressions, float tickDelta, VertexConsumerProvider.Immediate immediate, double x, double y, double z, BlockEntityRenderDispatcher dispatcher, BlockEntity entity) {
    }

    @Inject(method = "setupTerrain", at = @At(value = "INVOKE", target = "Lme/jellysquid/mods/sodium/client/render/chunk/RenderSectionManager;needsUpdate()Z", shift = At.Shift.BEFORE))
    private void injectTerrainSetup(Camera camera, Viewport viewport, int frame, boolean spectator, boolean updateChunksImmediately, CallbackInfo ci) {
        //Iris shadow pass: the async BFS is main-camera state, never feed it the shadow camera/viewport
        if (Nvidium.IS_ENABLED && Nvidium.config.async_bfs && !IrisCheck.isIrisShadowPass()) {
            var renderer = ((INvidiumWorldRendererGetter)renderSectionManager).getRenderer();
            if (renderer != null) {
                renderer.update(camera, viewport, frame, spectator);
            }
        }
    }

    @Inject(method = "renderBlockEntities(Lnet/minecraft/client/util/math/MatrixStack;Lnet/minecraft/client/render/BufferBuilderStorage;Lit/unimi/dsi/fastutil/longs/Long2ObjectMap;FLnet/minecraft/client/render/VertexConsumerProvider$Immediate;DDDLnet/minecraft/client/render/block/entity/BlockEntityRenderDispatcher;)V", at = @At("HEAD"), cancellable = true, remap = true)
    private void overrideEntityRenderer(MatrixStack matrices, BufferBuilderStorage bufferBuilders, Long2ObjectMap<SortedSet<BlockBreakingInfo>> blockBreakingProgressions, float tickDelta, VertexConsumerProvider.Immediate immediate, double x, double y, double z, BlockEntityRenderDispatcher blockEntityRenderer, CallbackInfo ci) {
        //NOTE (Iris shadow pass, synthesis §3 Phase 2): this also runs for Iris's shadow block-entity pass and draws the
        // main-camera BFS block-entity set (Sodium's shadow render lists are empty since createTerrainRenderList is
        // cancelled with async_bfs). Result: some BE shadows from behind the camera are missing. Accepted for now.
        if (Nvidium.IS_ENABLED && Nvidium.config.async_bfs) {
            var renderer = ((INvidiumWorldRendererGetter)renderSectionManager).getRenderer();
            if (renderer == null) {
                return;//no LJ renderer: let Sodium draw its own lists
            }
            ci.cancel();
            //Iris's shadow_map mixin filters this method's renderBlockEntity calls to light emitters when the pack's
            // shadow directives ask for "lights only"; the cancel above bypasses that, so mirror it (port-plan B8)
            boolean shadow = IrisCheck.isIrisShadowPass();
            boolean lightsOnly = shadow && IrisCompat.shadowBlockEntitiesLightsOnly();
            int drawn = 0;
            var sectionsWithEntities = renderer.getSectionsWithEntities();
            for (var section : sectionsWithEntities) {
                if (section.isDisposed() || section.getCulledBlockEntities() == null)
                    continue;
                for (var entity : section.getCulledBlockEntities()) {
                    if (lightsOnly && entity.getCachedState().getLuminance() <= 0) {
                        continue;
                    }
                    renderBlockEntity(matrices, bufferBuilders, blockBreakingProgressions, tickDelta, immediate, x, y, z, blockEntityRenderer, entity);
                    drawn++;
                }
            }
            if (shadow) {
                IrisCompat.setShadowBlockEntityCount(drawn);
            }
        }
    }

    @Override
    public NvidiumWorldRenderer getRenderer() {
        if (Nvidium.IS_ENABLED) {
            return ((INvidiumWorldRendererGetter)renderSectionManager).getRenderer();
        } else {
            return null;
        }
    }
}
