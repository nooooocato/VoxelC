package dev.voxelc.adapter.backend.vulkan;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import dev.voxelc.adapter.mixin.accessor.FrontendGpuDeviceAccessor;
import dev.voxelc.adapter.mixin.accessor.VulkanCommandEncoderAccessor;
import dev.voxelc.adapter.mixin.accessor.VulkanDeviceAccessor;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import dev.voxelc.core.hardware.GpuArchitectureTier;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceInfo;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceProber;
import dev.voxelc.core.material.GpuTextureFormatNegotiator;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.vulkan.runtime.ViewportResourceSet;
import dev.voxelc.core.vulkan.runtime.VulkanHostGraphicsPort;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Live Renderpearl {@link VulkanHostGraphicsPort} implementation that unwraps Minecraft 26.3's
 * active Vulkan device, runs hardware probing and {@link CapabilityEvaluator} / {@link
 * AdaptiveParameterSolver} lazily on first frame, and coordinates resolve target lifecycle (Spec
 * Sections 3.7 &amp; 4.1).
 */
public final class RenderpearlVulkanBackendPort implements VulkanHostGraphicsPort {

    private static final Logger LOGGER = LoggerFactory.getLogger("voxelc");

    /**
     * Immutable outcome of lazy hardware probing and capability evaluation.
     *
     * @param decision evaluated backend capability decision
     * @param hardwareSnapshot probed GPU hardware snapshot
     * @param solvedParameters solved adaptive parameters when probing succeeded
     * @param minSubgroupSize minimum Vulkan subgroup size reported by the physical device
     * @param maxSubgroupSize maximum Vulkan subgroup size reported by the physical device
     * @param compressionCapabilities negotiated GPU texture compression capabilities
     * @param maxSamplerAnisotropy clamped physical device {@code maxSamplerAnisotropy} limit
     */
    public record ProbeResult(
            CapabilityEvaluator.CapabilityDecision decision,
            HardwareSnapshot hardwareSnapshot,
            Optional<AdaptiveParameterSolver.SolvedParameters> solvedParameters,
            int minSubgroupSize,
            int maxSubgroupSize,
            GpuTextureFormatNegotiator.CompressionCapabilities compressionCapabilities,
            int maxSamplerAnisotropy) {
        /** Validates non-null components on {@link ProbeResult}. */
        public ProbeResult {
            Objects.requireNonNull(decision, "decision");
            Objects.requireNonNull(hardwareSnapshot, "hardwareSnapshot");
            Objects.requireNonNull(solvedParameters, "solvedParameters");
            compressionCapabilities =
                    compressionCapabilities != null
                            ? compressionCapabilities
                            : GpuTextureFormatNegotiator.CompressionCapabilities.UNCOMPRESSED;
            maxSamplerAnisotropy = Math.clamp(maxSamplerAnisotropy, 1, 16);
        }

        /** Constructs a {@link ProbeResult} defaulting subgroup size bounds to {@code 32}. */
        public ProbeResult(
                CapabilityEvaluator.CapabilityDecision decision,
                HardwareSnapshot hardwareSnapshot,
                Optional<AdaptiveParameterSolver.SolvedParameters> solvedParameters) {
            this(
                    decision,
                    hardwareSnapshot,
                    solvedParameters,
                    32,
                    32,
                    GpuTextureFormatNegotiator.CompressionCapabilities.UNCOMPRESSED,
                    1);
        }

        /**
         * Constructs a {@link ProbeResult} defaulting texture compression capabilities to
         * uncompressed.
         */
        public ProbeResult(
                CapabilityEvaluator.CapabilityDecision decision,
                HardwareSnapshot hardwareSnapshot,
                Optional<AdaptiveParameterSolver.SolvedParameters> solvedParameters,
                int minSubgroupSize,
                int maxSubgroupSize) {
            this(
                    decision,
                    hardwareSnapshot,
                    solvedParameters,
                    minSubgroupSize,
                    maxSubgroupSize,
                    GpuTextureFormatNegotiator.CompressionCapabilities.UNCOMPRESSED,
                    1);
        }
    }

