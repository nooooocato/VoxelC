package dev.voxelc.adapter.render;

import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.backend.vulkan.RenderpearlVulkanBackendPort;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.config.VulkanCapabilityClamp;
import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.material.GpuTextureFormatNegotiator;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns Vulkan backend capability probing, probed hardware limits, cached adaptive micro-pixel
 * thresholds, and {@link ShaderPipelineManager.CompileRequestContext} assembly extracted from
 * {@link ClientFramePipeline}.
 */
final class BackendCapabilityState {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());

    private final VoxelCControlController controller;
    private final HostGraphicsPort backendPort;

    private volatile CapabilityEvaluator.CapabilityDecision lastCapabilityDecision;
    private volatile HardwareSnapshot lastHardwareSnapshot = HardwareSnapshot.UNKNOWN;
    private volatile int lastMinSubgroupSize = 32;
    private volatile int lastMaxSubgroupSize = 32;
    private volatile int lastMaxSamplerAnisotropy = 1;
    private volatile GpuTextureFormatNegotiator.CompressionCapabilities
            lastCompressionCapabilities =
                    GpuTextureFormatNegotiator.CompressionCapabilities.UNCOMPRESSED;

    private int cachedSolvedViewportWidth = -1;
    private int cachedSolvedViewportHeight = -1;
    private HardwareSnapshot cachedSolvedHardware;
    private int cachedSolvedMicroMaxPixels = RenderpearlCameraExtractor.DEFAULT_MICRO_MAX_PIXELS;
    private int cachedSolvedMicroCutoutMaxPixels =
            RenderpearlCameraExtractor.DEFAULT_MICRO_CUTOUT_MAX_PIXELS;
    private boolean capabilityProbed;

    BackendCapabilityState(VoxelCControlController controller, HostGraphicsPort backendPort) {
        this.controller = controller;
        this.backendPort = backendPort;
    }

    boolean isProbed() {
        return capabilityProbed;
    }

    void markProbedForTest() {
        this.capabilityProbed = true;
    }

    CapabilityEvaluator.CapabilityDecision lastDecision() {
        return lastCapabilityDecision;
    }

    HardwareSnapshot hardwareSnapshot() {
        return lastHardwareSnapshot;
    }

    int minSubgroupSize() {
        return lastMinSubgroupSize;
    }

    int maxSubgroupSize() {
        return lastMaxSubgroupSize;
    }

    int maxSamplerAnisotropy() {
        return lastMaxSamplerAnisotropy;
    }

    GpuTextureFormatNegotiator.CompressionCapabilities compressionCapabilities() {
        return lastCompressionCapabilities;
    }

    int cachedMicroMaxPixels() {
        return cachedSolvedMicroMaxPixels;
    }

    int cachedMicroCutoutMaxPixels() {
        return cachedSolvedMicroCutoutMaxPixels;
    }

    /**
     * Probes Vulkan backend capabilities once and updates {@link VoxelCControlController} status.
     */
    CapabilityEvaluator.CapabilityDecision probeBackendCapabilities() {
        capabilityProbed = true;
        CapabilityEvaluator.CapabilityDecision decision;
        AdaptiveParameterSolver.SolvedParameters solvedBaseline = null;
        if (backendPort instanceof RenderpearlVulkanBackendPort renderpearlPort) {
            RenderpearlVulkanBackendPort.ProbeResult probe = renderpearlPort.probeIfNeeded(true);
            decision = probe.decision();
            lastHardwareSnapshot = probe.hardwareSnapshot();
            lastMinSubgroupSize = probe.minSubgroupSize();
            lastMaxSubgroupSize = probe.maxSubgroupSize();
            lastMaxSamplerAnisotropy = probe.maxSamplerAnisotropy();
            lastCompressionCapabilities = probe.compressionCapabilities();
            solvedBaseline = probe.solvedParameters().orElse(null);
        } else {
            decision = RenderpearlVulkanBackendPort.evaluateFallbackCapabilities(backendPort);
            lastHardwareSnapshot = HardwareSnapshot.UNKNOWN;
            lastMinSubgroupSize = 32;
            lastMaxSubgroupSize = 32;
            lastMaxSamplerAnisotropy =
                    backendPort.enabledFeatures().contains("samplerAnisotropy") ? 16 : 1;
            lastCompressionCapabilities =
                    GpuTextureFormatNegotiator.CompressionCapabilities.UNCOMPRESSED;
        }
        lastCapabilityDecision = decision;
        controller.setBackendStatus(decision.status(), decision.reason());
        if (decision.isActive()) {
            controller.setHardwareSnapshot(lastHardwareSnapshot);
            controller.setHardwareLimits(
                    new VulkanCapabilityClamp.HardwareLimits(
                            lastMaxSamplerAnisotropy,
                            ConfigKey.MAX_RESIDENT_SECTIONS.maxBits(),
                            FrameUniformsLayout.MAX_RASTER_QUADS,
                            ConfigKey.QUAD_ARENA_CAPACITY_SLOTS.maxBits(),
                            Runtime.getRuntime().availableProcessors()));
            if (solvedBaseline != null) {
                controller.applyAutoBaseline(solvedBaseline);
            }
            LOGGER.info(
                    "VoxelC Vulkan backend ACTIVE (device=0x{}, sharedInt64Atomics={}, bindless={}, subgroupSizeControl={}).",
                    Long.toHexString(backendPort.deviceHandle()),
                    decision.shaderSharedInt64Atomics(),
                    decision.bindlessTextures(),
                    decision.subgroupSizeControl());
        } else {
            LOGGER.error(
                    "VoxelC backend unavailable: status={} reason='{}' (vulkanActive={}, int64Atomics={}).",
                    decision.status().name(),
                    decision.reason(),
                    backendPort.isVulkanBackendActive(),
                    backendPort.isBufferInt64AtomicsEnabled());
        }
        return decision;
    }

    void ensureSolvedMicroThresholdsCached(int viewportWidth, int viewportHeight) {
        HardwareSnapshot hw = lastHardwareSnapshot;
        if (viewportWidth == cachedSolvedViewportWidth
                && viewportHeight == cachedSolvedViewportHeight
                && hw == cachedSolvedHardware) {
            return;
        }
        int[] solved =
                AdaptiveParameterSolver.solveActiveMicroThresholds(
                        hw, viewportWidth, viewportHeight);
        cachedSolvedViewportWidth = viewportWidth;
        cachedSolvedViewportHeight = viewportHeight;
        cachedSolvedHardware = hw;
        cachedSolvedMicroMaxPixels = solved[0];
        cachedSolvedMicroCutoutMaxPixels = solved[1];
    }

    ShaderPipelineManager.CompileRequestContext buildCompileRequestContext(
            int lastViewportWidth,
            int lastViewportHeight,
            LongSupplier bindlessLayoutHandleSupplier) {
        HardwareSnapshot compileSnapshot =
                AdaptiveParameterSolver.resolveSnapshotForViewport(
                        lastHardwareSnapshot, lastViewportWidth, lastViewportHeight);
        BackendProfile resolvedProfile =
                lastCapabilityDecision != null
                        ? lastCapabilityDecision.backendProfile()
                        : BackendProfile.BASELINE_SSBO;
        if (lastCapabilityDecision != null
                && resolvedProfile.usesSamplerFilterMinmax()
                && !lastCapabilityDecision.samplerFilterMinmax()) {
            resolvedProfile = BackendProfile.BASELINE_SSBO;
        }
        boolean subgroupControl =
                lastCapabilityDecision != null && lastCapabilityDecision.subgroupSizeControl();
        boolean bindlessTextures =
                lastCapabilityDecision != null && lastCapabilityDecision.bindlessTextures();
        return new ShaderPipelineManager.CompileRequestContext(
                compileSnapshot,
                resolvedProfile,
                backendPort.deviceHandle(),
                bindlessLayoutHandleSupplier,
                subgroupControl,
                bindlessTextures,
                lastMinSubgroupSize,
                lastMaxSubgroupSize);
    }
}
