package dev.voxelc.adapter.render;

import dev.voxelc.adapter.backend.vulkan.RenderpearlVulkanBackendPort;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.VirtualShaderOverlay;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;
import dev.voxelc.compiler.cache.GlslPostProcessor;
import dev.voxelc.compiler.cache.ShaderArtifactCache;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceProber;
import dev.voxelc.core.shader.ShaderPackHotReloadBridge;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.runtime.ComputePipelineCompilePlan;
import dev.voxelc.core.vulkan.runtime.SpecializationConstants;
import dev.voxelc.core.vulkan.runtime.VulkanComputePipelineSet;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.lwjgl.vulkan.VkDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns VoxelC's shader compilation, disk artifact caching, asynchronous hot-reload state machine,
 * and background compute pipeline pre-building.
 */
public final class ShaderPipelineManager implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger("VoxelC-ShaderPipeline");

    /** Live pipeline compilation / readiness state. */
    public enum PipelineState {
        UNINITIALIZED,
        COMPILING_SHADERS,
        READY,
        FALLBACK_ERROR
    }

    /** Snapshot of device/hardware parameters needed during a single compile or pre-build pass. */
    record CompileRequestContext(
            HardwareSnapshot hardwareSnapshot,
            BackendProfile backendProfile,
            long deviceHandle,
            LongSupplier bindlessLayoutSupplier,
            boolean subgroupControl,
            boolean bindlessTextures,
            int minSubgroupSize,
            int maxSubgroupSize) {}

    private final Supplier<ShaderCompilerBackend> compilerFactory;
    private final LongSupplier nanoTimeSupplier;
    private final ShaderArtifactCache artifactCache;
    private final ShaderPackHotReloadBridge<CompiledPipelineBundle> hotReloadBridge;
    private final ShaderHotReloadTracker reloadTracker = new ShaderHotReloadTracker();

    private volatile PipelineState pipelineState = PipelineState.UNINITIALIZED;
    private volatile String lastError = "";
    private volatile boolean pendingShaderReload;
    private volatile boolean reloadInFlight;
    private volatile boolean reloadWasSeamless;
    private volatile String pipelineCacheKey;
    private final AtomicInteger shaderRecompileCount = new AtomicInteger();
    private final AtomicInteger reloadAttemptCount = new AtomicInteger();
    private volatile boolean closed;

    public ShaderPipelineManager(
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier,
            ShaderArtifactCache artifactCache) {
        this.compilerFactory = Objects.requireNonNull(compilerFactory, "compilerFactory");
        this.nanoTimeSupplier = Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier");
        this.artifactCache = artifactCache;
        this.hotReloadBridge =
                new ShaderPackHotReloadBridge<>(
                        CompiledPipelineBundle.EMPTY, () -> CompiledPipelineBundle.EMPTY);
    }

    /**
     * Builds an on-disk shader artifact cache under {@code <gameDirectory>/.voxelc-cache/}.
     * Degrades to {@code null} (uncached) if the directory cannot be created.
     */
    public static ShaderArtifactCache openArtifactCache(Path gameDirectory) {
        if (gameDirectory == null) {
            return null;
        }
        try {
            return ShaderArtifactCache.underGameDirectory(gameDirectory);
        } catch (IOException ex) {
            LOGGER.warn(
                    "VoxelC cannot create the shader cache under {}; compiling without it.",
                    gameDirectory,
                    ex);
            return null;
        }
    }

    public static Supplier<ShaderCompilerBackend> diskCachingCompilerFactory(
            ShaderArtifactCache cache) {
        return () ->
                new RefuxSlangBackend(
                        ShaderPipelineManager.class.getClassLoader(),
                        "assets/voxelc/shaders/",
                        cache,
                        "");
    }

    static Map<String, String> buildComputeCompileMacros(
            HardwareSnapshot hw, boolean enableCutoutAlphaMask) {
        return ComputePipelineCompilePlan.buildComputeMacros(hw);
    }

    static CompiledPipelineBundle compileAllShaders(
            Supplier<ShaderCompilerBackend> compilerFactory, LongSupplier nanoTimeSupplier) {
        return compileAllShaders(compilerFactory, nanoTimeSupplier, HardwareSnapshot.UNKNOWN, true);
    }

    static CompiledPipelineBundle compileAllShaders(
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier,
            HardwareSnapshot hardwareSnapshot,
            boolean enableCutoutAlphaMask) {
        return compileAllShaders(
                compilerFactory,
                nanoTimeSupplier,
                hardwareSnapshot,
                enableCutoutAlphaMask,
                false,
                false);
    }

    static CompiledPipelineBundle compileAllShaders(
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier,
            HardwareSnapshot hardwareSnapshot,
            boolean enableCutoutAlphaMask,
            boolean useSamplerFilterMinmax,
            boolean useFastHalf) {
        BackendProfile fallbackProfile =
                (useSamplerFilterMinmax && useFastHalf)
                        ? BackendProfile.IMR_SSBO_MODERN_FP16
                        : (useSamplerFilterMinmax
                                ? BackendProfile.IMR_SSBO_MINMAX
                                : BackendProfile.BASELINE_SSBO);
        HardwareSnapshot effectiveHw =
                (useSamplerFilterMinmax
                                && hardwareSnapshot != null
                                && !hardwareSnapshot.samplerFilterMinmax())
                        ? new HardwareSnapshot(
                                hardwareSnapshot.gpuName(),
                                hardwareSnapshot.vendorId(),
                                hardwareSnapshot.architectureTier(),
                                hardwareSnapshot.vulkanApiVersion(),
                                hardwareSnapshot.computeUnits(),
                                hardwareSnapshot.subgroupSize(),
                                hardwareSnapshot.maxSharedMemoryBytes(),
                                hardwareSnapshot.dedicatedVramBytes(),
                                hardwareSnapshot.shaderBufferInt64Atomics(),
                                hardwareSnapshot.shaderSharedInt64Atomics(),
                                hardwareSnapshot.bindlessTextures(),
                                hardwareSnapshot.subgroupSizeControl(),
                                true,
                                hardwareSnapshot.hasPackedDp4a(),
                                hardwareSnapshot.microMaxPixels(),
                                hardwareSnapshot.microCutoutMaxPixels(),
                                hardwareSnapshot.heavyTileChunkQuads(),
                                hardwareSnapshot.rasterBatchSize(),
                                hardwareSnapshot.translucentBatchSize())
                        : hardwareSnapshot;
        return compileAllShaders(
                compilerFactory,
                nanoTimeSupplier,
                effectiveHw,
                enableCutoutAlphaMask,
                fallbackProfile);
    }

    static CompiledPipelineBundle compileAllShaders(
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier,
            HardwareSnapshot hardwareSnapshot,
            boolean enableCutoutAlphaMask,
            BackendProfile requestedProfile) {
        return compileAllShaders(
                compilerFactory,
                nanoTimeSupplier,
                hardwareSnapshot,
                enableCutoutAlphaMask,
                requestedProfile,
                false);
    }

    static CompiledPipelineBundle compileAllShaders(
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier,
            HardwareSnapshot hardwareSnapshot,
            boolean enableCutoutAlphaMask,
            BackendProfile requestedProfile,
            boolean enableTierATextures) {
        long startNanos = nanoTimeSupplier.getAsLong();
        ComputePipelineCompilePlan plan =
                ComputePipelineCompilePlan.resolve(
                                hardwareSnapshot,
                                requestedProfile,
                                enableCutoutAlphaMask,
                                false,
                                DiagnosticsSpi.isAgentAttached())
                        .withTierATextures(enableTierATextures);
        BackendProfile backendProfile = plan.backendProfile();
        Map<String, String> computeMacros = plan.computeMacros();
        VirtualShaderOverlay profileOverlay = plan.backendOverlay();
        SpecializationConstants specConstants = plan.specializationConstants();

        LOGGER.info(
                "VoxelC compiling {} compute passes (profile={}, macros={})",
                ComputePassId.values().length,
                backendProfile,
                new TreeMap<>(computeMacros));
        ShaderCompileOptions computeOptions =
                ShaderCompileOptions.spirv15(computeMacros, profileOverlay);

        EnumMap<ComputePassId, byte[]> spirvByPass = new EnumMap<>(ComputePassId.class);
        try (ShaderCompilerBackend compiler =
                Objects.requireNonNull(compilerFactory.get(), "compilerFactory returned null")) {
            compiler.invalidateSourceCaches();
            List<CompileRequest> requests = new ArrayList<>();
            List<ComputePassId> order = new ArrayList<>();
            for (ComputePassId pass : ComputePassId.values()) {
                String path = pass.shaderPath();
                String moduleName =
                        path.endsWith(".slang")
                                ? path.substring(0, path.length() - ".slang".length())
                                : path;
                ShaderCompileOptions passOptions =
                        pass.compileMacros().isEmpty()
                                ? computeOptions
                                : ShaderCompileOptions.spirv15(
                                        plan.macrosForPass(pass), profileOverlay);
                requests.add(CompileRequest.classpath(moduleName, pass.entryPoint(), passOptions));
                order.add(pass);
            }
            List<CompiledArtifact> compiledBatch = compiler.compileBatch(requests);
            for (int i = 0; i < order.size(); i++) {
                spirvByPass.put(order.get(i), compiledBatch.get(i).bytecode());
            }

            String resolveVert =
                    GlslPostProcessor.stripResolveSamplerSuffixes(
                            compiler.compile(
                                            CompileRequest.classpath(
                                                    "resolve",
                                                    "vertexMain",
                                                    ShaderCompileOptions.glsl460(Map.of())))
                                    .asUtf8Text());
            String resolveFragNoDepth =
                    GlslPostProcessor.stripResolveSamplerSuffixes(
                            compiler.compile(
                                            CompileRequest.classpath(
                                                    "resolve",
                                                    "fragmentMain",
                                                    ShaderCompileOptions.glsl460(Map.of())))
                                    .asUtf8Text());
            String resolveFragDepth =
                    GlslPostProcessor.stripResolveSamplerSuffixes(
                            compiler.compile(
                                            CompileRequest.classpath(
                                                    "resolve",
                                                    "fragmentMain",
                                                    ShaderCompileOptions.glsl460(
                                                            Map.of("VOXELC_WRITE_DEPTH", "1"))))
                                    .asUtf8Text());
            String resolveFragDiff =
                    GlslPostProcessor.stripResolveSamplerSuffixes(
                            compiler.compile(
                                            CompileRequest.classpath(
                                                    "resolve",
                                                    "fragmentMain",
                                                    ShaderCompileOptions.glsl460(
                                                            Map.of("VOXELC_DIFF_COMPARE", "1"))))
                                    .asUtf8Text());

            long elapsedMs = Math.max(0L, (nanoTimeSupplier.getAsLong() - startNanos) / 1_000_000L);
            return new CompiledPipelineBundle(
                    spirvByPass,
                    resolveVert,
                    resolveFragNoDepth,
                    resolveFragDepth,
                    resolveFragDiff,
                    elapsedMs,
                    backendProfile,
                    specConstants,
                    plan.toApiConfig(),
                    null);
        }
    }

    /**
     * Clamps {@link dev.voxelc.core.hardware.CapabilityEvaluator#resolveProfile} output to
     * SSBO-backed profiles until {@code ViewportResourceSet} allocates an {@code R64_UINT} storage
     * image visibility buffer.
     */
    static BackendProfile clampToSupportedLiveProfile(BackendProfile requested) {
        return ComputePipelineCompilePlan.clampProfile(requested, true);
    }

    CompletableFuture<Void> triggerAsyncShaderCompile(
            Supplier<CompileRequestContext> contextSupplier) {
        if (closed) {
            return CompletableFuture.completedFuture(null);
        }
        boolean keepReadyDuringReload =
                pipelineState == PipelineState.READY && activeBundle().isCompiled();
        if (keepReadyDuringReload) {
            reloadAttemptCount.incrementAndGet();
        } else {
            pipelineState = PipelineState.COMPILING_SHADERS;
        }
        reloadWasSeamless = keepReadyDuringReload;
        reloadInFlight = true;
        reloadTracker.onCompileStarted();
        LOGGER.info(
                "VoxelC starting async Slang shader compilation ({} compute passes + resolve.slang, seamless={}).",
                ComputePassId.PASS_COUNT,
                keepReadyDuringReload);

        return hotReloadBridge.requestReload(
                () -> compileAndPrebuild(contextSupplier.get()), keepReadyDuringReload);
    }

    public boolean queueShaderReload() {
        if (closed) {
            return false;
        }
        pendingShaderReload = true;
        LOGGER.info("VoxelC queued asynchronous shader reload for next active frame.");
        return true;
    }

    /**
     * Queues a live {@code .slang} hot-reload (after validating {@code precheck}) and returns a
     * future completing strictly after {@link GpuRenderSession} swaps {@code
     * VulkanComputePipelineSet} and publishes refreshed {@code /api/shader-isa} reports (or
     * immediately on fast-fail / compile error).
     *
     * @param precheck current client world/screen/viewport readiness snapshot
     * @return future resolving to {@link ShaderReloadOutcome}
     */
    public CompletableFuture<ShaderReloadOutcome> reloadShadersAndAwait(
            ShaderReloadPrecheck precheck) {
        Objects.requireNonNull(precheck, "precheck");
        if (closed) {
            return CompletableFuture.completedFuture(
                    new ShaderReloadOutcome(
                            false,
                            shaderRecompileCount.get(),
                            reloadAttemptCount.get(),
                            0L,
                            "ShaderPipelineManager is closed",
                            0));
        }
        String blockingReason = precheck.blockingReason();
        if (blockingReason != null) {
            return CompletableFuture.completedFuture(
                    new ShaderReloadOutcome(
                            false,
                            shaderRecompileCount.get(),
                            reloadAttemptCount.get(),
                            0L,
                            blockingReason,
                            0));
        }
        CompletableFuture<ShaderReloadOutcome> future = reloadTracker.enqueueAwaiter();
        queueShaderReload();
        return future;
    }

    /**
     * Invoked by {@link GpuRenderSession#ensureReady} on the render thread once the newly compiled
     * {@link CompiledPipelineBundle} has swapped its {@code VulkanComputePipelineSet} and published
     * ISA reports.
     *
     * @param bundle newly active compiled bundle
     * @param refreshedIsaPassCount number of compute passes whose ISA reports were refreshed
     */
    public void notifyGpuPipelineSwapped(CompiledPipelineBundle bundle, int refreshedIsaPassCount) {
        reloadTracker.onGpuPipelineSwapped(
                bundle,
                refreshedIsaPassCount,
                shaderRecompileCount::incrementAndGet,
                shaderRecompileCount.get(),
                reloadAttemptCount.get());
    }

    boolean consumePendingShaderReload() {
        if (!pendingShaderReload) {
            return false;
        }
        pendingShaderReload = false;
        return true;
    }

    void pollCompletedShaderSwap(long frameIndex, Consumer<Throwable> fatalErrorSink) {
        boolean swapped =
                hotReloadBridge.pollRenderThread(
                        frameIndex, CompiledPipelineBundle::closeUnusedPrebuilt);
        if (!swapped) {
            if (reloadInFlight && !hotReloadBridge.reloadState().isReloading()) {
                reloadInFlight = false;
                reloadWasSeamless = false;
                String reason = hotReloadBridge.reloadState().lastError().orElse(null);
                if (reason != null) {
                    CompiledPipelineBundle active = activeBundle();
                    if (active.isCompiled()) {
                        lastError = reason;
                        pipelineState = PipelineState.READY;
                        LOGGER.warn(
                                "VoxelC shader hot-reload failed; keeping previous working pipelines: {}",
                                reason);
                    } else {
                        recordFailure(
                                new IllegalStateException(
                                        "Async Slang shader compilation failed: " + reason),
                                fatalErrorSink);
                    }
                    reloadTracker.onReloadFailed(
                            reason, shaderRecompileCount.get(), reloadAttemptCount.get());
                }
            }
            return;
        }
        boolean seamlessSwap = reloadWasSeamless;
        reloadInFlight = false;
        reloadWasSeamless = false;
        if (hotReloadBridge.isUsingFallback()) {
            String reason =
                    hotReloadBridge.lastFallbackReason().orElse("Shader compilation failed");
            CompiledPipelineBundle previous = activeBundle();
            if (previous.isCompiled()) {
                lastError = reason;
                pipelineState = PipelineState.READY;
                LOGGER.warn(
                        "VoxelC shader hot-reload failed; keeping previous working pipelines: {}",
                        reason);
                reloadTracker.onReloadFailed(
                        reason, shaderRecompileCount.get(), reloadAttemptCount.get());
                return;
            }
            recordFailure(
                    new IllegalStateException("Async Slang shader compilation failed: " + reason),
                    fatalErrorSink);
            reloadTracker.onReloadFailed(
                    reason, shaderRecompileCount.get(), reloadAttemptCount.get());
            return;
        }
        CompiledPipelineBundle active = activeBundle();
        if (active.isCompiled()) {
            pipelineState = PipelineState.READY;
            lastError = "";
            reloadTracker.onBundleSwappedPendingGpu(active, seamlessSwap);
            LOGGER.info(
                    "VoxelC shader pipeline READY ({} compute passes + 3 resolve GLSL variants compiled in {} ms).",
                    active.computeSpirv().size(),
                    active.compileElapsedMs());
        }
    }

    private CompiledPipelineBundle compileAndPrebuild(CompileRequestContext ctx) {
        CompiledPipelineBundle bundle =
                compileAllShaders(
                        compilerFactory,
                        nanoTimeSupplier,
                        ctx.hardwareSnapshot(),
                        true,
                        ctx.backendProfile(),
                        ctx.bindlessTextures());
        return prebuildComputePipelinesIfDeviceReady(bundle, ctx);
    }

    private CompiledPipelineBundle prebuildComputePipelinesIfDeviceReady(
            CompiledPipelineBundle bundle, CompileRequestContext ctx) {
        if (ctx.deviceHandle() == 0L) {
            return bundle;
        }
        VkDevice vkDevice = RenderpearlVulkanBackendPort.tryUnwrapVkDevice();
        if (vkDevice == null) {
            return bundle;
        }
        long bindlessLayout = ctx.bindlessLayoutSupplier().getAsLong();
        if (ctx.bindlessTextures() && bindlessLayout == 0L) {
            return bundle;
        }
        String cacheKey = resolvePipelineCacheKey(vkDevice);
        VulkanComputePipelineSet computeSet =
                new VulkanComputePipelineSet(
                        vkDevice,
                        bundle.computeSpirv(),
                        bindlessLayout,
                        ctx.subgroupControl(),
                        ctx.minSubgroupSize(),
                        ctx.maxSubgroupSize(),
                        artifactCache,
                        cacheKey,
                        bundle.specializationConstants());
        return bundle.withPrebuiltCompute(
                new CompiledPipelineBundle.PrebuiltComputeHolder(
                        computeSet,
                        bindlessLayout,
                        ctx.subgroupControl(),
                        ctx.minSubgroupSize(),
                        ctx.maxSubgroupSize()));
    }

    String resolvePipelineCacheKey(VkDevice vkDevice) {
        String existing = pipelineCacheKey;
        if (existing != null) {
            return existing;
        }
        if (vkDevice == null || vkDevice.getPhysicalDevice() == null) {
            return null;
        }
        String probed =
                VulkanPhysicalDeviceProber.probePipelineCacheIdentity(vkDevice.getPhysicalDevice());
        pipelineCacheKey = probed;
        return probed;
    }

    ShaderArtifactCache artifactCache() {
        return artifactCache;
    }

    void recordFailure(Throwable error, Consumer<Throwable> fatalErrorSink) {
        String msg =
                error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName();
        pipelineState = PipelineState.FALLBACK_ERROR;
        lastError = msg;
        reloadTracker.onGpuSwapFailed(msg, shaderRecompileCount.get(), reloadAttemptCount.get());
        if (fatalErrorSink != null) {
            fatalErrorSink.accept(error);
        }
    }

    CompiledPipelineBundle activeBundle() {
        return hotReloadBridge.activePack().orElse(CompiledPipelineBundle.EMPTY);
    }

    ShaderPackHotReloadBridge<CompiledPipelineBundle> hotReloadBridge() {
        return hotReloadBridge;
    }

    PipelineState pipelineState() {
        return pipelineState;
    }

    /** Returns whether an asynchronous shader reload has been queued. */
    public boolean pendingShaderReload() {
        return pendingShaderReload;
    }

    void markReadyForTest() {
        this.pipelineState = PipelineState.READY;
    }

    int shaderRecompileCount() {
        return shaderRecompileCount.get();
    }

    int reloadAttemptCount() {
        return reloadAttemptCount.get();
    }

    /** Returns whether an asynchronous shader compilation or hot-reload is currently in flight. */
    public boolean isReloadInFlight() {
        return reloadInFlight;
    }

    String lastError() {
        return lastError;
    }

    void clearError() {
        this.lastError = "";
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            reloadTracker.closeAll(shaderRecompileCount.get(), reloadAttemptCount.get());
            hotReloadBridge.close(CompiledPipelineBundle::closeUnusedPrebuilt);
        }
    }
}
