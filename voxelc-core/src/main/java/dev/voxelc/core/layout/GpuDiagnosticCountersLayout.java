package dev.voxelc.core.layout;

import dev.voxelc.schema.layout.LayoutBuffers;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;

/**
 * {@code GpuDiagnosticCounters} SSBO layout (80 bytes = 20x {@code uint32}, little-endian) and
 * derived telemetry formulas matching Spec Section 3.3.
 */
public final class GpuDiagnosticCountersLayout {

    /** Number of 32-bit unsigned counters. */
    public static final int COUNTER_COUNT = 20;

    /** Size in bytes of the diagnostic counters buffer ({@code 20 * 4 = 80}). */
    public static final int BYTE_SIZE = COUNTER_COUNT * 4;

    /** Alignment in bytes. */
    public static final int ALIGNMENT = 4;

    /** Sentinel value seeded by {@code clear.slang} into indices {@code [15]} and {@code [16]}. */
    public static final int UNSET_SENTINEL = 0xFFFFFFFF;

    /** Indicates all four V2 routing counters {@code [11..14]} are wired by default. */
    public static final boolean ROUTING_COUNTERS_WIRED = true;

    /** Index 0 (+0): {@code tile_prefix_sum} bin index overflow count. */
    public static final int IDX_BIN_INDEX_OVERFLOWS = 0;

    /** Index 1 (+4): visible sections (Phase 1 + Phase 2 resurrected). */
    public static final int IDX_VISIBLE_SECTIONS = 1;

    /** Index 2 (+8): Phase 1 distance/frustum/inactive culled sections. */
    public static final int IDX_CULLED_SECTIONS = 2;

    /** Index 3 (+12): Larrabee tile refs written. */
    public static final int IDX_BINNED_QUADS = 3;

    /** Index 4 (+16): unique quads added to {@code rasterQuads}. */
    public static final int IDX_RASTERIZED_QUADS = 4;

    /** Index 5 (+20): max Bin 0 tile quad count. */
    public static final int IDX_MAX_TILE_QUADS = 5;

    /** Index 6 (+24): active Bin 0 tile count. */
    public static final int IDX_ACTIVE_TILES = 6;

    /** Index 7 (+28): sum of tile refs across all binned quads. */
    public static final int IDX_TOTAL_TILE_QUADS_SUM = 7;

    /** Index 8 (+32): Phase 1 Hi-Z occluded sections. */
    public static final int IDX_HIZ_CULLED_SECTIONS = 8;

    /** Index 9 (+36): Phase 2 Hi-Z resurrected sections. */
    public static final int IDX_HIZ_RESURRECTED_SECTIONS = 9;

    /** Index 10 (+40): setup buffer overflow count. */
    public static final int IDX_SETUP_OVERFLOWS = 10;

    /** Index 11 (+44): Nanite micro-quads rasterized in-place. */
    public static final int IDX_MICRO_RASTERIZED_QUADS = 11;

    /** Index 12 (+48): Bin 0 heavy tiles split across multiple {@code TileWorkItem}s. */
    public static final int IDX_SPLIT_HEAVY_TILES = 12;

    /** Index 13 (+52): cutout pixels resolved via 16x16 {@code CutoutAlphaMask}. */
    public static final int IDX_CUTOUT_MASK_HITS = 13;

    /** Index 14 (+56): subblocks/quads pruned by Early-Z or current-frame Hi-Z. */
    public static final int IDX_SUBBLOCK_EARLY_Z_PRUNED = 14;

    /**
     * Index 15 (+60): min active Bin 0 tile quad count (seeded {@code 0xFFFFFFFF}; unset decodes to
     * {@code 0}).
     */
    public static final int IDX_MIN_ACTIVE_TILE_QUADS = 15;

    /**
     * Index 16 (+64): heaviest Bin 0 tile ID (seeded {@code 0xFFFFFFFF}; unset decodes to {@code
     * -1}).
     */
    public static final int IDX_HEAVIEST_TILE_ID = 16;

    /** Index 17 (+68): wave-summed shared-memory atomics in {@code raster_larrabee}. */
    public static final int IDX_RASTER_SHARED_ATOMICS = 17;

    /** Index 18 (+72): subblock classification slots tested. */
    public static final int IDX_SUBBLOCK_SLOTS_TESTED = 18;

    /** Index 19 (+76): subblock classification slots accepted. */
    public static final int IDX_SUBBLOCK_SLOTS_ACCEPTED = 19;

    private static final ValueLayout.OfInt LE_INT =
            ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final double BANDWIDTH_WINDOW_FLOOR_MS = 0.05;

    private GpuDiagnosticCountersLayout() {}

