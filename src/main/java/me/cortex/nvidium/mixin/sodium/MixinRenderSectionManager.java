package me.cortex.nvidium.mixin.sodium;

import it.unimi.dsi.fastutil.longs.Long2ReferenceMap;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.NvidiumWorldRenderer;
import me.cortex.nvidium.iris.IrisCompat;
import me.cortex.nvidium.iris.IrisMode;
import me.cortex.nvidium.renderers.IrisTerrainRasterizer;
import me.cortex.nvidium.managers.AsyncOcclusionTracker;
import me.cortex.nvidium.sodiumCompat.INvidiumWorldRendererGetter;
import me.cortex.nvidium.sodiumCompat.INvidiumWorldRendererSetter;
import me.cortex.nvidium.sodiumCompat.IRenderSectionExtension;
import me.cortex.nvidium.sodiumCompat.IrisCheck;
import me.jellysquid.mods.sodium.client.SodiumClientMod;
import me.jellysquid.mods.sodium.client.gl.device.CommandList;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkUpdateType;
import me.jellysquid.mods.sodium.client.render.chunk.RenderSection;
import me.jellysquid.mods.sodium.client.render.chunk.RenderSectionManager;
import me.jellysquid.mods.sodium.client.render.chunk.data.BuiltSectionInfo;
import me.jellysquid.mods.sodium.client.render.chunk.region.RenderRegionManager;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import me.jellysquid.mods.sodium.client.render.texture.SpriteUtil;
import me.jellysquid.mods.sodium.client.render.viewport.Viewport;
import net.minecraft.client.render.Camera;
import net.minecraft.client.world.ClientWorld;
import org.jetbrains.annotations.NotNull;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.spongepowered.asm.mixin.injection.callback.LocalCapture;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Map;

@Mixin(value = RenderSectionManager.class, remap = false)
public class MixinRenderSectionManager implements INvidiumWorldRendererGetter {
    @Shadow @Final private RenderRegionManager regions;
    @Shadow @Final private Long2ReferenceMap<RenderSection> sectionByPosition;
    @Shadow private @NotNull Map<ChunkUpdateType, ArrayDeque<RenderSection>> rebuildLists;
    @Shadow @Final private int renderDistance;
    @Unique private NvidiumWorldRenderer renderer;
    @Unique private Viewport viewport;//Main camera viewport
    @Unique private Viewport nvidium$shadowViewport;//Iris shadow pass viewport (Iris mode only)


    @Inject(method = "<init>", at = @At("TAIL"))
    private void init(ClientWorld world, int renderDistance, CommandList commandList, CallbackInfo ci) {
        boolean irisBlocked = false;
        if (IrisCheck.IRIS_LOADED) {
            try {
                //Decide Iris mode (IrisMode.extendedFormat/separateAo) for the lifetime of this RSM, before the renderer exists
                IrisCompat.updateModeAtInit();
                if (IrisCompat.isCurrentPipelineBlacklisted()) {
                    irisBlocked = true;
                    Nvidium.LOGGER.info("Nvidium disabled for the current shaderpack: " + IrisCompat.lastBlacklistReason());
                } else if (!IrisMode.extendedFormat && IrisCheck.isShaderPackInUse()) {
                    //A pack pipeline is active but Sodium is not building Iris's extended vertex format: Nvidium cannot
                    // render it (and the vanilla Nvidium shaders would break the pack), keep the old behaviour of disabling
                    irisBlocked = true;
                    Nvidium.LOGGER.warn("Nvidium disabled: shaderpack active without Iris extended vertex format");
                }
            } catch (Throwable t) {
                irisBlocked = true;
                IrisMode.extendedFormat = false;
                Nvidium.LOGGER.error("Nvidium: failed to query Iris state, disabling Nvidium for this world renderer", t);
            }
        }
        Nvidium.IS_ENABLED = (!Nvidium.FORCE_DISABLE) && Nvidium.IS_COMPATIBLE && !irisBlocked;
        if (Nvidium.IS_ENABLED && IrisMode.isActive()) {
            Nvidium.LOGGER.info("Nvidium rendering terrain through Iris shaderpack programs (separateAo=" + IrisMode.separateAo + ")");
        }
        if (Nvidium.IS_ENABLED) {
            if (renderer != null)
                throw new IllegalStateException("Cannot have multiple world renderers");
            renderer = new NvidiumWorldRenderer(Nvidium.config.async_bfs?new AsyncOcclusionTracker(renderDistance, sectionByPosition, world, rebuildLists):null);
            renderer.setSodiumSectionMap(sectionByPosition);
            ((INvidiumWorldRendererSetter)regions).setWorldRenderer(renderer);
        }
    }

