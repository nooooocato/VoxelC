package dev.voxelc.adapter.render;

import dev.voxelc.adapter.backend.vulkan.RenderpearlVulkanBackendPort;
import dev.voxelc.adapter.config.MicroLodGsonLoader;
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
import dev.voxelc.core.hardware.BackendConfigGenerator;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceProber;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.lod.LodSlangTableGenerator;
import dev.voxelc.core.shader.ShaderPackHotReloadBridge;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.runtime.SpecializationConstants;
import dev.voxelc.core.vulkan.runtime.VulkanComputePipelineSet;
import org.lwjgl.vulkan.VkDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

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
            int maxSubgroupSize
    ) {
    }

    private final Supplier<ShaderCompilerBackend> compilerFactory;
    private final LongSupplier nanoTimeSupplier;
    private final ShaderArtifactCache artifactCache;
    private final ShaderPackHotReloadBridge<CompiledPipelineBundle> hotReloadBridge;

    private volatile PipelineState pipelineState = PipelineState.UNINITIALIZED;
    private volatile String lastError = "";
    private volatile boolean pendingShaderReload;
    private volatile boolean reloadInFlight;
    private volatile String pipelineCacheKey;
    private volatile boolean compiledWithSharedInt64Atomics;
    private volatile int shaderRecompileCount;
    private volatile boolean closed;

    ShaderPipelineManager(
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier,
            ShaderArtifactCache artifactCache) {
        this.compilerFactory = Objects.requireNonNull(compilerFactory, "compilerFactory");
        this.nanoTimeSupplier = Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier");
        this.artifactCache = artifactCache;
        this.hotReloadBridge = new ShaderPackHotReloadBridge<>(
                CompiledPipelineBundle.EMPTY, () -> CompiledPipelineBundle.EMPTY);
    }

    /**
     * Builds an on-disk shader artifact cache under {@code <gameDirectory>/.voxelc-cache/}.
     * Degrades to {@code null} (uncached) if the directory cannot be created.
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
                ShaderPipelineManager.class.getClassLoader(),
                "assets/voxelc/shaders/",
                cache,
                "");
    }

    static Map<String, String> buildComputeCompileMacros(
            HardwareSnapshot hw,
            boolean useSharedInt64Atomics,
            boolean enableCutoutAlphaMask
    ) {
        return buildComputeCompileMacros(hw, useSharedInt64Atomics, enableCutoutAlphaMask, false, false);
    }

    static Map<String, String> buildComputeCompileMacros(
            HardwareSnapshot hw,
            boolean useSharedInt64Atomics,
            boolean enableCutoutAlphaMask,
            boolean useSamplerFilterMinmax,
            boolean useFastHalf
    ) {
        HardwareSnapshot resolved = hw != null ? hw : HardwareSnapshot.UNKNOWN;
        int heavyTileChunkQuads = resolved.heavyTileChunkQuads() > 0 ? resolved.heavyTileChunkQuads() : 256;
        int cutoutCompactCap = heavyTileChunkQuads > 256 ? 512 : 256;
        // Tier C thresholds travel in FrameUniforms.tuningParams; Tier B constants travel via
        // VkSpecializationInfo, so neither invalidates the SPIR-V disk cache.
        return Map.of(
                "RASTER_BATCH_SIZE", Integer.toString(resolved.rasterBatchSize() > 0 ? resolved.rasterBatchSize() : 8),
                "TRANSLUCENT_BATCH_SIZE", Integer.toString(resolved.translucentBatchSize() > 0 ? resolved.translucentBatchSize() : 4),
                "CUTOUT_COMPACT_CAP", Integer.toString(cutoutCompactCap),
                "USE_SHARED_INT64_ATOMICS", useSharedInt64Atomics ? "1" : "0"
        );
    }

    static CompiledPipelineBundle compileAllShaders(
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier,
            boolean useSharedInt64Atomics) {
        return compileAllShaders(
                compilerFactory, nanoTimeSupplier, HardwareSnapshot.UNKNOWN, useSharedInt64Atomics, true);
    }

    static CompiledPipelineBundle compileAllShaders(
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier,
            HardwareSnapshot hardwareSnapshot,
            boolean useSharedInt64Atomics,
            boolean enableCutoutAlphaMask) {
        return compileAllShaders(
                compilerFactory, nanoTimeSupplier, hardwareSnapshot,
                useSharedInt64Atomics, enableCutoutAlphaMask, false, false);
    }

    static CompiledPipelineBundle compileAllShaders(
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier,
            HardwareSnapshot hardwareSnapshot,
            boolean useSharedInt64Atomics,
            boolean enableCutoutAlphaMask,
            boolean useSamplerFilterMinmax,
            boolean useFastHalf) {
        BackendProfile fallbackProfile = useFastHalf
                ? BackendProfile.TBDR_LOW_BANDWIDTH
                : (useSamplerFilterMinmax ? BackendProfile.IMR_SSBO_MINMAX : BackendProfile.BASELINE_SSBO);
        return compileAllShaders(
                compilerFactory, nanoTimeSupplier, hardwareSnapshot,
                useSharedInt64Atomics, enableCutoutAlphaMask, fallbackProfile);
    }

    static CompiledPipelineBundle compileAllShaders(
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier,
            HardwareSnapshot hardwareSnapshot,
            boolean useSharedInt64Atomics,
            boolean enableCutoutAlphaMask,
            BackendProfile requestedProfile) {
        return compileAllShaders(
                compilerFactory,
                nanoTimeSupplier,
                hardwareSnapshot,
                useSharedInt64Atomics,
                enableCutoutAlphaMask,
                requestedProfile,
                MicroLodGsonLoader.shared().activeTable());
    }

    static CompiledPipelineBundle compileAllShaders(
            Supplier<ShaderCompilerBackend> compilerFactory,
            LongSupplier nanoTimeSupplier,
            HardwareSnapshot hardwareSnapshot,
            boolean useSharedInt64Atomics,
            boolean enableCutoutAlphaMask,
            BackendProfile requestedProfile,
            CompiledLodTable lodTable) {
        long startNanos = nanoTimeSupplier.getAsLong();
        BackendProfile backendProfile = clampToSupportedLiveProfile(requestedProfile);
        Map<String, String> computeMacros = buildComputeCompileMacros(
                hardwareSnapshot,
                useSharedInt64Atomics,
                enableCutoutAlphaMask,
                backendProfile.usesSamplerFilterMinmax(),
                backendProfile.usesFastHalf());
        CompiledLodTable effectiveLodTable = lodTable != null
                ? lodTable
                : MicroLodGsonLoader.shared().activeTable();
        VirtualShaderOverlay profileOverlay = BackendConfigGenerator.generateOverlay(backendProfile)
                .merge(LodSlangTableGenerator.generateOverlay(effectiveLodTable));
        SpecializationConstants specConstants = SpecializationConstants.from(
                hardwareSnapshot, enableCutoutAlphaMask, false, DiagnosticsSpi.isAgentAttached());

        LOGGER.info("VoxelC compiling {} compute passes (profile={}, macros={})",
                ComputePassId.values().length, backendProfile, new TreeMap<>(computeMacros));
        ShaderCompileOptions computeOptions = ShaderCompileOptions.spirv15(computeMacros, profileOverlay);

        EnumMap<ComputePassId, byte[]> spirvByPass = new EnumMap<>(ComputePassId.class);
        try (ShaderCompilerBackend compiler = Objects.requireNonNull(
                compilerFactory.get(), "compilerFactory returned null")) {
            List<CompileRequest> requests = new ArrayList<>();
            List<ComputePassId> order = new ArrayList<>();
            for (ComputePassId pass : ComputePassId.values()) {
                String path = pass.shaderPath();
                String moduleName = path.endsWith(".slang")
                        ? path.substring(0, path.length() - ".slang".length())
                        : path;
                ShaderCompileOptions passOptions = computeOptions;
                if (!pass.compileMacros().isEmpty()) {
                    Map<String, String> merged = new HashMap<>(computeMacros);
                    merged.putAll(pass.compileMacros());
                    passOptions = ShaderCompileOptions.spirv15(merged, profileOverlay);
                }
                requests.add(CompileRequest.classpath(moduleName, pass.entryPoint(), passOptions));
                order.add(pass);
            }
            List<CompiledArtifact> compiledBatch = compiler.compileBatch(requests);
            for (int i = 0; i < order.size(); i++) {
                spirvByPass.put(order.get(i), compiledBatch.get(i).bytecode());
            }

            String resolveVert = GlslPostProcessor.stripResolveSamplerSuffixes(
                    compiler.compile(CompileRequest.classpath(
                            "resolve", "vertexMain", ShaderCompileOptions.glsl460(Map.of())))
                            .asUtf8Text());
            String resolveFragNoDepth = GlslPostProcessor.stripResolveSamplerSuffixes(
                    compiler.compile(CompileRequest.classpath(
                            "resolve", "fragmentMain", ShaderCompileOptions.glsl460(Map.of())))
                            .asUtf8Text());
            String resolveFragDepth = GlslPostProcessor.stripResolveSamplerSuffixes(
                    compiler.compile(CompileRequest.classpath(
                            "resolve", "fragmentMain",
                            ShaderCompileOptions.glsl460(Map.of("VOXELC_WRITE_DEPTH", "1"))))
                            .asUtf8Text());
            String resolveFragDiff = GlslPostProcessor.stripResolveSamplerSuffixes(
                    compiler.compile(CompileRequest.classpath(
                            "resolve", "fragmentMain",
                            ShaderCompileOptions.glsl460(Map.of("VOXELC_DIFF_COMPARE", "1"))))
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
                    null);
        }
    }

    /**
     * Clamps {@link dev.voxelc.core.hardware.CapabilityEvaluator#resolveProfile} output to
     * SSBO-backed profiles until {@code ViewportResourceSet} allocates an {@code R64_UINT} storage
     * image visibility buffer.
     */
    static BackendProfile clampToSupportedLiveProfile(BackendProfile requested) {
        if (requested == null) {
            return BackendProfile.BASELINE_SSBO;
        }
        return requested.usesImage64VisBuffer() ? BackendProfile.IMR_SSBO_MINMAX : requested;
    }

    CompletableFuture<Void> triggerAsyncShaderCompile(
            boolean useSharedInt64,
            Supplier<CompileRequestContext> contextSupplier) {
        if (closed) {
            return CompletableFuture.completedFuture(null);
        }
        boolean keepReadyDuringReload = pipelineState == PipelineState.READY
                && activeBundle().isCompiled();
        if (keepReadyDuringReload) {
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

        return hotReloadBridge.requestReload(
                () -> compileAndPrebuild(useSharedInt64, contextSupplier.get()),
                keepReadyDuringReload);
    }

    boolean reloadShadersImmediate(
            boolean useSharedInt64,
            long frameIndex,
            CompileRequestContext context,
            Consumer<Throwable> fatalErrorSink) {
        if (closed) {
            return false;
        }
        pendingShaderReload = false;
        compiledWithSharedInt64Atomics = useSharedInt64;
        boolean keepReady = pipelineState == PipelineState.READY && activeBundle().isCompiled();
        try {
            if (!keepReady) {
                pipelineState = PipelineState.COMPILING_SHADERS;
            }
            CompiledPipelineBundle bundle = compileAndPrebuild(useSharedInt64, context);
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
                recordFailure(t, fatalErrorSink);
            }
            return false;
        }
    }

    boolean queueShaderReload() {
        if (closed) {
            return false;
        }
        pendingShaderReload = true;
        LOGGER.info("VoxelC queued asynchronous shader reload for next active frame.");
        return true;
    }

    boolean consumePendingShaderReload() {
        if (!pendingShaderReload) {
            return false;
        }
        pendingShaderReload = false;
        return true;
    }

    void pollCompletedShaderSwap(long frameIndex, Consumer<Throwable> fatalErrorSink) {
        boolean swapped = hotReloadBridge.pollRenderThread(
                frameIndex, CompiledPipelineBundle::closeUnusedPrebuilt);
        if (!swapped) {
            if (reloadInFlight && !hotReloadBridge.reloadState().isReloading()) {
                reloadInFlight = false;
                String reason = hotReloadBridge.reloadState().lastError().orElse(null);
                if (reason != null) {
                    CompiledPipelineBundle active = activeBundle();
                    if (active.isCompiled()) {
                        lastError = reason;
                        pipelineState = PipelineState.READY;
                        LOGGER.warn("VoxelC shader hot-reload failed; keeping previous working pipelines: {}", reason);
                    } else {
                        recordFailure(new IllegalStateException("Async Slang shader compilation failed: " + reason), fatalErrorSink);
                    }
                }
            }
            return;
        }
        reloadInFlight = false;
        if (hotReloadBridge.isUsingFallback()) {
            String reason = hotReloadBridge.lastFallbackReason().orElse("Shader compilation failed");
            CompiledPipelineBundle previous = activeBundle();
            if (previous.isCompiled()) {
                lastError = reason;
                pipelineState = PipelineState.READY;
                LOGGER.warn("VoxelC shader hot-reload failed; keeping previous working pipelines: {}", reason);
                return;
            }
            recordFailure(new IllegalStateException("Async Slang shader compilation failed: " + reason), fatalErrorSink);
            return;
        }
        CompiledPipelineBundle active = activeBundle();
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

    private CompiledPipelineBundle compileAndPrebuild(
            boolean useSharedInt64Atomics,
            CompileRequestContext ctx) {
        CompiledPipelineBundle bundle = compileAllShaders(
                compilerFactory,
                nanoTimeSupplier,
                ctx.hardwareSnapshot(),
                useSharedInt64Atomics,
                true,
                ctx.backendProfile());
        return prebuildComputePipelinesIfDeviceReady(bundle, ctx);
    }

    private CompiledPipelineBundle prebuildComputePipelinesIfDeviceReady(
            CompiledPipelineBundle bundle,
            CompileRequestContext ctx) {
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
        VulkanComputePipelineSet computeSet = new VulkanComputePipelineSet(
                vkDevice,
                bundle.computeSpirv(),
                bindlessLayout,
                ctx.subgroupControl(),
                ctx.minSubgroupSize(),
                ctx.maxSubgroupSize(),
                artifactCache,
                cacheKey,
                bundle.specializationConstants());
        return bundle.withPrebuiltCompute(new CompiledPipelineBundle.PrebuiltComputeHolder(
                computeSet, bindlessLayout, ctx.subgroupControl(),
                ctx.minSubgroupSize(), ctx.maxSubgroupSize()));
    }

    String resolvePipelineCacheKey(VkDevice vkDevice) {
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

    ShaderArtifactCache artifactCache() {
        return artifactCache;
    }

    void recordFailure(Throwable error, Consumer<Throwable> fatalErrorSink) {
        String msg = error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName();
        pipelineState = PipelineState.FALLBACK_ERROR;
        lastError = msg;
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

    void markReadyForTest() {
        this.pipelineState = PipelineState.READY;
    }

    int shaderRecompileCount() {
        return shaderRecompileCount;
    }

    boolean compiledWithSharedInt64Atomics() {
        return compiledWithSharedInt64Atomics;
    }

    boolean isReloadInFlight() {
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
            hotReloadBridge.close(CompiledPipelineBundle::closeUnusedPrebuilt);
        }
    }
}
