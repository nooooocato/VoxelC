package dev.voxelc.core.lod;

import dev.voxelc.core.layout.LodProfileLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Compiles ordered data-driven {@link LodRuleSpec} declarations and {@link LodGlobalTuning} into
 * a {@link CompiledLodTable}:
 * <ul>
 *   <li>Fixes slot {@code 0 = protected} (uncullable no-op).</li>
 *   <li>Assigns enabled rules sequentially to dynamic GPU slots {@code 1..15}.</li>
 *   <li>Logs a {@code WARN} and safely degrades overflow rules ({@code > 15}) to slot {@code 0}.</li>
 *   <li>Computes conservative per-slot hard-cull distances and partitions them into 4
 *       descending {@code SectionMeta} tail-truncation buckets {@code 1..4}.</li>
 * </ul>
 */
public final class LodRuleCompiler {

    private static final Logger LOGGER = LoggerFactory.getLogger("voxelc");
    private static final int MAX_DYNAMIC_SLOTS = LodProfileLayout.MAX_PROFILES - 1;
    private static final int BUCKET_COUNT = CompiledLodTable.SURVIVAL_BUCKET_COUNT;

    private LodRuleCompiler() {
    }

    /**
     * Compiles rules using default {@link Logger} warning output.
     *
     * @param globalTuning   global perceptual curve and solidify-shading settings
     * @param disabledBlocks global blacklist of block IDs and {@code #tags}
     * @param blockOverrides explicit block ID / {@code #tag} -> rule name map
     * @param rules          ordered rule specifications
     * @return immutable compiled GPU/CPU LOD table
     */
    public static CompiledLodTable compile(
            LodGlobalTuning globalTuning,
            Set<String> disabledBlocks,
            Map<String, String> blockOverrides,
            List<LodRuleSpec> rules
    ) {
        return compile(globalTuning, disabledBlocks, blockOverrides, rules, _ -> { });
    }

    /**
     * Compiles rules while forwarding any overflow warning strings to {@code warningListener}
     * in addition to SLF4J {@code WARN} logging.
     *
     * @param globalTuning    global perceptual curve and solidify-shading settings
     * @param disabledBlocks  global blacklist of block IDs and {@code #tags}
     * @param blockOverrides  explicit block ID / {@code #tag} -> rule name map
     * @param rules           ordered rule specifications
     * @param warningListener optional callback invoked on WARN conditions
     * @return immutable compiled GPU/CPU LOD table
     */
    public static CompiledLodTable compile(
            LodGlobalTuning globalTuning,
            Set<String> disabledBlocks,
            Map<String, String> blockOverrides,
            List<LodRuleSpec> rules,
            Consumer<String> warningListener
    ) {
        LodGlobalTuning tuning = globalTuning != null ? globalTuning : LodGlobalTuning.DEFAULTS;
        Set<String> normalizedDisabled = disabledBlocks != null ? disabledBlocks : Set.of();
        Map<String, String> normalizedOverrides = blockOverrides != null ? blockOverrides : Map.of();
        List<LodRuleSpec> ruleList = rules != null ? rules : List.of();
        Consumer<String> listener = Objects.requireNonNullElse(warningListener, _ -> { });

        LodProfileLayout.LodProfileGpu[] gpuTable = new LodProfileLayout.LodProfileGpu[LodProfileLayout.MAX_PROFILES];
        gpuTable[0] = LodProfileLayout.LodProfileGpu.PROTECTED;

        List<LodRuleSpec> assignedSpecs = new ArrayList<>();
        List<LodRuleSpec> overflowSpecs = new ArrayList<>();
        Map<String, Integer> nameToSlot = new LinkedHashMap<>();
        Set<String> overflowNames = new LinkedHashSet<>();

        int nextSlot = 1;
        for (LodRuleSpec spec : ruleList) {
            if (spec == null || !spec.enabled() || "protected".equals(spec.name())) {
                continue;
            }
            if (nextSlot <= MAX_DYNAMIC_SLOTS) {
                int slot = nextSlot++;
                gpuTable[slot] = spec.toGpu(tuning);
                nameToSlot.put(spec.name(), slot);
                assignedSpecs.add(spec);
            } else {
                overflowSpecs.add(spec);
                overflowNames.add(spec.name());
                String warn = "Micro-LOD rule '" + spec.name()
                        + "' exceeds maximum " + MAX_DYNAMIC_SLOTS
                        + " active GPU slots (1..15) and has been safely degraded to slot 0 (protected).";
                LOGGER.warn(warn);
                listener.accept(warn);
            }
        }
        for (int s = nextSlot; s < LodProfileLayout.MAX_PROFILES; s++) {
            gpuTable[s] = LodProfileLayout.LodProfileGpu.PROTECTED;
        }

        double[] slotHardMaxDist = new double[LodProfileLayout.MAX_PROFILES];
        Arrays.fill(slotHardMaxDist, Double.POSITIVE_INFINITY);
        for (int i = 0; i < assignedSpecs.size(); i++) {
            int slot = i + 1;
            slotHardMaxDist[slot] = computeConservativeHardCullDist(assignedSpecs.get(i), tuning);
        }

        int[] slotBuckets = new int[LodProfileLayout.MAX_PROFILES];
        float[] bucketHardMaxDistSq = partitionSurvivalBuckets(slotHardMaxDist, assignedSpecs.size(), slotBuckets);

        List<CompiledLodTable.CompiledRule> compiledRules = new ArrayList<>(assignedSpecs.size());
        for (int i = 0; i < assignedSpecs.size(); i++) {
            int slot = i + 1;
            compiledRules.add(new CompiledLodTable.CompiledRule(
                    slot, slotBuckets[slot], assignedSpecs.get(i)));
        }

        return new CompiledLodTable(
                tuning,
                gpuTable,
                slotBuckets,
                bucketHardMaxDistSq,
                nameToSlot,
                overflowNames,
                compiledRules,
                overflowSpecs,
                normalizedDisabled,
                normalizedOverrides
        );
    }

