package dev.voxelc.adapter;

import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.backend.SkyAndCloudExtractor;
import dev.voxelc.adapter.backend.vulkan.RenderpearlVulkanBackendPort;
import dev.voxelc.adapter.config.MicroLodGsonLoader;
import dev.voxelc.adapter.config.VoxelCOptions;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.control.VoxelCKeybinds;
import dev.voxelc.adapter.debug.CrosshairRenderInspector;
import dev.voxelc.adapter.dynamic.DynamicFrameCaptureSession;
import dev.voxelc.adapter.dynamic.MinecraftHostModelPort;
import dev.voxelc.adapter.hud.CompactF3HudFormatter;
import dev.voxelc.adapter.hud.F3LinePadder;
import dev.voxelc.adapter.render.ShaderPipelineManager;
import dev.voxelc.adapter.render.VoxelCLiveRenderer;
import dev.voxelc.adapter.world.MinecraftHostWorldPort;
import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.adapter.world.VanillaModelPrototypeScanner;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.host.HostClientPort;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.api.host.HostModelPort;
import dev.voxelc.api.host.HostWorldPort;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.config.TerrainConfig;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.feature.FeatureRenderer;
import net.minecraft.client.renderer.feature.QuadParticleFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.core.SectionPos;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Single instantiated root container for all {@code voxelc-adapter} runtime state, owning the
 * 4-Port implementations ({@link HostWorldPort}, {@link HostModelPort}, {@link HostGraphicsPort},
 * {@link HostClientPort}), {@link VoxelCControlController}, {@link TerrainCoordinator},
 * {@link VoxelCLiveRenderer}, and per-world extractors/hooks.
 */