    /**
     * Decoded snapshot of all 20 GPU diagnostic counters and sentinel availability flags.
     *
     * @param binIndexOverflows counter [0]
     * @param visibleSections counter [1]
     * @param culledSections counter [2]
     * @param binnedQuads counter [3]
     * @param rasterizedQuads counter [4]
     * @param maxTileQuads counter [5]
     * @param activeTiles counter [6]
     * @param totalTileQuadsSum counter [7]
     * @param hiZCulledSections counter [8]
     * @param hiZResurrectedSections counter [9]
     * @param setupOverflows counter [10]
     * @param microRasterizedQuads counter [11]
     * @param splitHeavyTiles counter [12]
     * @param cutoutMaskHits counter [13]
     * @param subblockEarlyZPruned counter [14]
     * @param minActiveTileQuads counter [15] ({@code 0} when unset)
     * @param minActiveTileQuadsMeasured {@code true} if raw [15] != {@code 0xFFFFFFFF}
     * @param heaviestTileId counter [16] ({@code -1} when unset, preserving tile {@code 0})
     * @param heaviestTileIdMeasured {@code true} if raw [16] != {@code 0xFFFFFFFF}
     * @param rasterSharedAtomics counter [17]
     * @param subblockSlotsTested counter [18]
     * @param subblockSlotsAccepted counter [19]
     */
    public record GpuDiagnosticCounters(
            long binIndexOverflows,
            long visibleSections,
            long culledSections,
            long binnedQuads,
            long rasterizedQuads,
            long maxTileQuads,
            long activeTiles,
            long totalTileQuadsSum,
            long hiZCulledSections,
            long hiZResurrectedSections,
            long setupOverflows,
            long microRasterizedQuads,
            long splitHeavyTiles,
            long cutoutMaskHits,
            long subblockEarlyZPruned,
            long minActiveTileQuads,
            boolean minActiveTileQuadsMeasured,
            int heaviestTileId,
            boolean heaviestTileIdMeasured,
            long rasterSharedAtomics,
            long subblockSlotsTested,
            long subblockSlotsAccepted) {

        /**
         * @return average binned quads per active tile ({@code 0.0} if {@code activeTiles <= 0}).
         */
        public double avgTileQuads() {
            return activeTiles <= 0L ? 0.0 : totalTileQuadsSum / (double) activeTiles;
        }

        /**
         * @return net Hi-Z cull rate percentage in {@code [0, 100]}.
         */
        public double hiZCullRatePercent() {
            long netCulled = Math.max(0L, hiZCulledSections - hiZResurrectedSections);
            long denom = visibleSections + netCulled;
            return denom <= 0L ? 0.0 : (netCulled * 100.0) / denom;
        }

        /**
         * @return tile work imbalance {@code max(0, maxTileQuads - minActiveTileQuads)}.
         */
        public long tileWorkImbalanceQuads() {
            return Math.max(0L, maxTileQuads - minActiveTileQuads);
        }

        /**
         * @return subblock accept rate percentage in {@code [0, 100]}.
         */
        public double subblockAcceptRatePercent() {
            return subblockSlotsTested <= 0L
                    ? 0.0
                    : (subblockSlotsAccepted * 100.0) / subblockSlotsTested;
        }

        /**
         * Estimates effective GPU memory traffic in bytes per Spec Section 3.3.
         *
         * @param active whether VoxelC rendering is active
         * @param width viewport width
         * @param height viewport height
         * @param stagingUploadBytes CPU-to-GPU staging upload bytes
         * @return estimated total bytes transferred
         */
        public long estimateBandwidthBytes(
                boolean active, int width, int height, long stagingUploadBytes) {
            long upload = Math.max(0L, stagingUploadBytes);
            if (!active) {
                return upload;
            }
            return (long) width * height * 48L
                    + (visibleSections + culledSections) * 32L
                    + binnedQuads * 12L
                    + microRasterizedQuads * 16L
                    + upload;
        }
    }

    /**
     * Converts estimated bandwidth bytes and GPU timing window to GB/s using the 50 us floor.
     *
     * @param bytes estimated transferred bytes
     * @param gpuSpanMs enclosing GPU frame span in ms ({@code <= 0} falls back to {@code
     *     gpuTotalMs})
     * @param gpuTotalMs disjoint sum of GPU passes in ms
     * @return estimated bandwidth in GB/s
     */
    public static double estimateBandwidthGbps(long bytes, double gpuSpanMs, double gpuTotalMs) {
        if (bytes <= 0L) {
            return 0.0;
        }
        double gpuWindowMs = gpuSpanMs > 0.0 ? gpuSpanMs : gpuTotalMs;
        return (bytes / 1e9) / (Math.max(gpuWindowMs, BANDWIDTH_WINDOW_FLOOR_MS) / 1000.0);
    }

