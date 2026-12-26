package dev.voxelc.lod.harness;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Immutable machine-readable verdict emitted by {@link StorageCrashAndFlushOracle}.
 *
 * @param passed {@code true} iff all storage crash, LRU, and exit-flush invariants passed
 * @param tornTailTrials number of torn-tail crash recovery trials executed
 * @param tornTailLostCommittedPages number of previously committed pages lost across torn-tail
 *     remounts
 * @param mountErrors number of store mount/remount crashes or unexpected exceptions
 * @param corruptDecodes number of corrupt/failed page decodes after recovery
 * @param lruPeakDiskBytes peak observed {@code 1 m} static {@code L1} disk LRU footprint in bytes
 * @param lruCapBytes configured {@code 1 m} disk LRU cap in bytes
 * @param lruEvictions total {@code 1 m} disk LRU evictions observed
 * @param lruReconnectSurvived {@code true} when recently visited {@code 1 m} pages survived
 *     reconnect/reopen
 * @param lruCapExceeded {@code true} if {@code lruPeakDiskBytes > lruCapBytes} at any point
 * @param exitFlushMs measured graceful {@code close()} duration in milliseconds
 * @param exitFlushBudgetMs configured exit-flush deadline in milliseconds (SSOT {@code 100.0 ms})
 * @param exitFlushExceeded {@code true} if {@code exitFlushMs > exitFlushBudgetMs}
 * @param hungOrInterruptedIoThreads count of hung or interrupted {@code voxelc-vclod-*} IO threads
 *     on close
 * @param failedInvariants non-empty list of breached invariant identifiers when {@code !passed}
 * @param sampleViolations diagnostic violation messages for root-causing
 */
public record StorageSoakVerdict(
        boolean passed,
        int tornTailTrials,
        int tornTailLostCommittedPages,
        int mountErrors,
        int corruptDecodes,
        long lruPeakDiskBytes,
        long lruCapBytes,
        long lruEvictions,
        boolean lruReconnectSurvived,
        boolean lruCapExceeded,
        double exitFlushMs,
        double exitFlushBudgetMs,
        boolean exitFlushExceeded,
        int hungOrInterruptedIoThreads,
        List<String> failedInvariants,
        List<String> sampleViolations) {
    /** SSOT exit-flush deadline per {@code [DEC-20261216-01]} ({@code 100.0 ms}). */
    public static final double DEFAULT_EXIT_FLUSH_BUDGET_MS = 100.0;

    public StorageSoakVerdict {
        failedInvariants = failedInvariants == null ? List.of() : List.copyOf(failedInvariants);
        sampleViolations = sampleViolations == null ? List.of() : List.copyOf(sampleViolations);
    }

    /**
     * Evaluates raw soak measurements against SSOT storage invariants into a {@link
     * StorageSoakVerdict}.
     */
    public static StorageSoakVerdict evaluate(
            int tornTailTrials,
            int tornTailLostCommittedPages,
            int mountErrors,
            int corruptDecodes,
            long lruPeakDiskBytes,
            long lruCapBytes,
            long lruEvictions,
            boolean lruReconnectSurvived,
            double exitFlushMs,
            double exitFlushBudgetMs,
            int hungOrInterruptedIoThreads,
            List<String> sampleViolations) {
        boolean lruCapExceeded = lruCapBytes > 0L && lruPeakDiskBytes > lruCapBytes;
        boolean flushExceeded =
                !Double.isFinite(exitFlushMs)
                        || exitFlushMs < 0.0
                        || exitFlushMs > exitFlushBudgetMs;

        java.util.ArrayList<String> failed = new java.util.ArrayList<>();
        if (tornTailLostCommittedPages > 0) {
            failed.add("tornTailLostCommittedPages>0");
        }
        if (mountErrors > 0) {
            failed.add("mountErrors>0");
        }
        if (corruptDecodes > 0) {
            failed.add("corruptDecodes>0");
        }
        if (lruCapExceeded) {
            failed.add("lruDiskBytes>cap");
        }
        if (!lruReconnectSurvived) {
            failed.add("lruReconnectSurvived=false");
        }
        if (flushExceeded) {
            failed.add("exitFlushMs>budget");
        }
        if (hungOrInterruptedIoThreads > 0) {
            failed.add("hungOrInterruptedIoThreads>0");
        }
        return new StorageSoakVerdict(
                failed.isEmpty(),
                tornTailTrials,
                tornTailLostCommittedPages,
                mountErrors,
                corruptDecodes,
                lruPeakDiskBytes,
                lruCapBytes,
                lruEvictions,
                lruReconnectSurvived,
                lruCapExceeded,
                exitFlushMs,
                exitFlushBudgetMs,
                flushExceeded,
                hungOrInterruptedIoThreads,
                List.copyOf(failed),
                sampleViolations == null ? List.of() : List.copyOf(sampleViolations));
    }

    /** Serializes this verdict into machine-readable JSON. */
    public String toJson() {
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\"ok\":")
                .append(passed)
                .append(",\"passed\":")
                .append(passed)
                .append(",\"tornTailTrials\":")
                .append(tornTailTrials)
                .append(",\"tornTailLostCommittedPages\":")
                .append(tornTailLostCommittedPages)
                .append(",\"mountErrors\":")
                .append(mountErrors)
                .append(",\"corruptDecodes\":")
                .append(corruptDecodes)
                .append(",\"lruPeakDiskBytes\":")
                .append(lruPeakDiskBytes)
                .append(",\"lruCapBytes\":")
                .append(lruCapBytes)
                .append(",\"lruEvictions\":")
                .append(lruEvictions)
                .append(",\"lruReconnectSurvived\":")
                .append(lruReconnectSurvived)
                .append(",\"lruCapExceeded\":")
                .append(lruCapExceeded)
                .append(",\"exitFlushMs\":")
                .append(String.format(Locale.ROOT, "%.3f", exitFlushMs))
                .append(",\"exitFlushBudgetMs\":")
                .append(String.format(Locale.ROOT, "%.3f", exitFlushBudgetMs))
                .append(",\"exitFlushExceeded\":")
                .append(exitFlushExceeded)
                .append(",\"hungOrInterruptedIoThreads\":")
                .append(hungOrInterruptedIoThreads)
                .append(",\"failedInvariants\":");
        appendArray(sb, failedInvariants);
        sb.append(",\"sampleViolations\":");
        appendArray(sb, sampleViolations);
        sb.append('}');
        return sb.toString();
    }

    private static void appendArray(StringBuilder sb, List<String> items) {
        sb.append('[');
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('"').append(escape(items.get(i))).append('"');
        }
        sb.append(']');
    }

    private static String escape(String s) {
        return Objects.requireNonNullElse(s, "")
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }
}