    /**
     * Low-level backend probe source decoupled from live RenderSystem singletons for headless
     * tests.
     */
    public interface BackendProbeSource {
        /** Returns whether a Vulkan device backend is currently active. */
        boolean isVulkanBackendActive();

        /** Returns the native {@code VkPhysicalDevice} handle, or {@code 0L}. */
        long physicalDeviceHandle();

        /** Returns the native {@code VkDevice} handle, or {@code 0L}. */
        long deviceHandle();

        /** Returns the active frame {@code VkCommandBuffer} handle, or {@code 0L}. */
        long currentCommandBufferHandle();

        /** Returns the set of enabled Vulkan extension and feature names. */
        Set<String> enabledFeatures();

        /** Returns the parsed Renderpearl {@link FeatureSet}, if available. */
        default Optional<FeatureSet> enabledFeatureSet() {
            return Optional.empty();
        }

        /** Returns the live LWJGL {@link VkPhysicalDevice}, or {@code null}. */
        default VkPhysicalDevice vkPhysicalDevice() {
            return null;
        }

        /** Returns the live LWJGL {@link VkDevice}, or {@code null}. */
        default VkDevice vkDevice() {
            return null;
        }

        /** Returns the live LWJGL {@link VkCommandBuffer}, or {@code null}. */
        default VkCommandBuffer currentVkCommandBuffer() {
            return null;
        }

        /** Probes physical device properties and limits for capability evaluation. */
        Optional<VulkanPhysicalDeviceInfo> probeVulkanPhysicalDevice(
                boolean shaderInt64,
                boolean shaderBufferInt64Atomics,
                boolean shaderSharedInt64Atomics,
                boolean bindlessTextures,
                boolean subgroupSizeControl);
    }

    /** Returns the active Renderpearl {@link VkDevice}, or {@code null} if unavailable. */
    public static VkDevice tryUnwrapVkDevice() {
        return LiveRenderpearlProbeSource.unwrapVkDevice();
    }

    /** Returns the active Renderpearl {@link VkCommandBuffer}, or {@code null} if unavailable. */
    public static VkCommandBuffer tryUnwrapCommandBuffer() {
        return LiveRenderpearlProbeSource.unwrapCommandBuffer();
    }

    /** Evaluates capability decision for a {@link HostGraphicsPort} (used in headless tests). */
    public static CapabilityEvaluator.CapabilityDecision evaluateFallbackCapabilities(
            HostGraphicsPort port) {
        boolean vulkanActive = port.isVulkanBackendActive();
        boolean int64Atomics = port.isBufferInt64AtomicsEnabled();
        return CapabilityEvaluator.evaluate(
                CapabilityEvaluator.CapabilityInput.builder()
                        .enabledByUser(true)
                        .vulkanBackendAvailable(vulkanActive)
                        .shaderInt64(int64Atomics)
                        .shaderBufferInt64Atomics(int64Atomics)
                        .shaderSharedInt64Atomics(port.isSharedInt64AtomicsEnabled())
                        .bindlessTextures(port.isBindlessTexturesEnabled())
                        .subgroupSizeControl(port.isSubgroupSizeControlEnabled())
                        .build());
    }

    private final BackendProbeSource source;
    private final Supplier<RenderTarget> mainTargetSupplier;
    private volatile RenderpearlResolveBridge resolveBridge;
    private volatile ProbeResult cachedProbeResult;

    /** Creates a live backend port backed by Minecraft 26.3's active RenderSystem device. */
    public RenderpearlVulkanBackendPort() {
        this(
                new LiveRenderpearlProbeSource(),
                RenderpearlVulkanBackendPort::defaultMainRenderTarget,
                null);
    }

