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
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;
import dev.voxelc.compiler.cache.ShaderArtifactCache;
import dev.voxelc.core.shader.ShaderPackHotReloadBridge;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.runtime.SpecializationConstants;
import dev.voxelc.core.vulkan.runtime.VulkanComputePipelineSet;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.EnumMap;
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

    /** Live pipeline compilation / readiness state. */
    public enum PipelineState {
        UNINITIALIZED,
        COMPILING_SHADERS,
        READY,
        FALLBACK_ERROR
    }

    /** Holds an optional background-built {@link VulkanComputePipelineSet} until claimed by the render thread. */
    public static final class PrebuiltComputeHolder {
        private VulkanComputePipelineSet pipelines;
        private final long bindlessLayout;
        private final boolean subgroupSizeControlEnabled;
        private final int minSubgroupSize;
        private final int maxSubgroupSize;

        PrebuiltComputeHolder(
                VulkanComputePipelineSet pipelines,
                long bindlessLayout,
                boolean subgroupSizeControlEnabled,
                int minSubgroupSize,
                int maxSubgroupSize) {
            this.pipelines = pipelines;
            this.bindlessLayout = bindlessLayout;
            this.subgroupSizeControlEnabled = subgroupSizeControlEnabled;
            this.minSubgroupSize = minSubgroupSize;
            this.maxSubgroupSize = maxSubgroupSize;
        }

        synchronized VulkanComputePipelineSet takeIfMatches(
                long expectedBindlessLayout,
                boolean expectedSubgroupControl,
                int expectedMinSubgroup,
                int expectedMaxSubgroup) {
            if (pipelines == null) {
                return null;
            }
            if (bindlessLayout != expectedBindlessLayout
                    || subgroupSizeControlEnabled != expectedSubgroupControl
                    || minSubgroupSize != expectedMinSubgroup
                    || maxSubgroupSize != expectedMaxSubgroup) {
                return null;
            }
            VulkanComputePipelineSet claimed = pipelines;
            pipelines = null;
            return claimed;
        }

        synchronized void closeIfUnused() {
            if (pipelines != null) {
                pipelines.close();
                pipelines = null;
            }
        }
    }

    /**
     * Immutable bundle of all compiled VoxelC shaders produced by {@link SlangShaderCompiler}.
     *
     * @param computeSpirv           SPIR-V 1.5 bytecode for all 11 {@link ComputePassId} passes
     * @param resolveVertGlsl        GLSL 460 fullscreen resolve vertex shader
     * @param resolveFragNoDepthGlsl GLSL 460 debug resolve fragment shader (no depth write)
     * @param resolveFragDepthGlsl   GLSL 460 shaded resolve fragment shader ({@code VOXELC_WRITE_DEPTH})
     * @param resolveFragDiffGlsl    GLSL 460 vanilla-diff resolve fragment shader
     * @param compileElapsedMs       total compilation wall time in milliseconds
     * @param prebuiltCompute        optional background-built Vulkan compute pipelines
     */
    public record CompiledPipelineBundle(
            EnumMap<ComputePassId, byte[]> computeSpirv,
            String resolveVertGlsl,
            String resolveFragNoDepthGlsl,
            String resolveFragDepthGlsl,
            String resolveFragDiffGlsl,
            long compileElapsedMs,
            BackendProfile backendProfile,
            SpecializationConstants specializationConstants,
            PrebuiltComputeHolder prebuiltCompute
    ) {
        public CompiledPipelineBundle {
            backendProfile = backendProfile != null ? backendProfile : BackendProfile.BASELINE_SSBO;
            specializationConstants = specializationConstants != null
                    ? specializationConstants
                    : SpecializationConstants.DEFAULT;
        }

        public CompiledPipelineBundle(
                EnumMap<ComputePassId, byte[]> computeSpirv,
                String resolveVertGlsl,
                String resolveFragNoDepthGlsl,
                String resolveFragDepthGlsl,
                String resolveFragDiffGlsl,
                long compileElapsedMs,
                PrebuiltComputeHolder prebuiltCompute
        ) {
            this(computeSpirv, resolveVertGlsl, resolveFragNoDepthGlsl,
                    resolveFragDepthGlsl, resolveFragDiffGlsl, compileElapsedMs,
                    BackendProfile.BASELINE_SSBO, SpecializationConstants.DEFAULT, prebuiltCompute);
        }

        public CompiledPipelineBundle(
                EnumMap<ComputePassId, byte[]> computeSpirv,
                String resolveVertGlsl,
                String resolveFragNoDepthGlsl,
                String resolveFragDepthGlsl,
                String resolveFragDiffGlsl,
                long compileElapsedMs
        ) {
            this(computeSpirv, resolveVertGlsl, resolveFragNoDepthGlsl,
                    resolveFragDepthGlsl, resolveFragDiffGlsl, compileElapsedMs,
                    BackendProfile.BASELINE_SSBO, SpecializationConstants.DEFAULT, null);
        }

        public CompiledPipelineBundle(
                EnumMap<ComputePassId, byte[]> computeSpirv,
                String resolveVertGlsl,
                String resolveFragNoDepthGlsl,
                String resolveFragDepthGlsl,
                long compileElapsedMs
        ) {
            this(computeSpirv, resolveVertGlsl, resolveFragNoDepthGlsl, resolveFragDepthGlsl, "",
                    compileElapsedMs, BackendProfile.BASELINE_SSBO, SpecializationConstants.DEFAULT, null);
        }

        public static final CompiledPipelineBundle EMPTY = new CompiledPipelineBundle(
                new EnumMap<>(ComputePassId.class), "", "", "", "", 0L,
                BackendProfile.BASELINE_SSBO, SpecializationConstants.DEFAULT, null);

        public boolean isCompiled() {
            return computeSpirv.size() == ComputePassId.PASS_COUNT
                    && !resolveVertGlsl.isEmpty()
                    && !resolveFragNoDepthGlsl.isEmpty()
                    && !resolveFragDepthGlsl.isEmpty();
        }

        CompiledPipelineBundle withPrebuiltCompute(PrebuiltComputeHolder holder) {
            return new CompiledPipelineBundle(
                    computeSpirv, resolveVertGlsl, resolveFragNoDepthGlsl,
                    resolveFragDepthGlsl, resolveFragDiffGlsl, compileElapsedMs,
                    backendProfile, specializationConstants, holder);
        }

        VulkanComputePipelineSet takePrebuiltCompute(
                long bindlessLayout, boolean subgroupControl, int minSubgroup, int maxSubgroup) {
            return prebuiltCompute != null
                    ? prebuiltCompute.takeIfMatches(bindlessLayout, subgroupControl, minSubgroup, maxSubgroup)
                    : null;
        }

        void closeUnusedPrebuilt() {
            if (prebuiltCompute != null) {
                prebuiltCompute.closeIfUnused();
            }
        }
    }

    private final VoxelCControlController controller;
    private final VulkanBackendPort backendPort;
    private final TerrainCoordinator terrainCoordinator;
    private final Supplier<ShaderCompilerBackend> compilerFactory;
    private final LongSupplier nanoTimeSupplier;
    private final ShaderPackHotReloadBridge<CompiledPipelineBundle> hotReloadBridge;
    private final VoxelCGpuBridge gpuBridge = new VoxelCGpuBridge();
    private final ShaderArtifactCache artifactCache;
    private final long startNanos;

    private final double[] emptyPassTimings = new double[FrameTelemetryRecord.PASS_COUNT];
    private final int[] emptyDiagCounters = new int[FrameTelemetryRecord.DIAGNOSTIC_COUNTER_COUNT];

    private volatile PipelineState pipelineState = PipelineState.UNINITIALIZED;
    private volatile String lastError = "";
    private volatile CapabilityEvaluator.CapabilityDecision lastCapabilityDecision;
    private volatile HardwareSnapshot lastHardwareSnapshot = HardwareSnapshot.UNKNOWN;
    private volatile int lastMinSubgroupSize = 32;
    private volatile int lastMaxSubgroupSize = 32;
    private volatile double lastFrameIntervalMs;
    private volatile double lastCpuTotalMs = Double.NaN;
    private volatile int residentSections;
    private volatile int allocatedQuadSlots;
    private volatile boolean pendingShaderReload;
    private volatile boolean reloadInFlight;
    private volatile String pipelineCacheKey;
    private volatile boolean initialTakeoverReady;
    private boolean wasVanillaCompileShortCircuited;
    private volatile boolean compiledWithSharedInt64Atomics;
    private volatile int shaderRecompileCount;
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
     * Builds a compiler factory backed by {@code <gameDirectory>/.voxelc-cache/}.
     *
     * <p>A cache directory that cannot be created degrades to an uncached compiler instead of
     * failing renderer construction: shader compilation working without a cache is strictly better
     * than not starting at all.
     *
     * @param gameDirectory Minecraft game directory
     * @return compiler factory, never {@code null}
     */
    static ShaderArtifactCache openArtifactCache(Path gameDirectory) {
        if (gameDirectory == null) {
            return null;
        }
        try {
            return ShaderArtifactCache.underGameDirectory(gameDirectory);
        } catch (IOException ex) {
            LOGGER.warn("VoxelC cannot create the shader cache under {}; compiling without it.",
                    gameDirectory, ex);
            return null;
        }
    }

    static Supplier<ShaderCompilerBackend> diskCachingCompilerFactory(ShaderArtifactCache cache) {
        return () -> new RefuxSlangBackend(
                VoxelCLiveRenderer.class.getClassLoader(),
                "assets/voxelc/shaders/",
                cache,
                "");
    }

    /**
     * Creates a live renderer using the default {@link RefuxSlangBackend} and {@link System#nanoTime()}.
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
                openArtifactCache(gameDirectory), System::nanoTime);
    }

    private VoxelCLiveRenderer(
            VoxelCControlController controller,
            VulkanBackendPort backendPort,
            TerrainCoordinator terrainCoordinator,
            ShaderArtifactCache artifactCache,
            LongSupplier nanoTimeSupplier) {
        this(controller, backendPort, terrainCoordinator,
                diskCachingCompilerFactory(artifactCache), nanoTimeSupplier, artifactCache);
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
        this.compilerFactory = Objects.requireNonNull(compilerFactory, "compilerFactory");
        this.nanoTimeSupplier = Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier");
        this.artifactCache = artifactCache;
        this.startNanos = nanoTimeSupplier.getAsLong();
        this.hotReloadBridge = new ShaderPackHotReloadBridge<>(
                CompiledPipelineBundle.EMPTY, () -> CompiledPipelineBundle.EMPTY);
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

        pollCompletedShaderSwap();
        detectLevelSwitch();

        if (pendingShaderReload) {
            pendingShaderReload = false;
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
                    if (pipelineState == PipelineState.UNINITIALIZED) {
                        triggerAsyncShaderCompile();
                    } else if (lastCapabilityDecision != null
                            && lastCapabilityDecision.shaderSharedInt64Atomics() != compiledWithSharedInt64Atomics) {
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
        if (closed || pipelineState != PipelineState.UNINITIALIZED || !backendPort.isVulkanBackendActive()) {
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
        if (closed || pipelineState != PipelineState.UNINITIALIZED) {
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
        boolean keepReadyDuringReload = pipelineState == PipelineState.READY
                && hotReloadBridge.activePack().orElse(CompiledPipelineBundle.EMPTY).isCompiled();
        if (keepReadyDuringReload) {
            // Only a recompile while a working pipeline already exists counts; the initial
            // build and the title-screen pre-warm do not.
            shaderRecompileCount++;
        } else {
            pipelineState = PipelineState.COMPILING_SHADERS;
        }
        compiledWithSharedInt64Atomics = useSharedInt64;
        reloadInFlight = true;
        LOGGER.info(
                "VoxelC starting async Slang shader compilation ({} compute passes + resolve.slang, USE_SHARED_INT64_ATOMICS={}, seamless={}).",
                ComputePassId.PASS_COUNT,
                useSharedInt64 ? 1 : 0,
                keepReadyDuringReload
        );

        return hotReloadBridge.requestReload(() -> compileAllShaders(useSharedInt64), keepReadyDuringReload);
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
        return shaderRecompileCount;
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
        pendingShaderReload = false;
        boolean useSharedInt64 = lastCapabilityDecision != null
                && lastCapabilityDecision.shaderSharedInt64Atomics();
        compiledWithSharedInt64Atomics = useSharedInt64;
        boolean keepReady = pipelineState == PipelineState.READY
                && hotReloadBridge.activePack().orElse(CompiledPipelineBundle.EMPTY).isCompiled();
        try {
            if (!keepReady) {
                pipelineState = PipelineState.COMPILING_SHADERS;
            }
            CompiledPipelineBundle bundle = compileAllShaders(useSharedInt64);
            hotReloadBridge.installSync(bundle, frameIndex, CompiledPipelineBundle::closeUnusedPrebuilt);
            LOGGER.info(
                    "VoxelC immediate shader reload succeeded ({} compute passes + 3 resolve variants in {} ms).",
                    bundle.computeSpirv().size(),
                    bundle.compileElapsedMs()
            );
            pipelineState = PipelineState.READY;
            lastError = "";
            return true;
        } catch (Throwable t) {
            if (keepReady) {
                lastError = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                LOGGER.warn("VoxelC immediate shader reload failed; keeping previous working pipelines: {}", lastError);
            } else {
                recordFailure(t);
            }
            return false;
        }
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
        pendingShaderReload = true;
        LOGGER.info("VoxelC queued asynchronous shader reload for next active frame.");
        return true;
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
        String effectiveError = !lastError.isBlank() ? lastError : controller.failureReason();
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
                pipelineState.name(),
                effectiveError
        );
    }

    /** @return current pipeline compilation/readiness state. */
    public PipelineState pipelineState() {
        return pipelineState;
    }

    /** @return last compilation or frame error message (empty if none). */
    public String lastError() {
        return lastError;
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
        return pipelineState == PipelineState.READY
                && residentSections > 0
                && initialTakeoverReady;
    }

    private void executeActiveFrameStep(DebugViewMode mode, int viewportWidth, int viewportHeight) {
        terrainCoordinator.beginFrame();
        if (pipelineState != PipelineState.READY) {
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

        VkDevice vkDevice = VoxelCGpuBridge.tryUnwrapVkDevice();
        VkCommandBuffer vkCmd = VoxelCGpuBridge.tryUnwrapCommandBuffer();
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

        CompiledPipelineBundle bundle = hotReloadBridge.activePack().orElse(CompiledPipelineBundle.EMPTY);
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
                artifactCache,
                resolvePipelineCacheKey(vkDevice));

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

    private void pollCompletedShaderSwap() {
        boolean swapped = hotReloadBridge.pollRenderThread(
                frameIndex, CompiledPipelineBundle::closeUnusedPrebuilt);
        if (!swapped) {
            if (reloadInFlight && !hotReloadBridge.reloadState().isReloading()) {
                reloadInFlight = false;
                String reason = hotReloadBridge.reloadState().lastError().orElse(null);
                if (reason != null) {
                    CompiledPipelineBundle active = hotReloadBridge.activePack().orElse(CompiledPipelineBundle.EMPTY);
                    if (active.isCompiled()) {
                        lastError = reason;
                        pipelineState = PipelineState.READY;
                        LOGGER.warn("VoxelC shader hot-reload failed; keeping previous working pipelines: {}", reason);
                    } else {
                        recordFailure(new IllegalStateException("Async Slang shader compilation failed: " + reason));
                    }
                }
            }
            return;
        }
        reloadInFlight = false;
        if (hotReloadBridge.isUsingFallback()) {
            String reason = hotReloadBridge.lastFallbackReason().orElse("Shader compilation failed");
            CompiledPipelineBundle previous = hotReloadBridge.activePack().orElse(CompiledPipelineBundle.EMPTY);
            if (previous.isCompiled()) {
                lastError = reason;
                pipelineState = PipelineState.READY;
                LOGGER.warn("VoxelC shader hot-reload failed; keeping previous working pipelines: {}", reason);
                return;
            }
            recordFailure(new IllegalStateException("Async Slang shader compilation failed: " + reason));
            return;
        }
        CompiledPipelineBundle active = hotReloadBridge.activePack().orElse(CompiledPipelineBundle.EMPTY);
        if (active.isCompiled()) {
            pipelineState = PipelineState.READY;
            lastError = "";
            LOGGER.info(
                    "VoxelC shader pipeline READY ({} compute passes + 3 resolve GLSL variants compiled in {} ms).",
                    active.computeSpirv().size(),
                    active.compileElapsedMs()
            );
        }
    }

    private CompiledPipelineBundle compileAllShaders(boolean useSharedInt64Atomics) {
        HardwareSnapshot compileSnapshot = resolveSnapshotForViewport(
                lastHardwareSnapshot, lastViewportWidth, lastViewportHeight);
        dev.voxelc.core.hardware.BackendProfile resolvedProfile = lastCapabilityDecision != null
                ? lastCapabilityDecision.backendProfile()
                : dev.voxelc.core.hardware.BackendProfile.BASELINE_SSBO;
        CompiledPipelineBundle bundle = VoxelCGpuBridge.compileAllShaders(
                compilerFactory,
                nanoTimeSupplier,
                compileSnapshot,
                useSharedInt64Atomics,
                true,
                resolvedProfile);
        return prebuildComputePipelinesIfDeviceReady(bundle);
    }

    private CompiledPipelineBundle prebuildComputePipelinesIfDeviceReady(CompiledPipelineBundle bundle) {
        if (backendPort.deviceHandle() == 0L) {
            return bundle;
        }
        VkDevice vkDevice = VoxelCGpuBridge.tryUnwrapVkDevice();
        if (vkDevice == null) {
            return bundle;
        }
        boolean subgroupControl = lastCapabilityDecision != null && lastCapabilityDecision.subgroupSizeControl();
        boolean bindlessTextures = lastCapabilityDecision != null && lastCapabilityDecision.bindlessTextures();
        long bindlessLayout = gpuBridge.bindlessLayoutHandle();
        if (bindlessTextures && bindlessLayout == 0L) {
            // Initial boot before gpuBridge.ensureReady creates set=1 layout; build lazily on first frame.
            return bundle;
        }
        String cacheKey = resolvePipelineCacheKey(vkDevice);
        VulkanComputePipelineSet computeSet = new VulkanComputePipelineSet(
                vkDevice,
                bundle.computeSpirv(),
                bindlessLayout,
                subgroupControl,
                lastMinSubgroupSize,
                lastMaxSubgroupSize,
                artifactCache,
                cacheKey,
                bundle.specializationConstants());
        return bundle.withPrebuiltCompute(new PrebuiltComputeHolder(
                computeSet, bindlessLayout, subgroupControl, lastMinSubgroupSize, lastMaxSubgroupSize));
    }

    private String resolvePipelineCacheKey(VkDevice vkDevice) {
        String existing = pipelineCacheKey;
        if (existing != null) {
            return existing;
        }
        if (vkDevice == null || vkDevice.getPhysicalDevice() == null) {
            return null;
        }
        String probed = VulkanPhysicalDeviceProber.probePipelineCacheIdentity(vkDevice.getPhysicalDevice());
        pipelineCacheKey = probed;
        return probed;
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
        String msg = error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName();
        pipelineState = PipelineState.FALLBACK_ERROR;
        lastError = msg;
        controller.onFrameThrowable(error);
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

    private static String stripSlangExtension(String path) {
        return path.endsWith(".slang") ? path.substring(0, path.length() - ".slang".length()) : path;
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
            hotReloadBridge.close(CompiledPipelineBundle::closeUnusedPrebuilt);
            terrainCoordinator.close();
            LOGGER.info("VoxelC live renderer closed cleanly.");
        }
    }
}
