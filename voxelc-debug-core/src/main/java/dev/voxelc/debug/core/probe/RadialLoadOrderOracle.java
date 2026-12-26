package dev.voxelc.debug.core.probe;

import com.google.gson.JsonObject;
import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Radial star-burst load monotonicity oracle verifying that live uploaded/resident {@code L0} chunk
 * columns expand monotonically outward from camera distance rather than scanning row-by-row across
 * the chunk grid.
 *
 * <p>Combines two scale-free statistics:
 *
 * <ul>
 *   <li><b>Temporal Spearman rank correlation ({@code spearmanRho})</b> between column arrival
 *       order and Euclidean distance from the camera, plus far-before-near ring inversion rate;
 *   <li><b>Spatial radial separability ({@code radialAuc})</b> (Mann-Whitney U statistic) on
 *       intermediate partial-load snapshots measuring {@code P(dist(resident) < dist(unloaded))}.
 * </ul>
 */
public final class RadialLoadOrderOracle {

    public static final int MIN_SAMPLES = 16;
    public static final double MIN_SPEARMAN_RHO = 0.55;
    public static final double MIN_RADIAL_AUC = 0.78;
    public static final double MAX_FAR_BEFORE_NEAR_INVERSION_RATE = 0.18;
    public static final int RING_INVERSION_MARGIN = 2;

    private RadialLoadOrderOracle() {}

    /** Chunk column XZ coordinate. */
    public record ChunkCoord(int cx, int cz) {}

    /**
     * Single column first-arrival event with monotonic arrival order (upload seq or snapshot step).
     */
    public record ChunkArrival(int cx, int cz, int arrivalOrder) {}

    /** Radial load-order audit verdict. */
    public record Report(
            boolean passed,
            int sampleCount,
            double spearmanRho,
            double radialAuc,
            double farBeforeNearInversionRate,
            int maxRingObserved,
            int invertedRingPairs,
            String verdict,
            String summary) {
        public JsonObject toJsonObject() {
            JsonObject o = new JsonObject();
            o.addProperty("passed", passed);
            o.addProperty("sampleCount", sampleCount);
            o.addProperty("spearmanRho", round4(spearmanRho));
            o.addProperty("radialAuc", round4(radialAuc));
            o.addProperty("farBeforeNearInversionRate", round4(farBeforeNearInversionRate));
            o.addProperty("maxRingObserved", maxRingObserved);
            o.addProperty("invertedRingPairs", invertedRingPairs);
            o.addProperty("verdict", verdict);
            o.addProperty("summary", summary);
            return o;
        }
    }

    /**
     * Evaluates temporal arrival order monotonicity for columns streamed around {@code (camCx,
     * camCz)}.
     */
    public static Report evaluateArrivalSequence(
            int camCx, int camCz, List<ChunkArrival> arrivals) {
        Objects.requireNonNull(arrivals, "arrivals");
        int n = arrivals.size();
        if (n < MIN_SAMPLES) {
            return new Report(
                    false,
                    n,
                    0.0,
                    0.0,
                    1.0,
                    0,
                    0,
                    "INSUFFICIENT_SAMPLES",
                    "Only " + n + " arrivals observed (need >= " + MIN_SAMPLES + ")");
        }
        double[] orders = new double[n];
        double[] dists = new double[n];
        int[] chebs = new int[n];
        int maxRing = 0;
        for (int i = 0; i < n; i++) {
            ChunkArrival a = arrivals.get(i);
            int dx = a.cx() - camCx;
            int dz = a.cz() - camCz;
            orders[i] = a.arrivalOrder();
            dists[i] = Math.hypot(dx, dz);
            chebs[i] = Math.max(Math.abs(dx), Math.abs(dz));
            if (chebs[i] > maxRing) {
                maxRing = chebs[i];
            }
        }
        double rho = spearmanCorrelation(orders, dists);
        double inversionRate = computeFarBeforeNearInversionRate(orders, chebs);
        int invertedRingPairs = countInvertedRingPairs(orders, chebs, maxRing);
        boolean passed =
                rho >= MIN_SPEARMAN_RHO && inversionRate <= MAX_FAR_BEFORE_NEAR_INVERSION_RATE;
        String verdict =
                passed
                        ? "RADIAL_CONCENTRIC"
                        : (rho < 0.25 ? "ROW_SCAN_OR_NON_RADIAL" : "RADIAL_DEGRADED");
        String summary =
                String.format(
                        Locale.ROOT,
                        "%s samples=%d rho=%.3f invRate=%.3f maxRing=%d invRings=%d",
                        verdict,
                        n,
                        rho,
                        inversionRate,
                        maxRing,
                        invertedRingPairs);
        return new Report(
                passed, n, rho, 1.0, inversionRate, maxRing, invertedRingPairs, verdict, summary);
    }

