package dev.voxelc.adapter.render;

import com.mojang.blaze3d.pipeline.RenderTarget;
import dev.voxelc.adapter.VoxelCClientMod;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.backend.vulkan.RenderpearlVulkanBackendPort;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.hud.CompactF3HudFormatter;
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
import java.util.function.LongSupplier;
import net.minecraft.client.Minecraft;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Coordinates lazy backend capability probing, viewport micro-threshold caching, Vulkan handle
 * unwrapping, Stream 2 first-person hand sub-frame dispatch, and HUD/telemetry snapshot formatting
 * on behalf of {@link VoxelCLiveRenderer}.
 */
final class LiveRendererCapabilitySession {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());

    private volatile CapabilityEvaluator.CapabilityDecision lastCapabilityDecision;
    private volatile HardwareSnapshot lastHardwareSnapshot = HardwareSnapshot.UNKNOWN;
    private volatile int lastMinSubgroupSize = 32;
    private volatile int lastMaxSubgroupSize = 32;

    private int cachedSolvedViewportWidth = -1;
    private int cachedSolvedViewportHeight = -1;
    private HardwareSnapshot cachedSolvedHardware;
    private int cachedSolvedMicroMaxPixels = 16;
    private int cachedSolvedMicroCutoutMaxPixels = 8;

    private long lastFrameNanos = -1L;
    private boolean loggedInactiveWarning;
    private boolean loggedDispatchUnavailableWarning;
    private boolean loggedUncompiledBundleWarning;

    CapabilityEvaluator.CapabilityDecision probeBackendCapabilities(
            HostGraphicsPort backendPort,
            VoxelCControlController controller
    ) {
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

    CapabilityEvaluator.CapabilityDecision lastCapabilityDecision() {
        return lastCapabilityDecision;
    }

    HardwareSnapshot lastHardwareSnapshot() {
        return lastHardwareSnapshot;
    }

    int lastMinSubgroupSize() {
        return lastMinSubgroupSize;
    }

    int lastMaxSubgroupSize() {
        return lastMaxSubgroupSize;
    }

    int cachedSolvedMicroMaxPixels() {
        return cachedSolvedMicroMaxPixels;
    }

    int cachedSolvedMicroCutoutMaxPixels() {
        return cachedSolvedMicroCutoutMaxPixels;
    }

    boolean isSharedInt64AtomicsEnabled() {
        return lastCapabilityDecision != null && lastCapabilityDecision.shaderSharedInt64Atomics();
    }

    boolean shouldRecompileForSharedInt64(ShaderPipelineManager shaderManager) {
        return lastCapabilityDecision != null
                && lastCapabilityDecision.shaderSharedInt64Atomics()
                        != shaderManager.compiledWithSharedInt64Atomics();
    }

    void ensureSolvedMicroThresholdsCached(int viewportWidth, int viewportHeight) {
        HardwareSnapshot hw = lastHardwareSnapshot;
        if (viewportWidth == cachedSolvedViewportWidth
                && viewportHeight == cachedSolvedViewportHeight
                && hw == cachedSolvedHardware) {
            return;
        }
        int[] solved = AdaptiveParameterSolver.solveActiveMicroThresholds(hw, viewportWidth, viewportHeight);
        cachedSolvedViewportWidth = viewportWidth;
        cachedSolvedViewportHeight = viewportHeight;
        cachedSolvedHardware = hw;
        cachedSolvedMicroMaxPixels = solved[0];
        cachedSolvedMicroCutoutMaxPixels = solved[1];
    }

    ShaderPipelineManager.CompileRequestContext buildCompileRequestContext(
            HostGraphicsPort backendPort,
            LongSupplier bindlessLayoutSupplier,
            int viewportWidth,
            int viewportHeight
    ) {
        HardwareSnapshot compileSnapshot = AdaptiveParameterSolver.resolveSnapshotForViewport(
                lastHardwareSnapshot, viewportWidth, viewportHeight);
        BackendProfile resolvedProfile = lastCapabilityDecision != null
                ? lastCapabilityDecision.backendProfile()
                : BackendProfile.BASELINE_SSBO;
        if (lastCapabilityDecision != null
                && resolvedProfile.usesSamplerFilterMinmax()
                && !lastCapabilityDecision.samplerFilterMinmax()) {
            resolvedProfile = BackendProfile.BASELINE_SSBO;
        }
        boolean subgroupControl = lastCapabilityDecision != null && lastCapabilityDecision.subgroupSizeControl();
        boolean bindlessTextures = lastCapabilityDecision != null && lastCapabilityDecision.bindlessTextures();
        return new ShaderPipelineManager.CompileRequestContext(
                compileSnapshot,
                resolvedProfile,
                backendPort.deviceHandle(),
                bindlessLayoutSupplier,
                subgroupControl,
                bindlessTextures,
                lastMinSubgroupSize,
                lastMaxSubgroupSize);
    }

    double sampleWallIntervalMs(long nowNanos) {
        if (lastFrameNanos < 0L) {
            lastFrameNanos = nowNanos;
            return 0.0;
        }
        double intervalMs = (nowNanos - lastFrameNanos) / 1_000_000.0;
        lastFrameNanos = nowNanos;
        return (!Double.isFinite(intervalMs)
                        || intervalMs <= 0.0
                        || intervalMs > VoxelCLiveRenderer.MAX_FRAME_INTERVAL_MS)
                ? 0.0
                : intervalMs;
    }

    void logInactiveStatusIfNeeded(DebugViewMode activeMode, CapabilityEvaluator.BackendStatus status, String reason) {
        if (!loggedInactiveWarning) {
            loggedInactiveWarning = true;
            LOGGER.warn("VoxelC viewMode={} cannot render because backend status is {} ({}).",
                    activeMode.name(), status.name(), reason);
        }
    }

    void clearInactiveAndDispatchWarnings() {
        loggedInactiveWarning = false;
        loggedDispatchUnavailableWarning = false;
    }

    void clearInactiveWarning() {
        loggedInactiveWarning = false;
    }

    VkDevice resolveVkDeviceOrLog(
            HostGraphicsPort backendPort,
            DebugViewMode mode,
            int viewportWidth,
            int viewportHeight
    ) {
        long device = backendPort.deviceHandle();
        long cmdBuf = backendPort.currentCommandBufferHandle();
        if (device == 0L || cmdBuf == 0L) {
            if (!loggedDispatchUnavailableWarning) {
                loggedDispatchUnavailableWarning = true;
                LOGGER.warn(
                        "VoxelC shaders READY (mode={}, {}x{}), but native handles unavailable (VkDevice=0x{}, VkCommandBuffer=0x{}).",
                        mode.name(), viewportWidth, viewportHeight,
                        Long.toHexString(device), Long.toHexString(cmdBuf));
            }
            return null;
        }
        VkDevice vkDevice = unwrapVkDevice(backendPort);
        if (vkDevice == null && !loggedDispatchUnavailableWarning) {
            loggedDispatchUnavailableWarning = true;
            LOGGER.warn("VoxelC skipping active frame (mode={}): unwrapped VkDevice=false.", mode.name());
        }
        return vkDevice;
    }

    VkCommandBuffer resolveVkCommandBufferOrLog(HostGraphicsPort backendPort, DebugViewMode mode) {
        VkCommandBuffer vkCmd = unwrapVkCommandBuffer(backendPort);
        if (vkCmd == null) {
            if (!loggedDispatchUnavailableWarning) {
                loggedDispatchUnavailableWarning = true;
                LOGGER.warn("VoxelC skipping active frame (mode={}): unwrapped VkCommandBuffer=false.", mode.name());
            }
            return null;
        }
        loggedDispatchUnavailableWarning = false;
        return vkCmd;
    }

    boolean checkBundleCompiledOrLog(CompiledPipelineBundle bundle, DebugViewMode mode) {
        if (!bundle.isCompiled()) {
            if (!loggedUncompiledBundleWarning) {
                loggedUncompiledBundleWarning = true;
                LOGGER.warn("VoxelC skipping active frame (mode={}): bundle not compiled (passes={}).",
                        mode.name(), bundle.computeSpirv().size());
            }
            return false;
        }
        loggedUncompiledBundleWarning = false;
        return true;
    }

    void executeHandSubFrame(
            HostGraphicsPort backendPort,
            VoxelCGpuBridge gpuBridge,
            VoxelCControlController controller,
            RenderpearlCameraExtractor cameraExtractor,
            long frameIndex,
            long startNanos,
            LongSupplier nanoTimeSupplier,
            int quadOffset,
            int quadCount
    ) {
        DebugViewMode mode = controller.viewMode();
        if (!mode.isEnabled()) {
            return;
        }
        VkCommandBuffer vkCmd = unwrapVkCommandBuffer(backendPort);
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
                cameraExtractor.capturedHudProjection(), elapsedSeconds, width, height, dynamicChunkQuads,
                cachedSolvedMicroMaxPixels, cachedSolvedMicroCutoutMaxPixels, quadOffset, quadCount);
    }

    void dispatchActiveFrame(
            VkDevice vkDevice,
            VkCommandBuffer vkCmd,
            CompiledPipelineBundle bundle,
            ShaderPipelineManager shaderManager,
            VoxelCGpuBridge gpuBridge,
            VoxelCControlController controller,
            TerrainCoordinator terrainCoordinator,
            RenderpearlCameraExtractor cameraExtractor,
            Runnable atlasSyncHook,
            long frameIndex,
            long startNanos,
            LongSupplier nanoTimeSupplier,
            DebugViewMode mode,
            int viewportWidth,
            int viewportHeight,
            boolean initialTakeoverReady
    ) {
        boolean subgroupControl = lastCapabilityDecision != null && lastCapabilityDecision.subgroupSizeControl();
        boolean bindlessTextures = lastCapabilityDecision != null && lastCapabilityDecision.bindlessTextures();
        boolean r32SfloatStorage = lastCapabilityDecision == null || lastCapabilityDecision.r32SfloatStorageImage();
        gpuBridge.ensureReady(
                vkDevice, bundle, controller.config(), subgroupControl,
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
        atlasSyncHook.run();
        int uploadBudget = initialTakeoverReady
                ? Math.max(controller.config().maxUploadsPerFrame(), 64)
                : TerrainCoordinator.MAX_PENDING_UPLOADS;
        gpuBridge.drainAndUploadSections(terrainCoordinator, uploadBudget, frameIndex, camFrame);

        float elapsedSeconds = (float) Math.max(0.0, (nanoTimeSupplier.getAsLong() - startNanos) / 1_000_000_000.0);
        int dynamicChunkQuads = AdaptiveParameterSolver.solveActiveHeavyTileChunkQuads(
                lastHardwareSnapshot, viewportWidth, viewportHeight);
        Minecraft mc = Minecraft.getInstance();
        RenderTarget mainTarget =
                (mc != null && mc.gameRenderer != null) ? mc.gameRenderer.mainRenderTarget() : null;
        boolean diffCompare = VoxelCClientMod.isDiffCompareActive(mode, controller.config());
        gpuBridge.executeFrame(
                vkCmd, mc, mainTarget, diffCompare, frameIndex, mode, controller.config(),
                camFrame, elapsedSeconds, viewportWidth, viewportHeight, dynamicChunkQuads,
                cachedSolvedMicroMaxPixels, cachedSolvedMicroCutoutMaxPixels,
                terrainCoordinator::isSectionTracked);
    }

    CompactF3HudFormatter.CompactHudSnapshot buildCompactHudSnapshot(
            VoxelCControlController controller,
            ShaderPipelineManager shaderManager,
            double gpuTotalMs,
            double lastFrameIntervalMs,
            double lastCpuTotalMs,
            int residentSections,
            int allocatedQuadSlots
    ) {
        String effectiveError = !shaderManager.lastError().isBlank()
                ? shaderManager.lastError()
                : controller.failureReason();
        return new CompactF3HudFormatter.CompactHudSnapshot(
                controller.backendStatus(),
                controller.viewMode(),
                controller.isVanillaSuppressionEffective(),
                lastFrameIntervalMs,
                gpuTotalMs,
                lastCpuTotalMs,
                residentSections,
                controller.config().maxResidentSections(),
                allocatedQuadSlots,
                shaderManager.pipelineState().name(),
                effectiveError);
    }

    FrameTelemetryRecord buildTelemetryRecord(
            long frameIndex,
            VoxelCGpuTelemetry gpuTelemetry,
            DebugViewMode mode,
            double frameIntervalMs,
            double cpuMs,
            int viewportWidth,
            int viewportHeight,
            int residentSectionsValue,
            int lastDispatchedSlots,
            long stagingUploadBytes,
            int pcieCopyCount,
            int pcieReadbackCopyCount,
            long pcieReadbackBytes,
            int dynamicQuadCount,
            int handQuadCount
    ) {
        HardwareSnapshot liveHw = AdaptiveParameterSolver.resolveSnapshotForViewport(
                lastHardwareSnapshot, viewportWidth, viewportHeight);
        int dispatchedSlotBound = mode.isEnabled() ? lastDispatchedSlots : residentSectionsValue;
        return gpuTelemetry.buildTelemetryRecord(
                frameIndex, mode, frameIntervalMs, cpuMs, viewportWidth, viewportHeight,
                residentSectionsValue, dispatchedSlotBound, stagingUploadBytes,
                pcieCopyCount, pcieReadbackCopyCount, pcieReadbackBytes, liveHw,
                dynamicQuadCount, handQuadCount);
    }

    static void syncMinecraftRenderDistance(VoxelCControlController controller) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.options != null) {
                controller.config().applyAutoRenderDistance(mc.options.renderDistance().get());
            }
        } catch (Throwable _) {
        }
    }

    private static VkDevice unwrapVkDevice(HostGraphicsPort backendPort) {
        VkDevice vkDevice = backendPort instanceof VulkanHostGraphicsPort vkPort
                ? vkPort.vkDevice()
                : RenderpearlVulkanBackendPort.tryUnwrapVkDevice();
        return vkDevice != null ? vkDevice : RenderpearlVulkanBackendPort.tryUnwrapVkDevice();
    }

    private static VkCommandBuffer unwrapVkCommandBuffer(HostGraphicsPort backendPort) {
        VkCommandBuffer vkCmd = backendPort instanceof VulkanHostGraphicsPort vkPort
                ? vkPort.currentVkCommandBuffer()
                : RenderpearlVulkanBackendPort.tryUnwrapCommandBuffer();
        return vkCmd != null ? vkCmd : RenderpearlVulkanBackendPort.tryUnwrapCommandBuffer();
    }
}
