package dev.voxelc.adapter.render;

import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.hud.CompactF3HudFormatter;
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import java.util.Arrays;
import java.util.function.DoubleUnaryOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Zero-allocation frame telemetry, timing, viewport, residency counter, and HUD snapshot state
 * extracted from {@link ClientFramePipeline}.
 */
final class PipelineTelemetryState {

    /** Pause clamp threshold in milliseconds per Spec Section 4.4 &amp; 5.3. */
    static final double MAX_FRAME_INTERVAL_MS = 2_000.0;
    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());
    private static final int STAGE_SPLIT_RING_SIZE = 256;

    private final long startNanos;
    private final float[] stage1RingMs = new float[STAGE_SPLIT_RING_SIZE];
    private final float[] stage2RingMs = new float[STAGE_SPLIT_RING_SIZE];
    private int stageSplitCursor;
    private int stageSplitCount;
    private float stage1PeakMs;
    private float stage2PeakMs;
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
        logStageSplitSummaryAndReset();
        this.residentSections = 0;
        this.allocatedQuadSlots = 0;
    }

    private void recordStageSplit(long stage1CpuNanos, double cpuTotalMs) {
        if (!Double.isFinite(cpuTotalMs) || cpuTotalMs < 0.0) {
            return;
        }
        float s1 = (float) (Math.max(0L, stage1CpuNanos) / 1_000_000.0);
        float s2 = (float) Math.max(0.0, cpuTotalMs - s1);
        stage1RingMs[stageSplitCursor] = s1;
        stage2RingMs[stageSplitCursor] = s2;
        stageSplitCursor = (stageSplitCursor + 1) & (STAGE_SPLIT_RING_SIZE - 1);
        if (stageSplitCount < STAGE_SPLIT_RING_SIZE) {
            stageSplitCount++;
        }
        if (s1 > stage1PeakMs) {
            stage1PeakMs = s1;
        }
        if (s2 > stage2PeakMs) {
            stage2PeakMs = s2;
        }
    }

    private void logStageSplitSummaryAndReset() {
        int n = stageSplitCount;
        if (n >= 16) {
            float[] s1Copy = Arrays.copyOf(stage1RingMs, n);
            float[] s2Copy = Arrays.copyOf(stage2RingMs, n);
            Arrays.sort(s1Copy);
            Arrays.sort(s2Copy);
            int p50Idx = Math.min(n - 1, Math.max(0, (int) Math.ceil(0.50 * n) - 1));
            int p99Idx = Math.min(n - 1, Math.max(0, (int) Math.ceil(0.99 * n) - 1));
            LOGGER.info(
                    "VoxelC RT CPU split summary (window={}): stage1[p50={}ms, p99={}ms, max={}ms], stage2[p50={}ms, p99={}ms, max={}ms]",
                    n,
                    String.format(java.util.Locale.ROOT, "%.3f", s1Copy[p50Idx]),
                    String.format(java.util.Locale.ROOT, "%.3f", s1Copy[p99Idx]),
                    String.format(java.util.Locale.ROOT, "%.3f", stage1PeakMs),
                    String.format(java.util.Locale.ROOT, "%.3f", s2Copy[p50Idx]),
                    String.format(java.util.Locale.ROOT, "%.3f", s2Copy[p99Idx]),
                    String.format(java.util.Locale.ROOT, "%.3f", stage2PeakMs));
        }
        stageSplitCursor = 0;
        stageSplitCount = 0;
        stage1PeakMs = 0.0f;
        stage2PeakMs = 0.0f;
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
        if (activeMode.isEnabled()) {
            recordStageSplit(frameContext.stage1CpuNanos(), frameContext.cpuTotalMs());
        }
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
