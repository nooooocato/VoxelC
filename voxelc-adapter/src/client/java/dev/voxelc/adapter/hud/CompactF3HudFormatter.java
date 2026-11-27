package dev.voxelc.adapter.hud;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.DetailedHudProvider;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Formats the 4-line core-owned compact F3 HUD summary and delegates to
 * {@link DiagnosticsSpi#detailedHudProvider()} when F7 detailed mode is enabled and an agent is
 * attached (Spec Section 3.1). Allocates zero probe buffers when {@code voxelc-agent} is detached.
 */
public final class CompactF3HudFormatter {

    /** Expected number of lines in the compact F3 view. */
    public static final int COMPACT_LINE_COUNT = 4;

    /**
     * Pure snapshot of minimal runtime state needed for the 4-line compact F3 view.
     *
     * @param backendStatus            current backend lifecycle status
     * @param viewMode                 active {@link DebugViewMode}
     * @param vanillaSuppressed        whether vanilla terrain suppression is effectively active
     * @param frameIntervalMs          wall-clock frame interval in ms ({@code <= 0} or non-finite renders as {@code n/a})
     * @param gpuTotalMs               disjoint GPU total time in ms ({@code NaN} or {@code < 0} renders as {@code n/a})
     * @param cpuTotalMs               CPU recording time in ms ({@code NaN} or {@code < 0} renders as {@code n/a})
     * @param residentSections         currently resident sections in arena
     * @param maxResidentSections      configured section slot capacity
     * @param allocatedQuadSlots       currently allocated quad slots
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
            int allocatedQuadSlots
    ) {
        public CompactHudSnapshot {
            Objects.requireNonNull(backendStatus, "backendStatus");
            Objects.requireNonNull(viewMode, "viewMode");
        }
    }

    private CompactF3HudFormatter() {
    }

    /**
     * Builds either the detailed F7 lines (when {@code detailedF3Mode} is enabled and an attached
     * {@code voxelc-agent} provides them) or the 4-line compact F3 summary.
     *
     * @param snapshot       current runtime snapshot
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
        return buildCompactLines(snapshot);
    }

    /**
     * Builds the exact 4-line compact F3 summary (status/view, timings, arena residency, agent status).
     *
     * @param snapshot current runtime snapshot
     * @return immutable 4-element list of F3 lines
     */
    public static List<String> buildCompactLines(CompactHudSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        String line1 = String.format(
                Locale.ROOT,
                "[VoxelC] Status: %s | View: %s | Suppress: %s",
                snapshot.backendStatus().name(),
                snapshot.viewMode().displayLabel(),
                snapshot.vanillaSuppressed() ? "ON" : "OFF"
        );
        String line2 = String.format(
                Locale.ROOT,
                "[VoxelC] Frame: %s | GPU: %s | CPU: %s",
                formatPositiveMs(snapshot.frameIntervalMs()),
                formatNonNegativeMs(snapshot.gpuTotalMs()),
                formatNonNegativeMs(snapshot.cpuTotalMs())
        );
        String line3 = String.format(
                Locale.ROOT,
                "[VoxelC] Arena: %d/%d sections | Quads: %d",
                snapshot.residentSections(),
                snapshot.maxResidentSections(),
                snapshot.allocatedQuadSlots()
        );
        String agentStatus = DiagnosticsSpi.isAgentAttached()
                ? "attached (" + DiagnosticsSpi.activeProviderId().orElse("agent") + ")"
                : "detached";
        String line4 = "[VoxelC] Agent: " + agentStatus + " [F7 F3 | F8 View | F9 Reload | F10 Suppress]";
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
