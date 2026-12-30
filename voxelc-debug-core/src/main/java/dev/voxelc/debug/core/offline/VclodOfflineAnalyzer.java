package dev.voxelc.debug.core.offline;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.voxelc.debug.core.lod.MacroElevationExtractor;
import dev.voxelc.debug.core.offline.VclodPackReader.DecodedPackPage;
import dev.voxelc.debug.core.offline.VclodPackReader.PackIndex;
import dev.voxelc.debug.core.offline.VclodPackReader.PageRecord;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import javax.imageio.ImageIO;

/**
 * Shared pure-Java offline {@code .vclod5} / {@code pyramid_v5} analyzer backing CLI subcommands
 * ({@code summary}, {@code audit}, {@code column}, {@code page}, {@code map}), Web Inspector {@code
 * /api/offline/*}, and post-flush {@code e2a-live} integrity gates ({@code FR-4}, {@code FR-6}).
 */
public final class VclodOfflineAnalyzer {

    /** SSOT cross-LOD water elevation tolerance ({@code 0.15 m}) from Track D1 spec. */
    public static final double CROSS_LOD_WATER_STEP_THRESHOLD_METERS = 0.15;

    /**
     * Minimum {@code L3/L4} anisotropic eligibility ratio ({@code delta_y >= 2 * delta_xz}) for
     * {@code L-3} Go.
     */
    public static final double L3_ANISO_ELIGIBLE_GO_THRESHOLD = 0.30;

    private static final double PROJECTED_ANISO_STREAM0_SAVINGS_FACTOR = 0.50;
    private static final int DELTA_BUCKET_COUNT = 8;
    private static final String[] DELTA_BUCKET_LABELS = {
        "0m", "(0,0.25m]", "(0.25,0.5m]", "(0.5,1m]", "(1,2m]", "(2,4m]", "(4,8m]", ">8m"
    };
    private static final int MAX_SAMPLES_PER_KIND = 10;
    private static final int MAX_TOTAL_SAMPLE_DEFECTS = 64;

    private VclodOfflineAnalyzer() {}

