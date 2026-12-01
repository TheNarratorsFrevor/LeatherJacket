package me.cortex.nvidium;

import me.cortex.nvidium.config.NvidiumConfig;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.Util;
import org.lwjgl.opengl.GL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class Nvidium {
    public static final String MOD_VERSION;
    public static final Logger LOGGER = LoggerFactory.getLogger("LeatherJacket");
    public static boolean IS_COMPATIBLE = false;
    public static boolean IS_ENABLED = false;
    public static boolean IS_DEBUG = System.getProperty("nvidium.isDebug", "false").equals("TRUE");
    public static boolean SUPPORTS_PERSISTENT_SPARSE_ADDRESSABLE_BUFFER = true;
    public static boolean FORCE_DISABLE = false;
    /** Set once when LeatherJacket must stay off until restart (vanilla-path format loss, renderer creation failure). */
    public static volatile String SESSION_DISABLE_REASON = null;
    private static volatile boolean reloadQueued = false;

    public static NvidiumConfig config = NvidiumConfig.loadOrCreate();

    static {
        ModContainer mod = (ModContainer) FabricLoader.getInstance().getModContainer("leatherjacket").orElseThrow(NullPointerException::new);
        MOD_VERSION = mod.getMetadata().getVersion().getFriendlyString();
    }
    //TODO: basicly have the terrain be a virtual geometry buffer
    // once it gets too full, start culling via a callback task system
    // which executes a task on the gpu and calls back once its done
    // use this to then do a rasterizing check on the terrain and remove
    // the oldest regions and sections

    //TODO: ADD LODS

    public static void checkSystemIsCapable() {
        var cap = GL.getCapabilities();
        boolean supported = cap.GL_NV_mesh_shader &&
                cap.GL_NV_uniform_buffer_unified_memory &&
                cap.GL_NV_vertex_buffer_unified_memory &&
                cap.GL_NV_representative_fragment_test &&
                cap.GL_ARB_sparse_buffer &&
                cap.GL_NV_bindless_multi_draw_indirect;
        IS_COMPATIBLE = supported;
        if (IS_COMPATIBLE) {
            LOGGER.info("All capabilities met");
        } else {
            LOGGER.warn("Not all requirements met, disabling LeatherJacket");
        }
        if (IS_COMPATIBLE && Util.getOperatingSystem() == Util.OperatingSystem.LINUX) {
            LOGGER.warn("Linux currently uses fallback terrain buffer due to driver inconsistencies, expect increase vram usage");
            SUPPORTS_PERSISTENT_SPARSE_ADDRESSABLE_BUFFER = false;
        }

        if (IS_COMPATIBLE) {
            LOGGER.info("Enabling Nvidium");
        }
        IS_ENABLED = IS_COMPATIBLE;
    }


    /**
     * Queues WorldRenderer.reload() for the next MinecraftClient.runTasks() (never inline: callers may be mid-frame or
     * inside the RenderSectionManager constructor). Coalesces repeated requests.
     */
    public static void scheduleWorldRendererReload() {
        if (reloadQueued) {
            return;
        }
        reloadQueued = true;
        try {
            MinecraftClient mc = MinecraftClient.getInstance();
            mc.send(() -> {
                reloadQueued = false;
                try {
                    if (mc.worldRenderer != null) {
                        mc.worldRenderer.reload();
                    }
                } catch (Throwable t) {
                    LOGGER.error("LeatherJacket: deferred world renderer reload failed", t);
                }
            });
        } catch (Throwable t) {
            reloadQueued = false;
            LOGGER.error("LeatherJacket: failed to schedule a world renderer reload", t);
        }
    }

    public static void setupGLDebugCallback() {

    }

    public static void preWindowInit() {

    }
}
