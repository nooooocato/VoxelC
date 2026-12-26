package dev.voxelc.lod.harness;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Immutable machine-readable verdict produced by {@link ResidencyFuzzOracle}.
 *
 * @param passed {@code true} iff every invariant held across all audited frames
 * @param seed deterministic PRNG seed used for the run
 * @param totalFrames total simulated frames ({@code >= 10_000} for standard soak)
 * @param pausedFrames number of frames with admission paused
 * @param pausedFrameRatio fraction of frames paused ({@code <= 0.10} required)
 * @param holeCount total uncovered required horizon column observations
 * @param overlapCount total concurrent unhidden parent+child or cross-tier overlap count
 * @param oomCount total pool/slot hard-cap overflow or unrecovered OOM events
 * @param pEvictBangBangCycles total hysteresis violations or rapid pause/unpause thrashing cycles
 * @param unstrippedTierKeyViolations total disk/cache keys observed with {@code
 *     PackedNodeKey[56:55] != 0}
 * @param ghostEmptyResurrectionCount total {@code EMPTY_RESIDENT} demolished columns covered by
 *     ghost parents
 * @param elapsedMs wall-clock JVM execution duration in milliseconds
 * @param peakPEvict peak observed {@code P_evict} ratio across the run
 * @param peakPAdmit peak observed {@code P_admit} ratio across the run
 * @param failedInvariants non-empty list of breached invariant identifiers when {@code !passed}
 * @param sampleViolations first diagnostic violation strings for rapid root-causing
 */
public record ResidencyFuzzVerdict(
        boolean passed,
        long seed,
        int totalFrames,
        int pausedFrames,
        double pausedFrameRatio,
        int holeCount,
        int overlapCount,
        int oomCount,
        int pEvictBangBangCycles,
        int unstrippedTierKeyViolations,
        int ghostEmptyResurrectionCount,
        long elapsedMs,
        double peakPEvict,
        double peakPAdmit,
        List<String> failedInvariants,
        List<String> sampleViolations) {
    /** Maximum allowed paused frame ratio under sustained pressure ({@code 10%}). */
    public static final double MAX_PAUSED_FRAME_RATIO = 0.10;

    /** Hysteresis unlock threshold for {@code P_evict} ({@code <= 0.75}). */
    public static final double UNLOCK_P_EVICT_MAX = 0.75;

    /** Hysteresis unlock threshold for {@code P_admit} ({@code < 0.85}). */
    public static final double UNLOCK_P_ADMIT_MAX = 0.85;

    public ResidencyFuzzVerdict {
        failedInvariants = failedInvariants == null ? List.of() : List.copyOf(failedInvariants);
        sampleViolations = sampleViolations == null ? List.of() : List.copyOf(sampleViolations);
    }

    /** Serializes this verdict into canonical machine-readable JSON. */
    public String toJson() {
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\"ok\":")
                .append(passed)
                .append(",\"passed\":")
                .append(passed)
                .append(",\"seed\":")
                .append(seed)
                .append(",\"totalFrames\":")
                .append(totalFrames)
                .append(",\"pausedFrames\":")
                .append(pausedFrames)
                .append(",\"pausedFrameRatio\":")
                .append(fmt4(pausedFrameRatio))
                .append(",\"holeCount\":")
                .append(holeCount)
                .append(",\"overlapCount\":")
                .append(overlapCount)
                .append(",\"oomCount\":")
                .append(oomCount)
                .append(",\"pEvictBangBangCycles\":")
                .append(pEvictBangBangCycles)
                .append(",\"unstrippedTierKeyViolations\":")
                .append(unstrippedTierKeyViolations)
                .append(",\"ghostEmptyResurrectionCount\":")
                .append(ghostEmptyResurrectionCount)
                .append(",\"elapsedMs\":")
                .append(elapsedMs)
                .append(",\"peakPEvict\":")
                .append(fmt4(peakPEvict))
                .append(",\"peakPAdmit\":")
                .append(fmt4(peakPAdmit))
                .append(",\"failedInvariants\":");
        appendJsonStringArray(sb, failedInvariants);
        sb.append(",\"sampleViolations\":");
        appendJsonStringArray(sb, sampleViolations);
        sb.append('}');
        return sb.toString();
    }

    private static void appendJsonStringArray(StringBuilder sb, List<String> items) {
        sb.append('[');
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(quote(items.get(i)));
        }
        sb.append(']');
    }

    private static String fmt4(double v) {
        return Double.isFinite(v) ? String.format(Locale.ROOT, "%.4f", v) : "0.0000";
    }

    private static String quote(String raw) {
        String s = Objects.requireNonNullElse(raw, "");
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }
}