    /**
     * Evaluates spatial concentricity of a single partial-load snapshot within Chebyshev {@code
     * radiusChunks} around {@code (camCx, camCz)} via Mann-Whitney radial AUC.
     */
    public static Report evaluateSinglePartialSnapshot(
            int camCx, int camCz, int radiusChunks, List<ChunkCoord> residentL0) {
        Objects.requireNonNull(residentL0, "residentL0");
        int r = Math.max(2, radiusChunks);
        Set<Long> resSet = new HashSet<>(residentL0.size() * 2 + 16);
        for (ChunkCoord c : residentL0) {
            if (Math.max(Math.abs(c.cx() - camCx), Math.abs(c.cz() - camCz)) <= r) {
                resSet.add(PackedNodeKey.columnKey(0, c.cx(), c.cz()));
            }
        }
        int totalGrid = (2 * r + 1) * (2 * r + 1);
        int resCount = resSet.size();
        int unloadedCount = totalGrid - resCount;
        if (resCount < MIN_SAMPLES || unloadedCount <= 0) {
            return new Report(
                    resCount >= totalGrid,
                    resCount,
                    1.0,
                    resCount >= totalGrid ? 1.0 : 0.0,
                    0.0,
                    r,
                    0,
                    resCount >= totalGrid ? "FULLY_LOADED" : "INSUFFICIENT_PARTIAL_SNAPSHOT",
                    "res=" + resCount + "/" + totalGrid);
        }
        double[] resDists = new double[resCount];
        double[] unlDists = new double[unloadedCount];
        int ri = 0;
        int ui = 0;
        int maxRing = 0;
        for (int dz = -r; dz <= r; dz++) {
            for (int dx = -r; dx <= r; dx++) {
                double d = Math.hypot(dx, dz);
                long key = PackedNodeKey.columnKey(0, camCx + dx, camCz + dz);
                if (resSet.contains(key)) {
                    resDists[ri++] = d;
                    maxRing = Math.max(maxRing, Math.max(Math.abs(dx), Math.abs(dz)));
                } else {
                    unlDists[ui++] = d;
                }
            }
        }
        double auc = computeRadialAuc(resDists, unlDists);
        boolean passed = auc >= MIN_RADIAL_AUC;
        String verdict = passed ? "RADIAL_CONCENTRIC" : "ROW_SCAN_OR_NON_RADIAL";
        String summary =
                String.format(
                        Locale.ROOT,
                        "%s res=%d/%d radialAuc=%.3f maxRing=%d",
                        verdict,
                        resCount,
                        totalGrid,
                        auc,
                        maxRing);
        return new Report(passed, resCount, auc, auc, 1.0 - auc, maxRing, 0, verdict, summary);
    }

