package dev.voxelc.adapter.render;

import com.mojang.blaze3d.pipeline.RenderTarget;
import dev.voxelc.adapter.VoxelCClientMod;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.backend.SkyAndCloudExtractor;
import dev.voxelc.adapter.backend.vulkan.RenderpearlVulkanBackendPort;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.dynamic.DynamicCollectionController;
import dev.voxelc.adapter.dynamic.DynamicFrameCaptureSession;
import dev.voxelc.adapter.dynamic.Stream2ConsumerPool;
import dev.voxelc.adapter.hud.CompactF3HudFormatter;
import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import dev.voxelc.core.vulkan.runtime.VulkanHostGraphicsPort;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.cache.ShaderArtifactCache;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Coordinates VoxelC's live per-frame client lifecycle: lazy Vulkan capability probing,
 * asynchronous compilation of all 11 Slang compute passes + {@code resolve.slang}, real wall-clock
 * frame interval sampling (including {@code OFF} mode), {@link FrameTelemetryRecord} publication to
 * {@link DiagnosticsSpi}, and fail-safe {@code INIT_FAILED} recovery (Spec Sections 3.1, 4.1, 4.4,
 * 4.5 &amp; 5.3).
 */
public final class VoxelCLiveRenderer implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());

    /** Pause clamp threshold in milliseconds per Spec Section 4.4 &amp; 5.3. */
    public static final double MAX_FRAME_INTERVAL_MS = 2_000.0;

    private final VoxelCControlController controller;
    private final HostGraphicsPort backendPort;
    private final TerrainCoordinator terrainCoordinator;
    private final RenderpearlCameraExtractor cameraExtractor;
    private final SkyAndCloudExtractor skyAndCloudExtractor;
    private final SectionCompileHooks sectionCompileHooks;
    private final DynamicFrameCaptureSession dynamicCaptureSession;
    private final LongSupplier nanoTimeSupplier;
    private final ShaderPipelineManager shaderManager;
    private final VoxelCGpuBridge gpuBridge;
    private final long startNanos;

    private volatile CapabilityEvaluator.CapabilityDecision lastCapabilityDecision;
    private volatile HardwareSnapshot lastHardwareSnapshot = HardwareSnapshot.UNKNOWN;
    private volatile int lastMinSubgroupSize = 32;
    private volatile int lastMaxSubgroupSize = 32;
    private volatile double lastFrameIntervalMs;
    private volatile double lastCpuTotalMs = Double.NaN;
    private volatile int residentSections;
    private volatile int allocatedQuadSlots;
    private volatile boolean initialTakeoverReady;
    private boolean wasVanillaCompileShortCircuited;
    private volatile int lastViewportWidth;
    private volatile int lastViewportHeight;
    private int cachedSolvedViewportWidth = -1;
    private int cachedSolvedViewportHeight = -1;
    private HardwareSnapshot cachedSolvedHardware;
    private int cachedSolvedMicroMaxPixels = 16;
    private int cachedSolvedMicroCutoutMaxPixels = 8;

    private long frameIndex;
    private long lastFrameNanos = -1L;
    private volatile Runnable fallbackReloadHandler;
    private boolean capabilityProbed;
    private boolean loggedInactiveWarning;
    private boolean loggedDispatchUnavailableWarning;
    private boolean loggedUncompiledBundleWarning;
    private boolean closed;

    /** Creates a live renderer using the default Refux Slang backend and on-disk shader cache. */
    public VoxelCLiveRenderer(
            VoxelCControlController controller, HostGraphicsPort backendPort,
            TerrainCoordinator terrainCoordinator, Path gameDirectory) {
        this(controller, backendPort, terrainCoordinator,
                new RenderpearlCameraExtractor(), new SkyAndCloudExtractor(),
                new SectionCompileHooks(), new DynamicFrameCaptureSession(),
                gameDirectory);
    }

    /** Creates a live renderer with runtime-owned extractors, compile hooks, and dynamic FSM session. */
    public VoxelCLiveRenderer(
            VoxelCControlController controller, HostGraphicsPort backendPort,
            TerrainCoordinator terrainCoordinator,
            RenderpearlCameraExtractor cameraExtractor,
            SkyAndCloudExtractor skyAndCloudExtractor,
            SectionCompileHooks sectionCompileHooks,
            DynamicFrameCaptureSession dynamicCaptureSession,
            Path gameDirectory) {
        this(controller, backendPort, terrainCoordinator, cameraExtractor, skyAndCloudExtractor,
                sectionCompileHooks, dynamicCaptureSession,
                ShaderPipelineManager.openArtifactCache(gameDirectory), System::nanoTime);
    }

    private VoxelCLiveRenderer(
            VoxelCControlController controller, HostGraphicsPort backendPort,
            TerrainCoordinator terrainCoordinator,
            RenderpearlCameraExtractor cameraExtractor,
            SkyAndCloudExtractor skyAndCloudExtractor,
            SectionCompileHooks sectionCompileHooks,
            DynamicFrameCaptureSession dynamicCaptureSession,
            ShaderArtifactCache artifactCache,
            LongSupplier nanoTimeSupplier) {
        this(controller, backendPort, terrainCoordinator, cameraExtractor, skyAndCloudExtractor,
                sectionCompileHooks, dynamicCaptureSession,
                ShaderPipelineManager.diskCachingCompilerFactory(artifactCache), nanoTimeSupplier, artifactCache);
    }

    /** Creates a live renderer with injectable compiler factory and clock for headless testing. */
    public VoxelCLiveRenderer(
            VoxelCControlController controller, HostGraphicsPort backendPort,
            TerrainCoordinator terrainCoordinator, Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier) {
        this(controller, backendPort, terrainCoordinator,
                new RenderpearlCameraExtractor(), new SkyAndCloudExtractor(),
                new SectionCompileHooks(), new DynamicFrameCaptureSession(),
                compilerFactory, nanoTimeSupplier, null);
    }

    /** Creates a live renderer with injectable extractors, compile hooks, compiler factory, and clock. */
    public VoxelCLiveRenderer(
            VoxelCControlController controller, HostGraphicsPort backendPort,
            TerrainCoordinator terrainCoordinator,
            RenderpearlCameraExtractor cameraExtractor,
            SkyAndCloudExtractor skyAndCloudExtractor,
            SectionCompileHooks sectionCompileHooks,
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier) {
        this(controller, backendPort, terrainCoordinator, cameraExtractor, skyAndCloudExtractor,
                sectionCompileHooks, new DynamicFrameCaptureSession(),
                compilerFactory, nanoTimeSupplier, null);
    }

    /** Creates a live renderer with full runtime-owned collaborators for testing and production. */
    public VoxelCLiveRenderer(
            VoxelCControlController controller, HostGraphicsPort backendPort,
            TerrainCoordinator terrainCoordinator,
            RenderpearlCameraExtractor cameraExtractor,
            SkyAndCloudExtractor skyAndCloudExtractor,
            SectionCompileHooks sectionCompileHooks,
            DynamicFrameCaptureSession dynamicCaptureSession,
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier) {
        this(controller, backendPort, terrainCoordinator, cameraExtractor, skyAndCloudExtractor,
                sectionCompileHooks, dynamicCaptureSession, compilerFactory, nanoTimeSupplier, null);
    }

    private VoxelCLiveRenderer(
            VoxelCControlController controller, HostGraphicsPort backendPort,
            TerrainCoordinator terrainCoordinator,
            RenderpearlCameraExtractor cameraExtractor,
            SkyAndCloudExtractor skyAndCloudExtractor,
            SectionCompileHooks sectionCompileHooks,
            DynamicFrameCaptureSession dynamicCaptureSession,
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier, ShaderArtifactCache artifactCache) {
        this.controller = Objects.requireNonNull(controller, "controller");
        this.backendPort = Objects.requireNonNull(backendPort, "backendPort");
        this.terrainCoordinator = Objects.requireNonNull(terrainCoordinator, "terrainCoordinator");
        this.cameraExtractor = Objects.requireNonNull(cameraExtractor, "cameraExtractor");
        this.skyAndCloudExtractor = Objects.requireNonNull(skyAndCloudExtractor, "skyAndCloudExtractor");
        this.sectionCompileHooks = Objects.requireNonNull(sectionCompileHooks, "sectionCompileHooks");
        this.dynamicCaptureSession = Objects.requireNonNull(dynamicCaptureSession, "dynamicCaptureSession");
        this.nanoTimeSupplier = Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier");
        this.startNanos = nanoTimeSupplier.getAsLong();
        this.shaderManager = new ShaderPipelineManager(compilerFactory, nanoTimeSupplier, artifactCache);
        this.gpuBridge = new VoxelCGpuBridge(sectionCompileHooks, skyAndCloudExtractor);
        SectionCompileHooks.installCompileHook(
                this.terrainCoordinator, this.sectionCompileHooks, this.gpuBridge.registrySync().cutoutAlphaMaskRegistry());
    }

    /** Returns the Stream 2 dynamic collection controller owned by the registry sync. */
    public DynamicCollectionController dynamicCollectionController() {
        return gpuBridge.registrySync().dynamicCollectionController();
    }

    /** Returns the registry sync helper owned by {@link VoxelCGpuBridge}. */
    public VoxelCRegistrySync registrySync() {
        return gpuBridge.registrySync();
    }

    /** Returns the shader pipeline manager owned by this renderer. */
    public ShaderPipelineManager shaderPipelineManager() {
        return shaderManager;
    }

    /** Registers the fallback resource reload coordinator handler used on atlas handle diffs. */
    public void setFallbackReloadHandler(Runnable handler) {
        this.fallbackReloadHandler = Objects.requireNonNull(handler, "handler");
    }

    /**
     * Opens the Stream 2 3D world dynamic capture window before Minecraft submits entities,
     * block entities, and particles for the current frame.
     */
    public void beginDynamicWorld3DCapture(boolean suppressVanilla) {
        beginDynamicWorld3DCapture(suppressVanilla, false);
    }

    /**
     * Opens the Stream 2 3D world dynamic capture window with minimized-window short-circuiting.
     */
    public void beginDynamicWorld3DCapture(boolean suppressVanilla, boolean windowIconified) {
        boolean modeEnabled = !closed && controller.viewMode().isEnabled();
        boolean takeoverReady = !closed && isTerrainReadyForTakeover();
        if (!modeEnabled || !takeoverReady || windowIconified) {
            dynamicCaptureSession.endFrameOrAbort();
            return;
        }
        syncBlockAtlasAndHandleReload();
        dynamicCaptureSession.beginWorld3D(
                gpuBridge.registrySync(), frameIndex + 1L, suppressVanilla,
                takeoverReady, modeEnabled, windowIconified);
    }

    /** Flushes and uploads captured 3D world dynamic geometry right before GPU dispatch. */
    public void finishDynamicWorld3DCapture() {
        dynamicCaptureSession.finishWorld3DIfActive();
    }

    /** Unconditionally resets Stream 2 dynamic capture state back to {@code IDLE}. */
    public void endDynamicFrameOrAbort() {
        dynamicCaptureSession.endFrameOrAbort();
    }

    /**
     * Executes per-frame VoxelC lifecycle: samples wall interval (even in {@code OFF} mode),
     * polls completed async shader compilations, runs lazy initialization and active frame step
     * when {@code viewMode.isEnabled()}, and publishes {@link FrameTelemetryRecord} to
     * {@link DiagnosticsSpi#telemetrySink()}.
     *
     * @param viewportWidth  active viewport width in pixels
     * @param viewportHeight active viewport height in pixels
     */
    public void onLevelRenderFrame(int viewportWidth, int viewportHeight) {
        dynamicCaptureSession.finishWorld3DIfActive();
        if (closed) {
            return;
        }
        long frameStartNanos = nanoTimeSupplier.getAsLong();
        double frameIntervalMs = sampleWallIntervalMs(frameStartNanos);
        lastFrameIntervalMs = frameIntervalMs;
        frameIndex++;

        shaderManager.pollCompletedShaderSwap(frameIndex, controller::onFrameThrowable);

        if (shaderManager.consumePendingShaderReload()) {
            LOGGER.info("VoxelC executing queued asynchronous shader reload on frame {}.", frameIndex);
            triggerAsyncShaderCompile();
        }

        DebugViewMode activeMode = controller.viewMode();
        double cpuMs = Double.NaN;

        if (activeMode.isEnabled()) {
            try {
                if (!capabilityProbed) {
                    probeBackendCapabilities();
                }

                CapabilityEvaluator.BackendStatus status = controller.backendStatus();
                if (status != CapabilityEvaluator.BackendStatus.ACTIVE) {
                    if (!loggedInactiveWarning) {
                        loggedInactiveWarning = true;
                        LOGGER.warn(
                                "VoxelC viewMode={} cannot render because backend status is {} ({}).",
                                activeMode.name(),
                                status.name(),
                                controller.failureReason()
                        );
                    }
                } else if (viewportWidth <= 0 || viewportHeight <= 0) {
                    // Minimized / 0x0 viewport: short-circuit cleanly without clamping to 1x1.
                    loggedInactiveWarning = false;
                } else {
                    loggedInactiveWarning = false;
                    lastViewportWidth = viewportWidth;
                    lastViewportHeight = viewportHeight;
                    ensureSolvedMicroThresholdsCached(viewportWidth, viewportHeight);
                    if (shaderManager.pipelineState() == ShaderPipelineManager.PipelineState.UNINITIALIZED) {
                        triggerAsyncShaderCompile();
                    } else if (lastCapabilityDecision != null
                            && lastCapabilityDecision.shaderSharedInt64Atomics()
                                    != shaderManager.compiledWithSharedInt64Atomics()) {
                        LOGGER.info(
                                "VoxelC re-compiling shaders with probed USE_SHARED_INT64_ATOMICS={}.",
                                lastCapabilityDecision.shaderSharedInt64Atomics() ? 1 : 0);
                        triggerAsyncShaderCompile();
                    }
                    // FR-1: viewport-driven micro thresholds are runtime values in FrameUniforms.tuningParams.
                    syncMinecraftRenderDistance();
                    executeActiveFrameStep(activeMode, viewportWidth, viewportHeight);
                    cpuMs = (nanoTimeSupplier.getAsLong() - frameStartNanos) / 1_000_000.0;
                }
            } catch (Throwable t) {
                recordFailure(t);
            }
        } else {
            loggedInactiveWarning = false;
            loggedDispatchUnavailableWarning = false;
            gpuBridge.telemetry().recordInactiveFrame(frameIndex);
        }

        lastCpuTotalMs = cpuMs;
        wasVanillaCompileShortCircuited = VanillaVisibilityBridge.updateVanillaCompileShortCircuit(
                sectionCompileHooks,
                controller.viewMode(), controller.backendStatus() == CapabilityEvaluator.BackendStatus.ACTIVE,
                controller.isVanillaSuppressionEffective(),
                VoxelCClientMod.isDiffCompareActive(controller.viewMode(), controller.config()),
                isTerrainReadyForTakeover(), wasVanillaCompileShortCircuited, controller::rebuildSections);
        int dispatchedSlotBound = activeMode.isEnabled() ? gpuBridge.lastDispatchedSectionSlots() : residentSections;
        gpuBridge.telemetry().publishIfAttached(frameIndex, activeMode, frameIntervalMs, cpuMs,
                viewportWidth, viewportHeight, residentSections, dispatchedSlotBound,
                AdaptiveParameterSolver.resolveSnapshotForViewport(lastHardwareSnapshot, viewportWidth, viewportHeight));
    }

    /**
     * Probes Vulkan backend capabilities once and updates {@link VoxelCControlController} status.
     *
     * @return evaluated capability decision
     */
    public CapabilityEvaluator.CapabilityDecision probeBackendCapabilities() {
        capabilityProbed = true;
        CapabilityEvaluator.CapabilityDecision decision;
        if (backendPort instanceof RenderpearlVulkanBackendPort renderpearlPort) {
            RenderpearlVulkanBackendPort.ProbeResult probe = renderpearlPort.probeIfNeeded(true);
            decision = probe.decision();
            lastHardwareSnapshot = probe.hardwareSnapshot();
            lastMinSubgroupSize = probe.minSubgroupSize();
            lastMaxSubgroupSize = probe.maxSubgroupSize();
        } else {
            decision = RenderpearlVulkanBackendPort.evaluateFallbackCapabilities(backendPort);
            lastHardwareSnapshot = HardwareSnapshot.UNKNOWN;
            lastMinSubgroupSize = 32;
            lastMaxSubgroupSize = 32;
        }
        lastCapabilityDecision = decision;
        controller.setBackendStatus(decision.status(), decision.reason());

        if (decision.isActive()) {
            LOGGER.info("VoxelC Vulkan backend ACTIVE (device=0x{}, sharedInt64Atomics={}, bindless={}, subgroupSizeControl={}).",
                    Long.toHexString(backendPort.deviceHandle()), decision.shaderSharedInt64Atomics(),
                    decision.bindlessTextures(), decision.subgroupSizeControl());
        } else {
            LOGGER.error("VoxelC backend unavailable: status={} reason='{}' (vulkanActive={}, int64Atomics={}).",
                    decision.status().name(), decision.reason(),
                    backendPort.isVulkanBackendActive(), backendPort.isBufferInt64AtomicsEnabled());
        }
        return decision;
    }

    /**
     * Pre-warms Slang shader compilation on the first client tick once Renderpearl's Vulkan device
     * is active (e.g. on the title screen), probing hardware capabilities first so shaders compile
     * exactly once with the GPU's real {@code USE_SHARED_INT64_ATOMICS} capability.
     */
    public void prewarmShadersWhenBackendReady() {
        if (closed
                || shaderManager.pipelineState() != ShaderPipelineManager.PipelineState.UNINITIALIZED
                || !backendPort.isVulkanBackendActive()) {
            return;
        }
        if (!capabilityProbed) {
            CapabilityEvaluator.CapabilityDecision decision = probeBackendCapabilities();
            if (!decision.isActive()) {
                return;
            }
        }
        if (controller.backendStatus() == CapabilityEvaluator.BackendStatus.ACTIVE) {
            triggerAsyncShaderCompile();
        }
    }

    /**
     * Triggers an asynchronous compilation of all 11 compute passes + {@code resolve.slang}
     * on the {@code VoxelC-Slang-Compiler} daemon thread.
     *
     * @return future completing when compilation finishes
     */
    public CompletableFuture<Void> triggerAsyncShaderCompile() {
        boolean useSharedInt64 = lastCapabilityDecision != null
                && lastCapabilityDecision.shaderSharedInt64Atomics();
        return triggerAsyncShaderCompile(useSharedInt64);
    }

    private CompletableFuture<Void> triggerAsyncShaderCompile(boolean useSharedInt64) {
        return closed
                ? CompletableFuture.completedFuture(null)
                : shaderManager.triggerAsyncShaderCompile(useSharedInt64, this::buildCompileRequestContext);
    }

    /** Returns how many times a working shader pipeline was rebuilt after reaching {@code READY}. */
    public int shaderRecompileCount() {
        return shaderManager.shaderRecompileCount();
    }

    /** Queues an asynchronous shader reload for the next active frame (used by F9 when enabled). */
    public boolean queueShaderReload() {
        return !closed && shaderManager.queueShaderReload();
    }

    /**
     * Handles chunk column unload notifications.
     *
     * @param chunkX chunk X
     * @param chunkZ chunk Z
     */
    public void onChunkUnload(int chunkX, int chunkZ) {
        terrainCoordinator.onChunkUnload(chunkX, chunkZ);
        gpuBridge.evictChunkColumn(chunkX, chunkZ);
        sectionCompileHooks.onChunkColumnUnload(chunkX, chunkZ);
        residentSections = gpuBridge.residentSections();
        LOGGER.debug("VoxelC chunk unloaded: ({}, {}).", chunkX, chunkZ);
    }

    /**
     * Handles world switch / disconnect: advances {@link TerrainCoordinator#onWorldSwitch()},
     * clears GPU-resident sections in {@link VoxelCGpuBridge#resetWorld()}, and resets counters.
     */
    public void onWorldUnload() {
        dynamicCaptureSession.endFrameOrAbort();
        resetTerrainAndVisibility(true);
        gpuBridge.registrySync().clearOnResourceReload(frameIndex);
        skyAndCloudExtractor.reset();
        cameraExtractor.reset();
        LOGGER.info("VoxelC world unloaded; cleared GPU arena & advanced terrain worldEpoch to {}.",
                terrainCoordinator.worldEpoch());
    }

    /**
     * Handles texture-atlas / resource-pack reloads (including Mipmap level changes and {@code F3+T}):
     * routes through the ordered reload coordinator when attached, or falls back to local reset.
     */
    public void onResourceReload() {
        Runnable handler = fallbackReloadHandler;
        if (handler != null) {
            handler.run();
            return;
        }
        dynamicCaptureSession.invalidateCache();
        gpuBridge.registrySync().clearOnResourceReload(frameIndex);
        long nextEpoch = resetTerrainAndVisibility(false);
        LOGGER.info(
                "VoxelC block atlas reloaded; cleared GPU arena, advanced terrain worldEpoch to {}, and requested section rebuild.",
                nextEpoch);
    }

    /** Clears GPU arena, section compile visibility, and coordinator epoch on reload or quit. */
    public long resetTerrainAndVisibility(boolean worldUnloaded) {
        long nextEpoch = terrainCoordinator.onWorldSwitch();
        gpuBridge.resetWorld();
        sectionCompileHooks.clearKnownNonEmptySections();
        residentSections = 0;
        allocatedQuadSlots = 0;
        if (worldUnloaded) {
            initialTakeoverReady = false;
            wasVanillaCompileShortCircuited = false;
            sectionCompileHooks.setVanillaCompileShortCircuited(false);
        } else {
            controller.rebuildSections();
        }
        return nextEpoch;
    }

    private void syncBlockAtlasAndHandleReload() {
        RenderpearlCameraExtractor.SamplerHandles atlas = RenderpearlCameraExtractor.unwrapBlockAtlas();
        if (atlas != null && atlas.imageViewHandle() != 0L && atlas.samplerHandle() != 0L
                && gpuBridge.registrySync().syncBlockAtlasPin(
                        frameIndex, atlas.imageViewHandle(), atlas.samplerHandle())) {
            onResourceReload();
        }
    }

    /** Builds a live {@link CompactF3HudFormatter.CompactHudSnapshot}. */
    public CompactF3HudFormatter.CompactHudSnapshot buildCompactHudSnapshot() {
        String effectiveError = !shaderManager.lastError().isBlank()
                ? shaderManager.lastError() : controller.failureReason();
        return new CompactF3HudFormatter.CompactHudSnapshot(
                controller.backendStatus(), controller.viewMode(), controller.isVanillaSuppressionEffective(),
                lastFrameIntervalMs, gpuBridge.telemetry().gpuTotalMs(), lastCpuTotalMs, residentSections,
                controller.config().maxResidentSections(), allocatedQuadSlots,
                shaderManager.pipelineState().name(), effectiveError);
    }

    public ShaderPipelineManager.PipelineState pipelineState() { return shaderManager.pipelineState(); }

    public String lastError() { return shaderManager.lastError(); }

    public double lastFrameIntervalMs() { return lastFrameIntervalMs; }

    public long frameIndex() { return frameIndex; }

    public int residentSections() { return residentSections; }

    public boolean hasPendingSections() {
        return terrainCoordinator.queuedCount() > 0
                || terrainCoordinator.pendingUploadCount() > 0
                || terrainCoordinator.inFlightCount() > 0;
    }

    public boolean isTerrainReadyForTakeover() {
        return shaderManager.pipelineState() == ShaderPipelineManager.PipelineState.READY
                && residentSections > 0 && initialTakeoverReady;
    }

    private void executeActiveFrameStep(DebugViewMode mode, int viewportWidth, int viewportHeight) {
        terrainCoordinator.beginFrame();
        if (shaderManager.pipelineState() != ShaderPipelineManager.PipelineState.READY) {
            return;
        }

        long device = backendPort.deviceHandle();
        long cmdBuf = backendPort.currentCommandBufferHandle();
        if (device == 0L || cmdBuf == 0L) {
            if (!loggedDispatchUnavailableWarning) {
                loggedDispatchUnavailableWarning = true;
                LOGGER.warn("VoxelC shaders READY (mode={}, {}x{}), but native handles unavailable (VkDevice=0x{}, VkCommandBuffer=0x{}).",
                        mode.name(), viewportWidth, viewportHeight, Long.toHexString(device), Long.toHexString(cmdBuf));
            }
            return;
        }
        VkDevice vkDevice = backendPort instanceof VulkanHostGraphicsPort vkPort
                ? vkPort.vkDevice() : RenderpearlVulkanBackendPort.tryUnwrapVkDevice();
        if (vkDevice == null) {
            vkDevice = RenderpearlVulkanBackendPort.tryUnwrapVkDevice();
        }
        VkCommandBuffer vkCmd = backendPort instanceof VulkanHostGraphicsPort vkPort
                ? vkPort.currentVkCommandBuffer() : RenderpearlVulkanBackendPort.tryUnwrapCommandBuffer();
        if (vkCmd == null) {
            vkCmd = RenderpearlVulkanBackendPort.tryUnwrapCommandBuffer();
        }
        if (vkDevice == null || vkCmd == null) {
            if (!loggedDispatchUnavailableWarning) {
                loggedDispatchUnavailableWarning = true;
                LOGGER.warn("VoxelC skipping active frame (mode={}): unwrapped VkDevice={} or VkCommandBuffer={} null.",
                        mode.name(), vkDevice != null, vkCmd != null);
            }
            return;
        }
        loggedDispatchUnavailableWarning = false;

        CompiledPipelineBundle bundle = shaderManager.activeBundle();
        if (!bundle.isCompiled()) {
            if (!loggedUncompiledBundleWarning) {
                loggedUncompiledBundleWarning = true;
                LOGGER.warn("VoxelC skipping active frame (mode={}): bundle not compiled (passes={}).",
                        mode.name(), bundle.computeSpirv().size());
            }
            return;
        }
        loggedUncompiledBundleWarning = false;

        boolean subgroupControl = lastCapabilityDecision != null && lastCapabilityDecision.subgroupSizeControl();
        boolean bindlessTextures = lastCapabilityDecision != null && lastCapabilityDecision.bindlessTextures();
        boolean r32SfloatStorage = lastCapabilityDecision == null || lastCapabilityDecision.r32SfloatStorageImage();
        gpuBridge.ensureReady(vkDevice, bundle, controller.config(), subgroupControl,
                lastMinSubgroupSize, lastMaxSubgroupSize, bindlessTextures, frameIndex,
                shaderManager.artifactCache(), shaderManager.resolvePipelineCacheKey(vkDevice));
        gpuBridge.setDirectDepthStorageSupported(r32SfloatStorage);

        RenderpearlCameraExtractor.CapturedCameraFrame camFrame = cameraExtractor.latestFrame();
        if (camFrame != null) {
            terrainCoordinator.updateCameraState(
                    Math.floorDiv((int) Math.floor(camFrame.camPosX()), 16),
                    Math.floorDiv((int) Math.floor(camFrame.camPosY()), 16),
                    Math.floorDiv((int) Math.floor(camFrame.camPosZ()), 16),
                    camFrame.forwardX(), camFrame.forwardY(), camFrame.forwardZ(),
                    controller.config().maxFrustumDistance());
        }
        syncBlockAtlasAndHandleReload();
        int uploadBudget = initialTakeoverReady
                ? Math.max(controller.config().maxUploadsPerFrame(), 64)
                : TerrainCoordinator.MAX_PENDING_UPLOADS;
        gpuBridge.drainAndUploadSections(terrainCoordinator, uploadBudget, frameIndex, camFrame);
        residentSections = gpuBridge.residentSections();
        allocatedQuadSlots = gpuBridge.allocatedQuadSlots();

        if (!initialTakeoverReady) {
            // Take over immediately on the first compiled GPU frame so chunks stream directly
            // through VoxelC without a jarring 1-3s Vanilla->VoxelC full-screen pop, and immediately
            // short-circuit redundant Vanilla terrain meshing.
            initialTakeoverReady = true;
            LOGGER.info("VoxelC immediate native takeover enabled on frame {} (resident={}).",
                    frameIndex, residentSections);
        }

        float elapsedSeconds = (float) Math.max(0.0, (nanoTimeSupplier.getAsLong() - startNanos) / 1_000_000_000.0);
        int dynamicChunkQuads = AdaptiveParameterSolver.solveActiveHeavyTileChunkQuads(
                lastHardwareSnapshot, viewportWidth, viewportHeight);
        Minecraft mc = Minecraft.getInstance();
        RenderTarget mainTarget =
                (mc != null && mc.gameRenderer != null) ? mc.gameRenderer.mainRenderTarget() : null;
        boolean diffCompare = VoxelCClientMod.isDiffCompareActive(mode, controller.config());
        gpuBridge.executeFrame(vkCmd, mc, mainTarget, diffCompare, frameIndex, mode, controller.config(),
                camFrame, elapsedSeconds, viewportWidth, viewportHeight, dynamicChunkQuads,
                cachedSolvedMicroMaxPixels, cachedSolvedMicroCutoutMaxPixels, terrainCoordinator::isSectionTracked);
    }

    /** Opens Stream 2 capture for First-Person Hand rendering inside {@code renderItemInHand}. */
    public void beginFirstPersonHand(boolean suppressVanillaHand) {
        beginFirstPersonHand(suppressVanillaHand, false);
    }

    /**
     * Opens Stream 2 capture for First-Person Hand rendering inside {@code renderItemInHand},
     * running in suppressed takeover mode normally or tee mode during {@code F10} Diff View.
     */
    public void beginFirstPersonHand(boolean suppressVanillaHand, boolean diffCompare) {
        if (closed || (!suppressVanillaHand && !diffCompare)
                || shaderManager.pipelineState() != ShaderPipelineManager.PipelineState.READY
                || !controller.viewMode().isEnabled()) {
            return;
        }
        dynamicCaptureSession.beginFirstPersonHand(
                gpuBridge.registrySync(), frameIndex, suppressVanillaHand, controller.viewMode().isEnabled());
    }

    /** Closes First-Person Hand Stream 2 capture and dispatches the isolated hand GPU sub-frame. */
    public void endFirstPersonHand() {
        Stream2ConsumerPool.HandCaptureRange range = dynamicCaptureSession.finishHandIfActive();
        if (closed || range.quadCount() <= 0
                || shaderManager.pipelineState() != ShaderPipelineManager.PipelineState.READY
                || lastViewportWidth <= 0 || lastViewportHeight <= 0) {
            return;
        }
        DebugViewMode mode = controller.viewMode();
        if (!mode.isEnabled()) {
            return;
        }
        VkCommandBuffer vkCmd = backendPort instanceof VulkanHostGraphicsPort vkPort
                ? vkPort.currentVkCommandBuffer() : RenderpearlVulkanBackendPort.tryUnwrapCommandBuffer();
        if (vkCmd == null) {
            vkCmd = RenderpearlVulkanBackendPort.tryUnwrapCommandBuffer();
        }
        Minecraft mc = Minecraft.getInstance();
        RenderTarget mainTarget =
                (mc != null && mc.gameRenderer != null) ? mc.gameRenderer.mainRenderTarget() : null;
        RenderpearlCameraExtractor.CapturedCameraFrame camFrame = cameraExtractor.latestFrame();
        if (vkCmd == null || mainTarget == null || camFrame == null) {
            return;
        }
        float elapsedSeconds = (float) Math.max(0.0, (nanoTimeSupplier.getAsLong() - startNanos) / 1_000_000_000.0);
        int width = mainTarget.width;
        int height = mainTarget.height;
        if (width <= 0 || height <= 0) {
            return;
        }
        int dynamicChunkQuads = AdaptiveParameterSolver.solveActiveHeavyTileChunkQuads(
                lastHardwareSnapshot, width, height);
        boolean diffCompare = VoxelCClientMod.isDiffCompareActive(mode, controller.config());
        gpuBridge.executeHandSubFrame(
                vkCmd, mainTarget, diffCompare, frameIndex, mode, controller.config(), camFrame,
                cameraExtractor.capturedHudProjection(),
                elapsedSeconds, width, height, dynamicChunkQuads,
                cachedSolvedMicroMaxPixels, cachedSolvedMicroCutoutMaxPixels,
                range.quadOffset(), range.quadCount());
    }

    private void syncMinecraftRenderDistance() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.options != null) {
                controller.config().applyAutoRenderDistance(mc.options.renderDistance().get());
            }
        } catch (Throwable _) {
        }
    }

    private ShaderPipelineManager.CompileRequestContext buildCompileRequestContext() {
        HardwareSnapshot compileSnapshot = AdaptiveParameterSolver.resolveSnapshotForViewport(
                lastHardwareSnapshot, lastViewportWidth, lastViewportHeight);
        BackendProfile resolvedProfile = lastCapabilityDecision != null
                ? lastCapabilityDecision.backendProfile() : BackendProfile.BASELINE_SSBO;
        boolean subgroupControl = lastCapabilityDecision != null && lastCapabilityDecision.subgroupSizeControl();
        boolean bindlessTextures = lastCapabilityDecision != null && lastCapabilityDecision.bindlessTextures();
        return new ShaderPipelineManager.CompileRequestContext(
                compileSnapshot, resolvedProfile, backendPort.deviceHandle(), gpuBridge::bindlessLayoutHandle,
                subgroupControl, bindlessTextures, lastMinSubgroupSize, lastMaxSubgroupSize);
    }

    private void ensureSolvedMicroThresholdsCached(int viewportWidth, int viewportHeight) {
        HardwareSnapshot hw = lastHardwareSnapshot;
        if (viewportWidth == cachedSolvedViewportWidth
                && viewportHeight == cachedSolvedViewportHeight && hw == cachedSolvedHardware) {
            return;
        }
        int[] solved = AdaptiveParameterSolver.solveActiveMicroThresholds(hw, viewportWidth, viewportHeight);
        cachedSolvedViewportWidth = viewportWidth;
        cachedSolvedViewportHeight = viewportHeight;
        cachedSolvedHardware = hw;
        cachedSolvedMicroMaxPixels = solved[0];
        cachedSolvedMicroCutoutMaxPixels = solved[1];
    }

    private void recordFailure(Throwable error) {
        dynamicCaptureSession.endFrameOrAbort();
        shaderManager.recordFailure(error, controller::onFrameThrowable);
    }

    private double sampleWallIntervalMs(long nowNanos) {
        if (lastFrameNanos < 0L) {
            lastFrameNanos = nowNanos;
            return 0.0;
        }
        double intervalMs = (nowNanos - lastFrameNanos) / 1_000_000.0;
        lastFrameNanos = nowNanos;
        return (!Double.isFinite(intervalMs) || intervalMs <= 0.0 || intervalMs > MAX_FRAME_INTERVAL_MS)
                ? 0.0 : intervalMs;
    }

    /** Builds a {@link FrameTelemetryRecord} for one frame (exposed for unit tests). */
    FrameTelemetryRecord buildTelemetryRecord(
            DebugViewMode mode, double frameIntervalMs, double cpuMs, int viewportWidth, int viewportHeight,
            int residentSectionsValue, long stagingUploadBytes, int pcieCopyCount,
            int pcieReadbackCopyCount, long pcieReadbackBytes) {
        HardwareSnapshot liveHw = AdaptiveParameterSolver.resolveSnapshotForViewport(
                lastHardwareSnapshot, viewportWidth, viewportHeight);
        int dispatchedSlotBound = mode.isEnabled() ? gpuBridge.lastDispatchedSectionSlots() : residentSectionsValue;
        return gpuBridge.telemetry().buildTelemetryRecord(
                frameIndex, mode, frameIntervalMs, cpuMs, viewportWidth, viewportHeight,
                residentSectionsValue, dispatchedSlotBound, stagingUploadBytes,
                pcieCopyCount, pcieReadbackCopyCount, pcieReadbackBytes, liveHw);
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            wasVanillaCompileShortCircuited = false;
            sectionCompileHooks.setVanillaCompileShortCircuited(false);
            sectionCompileHooks.clearKnownNonEmptySections();
            dynamicCaptureSession.reset();
            sectionCompileHooks.setCompileListener(null);
            gpuBridge.close();
            shaderManager.close();
            terrainCoordinator.close();
            LOGGER.info("VoxelC live renderer closed cleanly.");
        }
    }
}