    /** Pack fragmentation &amp; composition summary for {@code vclod-inspect summary}. */
    public record SummaryReport(
            String resolvedPackDir,
            int segmentFileCount,
            int totalRecords,
            int livePageCount,
            long totalFileBytes,
            long liveBytes,
            long deadBytes,
            double fragmentationRatio,
            Map<Integer, Integer> pageCountByLod,
            Map<Integer, Integer> nodeCountByLod,
            int fine1mNodeCount,
            double fine1mRatio,
            long sidecarBytes,
            int staleEpochPageCount,
            Map<Integer, Integer> geometryEpochDistribution,
            long durationMs) {
        public String toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("resolvedPackDir", resolvedPackDir);
            o.addProperty("segmentFileCount", segmentFileCount);
            o.addProperty("totalRecords", totalRecords);
            o.addProperty("livePageCount", livePageCount);
            o.addProperty("totalFileBytes", totalFileBytes);
            o.addProperty("liveBytes", liveBytes);
            o.addProperty("deadBytes", deadBytes);
            o.addProperty("fragmentationRatio", round4(fragmentationRatio));
            o.add("pageCountByLod", toLodIntObject(pageCountByLod));
            o.add("nodeCountByLod", toLodIntObject(nodeCountByLod));
            o.addProperty("fine1mNodeCount", fine1mNodeCount);
            o.addProperty("fine1mRatio", round4(fine1mRatio));
            o.addProperty("sidecarBytes", sidecarBytes);
            o.addProperty("staleEpochPageCount", staleEpochPageCount);
            JsonObject ep = new JsonObject();
            for (Map.Entry<Integer, Integer> e : geometryEpochDistribution.entrySet()) {
                ep.addProperty("epoch_" + e.getKey(), e.getValue());
            }
            o.add("geometryEpochDistribution", ep);
            o.addProperty("durationMs", durationMs);
            return o.toString();
        }
    }

    /** Structured anomaly record emitted by {@link #audit}. */
    public record AuditDefect(String kind, int lod, int cx, int sy, int cz, String detail) {}

    /**
     * Full SSOT corruption &amp; geometric parity audit verdict for {@code vclod-inspect audit} and
     * {@code e2a-live}.
     */
    public record AuditReport(
            boolean passed,
            String resolvedPackDir,
            int livePageCount,
            int columnCount,
            int staleEpochCount,
            int verticalStrataBreakCount,
            int crossLodWaterElevationStepCount,
            int rollupOrphanCount,
            int zeroLightSurfaceCount,
            int isolatedEmptyColumnCount,
            int crcMismatchCount,
            int subterraneanFullSkyCount,
            int unloadedRimWallAsymmetryCount,
            int l2CheckerboardSkyGridCount,
            int sentinelMaterialQuadCount,
            List<AuditDefect> sampleDefects,
            long durationMs) {
        /**
         * Backwards-compatible 16-arg constructor defaulting {@code sentinelMaterialQuadCount = 0}.
         */
        public AuditReport(
                boolean passed,
                String resolvedPackDir,
                int livePageCount,
                int columnCount,
                int staleEpochCount,
                int verticalStrataBreakCount,
                int crossLodWaterElevationStepCount,
                int rollupOrphanCount,
                int zeroLightSurfaceCount,
                int isolatedEmptyColumnCount,
                int crcMismatchCount,
                int subterraneanFullSkyCount,
                int unloadedRimWallAsymmetryCount,
                int l2CheckerboardSkyGridCount,
                List<AuditDefect> sampleDefects,
                long durationMs) {
            this(
                    passed,
                    resolvedPackDir,
                    livePageCount,
                    columnCount,
                    staleEpochCount,
                    verticalStrataBreakCount,
                    crossLodWaterElevationStepCount,
                    rollupOrphanCount,
                    zeroLightSurfaceCount,
                    isolatedEmptyColumnCount,
                    crcMismatchCount,
                    subterraneanFullSkyCount,
                    unloadedRimWallAsymmetryCount,
                    l2CheckerboardSkyGridCount,
                    0,
                    sampleDefects,
                    durationMs);
        }

        public String toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("passed", passed);
            o.addProperty("resolvedPackDir", resolvedPackDir);
            o.addProperty("livePageCount", livePageCount);
            o.addProperty("columnCount", columnCount);
            o.addProperty("staleEpochCount", staleEpochCount);
            o.addProperty("verticalStrataBreakCount", verticalStrataBreakCount);
            o.addProperty("crossLodWaterElevationStepCount", crossLodWaterElevationStepCount);
            o.addProperty("rollupOrphanCount", rollupOrphanCount);
            o.addProperty("zeroLightSurfaceCount", zeroLightSurfaceCount);
            o.addProperty("isolatedEmptyColumnCount", isolatedEmptyColumnCount);
            o.addProperty("crcMismatchCount", crcMismatchCount);
            o.addProperty("subterraneanFullSkyCount", subterraneanFullSkyCount);
            o.addProperty("unloadedRimWallAsymmetryCount", unloadedRimWallAsymmetryCount);
            o.addProperty("l2CheckerboardSkyGridCount", l2CheckerboardSkyGridCount);
            o.addProperty("sentinelMaterialQuadCount", sentinelMaterialQuadCount);
            o.addProperty("durationMs", durationMs);
            JsonArray arr = new JsonArray();
            for (AuditDefect d : sampleDefects) {
                JsonObject item = new JsonObject();
                item.addProperty("kind", d.kind());
                item.addProperty("lod", d.lod());
                item.addProperty("cx", d.cx());
                item.addProperty("sy", d.sy());
                item.addProperty("cz", d.cz());
                item.addProperty("detail", d.detail());
                arr.add(item);
            }
            o.add("sampleDefects", arr);
            return o.toString();
        }
    }

    /** Sparse 2D {@code (delta_xz, delta_y)} bucket count inside {@link LodDeltaStats}. */
    public record DeltaBin2D(
            int xzBucket, int yBucket, String xzLabel, String yLabel, int nodeCount) {}

    /** Per-LOD {@code (delta_xz, delta_y)} terrain roughness statistics. */
    public record LodDeltaStats(
            int lodLevel,
            int totalNodes,
            int nonEmptyNodes,
            int deltaFieldNodes,
            int anisoEligibleNodes,
            double anisoEligibleRatio,
            long stream0VoxelQuads,
            long anisoEligibleStream0VoxelQuads,
            double avgDeltaXzMeters,
            double avgDeltaYMeters,
            double maxDeltaXzMeters,
            double maxDeltaYMeters,
            List<DeltaBin2D> histogram2d) {}

    /**
     * Automated {@code L-3} anisotropic slab Go/No-Go decision emitted by {@link
     * #analyzeDeltaHistogram}.
     */
    public record L3GoNoGoDecision(
            boolean go,
            double thresholdRatio,
            double l3l4AnisoEligibleRatio,
            long projectedStream0QuadSavings,
            String reason) {}

    /** Full D1 {@code (delta_xz, delta_y)} histogram &amp; {@code L-3} Go/No-Go verdict. */
    public record DeltaHistogramReport(
            String resolvedPackDir,
            boolean schemaHasDeltaFields,
            int totalPagesAnalyzed,
            int totalNodesAnalyzed,
            int deltaFieldNodeCount,
            int legacyNodeCount,
            int l3l4NonEmptyNodeCount,
            int l3l4AnisoEligibleCount,
            double l3l4AnisoEligibleRatio,
            long totalStream0VoxelQuads,
            long projectedStream0QuadSavings,
            double projectedStream0QuadSavingsRatio,
            long estimatedSectionMetaBytes,
            long estimatedBiomePaletteBytes,
            Map<Integer, LodDeltaStats> byLod,
            L3GoNoGoDecision l3GoNoGo,
            long durationMs) {
        public String toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("resolvedPackDir", resolvedPackDir);
            o.addProperty("schemaHasDeltaFields", schemaHasDeltaFields);
            o.addProperty("totalPagesAnalyzed", totalPagesAnalyzed);
            o.addProperty("totalNodesAnalyzed", totalNodesAnalyzed);
            o.addProperty("deltaFieldNodeCount", deltaFieldNodeCount);
            o.addProperty("legacyNodeCount", legacyNodeCount);
            o.addProperty("l3l4NonEmptyNodeCount", l3l4NonEmptyNodeCount);
            o.addProperty("l3l4AnisoEligibleCount", l3l4AnisoEligibleCount);
            o.addProperty("l3l4AnisoEligibleRatio", round4(l3l4AnisoEligibleRatio));
            o.addProperty("totalStream0VoxelQuads", totalStream0VoxelQuads);
            o.addProperty("projectedStream0QuadSavings", projectedStream0QuadSavings);
            o.addProperty(
                    "projectedStream0QuadSavingsRatio", round4(projectedStream0QuadSavingsRatio));
            o.addProperty("estimatedSectionMetaBytes", estimatedSectionMetaBytes);
            o.addProperty("estimatedBiomePaletteBytes", estimatedBiomePaletteBytes);

            JsonObject lodObj = new JsonObject();
            for (Map.Entry<Integer, LodDeltaStats> e : byLod.entrySet()) {
                LodDeltaStats st = e.getValue();
                JsonObject lo = new JsonObject();
                lo.addProperty("lod", st.lodLevel());
                lo.addProperty("totalNodes", st.totalNodes());
                lo.addProperty("nonEmptyNodes", st.nonEmptyNodes());
                lo.addProperty("deltaFieldNodes", st.deltaFieldNodes());
                lo.addProperty("anisoEligibleNodes", st.anisoEligibleNodes());
                lo.addProperty("anisoEligibleRatio", round4(st.anisoEligibleRatio()));
                lo.addProperty("stream0VoxelQuads", st.stream0VoxelQuads());
                lo.addProperty(
                        "anisoEligibleStream0VoxelQuads", st.anisoEligibleStream0VoxelQuads());
                lo.addProperty("avgDeltaXzMeters", round3(st.avgDeltaXzMeters()));
                lo.addProperty("avgDeltaYMeters", round3(st.avgDeltaYMeters()));
                lo.addProperty("maxDeltaXzMeters", round3(st.maxDeltaXzMeters()));
                lo.addProperty("maxDeltaYMeters", round3(st.maxDeltaYMeters()));
                JsonArray bins = new JsonArray();
                for (DeltaBin2D b : st.histogram2d()) {
                    JsonObject bo = new JsonObject();
                    bo.addProperty("xzBucket", b.xzBucket());
                    bo.addProperty("yBucket", b.yBucket());
                    bo.addProperty("xzLabel", b.xzLabel());
                    bo.addProperty("yLabel", b.yLabel());
                    bo.addProperty("count", b.nodeCount());
                    bins.add(bo);
                }
                lo.add("histogram2d", bins);
                lodObj.add("L" + e.getKey(), lo);
            }
            o.add("byLod", lodObj);

            JsonObject goObj = new JsonObject();
            goObj.addProperty("go", l3GoNoGo.go());
            goObj.addProperty("thresholdRatio", round4(l3GoNoGo.thresholdRatio()));
            goObj.addProperty("l3l4AnisoEligibleRatio", round4(l3GoNoGo.l3l4AnisoEligibleRatio()));
            goObj.addProperty(
                    "projectedStream0QuadSavings", l3GoNoGo.projectedStream0QuadSavings());
            goObj.addProperty("reason", l3GoNoGo.reason());
            o.add("l3GoNoGo", goObj);
            o.addProperty("durationMs", durationMs);
            return o.toString();
        }
    }

    /**
     * Analyzes per-LOD {@code (delta_xz, delta_y)} terrain roughness histograms and computes the
     * automated {@code L-3} anisotropic slab Go/No-Go report ({@code T-1 FR-3}). Gracefully reads
     * legacy pre-{@code L-1a} caches ({@code schemaHasDeltaFields = false}).
     */
    public static DeltaHistogramReport analyzeDeltaHistogram(PackIndex index) throws IOException {
        Objects.requireNonNull(index, "index");
        long t0 = System.nanoTime();
        Map<Integer, DeltaAcc> accByLod = new TreeMap<>();
        int pagesAnalyzed = 0;
        int totalNodes = 0;
        int deltaNodes = 0;
        int legacyNodes = 0;
        int nonEmptyTotalNodes = 0;
        int nodesWithPalette = 0;

        for (PageRecord rec : index.latestPages().values()) {
            if (!rec.headerValid() || rec.rawLen() <= 0 || rec.compressedLen() <= 0) {
                continue;
            }
            DecodedPackPage dec = VclodPackReader.decodePage(rec);
            pagesAnalyzed++;
            for (VclodV5Codec.PageNodeEntry node : dec.page().nodes()) {
                totalNodes++;
                int lod = Math.clamp(node.lodLevel() & 0x7F, 1, 4);
                DeltaAcc acc = accByLod.computeIfAbsent(lod, DeltaAcc::new);
                acc.totalNodes++;
                int vqCount = node.voxelQuadCount();
                boolean nonEmpty = vqCount > 0 || node.macroCardCount() > 0;
                if (nonEmpty) {
                    nonEmptyTotalNodes++;
                    acc.nonEmptyNodes++;
                    acc.stream0VoxelQuads += vqCount;
                    if (node.localBiomePalette().length > 0) {
                        nodesWithPalette++;
                    }
                }
                if (node.hasDeltaFields()) {
                    deltaNodes++;
                    acc.deltaFieldNodes++;
                    int dxz = node.deltaXzU8();
                    int dy = node.deltaYU8();
                    float mxz = VclodV5Codec.decodeDeltaMeters(dxz);
                    float my = VclodV5Codec.decodeDeltaMeters(dy);
                    acc.sumDeltaXz += mxz;
                    acc.sumDeltaY += my;
                    acc.maxDeltaXz = Math.max(acc.maxDeltaXz, mxz);
                    acc.maxDeltaY = Math.max(acc.maxDeltaY, my);
                    acc.bins[quantizeDeltaBucket(dxz)][quantizeDeltaBucket(dy)]++;
                    if (nonEmpty && dy >= 2 * dxz) {
                        acc.anisoEligibleNodes++;
                        acc.anisoEligibleQuads += vqCount;
                    }
                } else {
                    legacyNodes++;
                }
            }
        }

        boolean schemaHasDeltaFields = deltaNodes > 0;
        Map<Integer, LodDeltaStats> byLod = new TreeMap<>();
        int l3l4NonEmpty = 0;
        int l3l4Eligible = 0;
        long totalStream0Quads = 0L;
        long eligibleL3L4Quads = 0L;
        for (Map.Entry<Integer, DeltaAcc> e : accByLod.entrySet()) {
            DeltaAcc acc = e.getValue();
            LodDeltaStats stats = acc.toStats();
            byLod.put(e.getKey(), stats);
            totalStream0Quads += stats.stream0VoxelQuads();
            if (e.getKey() >= 3) {
                l3l4NonEmpty += stats.nonEmptyNodes();
                l3l4Eligible += stats.anisoEligibleNodes();
                eligibleL3L4Quads += stats.anisoEligibleStream0VoxelQuads();
            }
        }

        double l3l4Ratio = l3l4NonEmpty > 0 ? ((double) l3l4Eligible / l3l4NonEmpty) : 0.0;
        long projectedSavings =
                schemaHasDeltaFields
                        ? Math.round(eligibleL3L4Quads * PROJECTED_ANISO_STREAM0_SAVINGS_FACTOR)
                        : 0L;
        double savingsRatio =
                totalStream0Quads > 0L ? ((double) projectedSavings / totalStream0Quads) : 0.0;

        boolean go =
                schemaHasDeltaFields
                        && l3l4NonEmpty > 0
                        && l3l4Ratio >= L3_ANISO_ELIGIBLE_GO_THRESHOLD
                        && projectedSavings > 0L;
        String reason;
        if (!schemaHasDeltaFields) {
            reason =
                    "NO_GO: cache lacks Epoch-5 (delta_xz, delta_y) fields (schemaHasDeltaFields=false)";
        } else if (l3l4NonEmpty == 0) {
            reason = "NO_GO: no non-empty L3/L4 super-nodes present in cache";
        } else if (l3l4Ratio < L3_ANISO_ELIGIBLE_GO_THRESHOLD) {
            reason =
                    String.format(
                            Locale.ROOT,
                            "NO_GO: l3l4AnisoEligibleRatio=%.4f < %.2f threshold",
                            l3l4Ratio,
                            L3_ANISO_ELIGIBLE_GO_THRESHOLD);
        } else if (projectedSavings <= 0L) {
            reason = "NO_GO: projected Stream-0 quad savings <= 0";
        } else {
            reason =
                    String.format(
                            Locale.ROOT,
                            "GO: l3l4AnisoEligibleRatio=%.4f >= %.2f with %d projected Stream-0 quad savings",
                            l3l4Ratio,
                            L3_ANISO_ELIGIBLE_GO_THRESHOLD,
                            projectedSavings);
        }

        long sectionMetaBytes = (long) nonEmptyTotalNodes * 64L;
        long biomePaletteBytes = (long) nodesWithPalette * 1024L;
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        return new DeltaHistogramReport(
                index.resolvedPackDir().toString(),
                schemaHasDeltaFields,
                pagesAnalyzed,
                totalNodes,
                deltaNodes,
                legacyNodes,
                l3l4NonEmpty,
                l3l4Eligible,
                l3l4Ratio,
                totalStream0Quads,
                projectedSavings,
                savingsRatio,
                sectionMetaBytes,
                biomePaletteBytes,
                Map.copyOf(byLod),
                new L3GoNoGoDecision(
                        go, L3_ANISO_ELIGIBLE_GO_THRESHOLD, l3l4Ratio, projectedSavings, reason),
                ms);
    }

    private static int quantizeDeltaBucket(int u8) {
        if (u8 <= 0) {
            return 0;
        }
        if (u8 <= 2) {
            return 1;
        }
        if (u8 <= 4) {
            return 2;
        }
        if (u8 <= 8) {
            return 3;
        }
        if (u8 <= 16) {
            return 4;
        }
        if (u8 <= 32) {
            return 5;
        }
        if (u8 <= 64) {
            return 6;
        }
        return 7;
    }

    /** Computes fragmentation, epoch, fine1m, and sidecar statistics over {@code index}. */
    public static SummaryReport summarize(PackIndex index) throws IOException {
        Objects.requireNonNull(index, "index");
        long t0 = System.nanoTime();
        Map<Integer, Integer> pagesByLod = new TreeMap<>();
        Map<Integer, Integer> nodesByLod = new TreeMap<>();
        Map<Integer, Integer> epochDist = new TreeMap<>();
        int fine1mNodes = 0;
        int totalLod1Nodes = 0;
        long sidecarBytes = 0L;
        int staleEpochs = 0;

        for (PageRecord rec : index.latestPages().values()) {
            pagesByLod.merge(rec.lodLevel(), 1, Integer::sum);
            epochDist.merge(rec.geometryEpoch(), 1, Integer::sum);
            if (!rec.isEpochCurrent()) {
                staleEpochs++;
                continue;
            }
            DecodedPackPage dec = VclodPackReader.decodePage(rec);
            List<VclodV5Codec.PageNodeEntry> nodes = dec.page().nodes();
            nodesByLod.merge(rec.lodLevel(), nodes.size(), Integer::sum);
            for (VclodV5Codec.PageNodeEntry n : nodes) {
                sidecarBytes += n.volumetricSidecar().length;
                if ((n.lodLevel() & 0x7F) == 1) {
                    totalLod1Nodes++;
                    if (n.fine1m()) {
                        fine1mNodes++;
                    }
                }
            }
        }
        long denom = index.liveRecordBytes() + index.deadRecordBytes();
        double frag = denom > 0L ? ((double) index.deadRecordBytes() / denom) : 0.0;
        double fineRatio = totalLod1Nodes > 0 ? ((double) fine1mNodes / totalLod1Nodes) : 0.0;
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        return new SummaryReport(
                index.resolvedPackDir().toString(),
                index.segmentFiles().size(),
                index.totalRecordCount(),
                index.latestPages().size(),
                index.totalFileBytes(),
                index.liveRecordBytes(),
                index.deadRecordBytes(),
                frag,
                Map.copyOf(pagesByLod),
                Map.copyOf(nodesByLod),
                fine1mNodes,
                fineRatio,
                sidecarBytes,
                staleEpochs,
                Map.copyOf(epochDist),
                ms);
    }

    /** Executes full SSOT offline audit across all live pages inside {@code index}. */
    public static AuditReport audit(PackIndex index, long expectedOpticalPolicyHash)
            throws IOException {
        Objects.requireNonNull(index, "index");
        long t0 = System.nanoTime();
        AuditAcc acc = new AuditAcc();
        Map<Long, ColData> columns = new HashMap<>(4096);
        Map<Long, Set<Integer>> explicitTombstonesByCol = new HashMap<>(256);
        Set<Long> coveredByHigherLod256Pages = new HashSet<>(512);
        Set<Long> nonEmptyLod1256Pages = new HashSet<>(512);
        List<VclodSubterraneanAuditHelper.BuriedCandidate> buriedCandidates = new ArrayList<>(1024);
        VclodSubterraneanAuditHelper.DefectSink subSink =
                new VclodSubterraneanAuditHelper.DefectSink() {
                    @Override
                    public void onSubterraneanFullSky(int cx, int sy, int cz, String detail) {
                        acc.subterraneanFullSky++;
                        acc.addSample("SUBTERRANEAN_FULL_SKY", 1, cx, sy, cz, detail);
                    }

                    @Override
                    public void onUnloadedRimWallAsymmetry(int pageX, int pageZ, String detail) {
                        acc.unloadedRimWallAsymmetry++;
                        acc.addSample(
                                "UNLOADED_RIM_WALL_ASYMMETRY",
                                1,
                                pageX << 3,
                                0,
                                pageZ << 3,
                                detail);
                    }

                    @Override
                    public void onL2CheckerboardSkyGrid(int ox, int oy, int oz, String detail) {
                        acc.l2CheckerboardSkyGrid++;
                        acc.addSample("L2_CHECKERBOARD_SKY_GRID", 2, ox, oy, oz, detail);
                    }
                };

        for (PageRecord rec : index.latestPages().values()) {
            if (!rec.isEpochCurrent()
                    || (expectedOpticalPolicyHash != 0L
                            && rec.opticalPolicyHash() != expectedOpticalPolicyHash)) {
                acc.staleEpochs++;
                acc.addSample(
                        "STALE_EPOCH",
                        rec.lodLevel(),
                        rec.pageX() << 4,
                        0,
                        rec.pageZ() << 4,
                        "epoch=" + rec.geometryEpoch() + " policyHash=" + rec.opticalPolicyHash());
                continue;
            }
            DecodedPackPage dec = VclodPackReader.decodePage(rec);
            if (!dec.crcValid()) {
                acc.crcMismatches++;
                acc.addSample(
                        "CRC_MISMATCH",
                        rec.lodLevel(),
                        rec.pageX() << 4,
                        0,
                        rec.pageZ() << 4,
                        "crc32 mismatch");
            }
            accumulatePageIntoColumns(
                    dec.page(),
                    columns,
                    explicitTombstonesByCol,
                    coveredByHigherLod256Pages,
                    nonEmptyLod1256Pages);
            for (VclodV5Codec.PageNodeEntry node : dec.page().nodes()) {
                int lod = node.lodLevel() & 0x7F;
                inspectSentinelMaterialQuads(node, lod, acc);
                if (lod == 1 && PackedNodeKey.nodeShift(node.nodeKey()) == 0) {
                    VclodSubterraneanAuditHelper.BuriedCandidate cand =
                            VclodSubterraneanAuditHelper.inspectL1Node(
                                    rec.pageX(), rec.pageZ(), node);
                    if (cand != null) {
                        buriedCandidates.add(cand);
                    }
                } else if (lod == 2) {
                    VclodSubterraneanAuditHelper.inspectL2Checkerboard(node, subSink);
                }
            }
        }
        attachExplicitTombstones(columns, explicitTombstonesByCol);

        for (long pageKey256 : nonEmptyLod1256Pages) {
            if (!coveredByHigherLod256Pages.contains(pageKey256)) {
                acc.rollupOrphans++;
                int px = (int) (pageKey256 >> 32);
                int pz = (int) pageKey256;
                acc.addSample(
                        "ROLLUP_ORPHAN",
                        1,
                        px << 4,
                        0,
                        pz << 4,
                        "LOD1 page (" + px + "," + pz + ") has no covering LOD2..4 parent rollup");
            }
        }

        evaluateColumnDefects(columns, acc);
        evaluateSubterraneanDefects(columns, buriedCandidates, subSink);
        boolean passed =
                acc.staleEpochs == 0
                        && acc.verticalStrataBreaks == 0
                        && acc.waterSteps == 0
                        && acc.rollupOrphans == 0
                        && acc.zeroLightSurfaces == 0
                        && acc.isolatedEmptyCols == 0
                        && acc.crcMismatches == 0
                        && acc.subterraneanFullSky == 0
                        && acc.unloadedRimWallAsymmetry == 0
                        && acc.l2CheckerboardSkyGrid == 0
                        && acc.sentinelMaterialQuads == 0;
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        return new AuditReport(
                passed,
                index.resolvedPackDir().toString(),
                index.latestPages().size(),
                columns.size(),
                acc.staleEpochs,
                acc.verticalStrataBreaks,
                acc.waterSteps,
                acc.rollupOrphans,
                acc.zeroLightSurfaces,
                acc.isolatedEmptyCols,
                acc.crcMismatches,
                acc.subterraneanFullSky,
                acc.unloadedRimWallAsymmetry,
                acc.l2CheckerboardSkyGrid,
                acc.sentinelMaterialQuads,
                List.copyOf(acc.samples),
                ms);
    }

    private static void inspectSentinelMaterialQuads(
            VclodV5Codec.PageNodeEntry node, int lod, AuditAcc acc) {
        int[] vq = node.packedVoxelQuads();
        if (vq == null || vq.length < 2) {
            return;
        }
        int bad = 0;
        for (int i = 1; i < vq.length; i += 2) {
            if ((vq[i] & 0xFFFF) == 0) {
                bad++;
            }
        }
        if (bad > 0) {
            acc.sentinelMaterialQuads += bad;
            long nk = node.nodeKey();
            acc.addSample(
                    "SENTINEL_MATERIAL_QUAD",
                    lod,
                    PackedNodeKey.originSectionX(nk),
                    PackedNodeKey.originSectionY(nk),
                    PackedNodeKey.originSectionZ(nk),
                    bad + " voxel quad(s) reference sentinel materialId=0");
        }
    }

    /** Decodes and serializes all stored LOD sections/cells overlapping column {@code (cx, cz)}. */
    public static String inspectColumnJson(PackIndex index, int cx, int cz) throws IOException {
        Objects.requireNonNull(index, "index");
        JsonObject root = new JsonObject();
        root.addProperty("ok", true);
        root.addProperty("cx", cx);
        root.addProperty("cz", cz);
        JsonArray sectionsArr = new JsonArray();

        for (PageRecord rec : index.latestPages().values()) {
            if (!rec.isEpochCurrent() || !pageOverlapsColumn(rec, cx, cz)) {
                continue;
            }
            DecodedPackPage dec = VclodPackReader.decodePage(rec);
            for (VclodV5Codec.PageNodeEntry node : dec.page().nodes()) {
                if (!nodeOverlapsColumn(node.nodeKey(), cx, cz)) {
                    continue;
                }
                sectionsArr.add(encodeDecodedNodeForColumn(node, dec.capturedPalette(), cx, cz));
            }
        }
        root.add("sections", sectionsArr);
        return root.toString();
    }

    /** Decodes and serializes one {@code .vclod5} page record {@code (lodLevel, pageX, pageZ)}. */
    public static String inspectPageJson(PackIndex index, int lodLevel, int pageX, int pageZ)
            throws IOException {
        Objects.requireNonNull(index, "index");
        long key = VclodV5Codec.packPageKey(lodLevel, pageX, pageZ);
        PageRecord rec = index.latestPages().get(key);
        if (rec == null) {
            JsonObject err = new JsonObject();
            err.addProperty("ok", false);
            err.addProperty("errorCode", "PAGE_NOT_FOUND");
            err.addProperty(
                    "error",
                    String.format(
                            Locale.ROOT, "Page (%d, %d, %d) not found", lodLevel, pageX, pageZ));
            return err.toString();
        }
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("lod", rec.lodLevel());
        out.addProperty("pageX", rec.pageX());
        out.addProperty("pageZ", rec.pageZ());
        out.addProperty("geometryEpoch", rec.geometryEpoch());
        out.addProperty("opticalPolicyHash", rec.opticalPolicyHash());
        out.addProperty("compressedLen", rec.compressedLen());
        out.addProperty("rawLen", rec.rawLen());
        out.addProperty("entryCount", rec.entryCount());
        out.addProperty("crc32Hex", String.format(Locale.ROOT, "0x%08X", rec.crc32()));
        if (!rec.isEpochCurrent()) {
            out.addProperty("staleEpoch", true);
            return out.toString();
        }
        DecodedPackPage dec = VclodPackReader.decodePage(rec);
        out.addProperty("crcValid", dec.crcValid());
        out.addProperty("sharedBiomeCount", dec.page().sharedBiomePaletteCount());
        JsonArray palArr = new JsonArray();
        for (int i = 1; i < dec.capturedPalette().size() && i < 64; i++) {
            palArr.add(dec.capturedPalette().get(i).spriteKey());
        }
        out.add("sampleMaterials", palArr);
        JsonArray nodeArr = new JsonArray();
        for (VclodV5Codec.PageNodeEntry n : dec.page().nodes()) {
            JsonObject no = new JsonObject();
            no.addProperty("ox", PackedNodeKey.originSectionX(n.nodeKey()));
            no.addProperty("oy", PackedNodeKey.originSectionY(n.nodeKey()));
            no.addProperty("oz", PackedNodeKey.originSectionZ(n.nodeKey()));
            no.addProperty("shift", PackedNodeKey.nodeShift(n.nodeKey()));
            no.addProperty("lod", n.lodLevel() & 0x7F);
            no.addProperty("fine1m", n.fine1m());
            no.addProperty("voxelQuads", n.voxelQuadCount());
            no.addProperty("macroCards", n.macroCardCount());
            no.addProperty("uniformSkyLight", (n.uniformLight() >> 4) & 0xF);
            no.addProperty("sidecarBytes", n.volumetricSidecar().length);
            nodeArr.add(no);
        }
        out.add("nodes", nodeArr);
        return out.toString();
    }

    /**
     * Exports compact column map JSON and writes a color-coded PNG to {@code pngOut} when non-null.
     */
    public static String exportMapJsonAndPng(PackIndex index, Path pngOut) throws IOException {
        Objects.requireNonNull(index, "index");
        Map<Long, ColData> columns = new HashMap<>(4096);
        Map<Long, Set<Integer>> explicitTombstonesByCol = new HashMap<>(256);
        Set<Long> dummy1 = new HashSet<>();
        Set<Long> dummy2 = new HashSet<>();
        for (PageRecord rec : index.latestPages().values()) {
            if (!rec.isEpochCurrent()) {
                continue;
            }
            DecodedPackPage dec = VclodPackReader.decodePage(rec);
            accumulatePageIntoColumns(dec.page(), columns, explicitTombstonesByCol, dummy1, dummy2);
        }
        attachExplicitTombstones(columns, explicitTombstonesByCol);
        int minCx = Integer.MAX_VALUE;
        int maxCx = Integer.MIN_VALUE;
        int minCz = Integer.MAX_VALUE;
        int maxCz = Integer.MIN_VALUE;
        JsonArray colsArr = new JsonArray();
        Map<Long, Boolean> defectFlags = new HashMap<>(columns.size() * 2);
        for (Map.Entry<Long, ColData> entry : columns.entrySet()) {
            ColData col = entry.getValue();
            minCx = Math.min(minCx, col.cx);
            maxCx = Math.max(maxCx, col.cx);
            minCz = Math.min(minCz, col.cz);
            maxCz = Math.max(maxCz, col.cz);
            boolean strataBreak = col.hasVerticalStrataBreak(columns);
            boolean waterStep = col.waterStepDelta(columns) > CROSS_LOD_WATER_STEP_THRESHOLD_METERS;
            defectFlags.put(entry.getKey(), strataBreak || waterStep);
            JsonObject item = new JsonObject();
            item.addProperty("cx", col.cx);
            item.addProperty("cz", col.cz);
            item.addProperty("bestLod", col.bestLod());
            item.addProperty("fine1m", col.anyFine1m);
            item.addProperty("dirty", false);
            item.addProperty("empty", false);
            item.addProperty("strataBreak", strataBreak);
            item.addProperty("waterStep", waterStep);
            colsArr.add(item);
        }
        if (pngOut != null && minCx <= maxCx && minCz <= maxCz) {
            writeMapPng(columns, defectFlags, minCx, maxCx, minCz, maxCz, pngOut);
        }
        JsonObject root = new JsonObject();
        root.addProperty("ok", true);
        root.addProperty("resolvedPackDir", index.resolvedPackDir().toString());
        root.addProperty("minCx", minCx <= maxCx ? minCx : 0);
        root.addProperty("maxCx", minCx <= maxCx ? maxCx : 0);
        root.addProperty("minCz", minCz <= maxCz ? minCz : 0);
        root.addProperty("maxCz", minCz <= maxCz ? maxCz : 0);
        if (pngOut != null) {
            root.addProperty("pngPath", pngOut.toAbsolutePath().normalize().toString());
        }
        root.add("columns", colsArr);
        return root.toString();
    }

    private static void attachExplicitTombstones(
            Map<Long, ColData> columns, Map<Long, Set<Integer>> explicitTombstonesByCol) {
        if (explicitTombstonesByCol.isEmpty()) {
            return;
        }
        for (Map.Entry<Long, Set<Integer>> e : explicitTombstonesByCol.entrySet()) {
            ColData col = columns.get(e.getKey());
            if (col != null) {
                col.explicitLod1TombstoneSys.addAll(e.getValue());
            }
        }
    }

    private static void accumulatePageIntoColumns(
            VclodV5Codec.DecodedPage page,
            Map<Long, ColData> columns,
            Map<Long, Set<Integer>> explicitTombstonesByCol,
            Set<Long> coveredByHigherLod256Pages,
            Set<Long> nonEmptyLod1256Pages) {
        for (VclodV5Codec.PageNodeEntry n : page.nodes()) {
            long nk = n.nodeKey();
            int shift = PackedNodeKey.nodeShift(nk);
            int ox = PackedNodeKey.originSectionX(nk);
            int oy = PackedNodeKey.originSectionY(nk);
            int oz = PackedNodeKey.originSectionZ(nk);
            int span = 1 << shift;
            int lod = n.lodLevel() & 0x7F;
            boolean emptyPayload = n.voxelQuadCount() == 0 && n.macroCardCount() == 0;
            if (emptyPayload) {
                int fullOpaque8 = n.nodeFullOpaque8() & 0xFF;
                if (lod == 1 && fullOpaque8 == 0xFF) {
                    // Airtight buried solid stone section (0 exposed faces) is a continuous solid
                    // stratum.
                    ColData col =
                            columns.computeIfAbsent(packCoord2(ox, oz), _ -> new ColData(ox, oz));
                    col.lod1SyList.add(new SyInfo(oy, (n.uniformLight() >> 4) & 0xF, 0, 0xFF));
                } else if (lod == 1 && shift == 0 && fullOpaque8 == 0x00) {
                    // Explicitly persisted empty-section tombstone (ColumnAtomicArchiver / L-1a
                    // FR-5)
                    // marking a verified open-cavern/air stratum without creating phantom empty
                    // columns.
                    explicitTombstonesByCol
                            .computeIfAbsent(packCoord2(ox, oz), _ -> new HashSet<>())
                            .add(oy);
                }
                continue;
            }
            if (lod >= 2) {
                for (int dz = 0; dz < span; dz += 16) {
                    for (int dx = 0; dx < span; dx += 16) {
                        int px = Math.floorDiv(ox + dx, 16);
                        int pz = Math.floorDiv(oz + dz, 16);
                        coveredByHigherLod256Pages.add(packCoord2(px, pz));
                    }
                }
            }
            if (lod == 1) {
                int px = Math.floorDiv(ox, 16);
                int pz = Math.floorDiv(oz, 16);
                nonEmptyLod1256Pages.add(packCoord2(px, pz));
            }
            int topSky = (n.uniformLight() >> 4) & 0xF;
            for (int dz = 0; dz < span; dz++) {
                for (int dx = 0; dx < span; dx++) {
                    int cx = ox + dx;
                    int cz = oz + dz;
                    ColData col =
                            columns.computeIfAbsent(packCoord2(cx, cz), _ -> new ColData(cx, cz));
                    col.lodMask |= (1 << lod);
                    if (n.fine1m()) {
                        col.anyFine1m = true;
                    }
                    if (lod == 1) {
                        col.lod1SyList.add(
                                new SyInfo(
                                        oy,
                                        topSky,
                                        n.voxelQuadCount(),
                                        n.nodeFullOpaque8() & 0xFF));
                        if (oy > col.topLod1Sy || !col.hasTopLod1) {
                            col.hasTopLod1 = true;
                            col.topLod1Sy = oy;
                            col.topLod1SkyLight = topSky;
                        }
                    }
                    MacroElevationExtractor.ElevationSummary elev =
                            MacroElevationExtractor.extractFromRegionEntry(
                                    toRegionEntry(n), cx, cz);
                    if (topSky > 0 && Double.isFinite(elev.topWaterY())) {
                        col.waterTopYByLod.merge(lod, elev.topWaterY(), Math::max);
                    }
                    if (Double.isFinite(elev.topSurfaceY())) {
                        col.surfaceTopYByLod.merge(lod, elev.topSurfaceY(), Math::max);
                    }
                }
            }
        }
    }

    private static void evaluateColumnDefects(Map<Long, ColData> columns, AuditAcc acc) {
        if (columns.isEmpty()) {
            return;
        }
        Set<Long> checkedEmptyCandidates = new HashSet<>(256);
        for (ColData col : columns.values()) {
            if (col.hasVerticalStrataBreak(columns)) {
                acc.verticalStrataBreaks++;
                acc.addSample(
                        "VERTICAL_STRATA_BREAK",
                        1,
                        col.cx,
                        col.topLod1Sy,
                        col.cz,
                        "Missing lower adjacent section in column (" + col.cx + "," + col.cz + ")");
            }
            double deltaWater = col.waterStepDelta(columns);
            if (deltaWater > CROSS_LOD_WATER_STEP_THRESHOLD_METERS) {
                acc.waterSteps++;
                acc.addSample(
                        "CROSS_LOD_WATER_STEP",
                        1,
                        col.cx,
                        col.topLod1Sy,
                        col.cz,
                        String.format(
                                Locale.ROOT,
                                "waterDelta=%.3fm (>%.2fm)",
                                deltaWater,
                                CROSS_LOD_WATER_STEP_THRESHOLD_METERS));
            }
            if (col.hasTopLod1 && col.topLod1SkyLight == 0) {
                acc.zeroLightSurfaces++;
                acc.addSample(
                        "ZERO_LIGHT_SURFACE",
                        1,
                        col.cx,
                        col.topLod1Sy,
                        col.cz,
                        "Top surface section has uniformSkyLight=0");
            }
            checkNeighborIfEmpty(columns, checkedEmptyCandidates, col.cx + 1, col.cz, acc);
            checkNeighborIfEmpty(columns, checkedEmptyCandidates, col.cx - 1, col.cz, acc);
            checkNeighborIfEmpty(columns, checkedEmptyCandidates, col.cx, col.cz + 1, acc);
            checkNeighborIfEmpty(columns, checkedEmptyCandidates, col.cx, col.cz - 1, acc);
        }
    }

    private static void checkNeighborIfEmpty(
            Map<Long, ColData> columns, Set<Long> seen, int cx, int cz, AuditAcc acc) {
        long key = packCoord2(cx, cz);
        if (columns.containsKey(key) || !seen.add(key)) {
            return;
        }
        if (columns.containsKey(packCoord2(cx + 1, cz))
                && columns.containsKey(packCoord2(cx - 1, cz))
                && columns.containsKey(packCoord2(cx, cz + 1))
                && columns.containsKey(packCoord2(cx, cz - 1))) {
            acc.isolatedEmptyCols++;
            acc.addSample(
                    "ISOLATED_EMPTY_COLUMN",
                    1,
                    cx,
                    0,
                    cz,
                    "Empty column surrounded by populated cardinal neighbors");
        }
    }

    private static void evaluateSubterraneanDefects(
            Map<Long, ColData> columns,
            List<VclodSubterraneanAuditHelper.BuriedCandidate> buriedCandidates,
            VclodSubterraneanAuditHelper.DefectSink sink) {
        if (buriedCandidates.isEmpty()) {
            return;
        }
        Map<Long, Integer> capsAboveByColSy = new HashMap<>(buriedCandidates.size() * 2);
        Map<Long, Integer> minSyByCol = new HashMap<>(columns.size() * 2);
        for (ColData col : columns.values()) {
            if (col.lod1SyList.isEmpty()) {
                continue;
            }
            col.lod1SyList.sort(Comparator.comparingInt(SyInfo::sy));
            minSyByCol.put(packCoord2(col.cx, col.cz), col.lod1SyList.getFirst().sy());
            int capsAbove = 0;
            for (int i = col.lod1SyList.size() - 1; i >= 0; i--) {
                SyInfo info = col.lod1SyList.get(i);
                capsAboveByColSy.put(
                        VclodSubterraneanAuditHelper.packColSyKey(col.cx, info.sy(), col.cz),
                        capsAbove);
                if (info.nodeFullOpaque8() == 0xFF) {
                    capsAbove++;
                }
            }
        }
        VclodSubterraneanAuditHelper.evaluateBuriedCandidates(
                buriedCandidates, capsAboveByColSy, minSyByCol, sink);
    }

    private static JsonObject encodeDecodedNodeForColumn(
            VclodV5Codec.PageNodeEntry node, List<VclodCodec.MaterialKey> palette, int cx, int cz) {
        JsonObject o = new JsonObject();
        long nk = node.nodeKey();
        int lod = node.lodLevel() & 0x7F;
        o.addProperty("lod", lod);
        o.addProperty("originSx", PackedNodeKey.originSectionX(nk));
        o.addProperty("originSy", PackedNodeKey.originSectionY(nk));
        o.addProperty("originSz", PackedNodeKey.originSectionZ(nk));
        o.addProperty("nodeShift", PackedNodeKey.nodeShift(nk));
        o.addProperty("fine1m", node.fine1m());
        o.addProperty("uniformSkyLight", (node.uniformLight() >> 4) & 0xF);
        o.addProperty("voxelQuads", node.voxelQuadCount());
        o.addProperty("macroCards", node.macroCardCount());

        MacroElevationExtractor.ElevationSummary elev =
                MacroElevationExtractor.extractFromRegionEntry(toRegionEntry(node), cx, cz);
        if (Double.isFinite(elev.topSurfaceY())) {
            o.addProperty("surfaceTopY", round3(elev.topSurfaceY()));
        }
        if (Double.isFinite(elev.topWaterY())) {
            o.addProperty("waterTopY", round3(elev.topWaterY()));
        }
        Set<String> mats = new TreeSet<>();
        int[] vq = node.packedVoxelQuads();
        for (int i = 1; i < vq.length; i += 2) {
            int matIdx = vq[i] & 0xFFFF;
            if (matIdx > 0 && matIdx < palette.size()) {
                mats.add(palette.get(matIdx).spriteKey());
            }
            if (mats.size() >= 12) {
                break;
            }
        }
        JsonArray matArr = new JsonArray();
        for (String m : mats) {
            matArr.add(m);
        }
        o.add("materials", matArr);
        return o;
    }

    private static VclodCodec.RegionEntry toRegionEntry(VclodV5Codec.PageNodeEntry n) {
        return new VclodCodec.RegionEntry(
                n.nodeKey(),
                n.lodLevel(),
                n.visibilityMask(),
                n.uniformLight(),
                n.packedVoxelQuads(),
                n.localBiomePalette(),
                n.macroCards16(),
                n.nodeFullOpaque8(),
                n.volumetricSidecar(),
                n.fine1m());
    }

    private static boolean pageOverlapsColumn(PageRecord rec, int cx, int cz) {
        int lod = rec.lodLevel();
        if (lod <= 1) {
            // Check both 128m-region-keyed L1 pages and 256m-page-keyed L1 pages gracefully
            int rx = cx >> 3;
            int rz = cz >> 3;
            int px = Math.floorDiv(cx, 16);
            int pz = Math.floorDiv(cz, 16);
            return (rec.pageX() == px && rec.pageZ() == pz)
                    || (rec.pageX() == rx && rec.pageZ() == rz);
        }
        int minCx = rec.pageX() << 4;
        int minCz = rec.pageZ() << 4;
        return cx >= minCx && cx < minCx + 16 && cz >= minCz && cz < minCz + 16;
    }

    private static boolean nodeOverlapsColumn(long nk, int cx, int cz) {
        int ox = PackedNodeKey.originSectionX(nk);
        int oz = PackedNodeKey.originSectionZ(nk);
        int span = 1 << PackedNodeKey.nodeShift(nk);
        return cx >= ox && cx < ox + span && cz >= oz && cz < oz + span;
    }

    private static void writeMapPng(
            Map<Long, ColData> columns,
            Map<Long, Boolean> defectFlags,
            int minCx,
            int maxCx,
            int minCz,
            int maxCz,
            Path pngOut)
            throws IOException {
        int w = Math.min(2048, maxCx - minCx + 1);
        int h = Math.min(2048, maxCz - minCz + 1);
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        for (int z = 0; z < h; z++) {
            for (int x = 0; x < w; x++) {
                long colKey = packCoord2(minCx + x, minCz + z);
                ColData col = columns.get(colKey);
                int argb = 0xFF10141A;
                if (col != null) {
                    if (Boolean.TRUE.equals(defectFlags.get(colKey))) {
                        argb = 0xFFE53935;
                    } else if (col.anyFine1m) {
                        argb = 0xFF1FE6EE;
                    } else {
                        argb =
                                switch (col.bestLod()) {
                                    case 1 -> 0xFF4CAF50;
                                    case 2 -> 0xFF2196F3;
                                    case 3 -> 0xFFFFB300;
                                    case 4 -> 0xFF9C27B0;
                                    default -> 0xFF607D8B;
                                };
                    }
                }
                img.setRGB(x, z, argb);
            }
        }
        if (pngOut.getParent() != null) {
            Files.createDirectories(pngOut.getParent());
        }
        ImageIO.write(img, "png", pngOut.toFile());
    }

    private static JsonObject toLodIntObject(Map<Integer, Integer> map) {
        JsonObject o = new JsonObject();
        for (Map.Entry<Integer, Integer> e : map.entrySet()) {
            o.addProperty("L" + e.getKey(), e.getValue());
        }
        return o;
    }

    private static long packCoord2(int x, int z) {
        return (((long) x) << 32) | (z & 0xFFFF_FFFFL);
    }

    private static double round4(double v) {
        return Math.round(v * 10_000.0) / 10_000.0;
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }

    private record SyInfo(int sy, int skyLight, int voxelQuads, int nodeFullOpaque8) {}

    private static final class ColData {
        final int cx;
        final int cz;
        int lodMask;
        boolean anyFine1m;
        boolean hasTopLod1;
        int topLod1Sy = Integer.MIN_VALUE;
        int topLod1SkyLight = 15;
        final List<SyInfo> lod1SyList = new ArrayList<>(8);
        final Set<Integer> explicitLod1TombstoneSys = new HashSet<>(4);
        final Map<Integer, Double> waterTopYByLod = new LinkedHashMap<>();
        final Map<Integer, Double> surfaceTopYByLod = new LinkedHashMap<>();

        ColData(int cx, int cz) {
            this.cx = cx;
            this.cz = cz;
        }

        int bestLod() {
            for (int lod = 1; lod <= 4; lod++) {
                if ((lodMask & (1 << lod)) != 0) {
                    return lod;
                }
            }
            return -1;
        }

        boolean hasSyWithSkyLight(int sy) {
            for (SyInfo s : lod1SyList) {
                if (s.sy() == sy && s.skyLight() > 0) {
                    return true;
                }
            }
            return false;
        }

        boolean hasVerticalStrataBreak(Map<Long, ColData> columns) {
            if (lod1SyList.size() < 2) {
                return false;
            }
            lod1SyList.sort(Comparator.comparingInt(SyInfo::sy));
            for (int i = 1; i < lod1SyList.size(); i++) {
                SyInfo prev = lod1SyList.get(i - 1);
                SyInfo cur = lod1SyList.get(i);
                if (cur.sy() - prev.sy() > 1) {
                    if (allGapSectionsExplicitlyTombstoned(prev.sy() + 1, cur.sy() - 1)) {
                        continue;
                    }
                    // Genuine Minecraft open-air canopy/vine overhang (e.g., jungle canopy at y=80+
                    // over
                    // an open-sky river/plains surface at y=63): sparse non-opaque foliage above
                    // full sky.
                    boolean sparseOpenAirCanopyOverhang =
                            i == lod1SyList.size() - 1
                                    && prev.skyLight() >= 14
                                    && cur.nodeFullOpaque8() == 0
                                    && cur.voxelQuads() <= 64;
                    if (sparseOpenAirCanopyOverhang) {
                        continue;
                    }
                    // Subterranean airtight solid stone (0 skyLight above & below + no sunlit
                    // neighbor in gap) is valid.
                    if (prev.skyLight() > 0
                            || anyNeighborSunlitInGap(columns, prev.sy() + 1, cur.sy() - 1)) {
                        return true;
                    }
                }
            }
            return false;
        }

        private boolean allGapSectionsExplicitlyTombstoned(int minGapSy, int maxGapSy) {
            if (explicitLod1TombstoneSys.isEmpty()) {
                return false;
            }
            for (int sy = minGapSy; sy <= maxGapSy; sy++) {
                if (!explicitLod1TombstoneSys.contains(sy)) {
                    return false;
                }
            }
            return true;
        }

        private boolean anyNeighborSunlitInGap(
                Map<Long, ColData> columns, int minGapSy, int maxGapSy) {
            int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
            for (int[] d : dirs) {
                ColData nb = columns.get(packCoord2(cx + d[0], cz + d[1]));
                if (nb == null) {
                    continue;
                }
                for (int sy = minGapSy; sy <= maxGapSy; sy++) {
                    if (nb.hasSyWithSkyLight(sy)) {
                        return true;
                    }
                }
            }
            return false;
        }

        double waterStepDelta(Map<Long, ColData> columns) {
            if (waterTopYByLod.size() < 2) {
                return 0.0;
            }
            Double l1Water = waterTopYByLod.get(1);
            if (l1Water == null) {
                return 0.0;
            }
            Double l1Surf = surfaceTopYByLod.get(1);
            // Only enforce strict flat-water elevation parity when open water isn't buried under
            // higher steep terrain
            if (l1Surf != null && l1Surf > l1Water + 1.5) {
                return 0.0;
            }
            int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
            for (int[] d : dirs) {
                ColData nb = columns.get(packCoord2(cx + d[0], cz + d[1]));
                if (nb != null) {
                    Double nbWater = nb.waterTopYByLod.get(1);
                    if (nbWater != null
                            && Math.abs(nbWater - l1Water)
                                    > CROSS_LOD_WATER_STEP_THRESHOLD_METERS) {
                        return 0.0; // Natural waterfall / stepped river channel
                    }
                }
            }
            double min = Double.POSITIVE_INFINITY;
            double max = Double.NEGATIVE_INFINITY;
            int openSkySamples = 0;
            for (Map.Entry<Integer, Double> entry : waterTopYByLod.entrySet()) {
                int lod = entry.getKey();
                double wy = entry.getValue();
                if (lod >= 2) {
                    Double lodSurf = surfaceTopYByLod.get(lod);
                    // Exclude subterranean cave water buried under solid opaque surface inside a
                    // 64..256m super-node.
                    if (lodSurf != null && lodSurf > wy + 1.5) {
                        continue;
                    }
                }
                openSkySamples++;
                min = Math.min(min, wy);
                max = Math.max(max, wy);
            }
            return (openSkySamples >= 2 && min <= max) ? (max - min) : 0.0;
        }
    }

    private static final class DeltaAcc {
        final int lodLevel;
        int totalNodes;
        int nonEmptyNodes;
        int deltaFieldNodes;
        int anisoEligibleNodes;
        long stream0VoxelQuads;
        long anisoEligibleQuads;
        double sumDeltaXz;
        double sumDeltaY;
        double maxDeltaXz;
        double maxDeltaY;
        final int[][] bins = new int[DELTA_BUCKET_COUNT][DELTA_BUCKET_COUNT];

        DeltaAcc(int lodLevel) {
            this.lodLevel = lodLevel;
        }

        LodDeltaStats toStats() {
            double ratio = nonEmptyNodes > 0 ? ((double) anisoEligibleNodes / nonEmptyNodes) : 0.0;
            double avgXz = deltaFieldNodes > 0 ? (sumDeltaXz / deltaFieldNodes) : 0.0;
            double avgY = deltaFieldNodes > 0 ? (sumDeltaY / deltaFieldNodes) : 0.0;
            List<DeltaBin2D> sparse = new ArrayList<>();
            for (int bx = 0; bx < DELTA_BUCKET_COUNT; bx++) {
                for (int by = 0; by < DELTA_BUCKET_COUNT; by++) {
                    int cnt = bins[bx][by];
                    if (cnt > 0) {
                        sparse.add(
                                new DeltaBin2D(
                                        bx,
                                        by,
                                        DELTA_BUCKET_LABELS[bx],
                                        DELTA_BUCKET_LABELS[by],
                                        cnt));
                    }
                }
            }
            return new LodDeltaStats(
                    lodLevel,
                    totalNodes,
                    nonEmptyNodes,
                    deltaFieldNodes,
                    anisoEligibleNodes,
                    ratio,
                    stream0VoxelQuads,
                    anisoEligibleQuads,
                    avgXz,
                    avgY,
                    maxDeltaXz,
                    maxDeltaY,
                    List.copyOf(sparse));
        }
    }

    private static final class AuditAcc {
        int staleEpochs;
        int verticalStrataBreaks;
        int waterSteps;
        int rollupOrphans;
        int zeroLightSurfaces;
        int isolatedEmptyCols;
        int crcMismatches;
        int subterraneanFullSky;
        int unloadedRimWallAsymmetry;
        int l2CheckerboardSkyGrid;
        int sentinelMaterialQuads;
        final List<AuditDefect> samples = new ArrayList<>();
        final Map<String, Integer> sampleCountByKind = new HashMap<>();

        void addSample(String kind, int lod, int cx, int sy, int cz, String detail) {
            int kindCount = sampleCountByKind.getOrDefault(kind, 0);
            if (kindCount < MAX_SAMPLES_PER_KIND && samples.size() < MAX_TOTAL_SAMPLE_DEFECTS) {
                sampleCountByKind.put(kind, kindCount + 1);
                samples.add(new AuditDefect(kind, lod, cx, sy, cz, detail));
            }
        }
    }
}