    /**
     * Evaluates a chronological sequence of resident {@code L0} column snapshots as a fresh area
     * loads.
     */
    public static Report evaluateSnapshotSequence(
            int camCx, int camCz, int radiusChunks, List<List<ChunkCoord>> snapshots) {
        Objects.requireNonNull(snapshots, "snapshots");
        int r = Math.max(2, radiusChunks);
        int totalGrid = (2 * r + 1) * (2 * r + 1);
        Map<Long, ChunkArrival> firstSeen = new LinkedHashMap<>();
        double minPartialAuc = Double.POSITIVE_INFINITY;
        int partialCount = 0;
        for (int step = 0; step < snapshots.size(); step++) {
            List<ChunkCoord> snap = snapshots.get(step);
            if (snap == null) {
                continue;
            }
            int inRadiusCount = 0;
            for (ChunkCoord c : snap) {
                int cheb = Math.max(Math.abs(c.cx() - camCx), Math.abs(c.cz() - camCz));
                if (cheb <= r) {
                    inRadiusCount++;
                    long key = PackedNodeKey.columnKey(0, c.cx(), c.cz());
                    firstSeen.putIfAbsent(key, new ChunkArrival(c.cx(), c.cz(), step));
                }
            }
            double fill = (double) inRadiusCount / totalGrid;
            if (fill >= 0.10 && fill <= 0.85 && inRadiusCount >= MIN_SAMPLES) {
                Report part = evaluateSinglePartialSnapshot(camCx, camCz, r, snap);
                minPartialAuc = Math.min(minPartialAuc, part.radialAuc());
                partialCount++;
            }
        }
        List<ChunkArrival> arrivals = new ArrayList<>(firstSeen.values());
        int distinctSteps = countDistinctArrivalSteps(arrivals);
        double effectiveAuc = partialCount > 0 ? minPartialAuc : 1.0;
        if (distinctSteps < 2) {
            if (partialCount > 0) {
                boolean ok = effectiveAuc >= MIN_RADIAL_AUC;
                String verdict = ok ? "RADIAL_CONCENTRIC" : "ROW_SCAN_OR_NON_RADIAL";
                return new Report(
                        ok,
                        arrivals.size(),
                        effectiveAuc,
                        effectiveAuc,
                        1.0 - effectiveAuc,
                        r,
                        0,
                        verdict,
                        String.format(
                                Locale.ROOT,
                                "%s partialAuc=%.3f samples=%d",
                                verdict,
                                effectiveAuc,
                                arrivals.size()));
            }
            return evaluateArrivalSequence(camCx, camCz, arrivals);
        }
        Report temporal = evaluateArrivalSequence(camCx, camCz, arrivals);
        boolean passed = temporal.passed() && (partialCount == 0 || effectiveAuc >= MIN_RADIAL_AUC);
        String verdict = passed ? "RADIAL_CONCENTRIC" : "ROW_SCAN_OR_NON_RADIAL";
        String summary =
                String.format(
                        Locale.ROOT,
                        "%s samples=%d rho=%.3f radialAuc=%.3f invRate=%.3f maxRing=%d",
                        verdict,
                        temporal.sampleCount(),
                        temporal.spearmanRho(),
                        effectiveAuc,
                        temporal.farBeforeNearInversionRate(),
                        temporal.maxRingObserved());
        return new Report(
                passed,
                temporal.sampleCount(),
                temporal.spearmanRho(),
                effectiveAuc,
                temporal.farBeforeNearInversionRate(),
                temporal.maxRingObserved(),
                temporal.invertedRingPairs(),
                verdict,
                summary);
    }

    /** Stateful live tracker attached to {@code /api/inspect/lod-map?trackRadial=true}. */
    public static final class SessionTracker {
        private int anchorCx = Integer.MIN_VALUE;
        private int anchorCz = Integer.MIN_VALUE;
        private int anchorRadius = 12;
        private final List<List<ChunkCoord>> snapshots = new ArrayList<>();

        public synchronized Report recordSnapshot(
                int centerCx,
                int centerCz,
                int radiusChunks,
                List<ChunkCoord> residentL0,
                boolean reset) {
            boolean movedFar =
                    anchorCx == Integer.MIN_VALUE
                            || Math.max(
                                            Math.abs(centerCx - anchorCx),
                                            Math.abs(centerCz - anchorCz))
                                    > 4;
            if (reset || movedFar) {
                anchorCx = centerCx;
                anchorCz = centerCz;
                anchorRadius = Math.max(2, radiusChunks);
                snapshots.clear();
            }
            snapshots.add(residentL0 != null ? List.copyOf(residentL0) : List.of());
            if (snapshots.size() > 64) {
                snapshots.removeFirst();
            }
            return evaluateSnapshotSequence(anchorCx, anchorCz, anchorRadius, snapshots);
        }
    }

