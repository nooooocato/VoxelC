package dev.voxelc.adapter.render;

import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.hud.CompactF3HudFormatter;
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import java.util.function.DoubleUnaryOperator;

/**
 * Zero-allocation frame telemetry, timing, viewport, residency counter, and HUD snapshot state
 * extracted from {@link ClientFramePipeline}.
 */
final class PipelineTelemetryState {

    /** Pause clamp threshold in milliseconds per Spec Section 4.4 &amp; 5.3. */
    static final double MAX_FRAME_INTERVAL_MS = 2_000.0;

    private final long startNanos;
    private long lastFrameNanos = -1L;
    private long frameIndex;

    private volatile double lastFrameIntervalMs;
    private volatile double lastCpuTotalMs = Double.NaN;
    private volatile int residentSections;
    private volatile int allocatedQuadSlots;
    private volatile long lastVanillaRedrawFrameIndex = -100L;
    private volatile int lastViewportWidth;
    private volatile int lastViewportHeight;
    private volatile DoubleUnaryOperator elapsedSecondsFilter;

    private boolean loggedInactiveWarning;
    private boolean loggedDispatchUnavailableWarning;
    private boolean loggedUncompiledBundleWarning;

    PipelineTelemetryState(long startNanos) {
        this.startNanos = startNanos;
    }

    long advanceFrameIndex() {
        return ++frameIndex;
    }

    long frameIndex() {
        return frameIndex;
    }

    double lastFrameIntervalMs() {
        return lastFrameIntervalMs;
    }

    int residentSections() {
        return residentSections;
    }

    int lastViewportWidth() {
        return lastViewportWidth;
    }

    int lastViewportHeight() {
        return lastViewportHeight;
    }

    long lastVanillaRedrawFrameIndex() {
        return lastVanillaRedrawFrameIndex;
    }

    void setElapsedSecondsFilter(DoubleUnaryOperator filter) {
        this.elapsedSecondsFilter = filter;
    }

    void recordFrameIntervalMs(double frameIntervalMs) {
        this.lastFrameIntervalMs = frameIntervalMs;
    }

    void recordCpuTotalMs(double cpuMs) {
        this.lastCpuTotalMs = cpuMs;
    }

    void updateResidencyCounts(int resident, int allocated) {
        this.residentSections = Math.max(0, resident);
        this.allocatedQuadSlots = Math.max(0, allocated);
    }

    void setResidentSections(int resident) {
        this.residentSections = Math.max(0, resident);
    }

    void updateViewport(int width, int height) {
        this.lastViewportWidth = width;
        this.lastViewportHeight = height;
    }

    void recordVanillaRedrawFrame(long frameIdx) {
        this.lastVanillaRedrawFrameIndex = frameIdx;
    }

    void resetWorldResidency() {
        this.residentSections = 0;
        this.allocatedQuadSlots = 0;
    }

    boolean markInactiveWarningLogged() {
        if (loggedInactiveWarning) {
            return false;
        }
        loggedInactiveWarning = true;
        return true;
    }

    void clearInactiveWarning() {
        loggedInactiveWarning = false;
    }

    boolean markDispatchUnavailableWarningLogged() {
        if (loggedDispatchUnavailableWarning) {
            return false;
        }
        loggedDispatchUnavailableWarning = true;
        return true;
    }

    void clearDispatchUnavailableWarning() {
        loggedDispatchUnavailableWarning = false;
    }

    boolean markUncompiledBundleWarningLogged() {
        if (loggedUncompiledBundleWarning) {
            return false;
        }
        loggedUncompiledBundleWarning = true;
        return true;
    }

    void clearUncompiledBundleWarning() {
        loggedUncompiledBundleWarning = false;
    }

    float computeElapsedSeconds(long nowNanos) {
        double live = Math.max(0.0, (nowNanos - startNanos) / 1_000_000_000.0);
        DoubleUnaryOperator filter = elapsedSecondsFilter;
        return (float) (filter != null ? filter.applyAsDouble(live) : live);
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
                        || intervalMs > MAX_FRAME_INTERVAL_MS)
                ? 0.0
                : intervalMs;
    }

    CompactF3HudFormatter.CompactHudSnapshot buildCompactHudSnapshot(
            VoxelCControlController controller,
            ShaderPipelineManager shaderManager,
            GpuRenderSession gpuSession) {
        String effectiveError = !shaderManager.lastError().isBlank()
                ? shaderManager.lastError()
                : controller.failureReason();
        int realMaxResidentSections = gpuSession.isArenaReady()
                ? gpuSession.maxResidentSections()
                : controller.config().getInt(ConfigKey.MAX_RESIDENT_SECTIONS);
        return new CompactF3HudFormatter.CompactHudSnapshot(
                controller.backendStatus(),
                controller.viewMode(),
                controller.isVanillaSuppressionEffective(),
                lastFrameIntervalMs,
                gpuSession.telemetry().gpuTotalMs(),
                lastCpuTotalMs,
                residentSections,
                realMaxResidentSections,
                allocatedQuadSlots,
                gpuSession.voxelPoolUtilizationPct(),
                gpuSession.generalPoolUtilizationPct(),
                gpuSession.lightGridPoolUtilizationPct(),
                gpuSession.isArenaAdmissionPaused(),
                shaderManager.pipelineState().name(),
                effectiveError);
    }

    FrameTelemetryRecord buildTelemetryRecord(
            BackendCapabilityState capabilityState,
            GpuRenderSession gpuSession,
            FrameContext frameContext,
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
        HardwareSnapshot liveHw = AdaptiveParameterSolver.resolveSnapshotForViewport(
                capabilityState.hardwareSnapshot(), viewportWidth, viewportHeight);
        int dispatchedSlotBound = mode.isEnabled()
                ? gpuSession.lastDispatchedSectionSlots() : residentSectionsValue;
        return gpuSession.telemetry().buildTelemetryRecord(
                frameIndex, mode, frameIntervalMs, cpuMs, viewportWidth, viewportHeight,
                residentSectionsValue, dispatchedSlotBound, stagingUploadBytes,
                pcieCopyCount, pcieReadbackCopyCount, pcieReadbackBytes, liveHw,
                frameContext.dynamicQuadCount(), frameContext.handQuadCount());
    }

    void publishStage4Telemetry(
            FrameContext frameContext,
            BackendCapabilityState capabilityState,
            GpuRenderSession gpuSession) {
        DebugViewMode activeMode = frameContext.activeMode();
        int viewportWidth = frameContext.viewportWidth();
        int viewportHeight = frameContext.viewportHeight();
        int dispatchedSlotBound = activeMode.isEnabled()
                ? gpuSession.lastDispatchedSectionSlots() : residentSections;
        int dynamicQuadCount = activeMode.isEnabled() ? frameContext.dynamicQuadCount() : 0;
        int handQuadCount = activeMode.isEnabled() ? frameContext.handQuadCount() : 0;
        gpuSession.telemetry().publishIfAttached(
                frameContext.frameIndex(), activeMode,
                frameContext.frameIntervalMs(), frameContext.cpuTotalMs(),
                viewportWidth, viewportHeight, residentSections, dispatchedSlotBound,
                AdaptiveParameterSolver.resolveSnapshotForViewport(
                        capabilityState.hardwareSnapshot(), viewportWidth, viewportHeight),
                dynamicQuadCount, handQuadCount);
    }
}
