package dev.voxelc.adapter.render;

import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.backend.RenderpearlVulkanBackendPort;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.dynamic.Stream2FeatureCapture;
import dev.voxelc.adapter.hud.CompactF3HudFormatter;
import dev.voxelc.adapter.port.VulkanBackendPort;
import dev.voxelc.adapter.world.MinecraftSubchunkSource;
import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.adapter.world.SubchunkExtractor;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceProber;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.cache.ShaderArtifactCache;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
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

    private static final int[] DEFAULT_BIOME_PALETTE = createDefaultBiomePalette();

    private static int[] createDefaultBiomePalette() {
        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);
        return palette;
    }

    private final VoxelCControlController controller;
    private final VulkanBackendPort backendPort;
    private final TerrainCoordinator terrainCoordinator;
    private final LongSupplier nanoTimeSupplier;
    private final ShaderPipelineManager shaderManager;
    private final VoxelCGpuBridge gpuBridge = new VoxelCGpuBridge();
    private final long startNanos;

    private final double[] emptyPassTimings = new double[FrameTelemetryRecord.PASS_COUNT];
    private final int[] emptyDiagCounters = new int[FrameTelemetryRecord.DIAGNOSTIC_COUNTER_COUNT];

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
    private Object lastObservedLevel;
    private boolean capabilityProbed;
    private boolean loggedInactiveWarning;
    private boolean loggedDispatchUnavailableWarning;
    private boolean loggedUncompiledBundleWarning;
    private boolean loggedFirstSectionCompile;
    private boolean requestedInitialSectionRebuild;
    private int initialCatchUpFrames;
    private int consecutiveDrainedFrames;
    private boolean closed;

    /**
     * Creates a live renderer using the default {@link dev.voxelc.compiler.backend.refux.RefuxSlangBackend}
     * and {@link System#nanoTime()}.
     *
     * @param controller         runtime control controller
     * @param backendPort        Vulkan backend port
     * @param terrainCoordinator background terrain coordinator
     * @param gameDirectory      Minecraft game directory, used as the on-disk shader cache root
     */
    public VoxelCLiveRenderer(
            VoxelCControlController controller,
            VulkanBackendPort backendPort,
            TerrainCoordinator terrainCoordinator,
            Path gameDirectory) {
        this(controller, backendPort, terrainCoordinator,
                ShaderPipelineManager.openArtifactCache(gameDirectory), System::nanoTime);
    }

    private VoxelCLiveRenderer(
            VoxelCControlController controller,
            VulkanBackendPort backendPort,
            TerrainCoordinator terrainCoordinator,
            ShaderArtifactCache artifactCache,
            LongSupplier nanoTimeSupplier) {
        this(controller, backendPort, terrainCoordinator,
                ShaderPipelineManager.diskCachingCompilerFactory(artifactCache), nanoTimeSupplier, artifactCache);
    }

    /**
     * Creates a live renderer with injectable compiler factory and clock for headless testing.
     *
     * @param controller         runtime control controller
     * @param backendPort        Vulkan backend port
     * @param terrainCoordinator background terrain coordinator
     * @param compilerFactory    factory creating {@link ShaderCompilerBackend} instances
     * @param nanoTimeSupplier   monotonic nanosecond clock
     */
    public VoxelCLiveRenderer(
            VoxelCControlController controller,
            VulkanBackendPort backendPort,
            TerrainCoordinator terrainCoordinator,
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier) {
        this(controller, backendPort, terrainCoordinator, compilerFactory, nanoTimeSupplier, null);
    }

    private VoxelCLiveRenderer(
            VoxelCControlController controller,
            VulkanBackendPort backendPort,
            TerrainCoordinator terrainCoordinator,
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier,
            ShaderArtifactCache artifactCache) {
        this.controller = Objects.requireNonNull(controller, "controller");
        this.backendPort = Objects.requireNonNull(backendPort, "backendPort");
        this.terrainCoordinator = Objects.requireNonNull(terrainCoordinator, "terrainCoordinator");
        this.nanoTimeSupplier = Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier");
        this.startNanos = nanoTimeSupplier.getAsLong();
        this.shaderManager = new ShaderPipelineManager(compilerFactory, nanoTimeSupplier, artifactCache);
        SectionCompileHooks.setCompileListener((sectionPos, region) -> {
            if (!loggedFirstSectionCompile) {
                loggedFirstSectionCompile = true;
                LOGGER.info("VoxelC received first section compile hook at ({}, {}, {}).",
                        sectionPos.x(), sectionPos.y(), sectionPos.z());
            }
            int sx = sectionPos.x();
            int sy = sectionPos.y();
            int sz = sectionPos.z();
            boolean onRenderThread = false;
            try {
                net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
                onRenderThread = mc != null && mc.isSameThread();
            } catch (Throwable ignored) {
            }
            boolean highPriority = onRenderThread
                    || this.terrainCoordinator.isWithinCameraRadius(sx, sy, sz, 2);
            this.terrainCoordinator.enqueueSection(
                    sx,
                    sy,
                    sz,
                    highPriority,
                    () -> {
                        net.minecraft.client.renderer.block.BlockModelLighter.enableCaching();
                        try {
                            MinecraftSubchunkSource source = new MinecraftSubchunkSource(
                                    sectionPos, region, gpuBridge.registrySync().cutoutAlphaMaskRegistry());
                            return SubchunkExtractor.extract(source, source.biomePalette());
                        } finally {
                            net.minecraft.client.renderer.block.BlockModelLighter.clearCache();
                        }
                    });
        });
    }

    /**
     * Opens the Stream 2 3D world dynamic capture window before Minecraft submits entities,
     * block entities, and particles for the current frame.
     *
     * @param suppressVanilla {@code true} to skip vanilla draws for captured dynamic geometry
     */
    public void beginDynamicWorld3DCapture(boolean suppressVanilla) {
        if (closed || !controller.viewMode().isEnabled() || !isTerrainReadyForTakeover()) {
            Stream2FeatureCapture.finishCaptureForFrame();
            return;
        }
        RenderpearlCameraExtractor.SamplerHandles atlas = RenderpearlCameraExtractor.unwrapBlockAtlas();
        if (atlas != null && atlas.imageViewHandle() != 0L && atlas.samplerHandle() != 0L) {
            gpuBridge.registrySync().syncBlockAtlasPin(atlas.imageViewHandle(), atlas.samplerHandle());
        }
        Stream2FeatureCapture.beginFrame(gpuBridge.registrySync(), frameIndex + 1L, suppressVanilla);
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
        Stream2FeatureCapture.finishCaptureForFrame();
        if (closed) {
            return;
        }
        long frameStartNanos = nanoTimeSupplier.getAsLong();
        double frameIntervalMs = sampleWallIntervalMs(frameStartNanos);
        lastFrameIntervalMs = frameIntervalMs;
        frameIndex++;

        shaderManager.pollCompletedShaderSwap(frameIndex, controller::onFrameThrowable);
        detectLevelSwitch();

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
                    // FR-1: viewport-driven micro thresholds are runtime values in
                    // FrameUniforms.tuningParams, so resizing never recompiles shaders.
                    syncClientRenderDistance();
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
        updateVanillaCompileShortCircuit(controller.viewMode());
        publishTelemetry(activeMode, frameIntervalMs, cpuMs, viewportWidth, viewportHeight);
    }

    private void updateVanillaCompileShortCircuit(DebugViewMode currentMode) {
        boolean backendActive = controller.backendStatus() == CapabilityEvaluator.BackendStatus.ACTIVE;
        boolean diffCompareActive = dev.voxelc.adapter.VoxelCClientMod.isDiffCompareActive(
                currentMode, controller.config());
        boolean vanillaSuppressed = currentMode.isEnabled()
                && backendActive
                && controller.isVanillaSuppressionEffective();
        boolean nowShortCircuited = SectionCompileHooks.shouldShortCircuitVanillaCompile(
                vanillaSuppressed,
                isTerrainReadyForTakeover(),
                diffCompareActive);
        SectionCompileHooks.setVanillaCompileShortCircuited(nowShortCircuited);
        if (wasVanillaCompileShortCircuited && !nowShortCircuited) {
            wasVanillaCompileShortCircuited = false;
            long[] shortCircuited = SectionCompileHooks.drainShortCircuitedSections();
            boolean dirtiedTargeted = false;
            if (shortCircuited.length > 0) {
                try {
                    net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
                    if (mc != null && mc.level != null) {
                        for (long node : shortCircuited) {
                            int sx = net.minecraft.core.SectionPos.x(node);
                            int sy = net.minecraft.core.SectionPos.y(node);
                            int sz = net.minecraft.core.SectionPos.z(node);
                            mc.level.setSectionRangeDirty(sx, sy, sz, sx, sy, sz);
                        }
                        dirtiedTargeted = true;
                    }
                } catch (Throwable ignored) {
                }
            }
            if (!dirtiedTargeted) {
                controller.rebuildSections();
            }
        } else {
            wasVanillaCompileShortCircuited = nowShortCircuited;
        }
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
            boolean vulkanActive = backendPort.isVulkanBackendActive();
            boolean int64Atomics = backendPort.isBufferInt64AtomicsEnabled();
            CapabilityEvaluator.CapabilityInput input = CapabilityEvaluator.CapabilityInput.builder()
                    .enabledByUser(true)
                    .vulkanBackendAvailable(vulkanActive)
                    .shaderInt64(int64Atomics)
                    .shaderBufferInt64Atomics(int64Atomics)
                    .shaderSharedInt64Atomics(backendPort.isSharedInt64AtomicsEnabled())
                    .bindlessTextures(backendPort.isBindlessTexturesEnabled())
                    .subgroupSizeControl(backendPort.isSubgroupSizeControlEnabled())
                    .build();
            decision = CapabilityEvaluator.evaluate(input);
            lastHardwareSnapshot = HardwareSnapshot.UNKNOWN;
            lastMinSubgroupSize = 32;
            lastMaxSubgroupSize = 32;
        }
        lastCapabilityDecision = decision;
        controller.setBackendStatus(decision.status(), decision.reason());

        if (decision.isActive()) {
            LOGGER.info(
                    "VoxelC Vulkan backend ACTIVE (device=0x{}, sharedInt64Atomics={}, bindless={}, subgroupSizeControl={}).",
                    Long.toHexString(backendPort.deviceHandle()),
                    decision.shaderSharedInt64Atomics(),
                    decision.bindlessTextures(),
                    decision.subgroupSizeControl()
            );
        } else {
            LOGGER.error(
                    "VoxelC backend unavailable: status={} reason='{}' (vulkanActive={}, int64Atomics={}).",
                    decision.status().name(),
                    decision.reason(),
                    backendPort.isVulkanBackendActive(),
                    backendPort.isBufferInt64AtomicsEnabled()
            );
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
     * Pre-warms Slang shader compilation asynchronously during client startup so SPIR-V / GLSL
     * bundles are already ready before the player enters a world or toggles VoxelC modes.
     *
     * @return future completing when pre-warm compilation finishes
     */
    public CompletableFuture<Void> prewarmShadersAsync() {
        if (closed || shaderManager.pipelineState() != ShaderPipelineManager.PipelineState.UNINITIALIZED) {
            return CompletableFuture.completedFuture(null);
        }
        boolean useSharedInt64 = backendPort.isVulkanBackendActive()
                && backendPort.isSharedInt64AtomicsEnabled();
        return triggerAsyncShaderCompile(useSharedInt64);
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
        if (closed) {
            return CompletableFuture.completedFuture(null);
        }
        return shaderManager.triggerAsyncShaderCompile(useSharedInt64, this::buildCompileRequestContext);
    }

    /**
     * Returns how many times a working shader pipeline was rebuilt after reaching {@code READY}.
     *
     * <p>The initial build and the title-screen pre-warm are not counted. FR-1 requires this to
     * stay {@code 0} across viewport changes, since micro-quad thresholds are runtime uniforms.
     *
     * @return recompile count
     */
    public int shaderRecompileCount() {
        return shaderManager.shaderRecompileCount();
    }

    /**
     * Executes an immediate synchronous shader reload (used by F9 when {@code viewMode == OFF}).
     *
     * @return {@code true} if all shaders compiled cleanly
     */
    public boolean reloadShadersImmediate() {
        if (closed) {
            return false;
        }
        boolean useSharedInt64 = lastCapabilityDecision != null
                && lastCapabilityDecision.shaderSharedInt64Atomics();
        return shaderManager.reloadShadersImmediate(
                useSharedInt64, frameIndex, buildCompileRequestContext(), controller::onFrameThrowable);
    }

    /**
     * Queues an asynchronous shader reload for the next active frame (used by F9 when enabled).
     *
     * @return {@code true} if queued
     */
    public boolean queueShaderReload() {
        if (closed) {
            return false;
        }
        return shaderManager.queueShaderReload();
    }

    /**
     * Handles chunk column unload notifications.
     *
     * @param chunkX chunk X
     * @param chunkZ chunk Z
     */
    public void onChunkUnload(int chunkX, int chunkZ) {
        gpuBridge.evictChunkColumn(chunkX, chunkZ);
        SectionCompileHooks.onChunkColumnUnload(chunkX, chunkZ);
        residentSections = gpuBridge.residentSections();
        LOGGER.debug("VoxelC chunk unloaded: ({}, {}).", chunkX, chunkZ);
    }

    /**
     * Handles world switch / disconnect: advances {@link TerrainCoordinator#onWorldSwitch()},
     * clears GPU-resident sections in {@link VoxelCGpuBridge#resetWorld()}, and resets counters.
     */
    public void onWorldUnload() {
        Stream2FeatureCapture.finishCaptureForFrame();
        Stream2FeatureCapture.invalidateRenderTypeCache();
        long nextEpoch = terrainCoordinator.onWorldSwitch();
        gpuBridge.resetWorld();
        gpuBridge.registrySync().clearOnResourceReload();
        residentSections = 0;
        allocatedQuadSlots = 0;
        requestedInitialSectionRebuild = false;
        initialTakeoverReady = false;
        wasVanillaCompileShortCircuited = false;
        SectionCompileHooks.setVanillaCompileShortCircuited(false);
        SectionCompileHooks.clearKnownNonEmptySections();
        initialCatchUpFrames = 0;
        consecutiveDrainedFrames = 0;
        lastObservedLevel = null;
        LOGGER.info("VoxelC world unloaded; cleared GPU arena & advanced terrain worldEpoch to {}.", nextEpoch);
    }

    /**
     * Builds a live {@link CompactF3HudFormatter.CompactHudSnapshot} reflecting current frame
     * timings, backend status, and arena residency.
     *
     * @return compact HUD snapshot
     */
    public CompactF3HudFormatter.CompactHudSnapshot buildCompactHudSnapshot() {
        String effectiveError = !shaderManager.lastError().isBlank()
                ? shaderManager.lastError()
                : controller.failureReason();
        return new CompactF3HudFormatter.CompactHudSnapshot(
                controller.backendStatus(),
                controller.viewMode(),
                controller.isVanillaSuppressionEffective(),
                lastFrameIntervalMs,
                gpuBridge.telemetry().gpuTotalMs(),
                lastCpuTotalMs,
                residentSections,
                controller.config().maxResidentSections(),
                allocatedQuadSlots,
                shaderManager.pipelineState().name(),
                effectiveError
        );
    }

    /** @return current pipeline compilation/readiness state. */
    public ShaderPipelineManager.PipelineState pipelineState() {
        return shaderManager.pipelineState();
    }

    /** @return last compilation or frame error message (empty if none). */
    public String lastError() {
        return shaderManager.lastError();
    }

    /** @return last recorded wall-clock frame interval in milliseconds. */
    public double lastFrameIntervalMs() {
        return lastFrameIntervalMs;
    }

    /** @return monotonic rendered frame count. */
    public long frameIndex() {
        return frameIndex;
    }

    /** @return current resident section count in the GPU arena. */
    public int residentSections() {
        return residentSections;
    }

    /** @return {@code true} if any sections are queued, meshing, or waiting for GPU upload. */
    public boolean hasPendingSections() {
        return terrainCoordinator.queuedCount() > 0
                || terrainCoordinator.pendingUploadCount() > 0
                || terrainCoordinator.inFlightCount() > 0;
    }

    /**
     * Returns whether VoxelC's shader pipeline and initial section upload catch-up are complete,
     * allowing {@code ChunkSectionsToRenderMixin} to suppress vanilla terrain without a blank skybox.
     */
    public boolean isTerrainReadyForTakeover() {
        return shaderManager.pipelineState() == ShaderPipelineManager.PipelineState.READY
                && residentSections > 0
                && initialTakeoverReady;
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
                LOGGER.warn(
                        "VoxelC shaders are READY (viewMode={}, viewport={}x{}), but native Vulkan dispatch handles are unavailable (VkDevice=0x{}, VkCommandBuffer=0x{}).",
                        mode.name(),
                        viewportWidth,
                        viewportHeight,
                        Long.toHexString(device),
                        Long.toHexString(cmdBuf)
                );
            }
            return;
        }
        loggedDispatchUnavailableWarning = false;

        VkDevice vkDevice = RenderpearlVulkanBackendPort.tryUnwrapVkDevice();
        VkCommandBuffer vkCmd = RenderpearlVulkanBackendPort.tryUnwrapCommandBuffer();
        if (vkDevice == null || vkCmd == null) {
            if (!loggedDispatchUnavailableWarning) {
                loggedDispatchUnavailableWarning = true;
                LOGGER.warn(
                        "VoxelC skipping active frame (viewMode={}): Renderpearl VkDevice ({}) or VkCommandBuffer ({}) unwrapped to null.",
                        mode.name(),
                        vkDevice != null ? "non-null" : "null",
                        vkCmd != null ? "non-null" : "null");
            }
            return;
        }
        loggedDispatchUnavailableWarning = false;

        CompiledPipelineBundle bundle = shaderManager.activeBundle();
        if (!bundle.isCompiled()) {
            if (!loggedUncompiledBundleWarning) {
                loggedUncompiledBundleWarning = true;
                LOGGER.warn(
                        "VoxelC skipping active frame (viewMode={}): active shader bundle is not compiled (passes={}).",
                        mode.name(),
                        bundle.computeSpirv().size());
            }
            return;
        }
        loggedUncompiledBundleWarning = false;

        boolean subgroupControl = lastCapabilityDecision != null && lastCapabilityDecision.subgroupSizeControl();
        boolean bindlessTextures = lastCapabilityDecision != null && lastCapabilityDecision.bindlessTextures();
        gpuBridge.ensureReady(
                vkDevice,
                bundle,
                controller.config(),
                subgroupControl,
                lastMinSubgroupSize,
                lastMaxSubgroupSize,
                bindlessTextures,
                frameIndex,
                shaderManager.artifactCache(),
                shaderManager.resolvePipelineCacheKey(vkDevice));

        RenderpearlCameraExtractor.CapturedCameraFrame camFrame = RenderpearlCameraExtractor.latestFrame();
        if (camFrame != null) {
            // Align stale culling boundary with VmaRegionArena.evictOutOfRetentionWithGrace outer cap
            // so sections beyond maxFrustumDistance are never meshed & uploaded only to be immediately evicted.
            int retentionDist = controller.config().maxFrustumDistance();
            terrainCoordinator.updateCameraState(
                    Math.floorDiv((int) Math.floor(camFrame.camPosX()), 16),
                    Math.floorDiv((int) Math.floor(camFrame.camPosY()), 16),
                    Math.floorDiv((int) Math.floor(camFrame.camPosZ()), 16),
                    camFrame.forwardX(),
                    camFrame.forwardY(),
                    camFrame.forwardZ(),
                    retentionDist);
        }
        int uploadBudget = initialTakeoverReady
                ? Math.max(controller.config().maxUploadsPerFrame(), 64)
                : TerrainCoordinator.MAX_PENDING_UPLOADS;
        gpuBridge.drainAndUploadSections(
                terrainCoordinator,
                uploadBudget,
                frameIndex,
                camFrame);
        residentSections = gpuBridge.residentSections();
        allocatedQuadSlots = gpuBridge.allocatedQuadSlots();

        if (!initialTakeoverReady && residentSections > 0) {
            initialCatchUpFrames++;
            if (!hasPendingSections()) {
                consecutiveDrainedFrames++;
            } else {
                consecutiveDrainedFrames = 0;
            }
            VanillaVisibilityBridge.VisibleCoverage coverage = gpuBridge.measureVisibleCoverage(
                    net.minecraft.client.Minecraft.getInstance(), camFrame, 4);
            boolean coverageReady = coverage.isNearReadyAndCovered(90);
            boolean queueSettled = initialCatchUpFrames >= 20 && consecutiveDrainedFrames >= 10;
            boolean safetyTimeoutReached = initialCatchUpFrames >= 600 && coverage.nearMissingCount() == 0;
            if (coverageReady || queueSettled || safetyTimeoutReached) {
                initialTakeoverReady = true;
                LOGGER.info(
                        "VoxelC initial terrain catch-up complete (resident={}, visible={}/{}, nearMissing={}, frames={}); enabling seamless takeover.",
                        residentSections,
                        coverage.visibleResidentCount(),
                        coverage.visibleNonEmptyCount(),
                        coverage.nearMissingCount(),
                        initialCatchUpFrames);
            }
        }
        if (mode.autoSuppressesVanilla() && !initialTakeoverReady) {
            // Keep vanilla terrain visible with zero blank-skybox flash while draining initial sections.
            return;
        }

        float elapsedSeconds = (float) Math.max(0.0, (nanoTimeSupplier.getAsLong() - startNanos) / 1_000_000_000.0);
        int dynamicChunkQuads = solveActiveHeavyTileChunkQuads(viewportWidth, viewportHeight);
        gpuBridge.executeFrame(
                vkCmd,
                frameIndex,
                mode,
                controller.config(),
                camFrame,
                elapsedSeconds,
                viewportWidth,
                viewportHeight,
                dynamicChunkQuads,
                cachedSolvedMicroMaxPixels,
                cachedSolvedMicroCutoutMaxPixels,
                terrainCoordinator::isSectionTracked);
    }

    private int solveActiveHeavyTileChunkQuads(int viewportWidth, int viewportHeight) {
        HardwareSnapshot hw = lastHardwareSnapshot;
        int baseChunk = hw != null && hw.heavyTileChunkQuads() > 0 ? hw.heavyTileChunkQuads() : 256;
        int cus = hw != null && hw.computeUnits() > 0 ? hw.computeUnits() : 16;
        return AdaptiveParameterSolver.solveDynamicHeavyTileChunkQuads(
                baseChunk, viewportWidth, viewportHeight, cus);
    }

    private void syncClientRenderDistance() {
        try {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            if (mc != null && mc.options != null) {
                controller.config().applyAutoRenderDistance(mc.options.renderDistance().get());
            }
        } catch (Throwable ignored) {
            // Headless unit test without Minecraft client singleton.
        }
    }

    private void detectLevelSwitch() {
        try {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            Object currentLevel = mc != null ? mc.level : null;
            if (lastObservedLevel != null && currentLevel != lastObservedLevel) {
                onWorldUnload();
            }
            lastObservedLevel = currentLevel;
        } catch (Throwable ignored) {
            // Headless unit test without Minecraft client singleton.
        }
    }

    private ShaderPipelineManager.CompileRequestContext buildCompileRequestContext() {
        HardwareSnapshot compileSnapshot = resolveSnapshotForViewport(
                lastHardwareSnapshot, lastViewportWidth, lastViewportHeight);
        BackendProfile resolvedProfile = lastCapabilityDecision != null
                ? lastCapabilityDecision.backendProfile()
                : BackendProfile.BASELINE_SSBO;
        boolean subgroupControl = lastCapabilityDecision != null && lastCapabilityDecision.subgroupSizeControl();
        boolean bindlessTextures = lastCapabilityDecision != null && lastCapabilityDecision.bindlessTextures();
        return new ShaderPipelineManager.CompileRequestContext(
                compileSnapshot,
                resolvedProfile,
                backendPort.deviceHandle(),
                gpuBridge::bindlessLayoutHandle,
                subgroupControl,
                bindlessTextures,
                lastMinSubgroupSize,
                lastMaxSubgroupSize);
    }

    private void ensureSolvedMicroThresholdsCached(int viewportWidth, int viewportHeight) {
        HardwareSnapshot hw = lastHardwareSnapshot;
        if (viewportWidth == cachedSolvedViewportWidth
                && viewportHeight == cachedSolvedViewportHeight
                && hw == cachedSolvedHardware) {
            return;
        }
        int[] solved = solveActiveMicroThresholds(viewportWidth, viewportHeight);
        cachedSolvedViewportWidth = viewportWidth;
        cachedSolvedViewportHeight = viewportHeight;
        cachedSolvedHardware = hw;
        cachedSolvedMicroMaxPixels = solved[0];
        cachedSolvedMicroCutoutMaxPixels = solved[1];
    }

    private int[] solveActiveMicroThresholds(int viewportWidth, int viewportHeight) {
        HardwareSnapshot hw = lastHardwareSnapshot;
        if (hw == null || hw == HardwareSnapshot.UNKNOWN) {
            return new int[] { 16, 8 };
        }
        return AdaptiveParameterSolver.solveMicroThresholds(
                hw.architectureTier(),
                hw.vendorId(),
                hw.gpuName(),
                hw.computeUnits(),
                viewportWidth,
                viewportHeight);
    }

    private HardwareSnapshot resolveSnapshotForViewport(
            HardwareSnapshot baseHw, int viewportWidth, int viewportHeight) {
        if (baseHw == null || baseHw == HardwareSnapshot.UNKNOWN || viewportWidth <= 0 || viewportHeight <= 0) {
            return baseHw != null ? baseHw : HardwareSnapshot.UNKNOWN;
        }
        int[] micro = solveActiveMicroThresholds(viewportWidth, viewportHeight);
        int activeChunk = solveActiveHeavyTileChunkQuads(viewportWidth, viewportHeight);
        if (baseHw.microMaxPixels() == micro[0]
                && baseHw.microCutoutMaxPixels() == micro[1]
                && baseHw.heavyTileChunkQuads() == activeChunk) {
            return baseHw;
        }
        return new HardwareSnapshot(
                baseHw.gpuName(),
                baseHw.vendorId(),
                baseHw.architectureTier(),
                baseHw.vulkanApiVersion(),
                baseHw.computeUnits(),
                baseHw.subgroupSize(),
                baseHw.maxSharedMemoryBytes(),
                baseHw.dedicatedVramBytes(),
                baseHw.shaderBufferInt64Atomics(),
                baseHw.shaderSharedInt64Atomics(),
                baseHw.bindlessTextures(),
                baseHw.subgroupSizeControl(),
                micro[0],
                micro[1],
                activeChunk,
                baseHw.rasterBatchSize(),
                baseHw.translucentBatchSize());
    }

    private void recordFailure(Throwable error) {
        shaderManager.recordFailure(error, controller::onFrameThrowable);
    }

    private double sampleWallIntervalMs(long nowNanos) {
        if (lastFrameNanos < 0L) {
            lastFrameNanos = nowNanos;
            return 0.0;
        }
        double intervalMs = (nowNanos - lastFrameNanos) / 1_000_000.0;
        lastFrameNanos = nowNanos;
        if (!Double.isFinite(intervalMs) || intervalMs <= 0.0 || intervalMs > MAX_FRAME_INTERVAL_MS) {
            return 0.0;
        }
        return intervalMs;
    }

    private void publishTelemetry(
            DebugViewMode mode,
            double frameIntervalMs,
            double cpuMs,
            int viewportWidth,
            int viewportHeight) {
        if (!DiagnosticsSpi.isAgentAttached()) {
            return;
        }
        VoxelCGpuTelemetry tel = gpuBridge.telemetry();
        FrameTelemetryRecord record = buildTelemetryRecord(
                mode,
                frameIntervalMs,
                cpuMs,
                viewportWidth,
                viewportHeight,
                residentSections,
                tel.stagingUploadBytes(),
                tel.pcieCopyCount(),
                tel.pcieReadbackCopyCount(),
                tel.pcieReadbackBytes());
        DiagnosticsSpi.telemetrySink().recordFrame(record);
    }

    /**
     * Assembles the {@link FrameTelemetryRecord} published for one frame.
     *
     * <p>Kept separate from {@link #publishTelemetry} so the mapping — in particular that
     * {@code activeSectionSlotBound} reflects the slots actually dispatched rather than duplicating
     * {@code residentSections}, and that PCIe counters are forwarded verbatim — is verifiable
     * without a live Vulkan device.
     *
     * @param mode                   active view mode
     * @param frameIntervalMs        wall-clock frame interval in milliseconds
     * @param cpuMs                  CPU frame time in milliseconds
     * @param viewportWidth          viewport width in pixels
     * @param viewportHeight         viewport height in pixels
     * @param residentSectionsValue  arena resident section count
     * @param stagingUploadBytes     PCIe upload bytes staged this frame
     * @param pcieCopyCount          host-to-device copy/update submissions this frame
     * @param pcieReadbackCopyCount  device-to-host readback copy submissions this frame
     * @param pcieReadbackBytes      bytes read back host-side this frame
     * @return immutable telemetry record
     */
    FrameTelemetryRecord buildTelemetryRecord(
            DebugViewMode mode,
            double frameIntervalMs,
            double cpuMs,
            int viewportWidth,
            int viewportHeight,
            int residentSectionsValue,
            long stagingUploadBytes,
            int pcieCopyCount,
            int pcieReadbackCopyCount,
            long pcieReadbackBytes) {
        VoxelCGpuTelemetry tel = gpuBridge.telemetry();
        HardwareSnapshot liveHw = resolveSnapshotForViewport(lastHardwareSnapshot, viewportWidth, viewportHeight);
        // activeSectionSlotBound must reflect the slots actually dispatched to quad_setup this frame,
        // never a duplicate of the arena's resident count (FR-5).
        int dispatchedSlotBound = mode.isEnabled()
                ? gpuBridge.lastDispatchedSectionSlots()
                : residentSectionsValue;
        return new FrameTelemetryRecord(
                frameIndex,
                mode,
                frameIntervalMs,
                Double.isFinite(cpuMs) ? cpuMs : 0.0,
                tel.measuredPassesMask(),
                tel.passTimingsMs(),
                tel.diagnosticCountersArray(),
                tel.gpuTotalMs(),
                tel.gpuSpanMs(),
                Math.max(0, viewportWidth),
                Math.max(0, viewportHeight),
                residentSectionsValue,
                dispatchedSlotBound,
                stagingUploadBytes,
                pcieCopyCount,
                pcieReadbackCopyCount,
                pcieReadbackBytes,
                tel.rasterCountersAvailable(),
                liveHw
        );
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            wasVanillaCompileShortCircuited = false;
            SectionCompileHooks.setVanillaCompileShortCircuited(false);
            SectionCompileHooks.clearKnownNonEmptySections();
            Stream2FeatureCapture.reset();
            SectionCompileHooks.setCompileListener(null);
            gpuBridge.close();
            shaderManager.close();
            terrainCoordinator.close();
            LOGGER.info("VoxelC live renderer closed cleanly.");
        }
    }
}