    static double spearmanCorrelation(double[] xs, double[] ys) {
        int n = xs.length;
        if (n < 2) {
            return 0.0;
        }
        double[] rx = fractionalRanks(xs);
        double[] ry = fractionalRanks(ys);
        double meanX = 0.0;
        double meanY = 0.0;
        for (int i = 0; i < n; i++) {
            meanX += rx[i];
            meanY += ry[i];
        }
        meanX /= n;
        meanY /= n;
        double num = 0.0;
        double denX = 0.0;
        double denY = 0.0;
        for (int i = 0; i < n; i++) {
            double dx = rx[i] - meanX;
            double dy = ry[i] - meanY;
            num += dx * dy;
            denX += dx * dx;
            denY += dy * dy;
        }
        double denom = Math.sqrt(denX * denY);
        return denom > 1e-12 ? (num / denom) : 0.0;
    }

    private static double[] fractionalRanks(double[] vals) {
        int n = vals.length;
        Integer[] idx = new Integer[n];
        for (int i = 0; i < n; i++) {
            idx[i] = i;
        }
        Arrays.sort(idx, Comparator.comparingDouble(i -> vals[i]));
        double[] ranks = new double[n];
        int i = 0;
        while (i < n) {
            int j = i + 1;
            while (j < n && Double.compare(vals[idx[j]], vals[idx[i]]) == 0) {
                j++;
            }
            double avgRank = 0.5 * (i + (j - 1)) + 1.0;
            for (int k = i; k < j; k++) {
                ranks[idx[k]] = avgRank;
            }
            i = j;
        }
        return ranks;
    }

    private static double computeFarBeforeNearInversionRate(double[] orders, int[] chebs) {
        int n = orders.length;
        long comparable = 0L;
        long inverted = 0L;
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                if (orders[i] == orders[j] || chebs[i] == chebs[j]) {
                    continue;
                }
                int earlier = orders[i] < orders[j] ? i : j;
                int later = earlier == i ? j : i;
                comparable++;
                if (chebs[earlier] >= chebs[later] + RING_INVERSION_MARGIN) {
                    inverted++;
                }
            }
        }
        return comparable > 0L ? ((double) inverted / comparable) : 0.0;
    }

    private static int countInvertedRingPairs(double[] orders, int[] chebs, int maxRing) {
        int cap = Math.min(maxRing + 1, 64);
        double[] sum = new double[cap];
        int[] cnt = new int[cap];
        for (int i = 0; i < orders.length; i++) {
            int r = chebs[i];
            if (r >= 0 && r < cap) {
                sum[r] += orders[i];
                cnt[r]++;
            }
        }
        int inverted = 0;
        for (int rInner = 0; rInner < cap; rInner++) {
            if (cnt[rInner] == 0) {
                continue;
            }
            double meanInner = sum[rInner] / cnt[rInner];
            for (int rOuter = rInner + RING_INVERSION_MARGIN; rOuter < cap; rOuter++) {
                if (cnt[rOuter] == 0) {
                    continue;
                }
                double meanOuter = sum[rOuter] / cnt[rOuter];
                if (meanInner > meanOuter + 0.5) {
                    inverted++;
                }
            }
        }
        return inverted;
    }

    private static double computeRadialAuc(double[] resDists, double[] unlDists) {
        long wins = 0L;
        long ties = 0L;
        long total = (long) resDists.length * unlDists.length;
        if (total <= 0L) {
            return 0.0;
        }
        for (double rd : resDists) {
            for (double ud : unlDists) {
                if (rd < ud - 1e-6) {
                    wins++;
                } else if (Math.abs(rd - ud) <= 1e-6) {
                    ties++;
                }
            }
        }
        return (wins + 0.5 * ties) / total;
    }

    private static int countDistinctArrivalSteps(List<ChunkArrival> arrivals) {
        Set<Integer> steps = new HashSet<>();
        for (ChunkArrival a : arrivals) {
            steps.add(a.arrivalOrder());
        }
        return steps.size();
    }

    private static double round4(double v) {
        return Double.isFinite(v) ? (Math.round(v * 10_000.0) / 10_000.0) : 0.0;
    }
}