public final class VoxelCClientRuntime implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());

    private static final HostGraphicsPort UNAVAILABLE_BACKEND_PORT = new HostGraphicsPort() {
        @Override public boolean isVulkanBackendActive() { return false; }
        @Override public long physicalDeviceHandle() { return 0L; }
        @Override public long deviceHandle() { return 0L; }
        @Override public long currentCommandBufferHandle() { return 0L; }
        @Override public Set<String> enabledFeatures() { return Set.of(); }
        @Override public boolean isBufferInt64AtomicsEnabled() { return false; }
        @Override public boolean isSharedInt64AtomicsEnabled() { return false; }
        @Override public boolean isBindlessTexturesEnabled() { return false; }
        @Override public boolean isSubgroupSizeControlEnabled() { return false; }
    };

    private final TerrainConfig config;
    private final VoxelCControlController controller;
    private final HostGraphicsPort graphicsPort;
    private final MinecraftHostClientPort hostClientPort;
    private final MinecraftHostWorldPort hostWorldPort;
    private final MinecraftHostModelPort hostModelPort;
    private final TerrainCoordinator terrainCoordinator;
    private final RenderpearlCameraExtractor cameraExtractor;
    private final SkyAndCloudExtractor skyAndCloudExtractor;
    private final SectionCompileHooks sectionCompileHooks;
    private final DynamicFrameCaptureSession dynamicCaptureSession;
    private final VoxelCLiveRenderer liveRenderer;
    private final ClientResourceReloadCoordinator reloadCoordinator;
    private final VoxelCKeybinds keybinds;
    private volatile boolean closed;

    private VoxelCClientRuntime(
            TerrainConfig config,
            HostGraphicsPort graphicsPort,
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier,
            Path gameDir,
            boolean registerLiveKeybinds
    ) {
        this.config = Objects.requireNonNull(config, "config");
        this.graphicsPort = Objects.requireNonNull(graphicsPort, "graphicsPort");
        this.cameraExtractor = new RenderpearlCameraExtractor();
        this.skyAndCloudExtractor = new SkyAndCloudExtractor();
        this.sectionCompileHooks = new SectionCompileHooks();
        this.dynamicCaptureSession = new DynamicFrameCaptureSession();

        VoxelCLiveRenderer[] rendererRef = new VoxelCLiveRenderer[1];
        VoxelCControlController[] controllerRef = new VoxelCControlController[1];

        VoxelCControlController.ClientRuntimeHooks runtimeHooks = new VoxelCControlController.ClientRuntimeHooks() {
            @Override
            public boolean rebuildSections() {
                Minecraft mc = safeMinecraft();
                if (mc == null || mc.level == null || mc.levelRenderer == null) {
                    return false;
                }
                VoxelCLiveRenderer r = rendererRef[0];
                if (r != null && (r.residentSections() > 0 || r.hasPendingSections())) {
                    return true;
                }
                return forceRebuildSections();
            }

            @Override
            public boolean forceRebuildSections() {
                Minecraft mc = safeMinecraft();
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
            public boolean queueShaderReloadNextFrame() {
                VoxelCLiveRenderer r = rendererRef[0];
                if (r == null) {
                    LOGGER.warn("VoxelC queued shader reload ignored: liveRenderer not initialized.");
                    return false;
                }
                return r.queueShaderReload();
            }

            @Override
            public String inspectCrosshair() {
                return CrosshairRenderInspector.inspectAndPublish();
            }
        };

        this.controller = new VoxelCControlController(config, runtimeHooks);
        controllerRef[0] = this.controller;

        VoxelCOptions options = VoxelCOptions.loadOrCreate(gameDir);
        this.terrainCoordinator = new TerrainCoordinator(options);

        this.liveRenderer = compilerFactory != null
                ? new VoxelCLiveRenderer(
                        this.controller, graphicsPort, this.terrainCoordinator,
                        this.cameraExtractor, this.skyAndCloudExtractor,
                        this.sectionCompileHooks, this.dynamicCaptureSession,
                        compilerFactory, nanoTimeSupplier)
                : new VoxelCLiveRenderer(
                        this.controller, graphicsPort, this.terrainCoordinator,
                        this.cameraExtractor, this.skyAndCloudExtractor,
                        this.sectionCompileHooks, this.dynamicCaptureSession,
                        gameDir);
        rendererRef[0] = this.liveRenderer;

        this.reloadCoordinator = new ClientResourceReloadCoordinator(
                this.liveRenderer::frameIndex,
                RenderpearlCameraExtractor::unwrapBlockAtlas,
                MicroLodGsonLoader.shared(),
                List.of(
                        // 1. DynamicFrameCaptureSession
                        new ClientLifecycleParticipant() {
                            @Override
                            public void onResourceReload(ReloadContext ctx) {
                                dynamicCaptureSession.endFrameOrAbort();
                                dynamicCaptureSession.invalidateCache();
                            }

                            @Override
                            public void onWorldUnload() {
                                dynamicCaptureSession.endFrameOrAbort();
                                dynamicCaptureSession.invalidateCache();
                            }
                        },
                        // 2. VoxelCRegistrySync (preserves authoritative frameIndex for deferred reclaim)
                        new ClientLifecycleParticipant() {
                            @Override
                            public void onResourceReload(ReloadContext ctx) {
                                liveRenderer.registrySync().clearOnResourceReload(
                                        ctx.frameIndex(), ctx.atlasViewHandle(), ctx.atlasSamplerHandle(), false);
                            }

                            @Override
                            public void onWorldUnload() {
                                liveRenderer.registrySync().clearOnResourceReload(liveRenderer.frameIndex());
                            }
                        },
                        // 3. ShaderPipelineManager (recompiles Slang overlay when Micro-LOD rules changed)
                        new ClientLifecycleParticipant() {
                            @Override
                            public void onResourceReload(ReloadContext ctx) {
                                if (ctx.microLodRequiresRemesh()) {
                                    liveRenderer.queueShaderReload();
                                }
                            }
                        },
                        // 4. SkyAndCloudExtractor & RenderpearlCameraExtractor
                        new ClientLifecycleParticipant() {
                            @Override
                            public void onResourceReload(ReloadContext ctx) {
                                skyAndCloudExtractor.invalidateTextureSlots();
                                cameraExtractor.invalidateTextureSlots();
                            }

                            @Override
                            public void onWorldUnload() {
                                skyAndCloudExtractor.reset();
                                cameraExtractor.reset();
                            }
                        },
                        // 5. TerrainCoordinator + SectionCompileHooks + VoxelCGpuBridge
                        new ClientLifecycleParticipant() {
                            @Override
                            public void onResourceReload(ReloadContext ctx) {
                                liveRenderer.resetTerrainAndVisibility(false);
                            }

                            @Override
                            public void onWorldUnload() {
                                liveRenderer.resetTerrainAndVisibility(true);
                            }
                        }));
        this.liveRenderer.setFallbackReloadHandler(this.reloadCoordinator::onFallbackAtlasChanged);

        this.hostClientPort = registerLiveKeybinds
                ? MinecraftHostClientPort.createLive(
                        _ -> { },
                        () -> buildRawHudLines())
                : new MinecraftHostClientPort(
                        () -> false,
                        () -> 1280,
                        () -> 720,
                        () -> Optional.ofNullable(gameDir),
                        _ -> { },
                        this::buildRawHudLines);

        this.hostWorldPort = new MinecraftHostWorldPort(
                (_, _, _, _) -> { },
                (_, _, _) -> { },
                this::onChunkUnload,
                this::onWorldUnload,
                () -> "",
                () -> {
                    Minecraft mc = safeMinecraft();
                    return (mc != null && mc.level != null)
                            ? mc.level.dimension().identifier().toString()
                            : "";
                },
                this.controller::isVanillaSuppressionEffective,
                this.controller::rebuildSections);

        this.hostModelPort = new MinecraftHostModelPort(
                this.liveRenderer.dynamicCollectionController(),
                () -> dev.voxelc.adapter.world.BlockMaterialRegistry.shared().version(),
                this.dynamicCaptureSession::invalidateCache);

        this.keybinds = registerLiveKeybinds ? VoxelCKeybinds.register() : null;
        if (registerLiveKeybinds) {
            DiagnosticsSpi.registerControlHost(this.controller);
            DiagnosticsSpi.discoverFromServiceLoader();
        }
    }

    /** Creates and initializes the production {@link VoxelCClientRuntime}. */
    public static VoxelCClientRuntime createLive() {
        LOGGER.info("VoxelC client initialization starting (mod id: {}, java: {}).",
                VoxelCCore.modId(), System.getProperty("java.version"));
        MicroLodGsonLoader.shared().reloadFromClient();
        VanillaModelPrototypeScanner.shared().reloadFromClient();
        TerrainConfig config = new TerrainConfig();
        HostGraphicsPort backendPort = discoverVulkanBackendPort();
        Path gameDir = resolveCacheRoot();
        VoxelCClientRuntime runtime = new VoxelCClientRuntime(
                config, backendPort, null, System::nanoTime, gameDir, true);
        LOGGER.info("VoxelC client adapter initialized (mod id: {}, agent attached: {}, backendPort: {}).",
                VoxelCCore.modId(), DiagnosticsSpi.isAgentAttached(), backendPort.getClass().getSimpleName());
        return runtime;
    }

    /** Creates an isolated headless {@link VoxelCClientRuntime} for unit tests. */
    public static VoxelCClientRuntime createForTesting(
            TerrainConfig config,
            HostGraphicsPort graphicsPort,
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier
    ) {
        return new VoxelCClientRuntime(
                config, graphicsPort, compilerFactory, nanoTimeSupplier, null, false);
    }

    private static HostGraphicsPort discoverVulkanBackendPort() {
        try {
            return new RenderpearlVulkanBackendPort();
        } catch (Throwable t) {
            LOGGER.error("Failed to instantiate RenderpearlVulkanBackendPort; falling back to unavailable port.", t);
            return UNAVAILABLE_BACKEND_PORT;
        }
    }

    private static Path resolveCacheRoot() {
        Minecraft mc = safeMinecraft();
        return mc != null && mc.gameDirectory != null ? mc.gameDirectory.toPath() : null;
    }

    private static Minecraft safeMinecraft() {
        try {
            return Minecraft.getInstance();
        } catch (Throwable _) {
            return null;
        }
    }

    public TerrainConfig config() { return config; }
    public VoxelCControlController controller() { return controller; }
    public HostGraphicsPort graphicsPort() { return graphicsPort; }
    public MinecraftHostClientPort hostClientPort() { return hostClientPort; }
    public MinecraftHostWorldPort hostWorldPort() { return hostWorldPort; }
    public MinecraftHostModelPort hostModelPort() { return hostModelPort; }
    public TerrainCoordinator terrainCoordinator() { return terrainCoordinator; }
    public RenderpearlCameraExtractor cameraExtractor() { return cameraExtractor; }
    public SkyAndCloudExtractor skyAndCloudExtractor() { return skyAndCloudExtractor; }
    public SectionCompileHooks sectionCompileHooks() { return sectionCompileHooks; }
    public DynamicFrameCaptureSession dynamicCaptureSession() { return dynamicCaptureSession; }
    public VoxelCLiveRenderer liveRenderer() { return liveRenderer; }
    public ClientResourceReloadCoordinator reloadCoordinator() { return reloadCoordinator; }

    public void onClientTick(Minecraft client) {
        if (closed) {
            return;
        }
        liveRenderer.prewarmShadersWhenBackendReady();
        if (keybinds != null && client != null) {
            keybinds.poll(controller, client.hasShiftDown());
        }
    }

    public void onBeforeLevelRender(
            LevelRenderState levelRenderState,
            CameraRenderState cameraRenderState,
            Vector4f fogColor,
            boolean renderSky
    ) {
        if (closed) {
            return;
        }
        int width = hostClientPort.viewportWidth();
        int height = hostClientPort.viewportHeight();
        cameraExtractor.captureFrameState(cameraRenderState, fogColor, width, height);
        skyAndCloudExtractor.captureFrameState(levelRenderState, cameraRenderState, renderSky);
        liveRenderer.beginDynamicWorld3DCapture(
                isVanillaTerrainRenderSuppressed(), hostClientPort.isWindowIconified());
    }

    public void onBeforeMainPassExecute() {
        if (!closed && !isDiffCompareActive()) {
            liveRenderer.finishDynamicWorld3DCapture();
            dispatchLevelRenderFrame();
        }
    }

    public void onAfterFrameGraphExecute() {
        if (!closed && isDiffCompareActive()) {
            liveRenderer.finishDynamicWorld3DCapture();
            dispatchLevelRenderFrame();
        }
    }

    private void dispatchLevelRenderFrame() {
        liveRenderer.onLevelRenderFrame(hostClientPort.viewportWidth(), hostClientPort.viewportHeight());
    }

    public void onBeginWorldRender() {
        // World render entry hook (paired with onEndWorldRender teardown).
    }

    public void onEndWorldRender() {
        liveRenderer.endDynamicFrameOrAbort();
    }

    public void captureLevelProjectionMatrix(Matrix4f projection) {
        cameraExtractor.captureProjectionMatrix(projection);
    }

    public void captureHudProjection(Projection projection) {
        cameraExtractor.captureHudProjection(projection);
    }

    public void onBeginFirstPersonHand() {
        if (!closed) {
            liveRenderer.beginFirstPersonHand(isVanillaHandRenderSuppressed(), isDiffCompareActive());
        }
    }

    public void onEndFirstPersonHand() {
        if (!closed) {
            liveRenderer.endFirstPersonHand();
        }
    }

    public void onChunkUnload(int chunkX, int chunkZ) {
        if (!closed) {
            liveRenderer.onChunkUnload(chunkX, chunkZ);
        }
    }

    public void onWorldUnload() {
        if (!closed) {
            reloadCoordinator.onWorldUnload();
        }
    }

    public void onClientLevelChanged(net.minecraft.client.multiplayer.ClientLevel level) {
        onWorldUnload();
    }

    public void onRendererClose() {
        close();
    }

    public boolean isDiffCompareActive() {
        return VoxelCClientMod.isDiffCompareActive(controller.viewMode(), config);
    }

    public boolean isVanillaTerrainRenderSuppressed() {
        if (closed || !liveRenderer.isTerrainReadyForTakeover()) {
            return false;
        }
        if (isDiffCompareActive()) {
            return false;
        }
        return controller.isVanillaSuppressionEffective();
    }

    public boolean isGpuSkyCloudsSuppressed() {
        return controller.viewMode().isShaded() && isVanillaTerrainRenderSuppressed();
    }

    public boolean isVanillaHandRenderSuppressed() {
        return controller.viewMode().isEnabled() && isVanillaTerrainRenderSuppressed();
    }

    public void appendRightF3Lines(List<String> rightColumnLines, ToIntFunction<String> fontWidth) {
        Objects.requireNonNull(rightColumnLines, "rightColumnLines");
        Objects.requireNonNull(fontWidth, "fontWidth");
        List<String> rawLines = buildRawHudLines();
        List<String> padded = F3LinePadder.padLines(rawLines, fontWidth);
        if (!rightColumnLines.isEmpty()) {
            rightColumnLines.add("");
        }
        rightColumnLines.addAll(padded);
    }

    private List<String> buildRawHudLines() {
        CompactF3HudFormatter.CompactHudSnapshot snapshot = liveRenderer.buildCompactHudSnapshot();
        return CompactF3HudFormatter.buildHudLines(snapshot, config.detailedF3Mode());
    }

    public void onSectionCompile(SectionPos sectionPos, RenderSectionRegion region) {
        sectionCompileHooks.onSectionCompile(sectionPos, region);
    }

    public boolean isVanillaCompileShortCircuited() {
        return sectionCompileHooks.isVanillaCompileShortCircuited();
    }

    public SectionCompiler.Results compileLightweightResults(SectionPos sectionPos, RenderSectionRegion region) {
        return sectionCompileHooks.compileLightweightResults(sectionPos, region);
    }

    public boolean captureParticles(List<QuadParticleFeatureRenderer.Submit> submits) {
        return dynamicCaptureSession.captureParticles(submits);
    }

    public VertexConsumer tryCaptureSuppressed(FeatureRenderer<?> renderer, RenderType renderType) {
        return dynamicCaptureSession.tryCaptureSuppressed(renderer, renderType);
    }

    public VertexConsumer wrapTeeIfActive(
            FeatureRenderer<?> renderer, RenderType renderType, VertexConsumer original) {
        return dynamicCaptureSession.wrapTeeIfActive(renderer, renderType, original);
    }

    public void flushDynamicBatch() {
        dynamicCaptureSession.flushCurrentBatch();
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            liveRenderer.close();
            graphicsPort.close();
        }
    }
}