    /**
     * Creates a live backend port sharing an explicit {@link RenderpearlResolveBridge} instance.
     */
    public RenderpearlVulkanBackendPort(RenderpearlResolveBridge sharedResolveBridge) {
        this(
                new LiveRenderpearlProbeSource(),
                RenderpearlVulkanBackendPort::defaultMainRenderTarget,
                sharedResolveBridge);
    }

    /** Creates a backend port backed by a custom {@link BackendProbeSource} (for unit testing). */
    public RenderpearlVulkanBackendPort(BackendProbeSource source) {
        this(source, () -> null, null);
    }

    /** Creates a backend port with an injected probe source and main render-target supplier. */
    public RenderpearlVulkanBackendPort(
            BackendProbeSource source, Supplier<RenderTarget> mainTargetSupplier) {
        this(source, mainTargetSupplier, null);
    }

    /**
     * Creates a backend port with an injected probe source, target supplier, and shared resolve
     * bridge.
     */
    public RenderpearlVulkanBackendPort(
            BackendProbeSource source,
            Supplier<RenderTarget> mainTargetSupplier,
            RenderpearlResolveBridge sharedResolveBridge) {
        this.source = Objects.requireNonNull(source, "source");
        this.mainTargetSupplier = Objects.requireNonNull(mainTargetSupplier, "mainTargetSupplier");
        this.resolveBridge = sharedResolveBridge;
    }

    private static RenderTarget defaultMainRenderTarget() {
        try {
            Minecraft mc = Minecraft.getInstance();
            return (mc != null && mc.gameRenderer != null)
                    ? mc.gameRenderer.mainRenderTarget()
                    : null;
        } catch (Throwable _) {
            return null;
        }
    }

