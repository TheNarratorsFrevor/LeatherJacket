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
import me.cortex.nvidium.sodiumCompat.LjCompactChunkVertex;
import me.cortex.nvidium.sodiumCompat.SodiumResultCompatibility;
import me.jellysquid.mods.sodium.client.SodiumClientMod;
import me.jellysquid.mods.sodium.client.gl.device.CommandList;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkUpdateType;
import me.jellysquid.mods.sodium.client.render.chunk.RenderSection;
import me.jellysquid.mods.sodium.client.render.chunk.RenderSectionManager;
import me.jellysquid.mods.sodium.client.render.chunk.compile.executor.ChunkBuilder;
import me.jellysquid.mods.sodium.client.render.chunk.data.BuiltSectionInfo;
import me.jellysquid.mods.sodium.client.render.chunk.region.RenderRegionManager;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import me.jellysquid.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import me.jellysquid.mods.sodium.client.render.chunk.vertex.format.ChunkMeshFormats;
import me.jellysquid.mods.sodium.client.render.chunk.vertex.format.ChunkVertexType;
import me.jellysquid.mods.sodium.client.render.viewport.Viewport;
import net.caffeinemc.mods.sodium.api.texture.SpriteUtil;
import net.minecraft.client.render.Camera;
import net.minecraft.client.world.ClientWorld;
import org.jetbrains.annotations.NotNull;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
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
    @Shadow @Final private ChunkBuilder builder;
    @Unique private NvidiumWorldRenderer renderer;
    @Unique private Viewport viewport;//Main camera viewport
    @Unique private Viewport nvidium$shadowViewport;//Iris shadow pass viewport (Iris mode only)


    /** The enable decision for this RSM, made once in {@link #nvidium$chooseBuilderVertexType} (null = the hook never ran). */
    @Unique private Boolean nvidium$decided;

    /**
     * Sodium 0.5.7+ builds 20-byte vertices; LeatherJacket's vanilla path needs its own 16-byte layout, so the enable
     * decision has to be made here, while the RSM constructor creates the ChunkBuilder (before {@code <init>} TAIL,
     * upstream 9cfc18d/96e4df2). The decision is cached and reused at TAIL so the builder format and the renderer agree.
     * <p>Iris 1.7.6 has a ModifyArg on the same call that returns XHFP iff {@code shouldUseExtendedVertexFormat()};
     * IrisCompat.updateModeAtInit() reads the same flag on the same thread, and LJ only substitutes Sodium's own
     * {@code COMPACT} type, so the result is the same whichever ModifyArg runs first.</p>
     */
    @ModifyArg(method = "<init>",
            at = @At(value = "INVOKE",
                    target = "Lme/jellysquid/mods/sodium/client/render/chunk/compile/executor/ChunkBuilder;<init>(Lnet/minecraft/client/world/ClientWorld;Lme/jellysquid/mods/sodium/client/render/chunk/vertex/format/ChunkVertexType;)V",
                    remap = true),
            index = 1, require = 0)
    private ChunkVertexType nvidium$chooseBuilderVertexType(ChunkVertexType incoming) {
        if (this.nvidium$decided == null) {
            this.nvidium$decided = nvidium$decideEnabled();
        }
        if (!this.nvidium$decided) {
            return incoming;
        }
        if (IrisMode.extendedFormat) {
            //Iris mode: Sodium must build Iris's XHFP vertices (Iris's own ModifyArg substitutes them), LJ repacks those
            return incoming;
        }
        if (incoming != ChunkMeshFormats.COMPACT && incoming != LjCompactChunkVertex.INSTANCE) {
            //Some other mod replaced Sodium's vertex format; LJ cannot consume it
            Nvidium.LOGGER.error("LeatherJacket disabled for this world renderer: unexpected Sodium chunk vertex type {}", incoming);
            this.nvidium$decided = false;
            Nvidium.IS_ENABLED = false;
            return incoming;
        }
        return LjCompactChunkVertex.INSTANCE;
    }

    /** The former TAIL logic: FORCE_DISABLE / capability / session-disable / Iris state. Sets {@link Nvidium#IS_ENABLED}. */
    @Unique
    private static boolean nvidium$decideEnabled() {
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
        String sessionReason = Nvidium.SESSION_DISABLE_REASON;
        if (sessionReason != null && !Nvidium.FORCE_DISABLE && Nvidium.IS_COMPATIBLE) {
            Nvidium.LOGGER.warn("LeatherJacket stays disabled for this session: " + sessionReason);
        }
        Nvidium.IS_ENABLED = (!Nvidium.FORCE_DISABLE) && Nvidium.IS_COMPATIBLE && !irisBlocked && sessionReason == null;
        return Nvidium.IS_ENABLED;
    }

    @Inject(method = "<init>", at = @At("TAIL"))
    private void init(ClientWorld world, int renderDistance, CommandList commandList, CallbackInfo ci) {
        //A build failure still pending here was reported for the previous RSM (its builder threads are joined by
        // Sodium's destroy() before this one is created, and this RSM's builders have no jobs yet). It must not be
        // acted on by this RSM: e.g. late reports from a pack that was just blacklisted would otherwise disable LJ for
        // the session, or blacklist the next healthy pack, the first time a later RSM with a renderer draws SOLID.
        String staleFailure = SodiumResultCompatibility.takeBuildFailure();
        if (staleFailure != null) {
            Nvidium.LOGGER.debug("LeatherJacket: discarding a chunk build failure of the previous world renderer: " + staleFailure);
        }
        if (this.nvidium$decided == null) {
            //The ChunkBuilder vertex-type hook did not apply (Sodium changed?): Sodium builds its own 20-byte format,
            // which LJ cannot render. Stay disabled; Sodium renders normally.
            Nvidium.IS_ENABLED = false;
            if (!nvidium$warnedHookMissing) {
                nvidium$warnedHookMissing = true;
                Nvidium.LOGGER.error("LeatherJacket disabled: the Sodium ChunkBuilder vertex-type hook did not apply (unsupported Sodium build?)");
            }
            return;
        }
        if (!this.nvidium$decided) {
            Nvidium.IS_ENABLED = false;
            return;
        }

        //Verify the vertex type the builder actually ended up with (another mod's ModifyArg could run after ours)
        String formatProblem = nvidium$checkBuilderFormat();
        if (formatProblem != null) {
            if (IrisMode.extendedFormat) {
                //Iris mode: the builder emits whatever Iris/Sodium chose, which Sodium+Iris can render; just stay off
                Nvidium.IS_ENABLED = false;
                Nvidium.LOGGER.error("LeatherJacket disabled for this world renderer: " + formatProblem);
            } else {
                nvidium$disableForSession(formatProblem, null, nvidium$builderUsesLjFormat());
                Nvidium.IS_ENABLED = false;
            }
            return;
        }

        Nvidium.IS_ENABLED = true;
        if (IrisMode.isActive()) {
            Nvidium.LOGGER.info("Nvidium rendering terrain through Iris shaderpack programs (separateAo=" + IrisMode.separateAo + ")");
        }
        if (renderer != null) {
            Nvidium.LOGGER.error("LeatherJacket: world renderer already present at RSM init, replacing it");
            try { renderer.delete(); } catch (Throwable t) { Nvidium.LOGGER.error("LeatherJacket: failed to delete stale renderer", t); }
            renderer = null;
        }
        try {
            renderer = new NvidiumWorldRenderer(Nvidium.config.async_bfs?new AsyncOcclusionTracker(renderDistance, sectionByPosition, world, rebuildLists):null);
            renderer.setSodiumSectionMap(sectionByPosition);
            ((INvidiumWorldRendererSetter)regions).setWorldRenderer(renderer);
        } catch (Throwable t) {
            if (renderer != null) {
                try { renderer.delete(); } catch (Throwable t2) { t.addSuppressed(t2); }
                renderer = null;
            }
            ((INvidiumWorldRendererSetter)regions).setWorldRenderer(null);
            nvidium$disableForSession("failed to create the LeatherJacket world renderer: " + t, t, nvidium$builderUsesLjFormat());
            Nvidium.IS_ENABLED = false;
        }
    }

    @Unique private static boolean nvidium$warnedHookMissing;

    @Unique
    private ChunkVertexType nvidium$builderVertexType() {
        try {
            var ctx = ((ChunkBuilderAccessor) this.builder).nvidium$getLocalContext();
            return ((ChunkBuildBuffersAccessor) ctx.buffers).nvidium$getVertexType();
        } catch (Throwable t) {
            Nvidium.LOGGER.error("LeatherJacket: could not read the ChunkBuilder vertex type", t);
            return null;
        }
    }

    @Unique
    private boolean nvidium$builderUsesLjFormat() {
        return nvidium$builderVertexType() == LjCompactChunkVertex.INSTANCE;
    }

    /** Null if the builder's vertex type matches the mode LJ will render in, else a reason. */
    @Unique
    private String nvidium$checkBuilderFormat() {
        ChunkVertexType type = nvidium$builderVertexType();
        if (type == null) {
            return "could not read the ChunkBuilder vertex type";
        }
        return SodiumResultCompatibility.checkVertexType(type, IrisMode.extendedFormat);
    }

    /**
     * Disable LJ for the rest of the session (log once): the next RSM decides "disabled". Does not touch IS_ENABLED
     * (callers do, when no renderer exists). If the builder of this RSM emits LJ's 16-byte format, Sodium cannot render
     * it: queue a world renderer reload so the next RSM builds Sodium's own format.
     */
    @Unique
    private static void nvidium$disableForSession(String reason, Throwable cause, boolean needsReload) {
        if (Nvidium.SESSION_DISABLE_REASON == null) {
            Nvidium.SESSION_DISABLE_REASON = reason;
            Nvidium.LOGGER.error("LeatherJacket disabled for this session, falling back to Sodium: " + reason, cause);
        }
        if (needsReload) {
            Nvidium.scheduleWorldRendererReload();
        }
    }

    @Inject(method = "destroy", at = @At("TAIL"))
    private void destroy(CallbackInfo ci) {
        //Keyed on the renderer, not IS_ENABLED (which is global and may have changed since init): always free, never throw
        if (renderer != null) {
            try {
                ((INvidiumWorldRendererSetter)regions).setWorldRenderer(null);
                renderer.delete();
            } catch (Throwable t) {
                Nvidium.LOGGER.error("LeatherJacket: error while destroying the world renderer", t);
            } finally {
                renderer = null;
            }
        }
    }

    @Redirect(method = "onSectionRemoved", at = @At(value = "INVOKE", target = "Lme/jellysquid/mods/sodium/client/render/chunk/RenderSection;delete()V"))
    private void deleteSection(RenderSection section) {
        if (Nvidium.IS_ENABLED && renderer != null) {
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
        if (renderer != null && pass == DefaultTerrainRenderPasses.SOLID) {
            nvidium$handleBuildFailure();
        }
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
        if (Nvidium.IS_ENABLED && renderer != null) {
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

    /**
     * A chunk build failed the per-build format guard or the repack threw (builder thread, see
     * MixinChunkBuilderMeshingTask): fall back on the render thread. Iris mode blacklists the pack (which queues a
     * reload); the vanilla path disables LJ for the session and reloads. IS_ENABLED stays as is until the reload
     * replaces this RSM, so uploads keep going to LJ and Sodium never sees LJ-format meshes.
     */
    @Unique
    private void nvidium$handleBuildFailure() {
        String reason = SodiumResultCompatibility.takeBuildFailure();
        if (reason == null) {
            return;
        }
        Throwable cause = SodiumResultCompatibility.lastBuildFailureCause();
        if (IrisMode.isActive()) {
            try {
                IrisCompat.blacklistCurrent(reason, cause);
            } catch (Throwable t) {
                Nvidium.LOGGER.error("LeatherJacket: failed to blacklist the shaderpack after a chunk build failure", t);
                nvidium$disableForSession(reason, cause, true);
            }
        } else {
            nvidium$disableForSession(reason, cause, true);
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
        if (Nvidium.IS_ENABLED && renderer != null) {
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
        if (renderer == null) {
            return true;
        }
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
            var sprites = renderer == null ? null : renderer.getAnimatedSpriteSet();
            if (sprites == null) {
                return;
            }
            for (var sprite : sprites) {
                SpriteUtil.INSTANCE.markSpriteActive(sprite);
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

    //Upstream 0304b9a: with the async BFS Sodium's own render lists are empty, report the async visible geometry count
    @Inject(method = "getVisibleChunkCount", at = @At("HEAD"), cancellable = true)
    private void nvidium$visibleChunkCount(CallbackInfoReturnable<Integer> cir) {
        if (Nvidium.IS_ENABLED && Nvidium.config.async_bfs && renderer != null) {
            cir.setReturnValue(renderer.getAsyncBfsVisibilityCount());
        }
    }
}
