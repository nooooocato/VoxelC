package dev.voxelc.adapter;

import dev.voxelc.adapter.backend.vulkan.RenderpearlVulkanBackendPort;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.control.VoxelCKeybinds;
import dev.voxelc.adapter.debug.CrosshairRenderInspector;
import dev.voxelc.adapter.hud.CompactF3HudFormatter;
import dev.voxelc.adapter.hud.F3LinePadder;
import dev.voxelc.adapter.render.ShaderPipelineManager;
import dev.voxelc.adapter.render.VoxelCLiveRenderer;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.config.TerrainConfig;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.ToIntFunction;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fabric client entrypoint for VoxelC bridging Minecraft 26.3 mixins, keybinds (F7–F10),
 * compact/detailed F3 HUD formatting, {@link VoxelCLiveRenderer}, and {@link DiagnosticsSpi}.
 */
public final class VoxelCClientMod implements ClientModInitializer {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());

    private static final HostGraphicsPort UNAVAILABLE_BACKEND_PORT = new HostGraphicsPort() {
        @Override
        public boolean isVulkanBackendActive() {
            return false;
        }

        @Override
        public long physicalDeviceHandle() {
            return 0L;
        }

        @Override
        public long deviceHandle() {
            return 0L;
        }

        @Override
        public long currentCommandBufferHandle() {
            return 0L;
        }

        @Override
        public Set<String> enabledFeatures() {
            return Set.of();
        }

        @Override
        public boolean isBufferInt64AtomicsEnabled() {
            return false;
        }

        @Override
        public boolean isSharedInt64AtomicsEnabled() {
            return false;
        }

        @Override
        public boolean isBindlessTexturesEnabled() {
            return false;
        }

        @Override
        public boolean isSubgroupSizeControlEnabled() {
            return false;
        }
    };

    private static volatile VoxelCControlController controller;
    private static volatile VoxelCLiveRenderer liveRenderer;
    private static volatile VoxelCKeybinds keybinds;
    private static volatile boolean inWorldRender;

    @Override
    public void onInitializeClient() {
        LOGGER.info("VoxelC client initialization starting (mod id: {}, java: {}).",
                VoxelCCore.modId(), System.getProperty("java.version"));
        dev.voxelc.adapter.config.MicroLodGsonLoader.shared().reloadFromClient();
        dev.voxelc.adapter.world.VanillaModelPrototypeScanner.shared().reloadFromClient();
        TerrainConfig config = new TerrainConfig();
        VoxelCControlController ctrl = new VoxelCControlController(config, createRuntimeHooks());
        controller = ctrl;
        LOGGER.info("VoxelC [1/5] ControlController ready (initial viewMode={}, maxSections={}, quadCap={}).",
                ctrl.viewMode(), config.maxResidentSections(), config.quadArenaCapacitySlots());

        HostGraphicsPort backendPort = discoverVulkanBackendPort();
        LOGGER.info("VoxelC [2/5] BackendPort discovered: {}.", backendPort.getClass().getSimpleName());

        Path gameDir = resolveCacheRoot();
        dev.voxelc.adapter.config.VoxelCOptions options =
                dev.voxelc.adapter.config.VoxelCOptions.loadOrCreate(gameDir);
        TerrainCoordinator coordinator = new TerrainCoordinator(options);
        liveRenderer = new VoxelCLiveRenderer(ctrl, backendPort, coordinator, gameDir);
        LOGGER.info("VoxelC [3/5] LiveRenderer & TerrainCoordinator ready (threads={} bg + {} prio, maxQueued={}, options={}).",
                coordinator.backgroundThreadCount(),
                coordinator.priorityThreadCount(),
                options.maxQueuedSections(),
                gameDir != null ? gameDir.resolve(dev.voxelc.adapter.config.VoxelCOptions.FILE_NAME) : "in-memory");

        DiagnosticsSpi.registerControlHost(ctrl);
        DiagnosticsSpi.discoverFromServiceLoader();
        LOGGER.info("VoxelC [4/5] DiagnosticsSpi wired (agent attached: {}, provider: {}).",
                DiagnosticsSpi.isAgentAttached(),
                DiagnosticsSpi.activeProviderId().orElse("none"));

        VoxelCKeybinds registeredKeys = VoxelCKeybinds.register();
        keybinds = registeredKeys;
        LOGGER.info("VoxelC [5/5] Keybinds registered (F7=Detail, F8=ViewMode, F9=ShaderReload, F10=Suppression).");

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            VoxelCLiveRenderer renderer = liveRenderer;
            if (renderer != null) {
                renderer.prewarmShadersWhenBackendReady();
            }
            VoxelCControlController active = controller;
            if (active != null) {
                registeredKeys.poll(active, client.hasShiftDown());
            }
        });

        LOGGER.info(
                "VoxelC client adapter initialized (mod id: {}, agent attached: {}, backendPort: {}).",
                VoxelCCore.modId(),
                DiagnosticsSpi.isAgentAttached(),
                backendPort.getClass().getSimpleName()
        );
    }

    /**
     * Resolves the game directory used as the on-disk shader cache root.
     *
     * <p>Returns {@code null} rather than throwing when the client singleton is unavailable, in
     * which case the renderer compiles without a disk cache instead of failing to start.
     *
     * @return game directory, or {@code null} if it cannot be resolved yet
     */
    private static Path resolveCacheRoot() {
        try {
            Minecraft mc = Minecraft.getInstance();
            return mc != null && mc.gameDirectory != null ? mc.gameDirectory.toPath() : null;
        } catch (Throwable _) {
            return null;
        }
    }

    /**
     * Returns the active {@link VoxelCControlController}, if initialized.
     *
     * @return control controller, or {@code null} before client init
     */
    public static VoxelCControlController controller() {
        return controller;
    }

    /**
     * Returns the active {@link VoxelCLiveRenderer}, if initialized.
     *
     * @return live renderer, or {@code null} before client init
     */
    public static VoxelCLiveRenderer liveRenderer() {
        return liveRenderer;
    }

    /**
     * Appends pixel-width-padded VoxelC F3 lines (compact summary or detailed F7 lines)
     * to the right F3 column.
     *
     * @param rightColumnLines mutable F3 right-column line list
     * @param fontWidth        proportional pixel width provider ({@code Font::width})
     */
    public static void appendRightF3Lines(List<String> rightColumnLines, ToIntFunction<String> fontWidth) {
        Objects.requireNonNull(rightColumnLines, "rightColumnLines");
        Objects.requireNonNull(fontWidth, "fontWidth");
        VoxelCControlController active = controller;
        if (active == null) {
            return;
        }
        VoxelCLiveRenderer renderer = liveRenderer;
        CompactF3HudFormatter.CompactHudSnapshot snapshot = renderer != null
                ? renderer.buildCompactHudSnapshot()
                : new CompactF3HudFormatter.CompactHudSnapshot(
                        active.backendStatus(),
                        active.viewMode(),
                        active.isVanillaSuppressionEffective(),
                        0.0,
                        Double.NaN,
                        Double.NaN,
                        0,
                        active.config().maxResidentSections(),
                        0,
                        ShaderPipelineManager.PipelineState.UNINITIALIZED.name(),
                        active.failureReason());
        List<String> rawLines = CompactF3HudFormatter.buildHudLines(snapshot, active.config().detailedF3Mode());
        List<String> padded = F3LinePadder.padLines(rawLines, fontWidth);
        if (!rightColumnLines.isEmpty()) {
            rightColumnLines.add("");
        }
        rightColumnLines.addAll(padded);
    }

    /** Called at {@code GameRenderer.renderLevel} HEAD. */
    public static void onBeginWorldRender() {
        inWorldRender = true;
    }

    /** Called at {@code GameRenderer.renderLevel} RETURN. */
    public static void onEndWorldRender() {
        inWorldRender = false;
        dev.voxelc.adapter.dynamic.Stream2FeatureCapture.finishCaptureForFrame();
    }

    /** Returns whether execution is currently inside 3D world rendering. */
    public static boolean isInWorldRender() {
        return inWorldRender;
    }

    /**
     * Returns whether the real-time Vanilla pixel-diff heatmap is active:
     * active only in {@link dev.voxelc.api.DebugViewMode#SHADED} when F10 is toggled ON.
     * {@link dev.voxelc.api.DebugViewMode#WHITE_AO} always renders pure VoxelC White AO.
     */
    public static boolean isDiffCompareActive(dev.voxelc.api.DebugViewMode mode, TerrainConfig config) {
        if (mode == null || config == null) {
            return false;
        }
        return mode == dev.voxelc.api.DebugViewMode.SHADED && config.suppressVanillaFullBlocks();
    }

    /** Returns whether the real-time Vanilla pixel-diff heatmap is currently active. */
    public static boolean isDiffCompareActive() {
        VoxelCControlController ctrl = controller;
        return ctrl != null && isDiffCompareActive(ctrl.viewMode(), ctrl.config());
    }

    /**
     * Returns whether vanilla {@link net.minecraft.client.renderer.chunk.ChunkSectionsToRender}
     * draws should be skipped because VoxelC suppression is active and live sections have caught up.
     */
    public static boolean isVanillaTerrainRenderSuppressed() {
        VoxelCControlController ctrl = controller;
        VoxelCLiveRenderer renderer = liveRenderer;
        if (ctrl == null || renderer == null || !renderer.isTerrainReadyForTakeover()) {
            return false;
        }
        if (isDiffCompareActive(ctrl.viewMode(), ctrl.config())) {
            return false;
        }
        return ctrl.isVanillaSuppressionEffective();
    }

    /**
     * Returns whether Vanilla {@link net.minecraft.client.renderer.SkyRenderer} and
     * {@link net.minecraft.client.renderer.CloudRenderer} should be suppressed in favor of VoxelC's
     * {@code ENV_SKY_CLOUDS} compute pass.
     */
    public static boolean isGpuSkyCloudsSuppressed() {
        VoxelCControlController ctrl = controller;
        return ctrl != null && ctrl.viewMode().isShaded() && isVanillaTerrainRenderSuppressed();
    }

    /**
     * Returns whether Vanilla First-Person Hand rendering should be intercepted and rendered by
     * VoxelC's Stream 2 isolated hand sub-frame.
     */
    public static boolean isVanillaHandRenderSuppressed() {
        VoxelCControlController ctrl = controller;
        return ctrl != null && ctrl.viewMode().isEnabled() && isVanillaTerrainRenderSuppressed();
    }

    /** Called at {@code GameRenderer.renderItemInHand} HEAD. */
    public static void onBeginFirstPersonHand() {
        VoxelCLiveRenderer renderer = liveRenderer;
        if (renderer != null) {
            renderer.beginFirstPersonHand(isVanillaHandRenderSuppressed(), isDiffCompareActive());
        }
    }

    /** Called at {@code GameRenderer.renderItemInHand} RETURN. */
    public static void onEndFirstPersonHand() {
        VoxelCLiveRenderer renderer = liveRenderer;
        if (renderer != null) {
            renderer.endFirstPersonHand();
        }
    }

    /** Called at {@code LevelRenderer.render} HEAD right after camera state capture. */
    public static void onBeforeLevelRenderFrame() {
        VoxelCLiveRenderer renderer = liveRenderer;
        if (renderer != null) {
            renderer.beginDynamicWorld3DCapture(isVanillaTerrainRenderSuppressed());
        }
    }

    /** Called at {@code LevelRenderer.render} after {@code FrameGraphBuilder.execute}. */
    public static void onLevelRenderFrame() {
        VoxelCLiveRenderer renderer = liveRenderer;
        if (renderer == null) {
            return;
        }
        int width = 0;
        int height = 0;
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.getWindow() != null && !mc.getWindow().isIconified()
                && mc.gameRenderer != null && mc.gameRenderer.mainRenderTarget() != null) {
            width = Math.max(0, mc.gameRenderer.mainRenderTarget().width);
            height = Math.max(0, mc.gameRenderer.mainRenderTarget().height);
        }
        renderer.onLevelRenderFrame(width, height);
    }

    /** Called on {@code ClientLevel.unload(LevelChunk)}. */
    public static void onChunkUnload(int chunkX, int chunkZ) {
        VoxelCLiveRenderer renderer = liveRenderer;
        if (renderer != null) {
            renderer.onChunkUnload(chunkX, chunkZ);
        }
    }

    /** Called on {@code ClientLevel.disconnect(Component)}. */
    public static void onWorldUnload() {
        inWorldRender = false;
        VoxelCLiveRenderer renderer = liveRenderer;
        if (renderer != null) {
            renderer.onWorldUnload();
        }
    }

    /** Called on {@code LevelRenderer.close()}. */
    public static void onRendererClose() {
        inWorldRender = false;
        VoxelCLiveRenderer renderer = liveRenderer;
        if (renderer != null) {
            renderer.close();
            liveRenderer = null;
        }
    }

    private static HostGraphicsPort discoverVulkanBackendPort() {
        try {
            return new RenderpearlVulkanBackendPort();
        } catch (Throwable t) {
            LOGGER.error("Failed to instantiate RenderpearlVulkanBackendPort; falling back to unavailable port.", t);
            return UNAVAILABLE_BACKEND_PORT;
        }
    }

    private static VoxelCControlController.ClientRuntimeHooks createRuntimeHooks() {
        return new VoxelCControlController.ClientRuntimeHooks() {
            @Override
            public boolean rebuildSections() {
                Minecraft mc = Minecraft.getInstance();
                if (mc == null || mc.level == null || mc.levelRenderer == null) {
                    return false;
                }
                VoxelCLiveRenderer renderer = liveRenderer;
                if (renderer != null && (renderer.residentSections() > 0 || renderer.hasPendingSections())) {
                    // Draw-time suppression in ChunkSectionsToRenderMixin switches instantaneously
                    // without discarding vanilla's compiled section buffers or visible section list.
                    return true;
                }
                return forceRebuildSections();
            }

            @Override
            public boolean forceRebuildSections() {
                Minecraft mc = Minecraft.getInstance();
                if (mc == null || mc.level == null || mc.levelExtractor == null) {
                    return false;
                }
                mc.execute(() -> {
                    if (mc.levelExtractor != null && mc.level != null) {
                        LOGGER.info("VoxelC forcing full section rebuild via LevelExtractor.allChanged().");
                        mc.levelExtractor.allChanged();
                    }
                });
                return true;
            }

            @Override
            public boolean reloadShadersImmediate() {
                VoxelCLiveRenderer renderer = liveRenderer;
                if (renderer == null) {
                    LOGGER.warn("VoxelC immediate shader reload ignored: liveRenderer not initialized.");
                    return false;
                }
                return renderer.reloadShadersImmediate();
            }

            @Override
            public boolean queueShaderReloadNextFrame() {
                VoxelCLiveRenderer renderer = liveRenderer;
                if (renderer == null) {
                    LOGGER.warn("VoxelC queued shader reload ignored: liveRenderer not initialized.");
                    return false;
                }
                return renderer.queueShaderReload();
            }

            @Override
            public String inspectCrosshair() {
                return CrosshairRenderInspector.inspectAndPublish();
            }
        };
    }
}