    /**
     * Writes the {@code clear.slang} initial state (zeroes {@code [0..19]} except seeding {@code
     * [15]} and {@code [16]} with {@link #UNSET_SENTINEL}).
     *
     * @param buf target little-endian buffer
     * @param byteOffset starting byte offset
     */
    public static void writeClearInitialState(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        for (int i = 0; i < COUNTER_COUNT; i++) {
            int val =
                    (i == IDX_MIN_ACTIVE_TILE_QUADS || i == IDX_HEAVIEST_TILE_ID)
                            ? UNSET_SENTINEL
                            : 0;
            buf.putInt(byteOffset + i * 4, val);
        }
    }

    /**
     * Reads and decodes all 20 counters from a little-endian {@link ByteBuffer}.
     *
     * @param buf source little-endian buffer
     * @param byteOffset starting byte offset
     * @return decoded {@link GpuDiagnosticCounters}
     */
    public static GpuDiagnosticCounters readFrom(ByteBuffer buf, int byteOffset) {
        LayoutBuffers.requireWritable(buf, byteOffset, BYTE_SIZE);
        int[] raw = new int[COUNTER_COUNT];
        for (int i = 0; i < COUNTER_COUNT; i++) {
            raw[i] = buf.getInt(byteOffset + i * 4);
        }
        return decodeRaw(raw);
    }

    /**
     * Reads and decodes all 20 counters directly from a native {@link MemorySegment} (Java 25 FFM).
     *
     * @param segment native readback segment
     * @param byteOffset starting byte offset
     * @return decoded {@link GpuDiagnosticCounters}
     */
    public static GpuDiagnosticCounters readFrom(MemorySegment segment, long byteOffset) {
        Objects.requireNonNull(segment, "segment");
        if (byteOffset < 0 || byteOffset > segment.byteSize() - BYTE_SIZE) {
            throw new IndexOutOfBoundsException(
                    "Offset " + byteOffset + " exceeds segment size " + segment.byteSize());
        }
        int[] raw = new int[COUNTER_COUNT];
        for (int i = 0; i < COUNTER_COUNT; i++) {
            raw[i] = segment.get(LE_INT, byteOffset + (long) i * 4L);
        }
        return decodeRaw(raw);
    }

    private static GpuDiagnosticCounters decodeRaw(int[] raw) {
        int rawMinActive = raw[IDX_MIN_ACTIVE_TILE_QUADS];
        boolean minMeasured = rawMinActive != UNSET_SENTINEL;
        long minActive = minMeasured ? Integer.toUnsignedLong(rawMinActive) : 0L;

        int rawHeaviest = raw[IDX_HEAVIEST_TILE_ID];
        boolean heaviestMeasured = rawHeaviest != UNSET_SENTINEL;
        int heaviestTile = heaviestMeasured ? rawHeaviest : -1;

        return new GpuDiagnosticCounters(
                Integer.toUnsignedLong(raw[IDX_BIN_INDEX_OVERFLOWS]),
                Integer.toUnsignedLong(raw[IDX_VISIBLE_SECTIONS]),
                Integer.toUnsignedLong(raw[IDX_CULLED_SECTIONS]),
                Integer.toUnsignedLong(raw[IDX_BINNED_QUADS]),
                Integer.toUnsignedLong(raw[IDX_RASTERIZED_QUADS]),
                Integer.toUnsignedLong(raw[IDX_MAX_TILE_QUADS]),
                Integer.toUnsignedLong(raw[IDX_ACTIVE_TILES]),
                Integer.toUnsignedLong(raw[IDX_TOTAL_TILE_QUADS_SUM]),
                Integer.toUnsignedLong(raw[IDX_HIZ_CULLED_SECTIONS]),
                Integer.toUnsignedLong(raw[IDX_HIZ_RESURRECTED_SECTIONS]),
                Integer.toUnsignedLong(raw[IDX_SETUP_OVERFLOWS]),
                Integer.toUnsignedLong(raw[IDX_MICRO_RASTERIZED_QUADS]),
                Integer.toUnsignedLong(raw[IDX_SPLIT_HEAVY_TILES]),
                Integer.toUnsignedLong(raw[IDX_CUTOUT_MASK_HITS]),
                Integer.toUnsignedLong(raw[IDX_SUBBLOCK_EARLY_Z_PRUNED]),
                minActive,
                minMeasured,
                heaviestTile,
                heaviestMeasured,
                Integer.toUnsignedLong(raw[IDX_RASTER_SHARED_ATOMICS]),
                Integer.toUnsignedLong(raw[IDX_SUBBLOCK_SLOTS_TESTED]),
                Integer.toUnsignedLong(raw[IDX_SUBBLOCK_SLOTS_ACCEPTED]));
    }
}