    @Inject(method = "destroy", at = @At("TAIL"))
    private void destroy(CallbackInfo ci) {
        if (Nvidium.IS_ENABLED) {
            if (renderer == null)
                throw new IllegalStateException("Pipeline already destroyed");
            ((INvidiumWorldRendererSetter)regions).setWorldRenderer(null);
            renderer.delete();
            renderer = null;
        }
    }

    @Redirect(method = "onSectionRemoved", at = @At(value = "INVOKE", target = "Lme/jellysquid/mods/sodium/client/render/chunk/RenderSection;delete()V"))
    private void deleteSection(RenderSection section) {
        if (Nvidium.IS_ENABLED) {
            if (Nvidium.config.effectiveRegionKeepDistance() == 32) {
                renderer.deleteSection(section);
            }
        }
        section.delete();
    }

    //Opt-in shadow light-reach cull: connectivity changes (rebuild, load, unload) before the section's state is replaced.
    // RenderPipeline.onSectionInfoUpdate is a single null check while the option is off.
    @Inject(method = "updateSectionInfo", at = @At("HEAD"))
    private void nvidium$sectionInfoUpdate(RenderSection render, BuiltSectionInfo info, CallbackInfo ci) {
        if (renderer != null) {
            renderer.onSectionInfoUpdate(render, info);
        }
    }

    @Inject(method = "update", at = @At("HEAD"))
    private void trackViewport(Camera camera, Viewport viewport, int frame, boolean spectator, CallbackInfo ci) {
        if (IrisCheck.isIrisShadowPass()) {
            //Never let the shadow frustum replace the main camera viewport
            this.nvidium$shadowViewport = viewport;
        } else {
            this.viewport = viewport;
        }
    }

    @Inject(method = "renderLayer", at = @At("HEAD"), cancellable = true)
    public void renderLayer(ChunkRenderMatrices matrices, TerrainRenderPass pass, double x, double y, double z, CallbackInfo ci) {
        if (!Nvidium.IS_ENABLED) {
            if (IrisCheck.IRIS_LOADED && pass == DefaultTerrainRenderPasses.SOLID) {
                try {
                    IrisCompat.pollPipelineChangeWhileDisabled();
                } catch (Throwable t) {
                    Nvidium.LOGGER.error("Nvidium: failed to poll the Iris pipeline", t);
                }
            }
            return;
        }
        if (Nvidium.IS_ENABLED) {
            ci.cancel();
            if (IrisMode.isActive()) {
                nvidium$renderLayerIris(matrices, pass, x, y, z);
                return;
            }
            pass.startDrawing();
            if (pass == DefaultTerrainRenderPasses.SOLID) {
                renderer.renderFrame(viewport, matrices, x, y, z);
            } else if (pass == DefaultTerrainRenderPasses.TRANSLUCENT) {
                renderer.renderTranslucent();
            }
            pass.endDrawing();
        }
    }

    //Iris mode: IrisTerrainProgram.begin()/end() do pass.startDrawing()/endDrawing() and the framebuffer binds themselves
    @Unique
    private void nvidium$renderLayerIris(ChunkRenderMatrices matrices, TerrainRenderPass pass, double x, double y, double z) {
        try {
            if (IrisCheck.isIrisShadowPass()) {
                if (pass == DefaultTerrainRenderPasses.SOLID) {
                    renderer.renderShadowIris(nvidium$shadowViewport, matrices, pass, false, x, y, z);
                } else if (pass == DefaultTerrainRenderPasses.TRANSLUCENT) {
                    renderer.renderShadowIris(nvidium$shadowViewport, matrices, pass, true, x, y, z);
                }
                //CUTOUT: drawn together with SOLID
            } else {
                if (pass == DefaultTerrainRenderPasses.SOLID) {
                    renderer.renderFrameIris(viewport, matrices, pass, x, y, z);
                } else if (pass == DefaultTerrainRenderPasses.TRANSLUCENT) {
                    renderer.renderTranslucentIris(matrices, pass);
                }
                //CUTOUT: drawn together with SOLID
            }
        } catch (RuntimeException e) {
            //Never crash the game from the Iris path: fall back to Sodium+Iris for this pack
            IrisTerrainRasterizer.blacklist("Nvidium Iris-mode rendering failed: " + e, e);
        }
    }

