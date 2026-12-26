package dev.voxelc.adapter.hud;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.DetailedHudProvider;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Formats the 4-line core-owned compact F3 HUD summary and delegates to {@link
 * DiagnosticsSpi#detailedHudProvider()} when F7 detailed mode is enabled and an agent is attached
 * (Spec Section 3.1). Keeps F3 strictly to 4 compact lines when detached/compact (never dumping
 * error/warning/pipeline strings into F3) while reflecting F7 toggle state on line 4 and allocating
 * zero probe buffers when {@code voxelc-agent} is detached.
 */
public final class CompactF3HudFormatter {

    /** Fixed number of lines in the compact F3 view. */
    public static final int COMPACT_LINE_COUNT = 4;

    /**
     * Pure snapshot of minimal runtime state needed for the compact F3 view.
     *
     * @param backendStatus current backend lifecycle status
     * @param viewMode active {@link DebugViewMode}
     * @param vanillaSuppressed whether vanilla terrain suppression is effectively active
     * @param frameIntervalMs wall-clock frame interval in ms ({@code <= 0} or non-finite renders as
     *     {@code n/a})
     * @param gpuTotalMs disjoint GPU total time in ms ({@code NaN} or {@code < 0} renders as {@code
     *     n/a})
     * @param cpuTotalMs CPU recording time in ms ({@code NaN} or {@code < 0} renders as {@code
     *     n/a})
     * @param residentSections currently resident sections in arena
     * @param maxResidentSections configured section slot capacity
     * @param allocatedQuadSlots currently allocated quad slots
     * @param pipelineStatus optional live renderer pipeline state (e.g. {@code READY}, {@code
     *     COMPILING_SHADERS})
     * @param failureReason optional backend or pipeline error message surfaced directly in F3
     */
    public record CompactHudSnapshot(
            CapabilityEvaluator.BackendStatus backendStatus,
            DebugViewMode viewMode,
            boolean vanillaSuppressed,
            double frameIntervalMs,
            double gpuTotalMs,
            double cpuTotalMs,
            int residentSections,
            int maxResidentSections,
            int allocatedQuadSlots,
            int voxPct,
            int genPct,
            int lgtPct,
            boolean admissionPaused,
            String pipelineStatus,
            String failureReason) {
        public CompactHudSnapshot {
            Objects.requireNonNull(backendStatus, "backendStatus");
            Objects.requireNonNull(viewMode, "viewMode");
            pipelineStatus = pipelineStatus == null ? "" : pipelineStatus;
            failureReason = failureReason == null ? "" : failureReason;
        }

        /** Convenience constructor with empty {@code pipelineStatus} and {@code failureReason}. */
        public CompactHudSnapshot(
                CapabilityEvaluator.BackendStatus backendStatus,
                DebugViewMode viewMode,
                boolean vanillaSuppressed,
                double frameIntervalMs,
                double gpuTotalMs,
                double cpuTotalMs,
                int residentSections,
                int maxResidentSections,
                int allocatedQuadSlots) {
            this(
                    backendStatus,
                    viewMode,
                    vanillaSuppressed,
                    frameIntervalMs,
                    gpuTotalMs,
                    cpuTotalMs,
                    residentSections,
                    maxResidentSections,
                    allocatedQuadSlots,
                    0,
                    0,
                    0,
                    false,
                    "",
                    "");
        }

        /** Convenience constructor defaulting pool utilization percentages and pause flag. */
        public CompactHudSnapshot(
                CapabilityEvaluator.BackendStatus backendStatus,
                DebugViewMode viewMode,
                boolean vanillaSuppressed,
                double frameIntervalMs,
                double gpuTotalMs,
                double cpuTotalMs,
                int residentSections,
                int maxResidentSections,
                int allocatedQuadSlots,
                String pipelineStatus,
                String failureReason) {
            this(
                    backendStatus,
                    viewMode,
                    vanillaSuppressed,
                    frameIntervalMs,
                    gpuTotalMs,
                    cpuTotalMs,
                    residentSections,
                    maxResidentSections,
                    allocatedQuadSlots,
                    0,
                    0,
                    0,
                    false,
                    pipelineStatus,
                    failureReason);
        }
    }

    private CompactF3HudFormatter() {}

    /**
     * Builds either the detailed F7 lines (when {@code detailedF3Mode} is enabled and an attached
     * {@code voxelc-agent} provides them) or the compact F3 summary with visible F7 state and
     * error/pipeline diagnostic surfacing.
     *
     * @param snapshot current runtime snapshot
     * @param detailedF3Mode whether F7 detailed mode is toggled on
     * @return immutable list of formatted F3 lines
     */
    public static List<String> buildHudLines(CompactHudSnapshot snapshot, boolean detailedF3Mode) {
        Objects.requireNonNull(snapshot, "snapshot");
        if (detailedF3Mode && DiagnosticsSpi.isAgentAttached()) {
            DetailedHudProvider provider = DiagnosticsSpi.detailedHudProvider();
            if (provider.isAvailable()) {
                List<String> detailed = provider.buildDetailedLines();
                if (detailed != null && !detailed.isEmpty()) {
                    return List.copyOf(detailed);
                }
            }
        }
        return buildCompactLines(snapshot, detailedF3Mode);
    }

    /**
     * Builds the compact F3 summary with {@code detailedF3Mode = false}.
     *
     * @param snapshot current runtime snapshot
     * @return immutable list of F3 lines
     */
    public static List<String> buildCompactLines(CompactHudSnapshot snapshot) {
        return buildCompactLines(snapshot, false);
    }

    /**
     * Builds the strictly 4-line compact F3 summary, reflecting {@code detailedF3Mode} on line 4
     * without dumping error, warning, or pipeline diagnostic strings into F3.
     *
     * @param snapshot current runtime snapshot
     * @param detailedF3Mode whether F7 detailed mode is toggled on
     * @return immutable 4-line list of F3 lines
     */
    public static List<String> buildCompactLines(
            CompactHudSnapshot snapshot, boolean detailedF3Mode) {
        Objects.requireNonNull(snapshot, "snapshot");
        String line1 =
                String.format(
                        Locale.ROOT,
                        "[VoxelC] Status: %s | View: %s | Suppress: %s",
                        snapshot.backendStatus().name(),
                        snapshot.viewMode().displayLabel(),
                        snapshot.vanillaSuppressed() ? "ON" : "OFF");
        String line2 =
                String.format(
                        Locale.ROOT,
                        "[VoxelC] Frame: %s | GPU: %s | CPU: %s",
                        formatPositiveMs(snapshot.frameIntervalMs()),
                        formatNonNegativeMs(snapshot.gpuTotalMs()),
                        formatNonNegativeMs(snapshot.cpuTotalMs()));
        String pausedTag = snapshot.admissionPaused() ? " [PAUSED]" : "";
        String line3 =
                String.format(
                        Locale.ROOT,
                        "[VoxelC] Arena: %d/%d sections | Quads: %d | vox=%d%% gen=%d%% lgt=%d%%%s",
                        snapshot.residentSections(),
                        snapshot.maxResidentSections(),
                        snapshot.allocatedQuadSlots(),
                        snapshot.voxPct(),
                        snapshot.genPct(),
                        snapshot.lgtPct(),
                        pausedTag);

        boolean attached = DiagnosticsSpi.isAgentAttached();
        String agentStatus =
                attached
                        ? "attached (" + DiagnosticsSpi.activeProviderId().orElse("agent") + ")"
                        : "detached";
        String detailHint = detailedF3Mode ? "detail=ON" : "detail=OFF";
        String line4 = "[VoxelC] Agent: " + agentStatus + " | F7 " + detailHint;

        return List.of(line1, line2, line3, line4);
    }

    private static String formatPositiveMs(double ms) {
        if (!Double.isFinite(ms) || ms <= 0.0) {
            return "n/a";
        }
        return String.format(Locale.ROOT, "%.2f ms", ms);
    }

    private static String formatNonNegativeMs(double ms) {
        if (!Double.isFinite(ms) || ms < 0.0) {
            return "n/a";
        }
        return String.format(Locale.ROOT, "%.2f ms", ms);
    }
}