    /** Lazily probes the Vulkan/OpenCL hardware and solves adaptive parameters once. */
    public ProbeResult probeIfNeeded(boolean enabledByUser) {
        ProbeResult existing = cachedProbeResult;
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            if (cachedProbeResult != null) {
                return cachedProbeResult;
            }
            ProbeResult computed = executeProbe(enabledByUser);
            cachedProbeResult = computed;
            return computed;
        }
    }

    /** Returns the last cached {@link ProbeResult}, if {@link #probeIfNeeded(boolean)} has run. */
    public Optional<ProbeResult> lastProbeResult() {
        return Optional.ofNullable(cachedProbeResult);
    }

    /** Clears the cached probe result (e.g. after device teardown). */
    public void resetProbe() {
        synchronized (this) {
            cachedProbeResult = null;
        }
    }

    /** Returns the active {@link RenderpearlResolveBridge}, creating it lazily if needed. */
    public RenderpearlResolveBridge resolveBridge() {
        RenderpearlResolveBridge existing = resolveBridge;
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            if (resolveBridge == null) {
                resolveBridge = new RenderpearlResolveBridge();
            }
            return resolveBridge;
        }
    }

    @Override
    public boolean isVulkanBackendActive() {
        return source.isVulkanBackendActive();
    }

    @Override
    public VkPhysicalDevice vkPhysicalDevice() {
        return source.vkPhysicalDevice();
    }

    @Override
    public VkDevice vkDevice() {
        return source.vkDevice();
    }

    @Override
    public VkCommandBuffer currentVkCommandBuffer() {
        return source.currentVkCommandBuffer();
    }

    @Override
    public long physicalDeviceHandle() {
        VkPhysicalDevice pd = vkPhysicalDevice();
        return pd != null ? pd.address() : source.physicalDeviceHandle();
    }

    @Override
    public long deviceHandle() {
        VkDevice dev = vkDevice();
        return dev != null ? dev.address() : source.deviceHandle();
    }

    @Override
    public long currentCommandBufferHandle() {
        VkCommandBuffer cmd = currentVkCommandBuffer();
        return cmd != null ? cmd.address() : source.currentCommandBufferHandle();
    }

    @Override
    public Set<String> enabledFeatures() {
        return source.enabledFeatures();
    }

    @Override
    public boolean isBufferInt64AtomicsEnabled() {
        Optional<FeatureSet> fs = source.enabledFeatureSet();
        if (fs.isPresent() && fs.get().contains(VoxelCFeatureSets.INT64_ATOMICS)) {
            return true;
        }
        Set<String> features = enabledFeatures();
        return hasFeature(features, "shaderInt64")
                && hasFeature(features, "shaderBufferInt64Atomics");
    }

    @Override
    public boolean isSharedInt64AtomicsEnabled() {
        Optional<FeatureSet> fs = source.enabledFeatureSet();
        if (fs.isPresent() && fs.get().contains(VoxelCFeatureSets.SHARED_INT64_ATOMICS)) {
            return true;
        }
        return hasFeature(enabledFeatures(), "shaderSharedInt64Atomics");
    }

    @Override
    public boolean isBindlessTexturesEnabled() {
        Optional<FeatureSet> fs = source.enabledFeatureSet();
        if (fs.isPresent() && fs.get().contains(VoxelCFeatureSets.BINDLESS_TEXTURES)) {
            return true;
        }
        Set<String> features = enabledFeatures();
        return hasFeature(features, "descriptorIndexing")
                || hasFeature(features, "runtimeDescriptorArray")
                || hasFeature(features, "VK_EXT_descriptor_indexing");
    }

    @Override
    public boolean isSubgroupSizeControlEnabled() {
        Optional<FeatureSet> fs = source.enabledFeatureSet();
        if (fs.isPresent() && fs.get().contains(VoxelCFeatureSets.SUBGROUP_SIZE_CONTROL)) {
            return true;
        }
        Set<String> features = enabledFeatures();
        return hasFeature(features, "subgroupSizeControl")
                || hasFeature(features, "VK_EXT_subgroup_size_control");
    }

    @Override
    public SamplerImageHandles blockAtlasHandles() {
        return RenderpearlHandleUnwrapper.unwrapBlockAtlas();
    }

    @Override
    public SamplerImageHandles lightmapHandles() {
        return RenderpearlHandleUnwrapper.unwrapLightmap();
    }

    @Override
    public HostResolveTargetDesc activeResolveTarget() {
        RenderpearlResolveBridge bridge = resolveBridge;
        return bridge != null ? bridge.activeResolveTarget() : HostResolveTargetDesc.EMPTY;
    }

    @Override
    public void ensureResolveTargets(
            int width, int height, boolean diffCompareActive, long frameIndex) {
        if (width <= 0 || height <= 0) {
            return;
        }
        resolveBridge().ensureTargets(width, height, diffCompareActive, frameIndex);
    }

    @Override
    public void ensureResolvePipelines(
            String vertexGlsl, String overlayFragGlsl, String depthFragGlsl, String diffFragGlsl) {
        resolveBridge().ensurePipelines(vertexGlsl, overlayFragGlsl, depthFragGlsl, diffFragGlsl);
    }

    @Override
    public ComputeOutputTarget acquireComputeOutputTarget(
            boolean requiresHdrSceneColor,
            ViewportResourceSet fallbackResources,
            boolean internalImagesInitialized) {
        return resolveBridge()
                .acquireComputeOutputTarget(
                        requiresHdrSceneColor, fallbackResources, internalImagesInitialized);
    }

    @Override
    public void copyFromInternalOverlayIfNeeded(
            VkCommandBuffer cmd,
            long internalColorImage,
            long internalDepthImage,
            int width,
            int height,
            boolean copyDepth) {
        RenderpearlResolveBridge bridge = resolveBridge;
        if (bridge != null) {
            bridge.copyFromInternalOverlayIfNeeded(
                    cmd, internalColorImage, internalDepthImage, width, height, copyDepth);
        }
    }

    @Override
    public void resolveWorldToMainTarget(DebugViewMode mode, boolean diffCompare) {
        RenderTarget target = mainTargetSupplier.get();
        RenderpearlResolveBridge bridge = resolveBridge;
        if (target == null || bridge == null) {
            return;
        }
        if (diffCompare) {
            bridge.resolveDiffToMainTarget(target);
        } else {
            bridge.resolveToMainTarget(mode, target);
        }
    }

    @Override
    public void resolveHandToMainTarget(DebugViewMode mode, boolean diffCompare) {
        RenderTarget target = mainTargetSupplier.get();
        RenderpearlResolveBridge bridge = resolveBridge;
        if (target == null || bridge == null) {
            return;
        }
        if (diffCompare) {
            bridge.resolveHandDiffToMainTarget(target);
        } else {
            bridge.resolveHandToMainTarget(mode, target);
        }
    }

    @Override
    public void close() {
        RenderpearlResolveBridge bridge = resolveBridge;
        if (bridge != null) {
            resolveBridge = null;
            bridge.close();
        }
    }

    private ProbeResult executeProbe(boolean enabledByUser) {
        try {
            boolean vulkanActive = source.isVulkanBackendActive();
            Optional<FeatureSet> fs = vulkanActive ? source.enabledFeatureSet() : Optional.empty();
            Set<String> features = vulkanActive ? source.enabledFeatures() : Set.of();
            boolean shaderInt64 =
                    (fs.isPresent() && fs.get().contains(VoxelCFeatureSets.INT64_ATOMICS))
                            || hasFeature(features, "shaderInt64");
            boolean bufferInt64Atomics =
                    (fs.isPresent() && fs.get().contains(VoxelCFeatureSets.INT64_ATOMICS))
                            || hasFeature(features, "shaderBufferInt64Atomics");
            boolean sharedInt64Atomics =
                    (fs.isPresent() && fs.get().contains(VoxelCFeatureSets.SHARED_INT64_ATOMICS))
                            || hasFeature(features, "shaderSharedInt64Atomics");
            boolean bindless =
                    (fs.isPresent() && fs.get().contains(VoxelCFeatureSets.BINDLESS_TEXTURES))
                            || hasFeature(features, "descriptorIndexing")
                            || hasFeature(features, "runtimeDescriptorArray")
                            || hasFeature(features, "VK_EXT_descriptor_indexing");
            boolean subgroupControl =
                    (fs.isPresent() && fs.get().contains(VoxelCFeatureSets.SUBGROUP_SIZE_CONTROL))
                            || hasFeature(features, "subgroupSizeControl")
                            || hasFeature(features, "VK_EXT_subgroup_size_control");
            boolean integerDotProduct =
                    (fs.isPresent()
                                    && fs.get()
                                            .contains(VoxelCFeatureSets.SHADER_INTEGER_DOT_PRODUCT))
                            || hasFeature(features, "shaderIntegerDotProduct")
                            || hasFeature(features, "VK_KHR_shader_integer_dot_product");
            boolean samplerAnisotropy =
                    (fs.isPresent() && fs.get().contains(VoxelCFeatureSets.SAMPLER_ANISOTROPY))
                            || hasFeature(features, "samplerAnisotropy");

            boolean samplerFilterMinmax = false;
            boolean fastHalf = false;
            boolean r32SfloatStorageImage = true;
            GpuArchitectureTier architectureTier = GpuArchitectureTier.OTHER;
            HardwareSnapshot hwSnapshot = HardwareSnapshot.UNKNOWN;
            Optional<AdaptiveParameterSolver.SolvedParameters> solvedOpt = Optional.empty();
            int minSubgroupSize = 32;
            int maxSubgroupSize = 32;
            int maxSamplerAnisotropy = samplerAnisotropy ? 16 : 1;
            GpuTextureFormatNegotiator.CompressionCapabilities compressionCapabilities =
                    GpuTextureFormatNegotiator.CompressionCapabilities.UNCOMPRESSED;

            if (vulkanActive) {
                Optional<VulkanPhysicalDeviceInfo> vkInfoOpt =
                        source.probeVulkanPhysicalDevice(
                                shaderInt64,
                                bufferInt64Atomics,
                                sharedInt64Atomics,
                                bindless,
                                subgroupControl);
                if (vkInfoOpt.isPresent()) {
                    VulkanPhysicalDeviceInfo vkInfo = vkInfoOpt.get();
                    samplerFilterMinmax = vkInfo.samplerFilterMinmax();
                    fastHalf =
                            AdaptiveParameterSolver.supportsFastHalf(
                                    vkInfo, vkInfo.shaderFloat16());
                    r32SfloatStorageImage = vkInfo.r32SfloatStorageImage();
                    minSubgroupSize = vkInfo.minSubgroupSize();
                    maxSubgroupSize = vkInfo.maxSubgroupSize();
                    if (samplerAnisotropy && vkInfo.maxSamplerAnisotropy() > 0.0f) {
                        maxSamplerAnisotropy =
                                Math.clamp((int) Math.floor(vkInfo.maxSamplerAnisotropy()), 1, 16);
                    }
                    AdaptiveParameterSolver.SolvedParameters solved =
                            AdaptiveParameterSolver.solve(vkInfo);
                    architectureTier = solved.architectureTier();
                    compressionCapabilities =
                            GpuTextureFormatNegotiator.fromDevice(vkInfo, architectureTier)
                                    .capabilities();
                    hwSnapshot =
                            solved.toHardwareSnapshot(vkInfo)
                                    .withHasPackedDp4a(vkInfo.hasPackedDp4a() && integerDotProduct);
                    solvedOpt = Optional.of(solved);
                }
            }

            CapabilityEvaluator.CapabilityDecision decision =
                    CapabilityEvaluator.evaluate(
                            CapabilityEvaluator.CapabilityInput.builder()
                                    .enabledByUser(enabledByUser)
                                    .vulkanBackendAvailable(vulkanActive)
                                    .shaderInt64(shaderInt64)
                                    .shaderBufferInt64Atomics(bufferInt64Atomics)
                                    .shaderSharedInt64Atomics(sharedInt64Atomics)
                                    .bindlessTextures(bindless)
                                    .subgroupSizeControl(subgroupControl)
                                    .samplerFilterMinmax(samplerFilterMinmax)
                                    .fastHalf(fastHalf)
                                    .architectureTier(architectureTier)
                                    .r32SfloatStorageImage(r32SfloatStorageImage)
                                    .build());

            logProbeSummary(decision, hwSnapshot);
            return new ProbeResult(
                    decision,
                    hwSnapshot,
                    solvedOpt,
                    minSubgroupSize,
                    maxSubgroupSize,
                    compressionCapabilities,
                    maxSamplerAnisotropy);
        } catch (Throwable t) {
            String reason = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            LOGGER.error(
                    "[VoxelC] Vulkan backend probe failed (falling back to vanilla): {}",
                    reason,
                    t);
            CapabilityEvaluator.CapabilityDecision failed =
                    CapabilityEvaluator.evaluate(
                            CapabilityEvaluator.CapabilityInput.builder()
                                    .enabledByUser(enabledByUser)
                                    .vulkanBackendAvailable(true)
                                    .shaderInt64(true)
                                    .shaderBufferInt64Atomics(true)
                                    .initFailed(true)
                                    .initFailureReason(reason)
                                    .build());
            return new ProbeResult(failed, HardwareSnapshot.UNKNOWN, Optional.empty());
        }
    }

    private static void logProbeSummary(
            CapabilityEvaluator.CapabilityDecision decision, HardwareSnapshot hw) {
        if (decision.isActive()) {
            LOGGER.info(
                    "[VoxelC] Backend ACTIVE | GPU: {} | Vulkan: {} | Tier: {} | Optional[sharedInt64={}, bindless={}, subgroupCtrl={}]",
                    hw.gpuName(),
                    hw.vulkanApiVersion(),
                    hw.architectureTier(),
                    decision.shaderSharedInt64Atomics(),
                    decision.bindlessTextures(),
                    decision.subgroupSizeControl());
        } else {
            LOGGER.warn(
                    "[VoxelC] Backend {} | Reason: {} | GPU: {} | Vulkan: {} | Tier: {}",
                    decision.status().name(),
                    decision.reason(),
                    hw.gpuName(),
                    hw.vulkanApiVersion(),
                    hw.architectureTier());
        }
    }

    private static boolean hasFeature(Set<String> features, String name) {
        for (String f : features) {
            if (f.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    private static final class LiveRenderpearlProbeSource implements BackendProbeSource {

        @Override
        public boolean isVulkanBackendActive() {
            return unwrapVulkanDevice() != null;
        }

        @Override
        public VkPhysicalDevice vkPhysicalDevice() {
            VkDevice device = unwrapVkDevice();
            return device != null ? device.getPhysicalDevice() : null;
        }

        @Override
        public VkDevice vkDevice() {
            return unwrapVkDevice();
        }

        @Override
        public VkCommandBuffer currentVkCommandBuffer() {
            return unwrapCommandBuffer();
        }

        @Override
        public long physicalDeviceHandle() {
            VkPhysicalDevice phys = vkPhysicalDevice();
            return phys != null ? phys.address() : 0L;
        }

        @Override
        public long deviceHandle() {
            VkDevice device = unwrapVkDevice();
            return device != null ? device.address() : 0L;
        }

        @Override
        public long currentCommandBufferHandle() {
            VkCommandBuffer cmd = currentVkCommandBuffer();
            return cmd != null ? cmd.address() : 0L;
        }

        @Override
        public Optional<FeatureSet> enabledFeatureSet() {
            VulkanDevice vd = unwrapVulkanDevice();
            if (vd == null) {
                return Optional.empty();
            }
            return Optional.ofNullable(
                    ((VulkanDeviceAccessor) (Object) vd).voxelc$getEnabledFeatures());
        }

        @Override
        public Set<String> enabledFeatures() {
            FeatureSet fs = enabledFeatureSet().orElse(null);
            if (fs == null) {
                return Set.of();
            }
            Set<String> names = new LinkedHashSet<>(fs.extensions());
            for (VulkanFeature f : fs.features()) {
                if (f != null && f.name() != null) {
                    names.add(f.name());
                }
            }
            return Set.copyOf(names);
        }

        @Override
        public Optional<VulkanPhysicalDeviceInfo> probeVulkanPhysicalDevice(
                boolean shaderInt64,
                boolean shaderBufferInt64Atomics,
                boolean shaderSharedInt64Atomics,
                boolean bindlessTextures,
                boolean subgroupSizeControl) {
            VkDevice device = unwrapVkDevice();
            if (device == null || device.getPhysicalDevice() == null) {
                return Optional.empty();
            }
            return Optional.of(
                    VulkanPhysicalDeviceProber.probe(
                            device.getPhysicalDevice(),
                            shaderInt64,
                            shaderBufferInt64Atomics,
                            shaderSharedInt64Atomics,
                            bindlessTextures,
                            subgroupSizeControl));
        }

        static VulkanDevice unwrapVulkanDevice() {
            GpuDevice frontend = RenderSystem.tryGetDevice();
            if (frontend instanceof FrontendGpuDeviceAccessor accessor) {
                GpuDeviceBackend backend = accessor.voxelc$getBackend();
                if (backend instanceof VulkanDevice vd) {
                    return vd;
                }
            }
            return null;
        }

        static VkDevice unwrapVkDevice() {
            VulkanDevice vd = unwrapVulkanDevice();
            if (vd == null) {
                return null;
            }
            return ((VulkanDeviceAccessor) (Object) vd).voxelc$getVkDevice();
        }

        static VkCommandBuffer unwrapCommandBuffer() {
            VulkanDevice vd = unwrapVulkanDevice();
            if (vd == null) {
                return null;
            }
            VulkanCommandEncoder encoder =
                    ((VulkanDeviceAccessor) (Object) vd).voxelc$getCommandEncoder();
            return encoder != null
                    ? ((VulkanCommandEncoderAccessor) (Object) encoder)
                            .voxelc$getCurrentCommandBuffer()
                    : null;
        }
    }
}
