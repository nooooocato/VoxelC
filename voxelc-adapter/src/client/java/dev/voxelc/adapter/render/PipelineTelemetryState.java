package dev.voxelc.adapter.render;

import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.hud.CompactF3HudFormatter;
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.Arrays;
import java.util.Locale;
import java.util.function.DoubleUnaryOperator;
import java.util.function.LongSupplier;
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
    private static final ThreadMXBean THREAD_MX_BEAN = ManagementFactory.getThreadMXBean();
    private static final boolean THREAD_CPU_SUPPORTED =
            THREAD_MX_BEAN != null && THREAD_MX_BEAN.isCurrentThreadCpuTimeSupported();

    private final long startNanos;
    private final LongSupplier threadCpuNanosSupplier;
    private final float[] stage1RingMs = new float[STAGE_SPLIT_RING_SIZE];
    private final float[] stage2RingMs = new float[STAGE_SPLIT_RING_SIZE];
    private final float[] wallTotalRingMs = new float[STAGE_SPLIT_RING_SIZE];
    private final float[] threadCpuRingMs = new float[STAGE_SPLIT_RING_SIZE];
    private int stageSplitCursor;
    private int stageSplitCount;
    private float stage1PeakMs;
    private float stage2PeakMs;
    private float wallTotalPeakMs;
    private int threadCpuCursor;
    private int threadCpuCount;
    private float threadCpuPeakMs;
    private long stage1WallStartNanos;
    private long stage1ThreadCpuStartNanos = -1L;
    private long stage1ThreadCpuNanos = -1L;
    private long stage2ThreadCpuStartNanos = -1L;
    private long stage2ThreadCpuNanos = -1L;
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
        this(
                startNanos,
                THREAD_CPU_SUPPORTED ? PipelineTelemetryState::currentThreadCpuTimeNanos : null);
    }

    PipelineTelemetryState(long startNanos, LongSupplier threadCpuNanosSupplier) {
        this.startNanos = startNanos;
        this.threadCpuNanosSupplier = threadCpuNanosSupplier;
    }

    private static long currentThreadCpuTimeNanos() {
        return THREAD_MX_BEAN.getCurrentThreadCpuTime();
    }

    private long sampleThreadCpuNanos() {
        return threadCpuNanosSupplier != null ? threadCpuNanosSupplier.getAsLong() : -1L;
    }

    void beginStage1Timing(long nowNanos) {
        this.stage1WallStartNanos = nowNanos;
        this.stage1ThreadCpuStartNanos = sampleThreadCpuNanos();
        this.stage1ThreadCpuNanos = -1L;
    }

    void endStage1Timing(FrameContext frameContext, long nowNanos) {
        frameContext.setStage1CpuNanos(nowNanos - stage1WallStartNanos);
        long cpuStart = stage1ThreadCpuStartNanos;
        if (cpuStart >= 0L) {
            long cpuEnd = sampleThreadCpuNanos();
            stage1ThreadCpuNanos = cpuEnd >= cpuStart ? (cpuEnd - cpuStart) : -1L;
        }
        stage1ThreadCpuStartNanos = -1L;
    }

    double beginStage2Timing(long nowNanos, boolean standaloneCall) {
        double intervalMs = sampleWallIntervalMs(nowNanos);
        recordFrameIntervalMs(intervalMs);
        if (standaloneCall) {
            stage1ThreadCpuStartNanos = -1L;
            stage1ThreadCpuNanos = -1L;
        }
        stage2ThreadCpuStartNanos = sampleThreadCpuNanos();
        stage2ThreadCpuNanos = -1L;
        return intervalMs;
    }

    double endStage2Timing(FrameContext frameContext, long stage2WallStartNanos, long nowNanos) {
        long stage2WallNanos = Math.max(0L, nowNanos - stage2WallStartNanos);
        long cpuStart = stage2ThreadCpuStartNanos;
        if (cpuStart >= 0L) {
            long cpuEnd = sampleThreadCpuNanos();
            stage2ThreadCpuNanos = cpuEnd >= cpuStart ? (cpuEnd - cpuStart) : -1L;
        }
        stage2ThreadCpuStartNanos = -1L;
        return (frameContext.stage1CpuNanos() + stage2WallNanos) / 1_000_000.0;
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

    void recordStageSplit(long stage1CpuNanos, double cpuTotalMs) {
        long threadCpuNanos = consumeStageThreadCpuNanos(stage1CpuNanos);
        if (!Double.isFinite(cpuTotalMs) || cpuTotalMs < 0.0) {
            return;
        }
        float s1 = (float) (Math.max(0L, stage1CpuNanos) / 1_000_000.0);
        float s2 = (float) Math.max(0.0, cpuTotalMs - s1);
        float wall = (float) cpuTotalMs;
        stage1RingMs[stageSplitCursor] = s1;
        stage2RingMs[stageSplitCursor] = s2;
        wallTotalRingMs[stageSplitCursor] = wall;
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
        if (wall > wallTotalPeakMs) {
            wallTotalPeakMs = wall;
        }
        if (threadCpuNanos >= 0L) {
            float threadCpuMs = (float) (threadCpuNanos / 1_000_000.0);
            threadCpuRingMs[threadCpuCursor] = threadCpuMs;
            threadCpuCursor = (threadCpuCursor + 1) & (STAGE_SPLIT_RING_SIZE - 1);
            if (threadCpuCount < STAGE_SPLIT_RING_SIZE) {
                threadCpuCount++;
            }
            if (threadCpuMs > threadCpuPeakMs) {
                threadCpuPeakMs = threadCpuMs;
            }
        }
    }

    private long consumeStageThreadCpuNanos(long stage1WallNanos) {
        long s1 = stage1ThreadCpuNanos;
        long s2 = stage2ThreadCpuNanos;
        stage1ThreadCpuNanos = -1L;
        stage2ThreadCpuNanos = -1L;
        if (s2 < 0L) {
            return -1L;
        }
        if (s1 >= 0L) {
            return s1 + s2;
        }
        return stage1WallNanos <= 0L ? s2 : -1L;
    }

    String buildStageSplitSummaryOrNull() {
        int n = stageSplitCount;
        if (n < 16) {
            return null;
        }
        String s1Stats = formatRingStats(stage1RingMs, n, stage1PeakMs);
        String s2Stats = formatRingStats(stage2RingMs, n, stage2PeakMs);
        String wallStats = formatRingStats(wallTotalRingMs, n, wallTotalPeakMs);
        String threadCpuStats =
                threadCpuCount >= 16
                        ? formatRingStats(threadCpuRingMs, threadCpuCount, threadCpuPeakMs)
                        : "unsupported";
        return "VoxelC RT CPU split summary (window="
                + n
                + "): stage1["
                + s1Stats
                + "], stage2["
                + s2Stats
                + "], threadCpu["
                + threadCpuStats
                + "] vs wall["
                + wallStats
                + "]";
    }

    private static String formatRingStats(float[] ring, int count, float peakMs) {
        float[] copy = Arrays.copyOf(ring, count);
        Arrays.sort(copy);
        int p50Idx = Math.min(count - 1, Math.max(0, (int) Math.ceil(0.50 * count) - 1));
        int p99Idx = Math.min(count - 1, Math.max(0, (int) Math.ceil(0.99 * count) - 1));
        return String.format(
                Locale.ROOT,
                "p50=%.3fms, p99=%.3fms, max=%.3fms",
                copy[p50Idx],
                copy[p99Idx],
                peakMs);
    }

    private void logStageSplitSummaryAndReset() {
        String summary = buildStageSplitSummaryOrNull();
        if (summary != null) {
            LOGGER.info(summary);
        }
        stageSplitCursor = 0;
        stageSplitCount = 0;
        stage1PeakMs = 0.0f;
        stage2PeakMs = 0.0f;
        wallTotalPeakMs = 0.0f;
        threadCpuCursor = 0;
        threadCpuCount = 0;
        threadCpuPeakMs = 0.0f;
        stage1ThreadCpuStartNanos = -1L;
        stage1ThreadCpuNanos = -1L;
        stage2ThreadCpuStartNanos = -1L;
        stage2ThreadCpuNanos = -1L;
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
        String effectiveError =
                !shaderManager.lastError().isBlank()
                        ? shaderManager.lastError()
                        : controller.failureReason();
        int realMaxResidentSections =
                gpuSession.isArenaReady()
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
        HardwareSnapshot liveHw =
                AdaptiveParameterSolver.resolveSnapshotForViewport(
                        capabilityState.hardwareSnapshot(), viewportWidth, viewportHeight);
        int dispatchedSlotBound =
                mode.isEnabled() ? gpuSession.lastDispatchedSectionSlots() : residentSectionsValue;
        return gpuSession
                .telemetry()
                .buildTelemetryRecord(
                        frameIndex,
                        mode,
                        frameIntervalMs,
                        cpuMs,
                        viewportWidth,
                        viewportHeight,
                        residentSectionsValue,
                        dispatchedSlotBound,
                        stagingUploadBytes,
                        pcieCopyCount,
                        pcieReadbackCopyCount,
                        pcieReadbackBytes,
                        liveHw,
                        frameContext.dynamicQuadCount(),
                        frameContext.handQuadCount());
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
        int dispatchedSlotBound =
                activeMode.isEnabled() ? gpuSession.lastDispatchedSectionSlots() : residentSections;
        int dynamicQuadCount = activeMode.isEnabled() ? frameContext.dynamicQuadCount() : 0;
        int handQuadCount = activeMode.isEnabled() ? frameContext.handQuadCount() : 0;
        gpuSession
                .telemetry()
                .publishIfAttached(
                        frameContext.frameIndex(),
                        activeMode,
                        frameContext.frameIntervalMs(),
                        frameContext.cpuTotalMs(),
                        viewportWidth,
                        viewportHeight,
                        residentSections,
                        dispatchedSlotBound,
                        AdaptiveParameterSolver.resolveSnapshotForViewport(
                                capabilityState.hardwareSnapshot(), viewportWidth, viewportHeight),
                        dynamicQuadCount,
                        handQuadCount);
    }
}