    /**
     * Computes the conservative distance (in meters) beyond which every quad using {@code spec}
     * is guaranteed 100% culled regardless of view direction or world elevation angle, or returns
     * {@link Double#POSITIVE_INFINITY} when the rule may survive at arbitrary distance.
     */
    static double computeConservativeHardCullDist(LodRuleSpec spec, LodGlobalTuning tuning) {
        if (!spec.enabled()) {
            return Double.POSITIVE_INFINITY;
        }
        int flags = spec.actionFlags();
        double minHard = Double.POSITIVE_INFINITY;

        if ((flags & LodProfileLayout.ACTION_SHELL_CULL) != 0 && spec.stage1Dist() > 0) {
            double shellHard = spec.stage1Dist() * (double) tuning.elevGainMax();
            minHard = Math.min(minHard, shellHard);
        }

        int effectiveDither = spec.ditherHalfBand() != null ? spec.ditherHalfBand() : tuning.ditherHalfBand();
        if ((flags & LodProfileLayout.ACTION_FAR_CULL) != 0 && spec.farCullDist() > 0) {
            minHard = Math.min(minHard, computeTransitionHardEnd(spec.farCullDist(), effectiveDither, tuning));
        }

        if ((flags & LodProfileLayout.ACTION_CHAIN_STRETCH) != 0 && spec.chainFarDist() > 0) {
            minHard = Math.min(minHard, computeTransitionHardEnd(spec.chainFarDist(), effectiveDither, tuning));
        }

        return minHard;
    }

    private static double computeTransitionHardEnd(int baseDist, int minHalfBand, LodGlobalTuning tuning) {
        double maxCenter = baseDist * (double) tuning.elevGainMax();
        return Math.max(maxCenter + minHalfBand, maxCenter * tuning.octaveRatio());
    }

    /**
     * Partitions finite per-slot hard-cull distances into up to 4 descending {@code SectionMeta}
     * buckets {@code 1..4} (while uncullable slots remain in bucket {@code 0}). Rounding each finite
     * distance up to its enclosing bucket maximum guarantees zero false culling.
     */
    private static float[] partitionSurvivalBuckets(
            double[] slotHardMaxDist,
            int activeCount,
            int[] slotBucketsOut
    ) {
        TreeSet<Double> uniqueFinite = new TreeSet<>(Comparator.reverseOrder());
        for (int s = 1; s <= activeCount; s++) {
            double d = slotHardMaxDist[s];
            if (Double.isFinite(d) && d > 0.0) {
                uniqueFinite.add(d);
            }
        }
        float[] bucketDistSq = new float[BUCKET_COUNT];
        if (uniqueFinite.isEmpty()) {
            return bucketDistSq;
        }

        double[] descDists = uniqueFinite.stream().mapToDouble(Double::doubleValue).toArray();
        int m = descDists.length;
        double[] selectedMax = new double[BUCKET_COUNT];

        if (m <= BUCKET_COUNT) {
            for (int b = 0; b < m; b++) {
                selectedMax[b] = descDists[b];
                bucketDistSq[b] = (float) (descDists[b] * descDists[b]);
            }
        } else {
            // 1D dynamic programming splits descending unique distances into 4 contiguous groups
            // minimizing total squared-distance slack when snapping a slot up to its group's max.
            int kBuckets = BUCKET_COUNT;
            double[][] dp = new double[kBuckets + 1][m + 1];
            int[][] splitAt = new int[kBuckets + 1][m + 1];
            for (double[] row : dp) {
                Arrays.fill(row, Double.POSITIVE_INFINITY);
            }
            dp[0][0] = 0.0;
            for (int k = 1; k <= kBuckets; k++) {
                for (int end = k; end <= m; end++) {
                    for (int prev = k - 1; prev < end; prev++) {
                        double groupMaxSq = descDists[prev] * descDists[prev];
                        double slack = 0.0;
                        for (int j = prev; j < end; j++) {
                            slack += groupMaxSq - (descDists[j] * descDists[j]);
                        }
                        double candidate = dp[k - 1][prev] + slack;
                        if (candidate < dp[k][end]) {
                            dp[k][end] = candidate;
                            splitAt[k][end] = prev;
                        }
                    }
                }
            }
            int[] groupStarts = new int[BUCKET_COUNT];
            int curEnd = m;
            for (int k = BUCKET_COUNT; k >= 1; k--) {
                int start = splitAt[k][curEnd];
                groupStarts[k - 1] = start;
                curEnd = start;
            }
            for (int b = 0; b < BUCKET_COUNT; b++) {
                double maxD = descDists[groupStarts[b]];
                selectedMax[b] = maxD;
                bucketDistSq[b] = (float) (maxD * maxD);
            }
        }

        for (int s = 1; s <= activeCount; s++) {
            double d = slotHardMaxDist[s];
            if (!Double.isFinite(d) || d <= 0.0) {
                slotBucketsOut[s] = 0;
                continue;
            }
            // Pick the tightest (highest-numbered) bucket whose threshold encloses d.
            int chosen = 1;
            for (int b = 0; b < BUCKET_COUNT; b++) {
                if (selectedMax[b] >= d - 1e-6) {
                    chosen = b + 1;
                }
            }
            slotBucketsOut[s] = chosen;
        }
        return bucketDistSq;
    }
}