    @Inject(method = "getDebugStrings", at = @At("HEAD"), cancellable = true)
    private void redirectDebug(CallbackInfoReturnable<Collection<String>> cir) {
        if (Nvidium.IS_ENABLED) {
            var debugStrings = new ArrayList<String>();
            renderer.addDebugInfo(debugStrings);
            cir.setReturnValue(debugStrings);
            cir.cancel();
        }
    }

    @Override
    public NvidiumWorldRenderer getRenderer() {
        return renderer;
    }

    @Inject(method = "createTerrainRenderList", at = @At("HEAD"), cancellable = true)
    private void redirectTerrainRenderList(Camera camera, Viewport viewport, int frame, boolean spectator, CallbackInfo ci) {
        if (Nvidium.IS_ENABLED && Nvidium.config.async_bfs) {
            ci.cancel();
        }
    }

    @Redirect(method = "submitRebuildTasks", at = @At(value = "INVOKE", target = "Lme/jellysquid/mods/sodium/client/render/chunk/RenderSection;setPendingUpdate(Lme/jellysquid/mods/sodium/client/render/chunk/ChunkUpdateType;)V"))
    private void injectEnqueueFalse(RenderSection instance, ChunkUpdateType type) {
        instance.setPendingUpdate(type);
        if (Nvidium.IS_ENABLED && Nvidium.config.async_bfs) {
            //We need to reset the fact that its been submitted to the rebuild queue from the build queue
            ((IRenderSectionExtension) instance).isSubmittedRebuild(false);
        }
    }

    @Unique
    private boolean isSectionVisibleBfs(RenderSection section) {
        //The reason why this is done is that since the bfs search is async it could be updating the frame counter with the next frame
        // while some sections that arnt updated/ticked yet still have the old frame id
        int delta = Math.abs(section.getLastVisibleFrame() - renderer.getAsyncFrameId());
        return delta <= 1;
    }

    @Inject(method = "isSectionVisible", at = @At(value = "INVOKE", target = "Lme/jellysquid/mods/sodium/client/render/chunk/RenderSection;getLastVisibleFrame()I", shift = At.Shift.BEFORE), cancellable = true, locals = LocalCapture.CAPTURE_FAILHARD)
    private void redirectIsSectionVisible(int x, int y, int z, CallbackInfoReturnable<Boolean> cir, RenderSection render) {
        if (Nvidium.IS_ENABLED && Nvidium.config.async_bfs) {
            cir.setReturnValue(isSectionVisibleBfs(render));
        }
    }

    @Inject(method = "tickVisibleRenders", at = @At("HEAD"), cancellable = true)
    private void redirectAnimatedSpriteUpdates(CallbackInfo ci) {
        if (Nvidium.IS_ENABLED && Nvidium.config.async_bfs && SodiumClientMod.options().performance.animateOnlyVisibleTextures) {
            ci.cancel();
            var sprites = renderer.getAnimatedSpriteSet();
            if (sprites == null) {
                return;
            }
            for (var sprite : sprites) {
                SpriteUtil.markSpriteActive(sprite);
            }
        }
    }

    @Inject(method = "scheduleRebuild", at = @At(value = "INVOKE", target = "Lme/jellysquid/mods/sodium/client/render/chunk/RenderSection;setPendingUpdate(Lme/jellysquid/mods/sodium/client/render/chunk/ChunkUpdateType;)V", shift = At.Shift.AFTER), locals = LocalCapture.CAPTURE_FAILHARD)
    private void instantReschedule(int x, int y, int z, boolean important, CallbackInfo ci, RenderSection section, ChunkUpdateType pendingUpdate) {
        if (Nvidium.IS_ENABLED && Nvidium.config.async_bfs) {
            var queue = rebuildLists.get(pendingUpdate);
            //The async search can see the section at the wrong moment and queue it too; the contains() guard
            //(upstream 531bada) stops the double enqueue (duplicate build/upload, NPE with translucency sorting upstream)
            if (isSectionVisibleBfs(section) && queue.size() < pendingUpdate.getMaximumQueueSize() && !queue.contains(section)) {
                ((IRenderSectionExtension)section).isSubmittedRebuild(true);
                rebuildLists.get(pendingUpdate).add(section);
            }
        }
    }
}
