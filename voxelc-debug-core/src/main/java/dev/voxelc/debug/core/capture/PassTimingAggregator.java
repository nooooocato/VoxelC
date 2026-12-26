package dev.voxelc.debug.core.capture;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Aggregates multi-sample zero-copy GPU sub-pass timings ({@link CapturePreset#PROFILE_ONLY}) into
 * robust {@code min / median / p90 / max} statistics and relative percentage shares of the frame
 * span, neutralizing single-frame Windows WDDM preemption spikes and GPU P-state clock scaling.
 */
public final class PassTimingAggregator {

    /** Per-pass aggregated timing summary across {@code samples} frames. */
    public record PassStats(
            String passId,
            int samples,
            double minMs,
            double medianMs,
            double p90Ms,
            double maxMs,
            double sharePct) {}

    /** Aggregated World + Hand multi-sample GPU pass timing profile. */
    public record AggregatedProfile(
            int sampleCount,
            double worldTotalMinMs,
            double worldTotalMedianMs,
            double worldTotalP90Ms,
            double handTotalMinMs,
            double handTotalMedianMs,
            double handTotalP90Ms,
            Map<String, PassStats> worldPasses,
            Map<String, PassStats> handPasses) {}

    private PassTimingAggregator() {}

    /** Aggregates one or more {@link CaptureSnapshot}s into robust multi-sample statistics. */
    public static AggregatedProfile aggregate(List<CaptureSnapshot> snapshots) {
        if (snapshots == null || snapshots.isEmpty()) {
            return new AggregatedProfile(0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, Map.of(), Map.of());
        }
        int n = snapshots.size();
        double[] worldTotals = new double[n];
        double[] handTotals = new double[n];
        Map<String, List<Double>> worldSeries = new LinkedHashMap<>();
        Map<String, List<Double>> handSeries = new LinkedHashMap<>();

        for (int i = 0; i < n; i++) {
            CaptureSnapshot s = snapshots.get(i);
            double wt = 0.0;
            for (var e : s.worldSubPassTimingsMs().entrySet()) {
                worldSeries.computeIfAbsent(e.getKey(), _ -> new ArrayList<>(n)).add(e.getValue());
                wt += e.getValue();
            }
            worldTotals[i] = wt;

            double ht = 0.0;
            for (var e : s.handSubPassTimingsMs().entrySet()) {
                handSeries.computeIfAbsent(e.getKey(), _ -> new ArrayList<>(n)).add(e.getValue());
                ht += e.getValue();
            }
            handTotals[i] = ht;
        }

        Arrays.sort(worldTotals);
        Arrays.sort(handTotals);
        double wMin = round4(worldTotals[0]);
        double wMed = round4(percentile(worldTotals, 0.50));
        double wP90 = round4(percentile(worldTotals, 0.90));
        double hMin = round4(handTotals[0]);
        double hMed = round4(percentile(handTotals, 0.50));
        double hP90 = round4(percentile(handTotals, 0.90));

        Map<String, PassStats> worldStats = summarizeSeries(worldSeries, wMed);
        Map<String, PassStats> handStats = summarizeSeries(handSeries, hMed);
        return new AggregatedProfile(n, wMin, wMed, wP90, hMin, hMed, hP90, worldStats, handStats);
    }

    private static Map<String, PassStats> summarizeSeries(
            Map<String, List<Double>> series, double totalMedianMs) {
        Map<String, PassStats> out = new LinkedHashMap<>();
        for (var e : series.entrySet()) {
            List<Double> vals = e.getValue();
            double[] arr = new double[vals.size()];
            for (int i = 0; i < vals.size(); i++) {
                arr[i] = vals.get(i);
            }
            Arrays.sort(arr);
            double med = percentile(arr, 0.50);
            double share = totalMedianMs > 1e-9 ? (med / totalMedianMs) * 100.0 : 0.0;
            out.put(
                    e.getKey(),
                    new PassStats(
                            e.getKey(),
                            arr.length,
                            round4(arr[0]),
                            round4(med),
                            round4(percentile(arr, 0.90)),
                            round4(arr[arr.length - 1]),
                            Math.round(share * 100.0) / 100.0));
        }
        return Map.copyOf(out);
    }

    private static double percentile(double[] sorted, double p) {
        if (sorted.length == 0) {
            return 0.0;
        }
        if (sorted.length == 1) {
            return sorted[0];
        }
        double pos = (sorted.length - 1) * p;
        int lo = (int) Math.floor(pos);
        int hi = Math.min(sorted.length - 1, lo + 1);
        double frac = pos - lo;
        return sorted[lo] + (sorted[hi] - sorted[lo]) * frac;
    }

    private static double round4(double v) {
        return Math.round(v * 10_000.0) / 10_000.0;
    }
}
