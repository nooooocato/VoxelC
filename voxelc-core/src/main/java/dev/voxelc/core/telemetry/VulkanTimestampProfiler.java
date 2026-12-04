package dev.voxelc.core.telemetry;

import dev.voxelc.api.FrameTelemetryRecord;
import java.util.Arrays;
import java.util.Objects;
import org.lwjgl.vulkan.VK10;

/**
 * Triple-buffered Vulkan GPU timestamp profiler ({@code 3 frames x 36 queries = 108 queries})
 * with 19-ordinal {@link Pass} tracking, {@code measuredPassesMask}, and strict exclusion of nested
 * {@link Pass#HIZ_BUILD}, enclosing {@link Pass#FRAME_SPAN}, and post-span {@link Pass#HAND_SUBFRAME}
 * from {@code gpuTotalMs} (Spec Sections 3.3 &amp; 5.3, plus {@link Pass#TRANSFER},
 * {@link Pass#QUAD_SETUP_DYNAMIC}, {@link Pass#QUAD_SETUP_GENERAL}, {@link Pass#ENV_SKY_CLOUDS},
 * and {@link Pass#HAND_SUBFRAME}).
 */
public final class VulkanTimestampProfiler {

    /** Number of buffered frame slots in the query ring. */
    public static final int FRAMES_IN_FLIGHT = 3;
    /** Number of timestamp queries per frame slot (18 start/end pairs). */
    public static final int QUERIES_PER_FRAME = 36;
    /** Total queries allocated in the Vulkan {@code VkQueryPool} ({@code 3 * 36 = 108}). */
    public static final int TOTAL_QUERIES = FRAMES_IN_FLIGHT * QUERIES_PER_FRAME;
    /** Non-blocking 64-bit readback flags required by Spec Section 3.3. */
    public static final int READBACK_FLAGS =
            VK10.VK_QUERY_RESULT_64_BIT | VK10.VK_QUERY_RESULT_WITH_AVAILABILITY_BIT;

    /**
     * 19-ordinal GPU pass enum matching {@link FrameTelemetryRecord#PASS_COUNT}.
     * 16 disjoint passes sum into {@code gpuTotalMs}; {@link #HIZ_BUILD} (nested),
     * {@link #FRAME_SPAN} (enclosing), and {@link #HAND_SUBFRAME} (post-span) are excluded from {@code gpuTotalMs}.
     *
     * <p>{@link #QUAD_SETUP_DYNAMIC}, {@link #TRANSFER}, {@link #QUAD_SETUP_GENERAL},
     * {@link #ENV_SKY_CLOUDS}, and {@link #HAND_SUBFRAME} have dedicated hardware query pairs;
     * {@link #POST_PROCESS} remains an ordinal placeholder without hardware queries.
     */
    public enum Pass {
        CLEAR(0, 1, true),
        QUAD_SETUP(2, 3, true),
        TILE_PREFIX_SUM(4, 5, true),
        TILE_SCATTER(6, 7, true),
        RASTER_LARRABEE(8, 9, true),
        HIZ_BUILD(10, 11, false),
        PHASE2(12, 13, true),
        BLIT_VOXEL(14, 15, true),
        BLIT_GENERAL(16, 17, true),
        TRANSLUCENT(18, 19, true),
        RESOLVE(20, 21, true),
        DEBUG_BLIT(22, 23, true),
        FRAME_SPAN(24, 25, false),
        QUAD_SETUP_DYNAMIC(26, 27, true),
        TRANSFER(28, 29, true),
        QUAD_SETUP_GENERAL(30, 31, true),
        POST_PROCESS(-1, -1, true),
        ENV_SKY_CLOUDS(32, 33, true),
        HAND_SUBFRAME(34, 35, false);

        private final int startQueryOffset;
        private final int endQueryOffset;
        private final boolean includedInGpuTotal;

        Pass(int startQueryOffset, int endQueryOffset, boolean includedInGpuTotal) {
            this.startQueryOffset = startQueryOffset;
            this.endQueryOffset = endQueryOffset;
            this.includedInGpuTotal = includedInGpuTotal;
        }

        /**
         * Returns the per-frame start query offset in {@code [0, 35]}, or {@code -1} if unassigned.
         *
         * @return start query offset
         */
        public int startQueryOffset() {
            return startQueryOffset;
        }

        /**
         * Returns the per-frame end query offset in {@code [0, 35]}, or {@code -1} if unassigned.
         *
         * @return end query offset
         */
        public int endQueryOffset() {
            return endQueryOffset;
        }

        /**
         * Returns whether this pass has dedicated hardware timestamp query indices in the 36-query ring.
         *
         * @return {@code true} if backed by a hardware query pair
         */
        public boolean hasHardwareQueries() {
            return startQueryOffset >= 0 && endQueryOffset >= 0;
        }

        /**
         * Returns whether this pass is one of the disjoint passes summed into {@code gpuTotalMs}.
         *
         * @return {@code true} for disjoint passes; {@code false} for nested/enclosing passes
         */
        public boolean includedInGpuTotal() {
            return includedInGpuTotal;
        }

        /**
         * Returns the bitmask bit for this pass ordinal ({@code 1 << ordinal()}).
         *
         * @return single-bit mask
         */
        public int bit() {
            return 1 << ordinal();
        }
    }

    /**
     * Backend abstraction over {@code vkGetQueryPoolResults} for GPU-free unit testing.
     */
    @FunctionalInterface
    public interface TimestampQueryBackend {
        /**
         * Reads {@code queryCount} consecutive 64-bit timestamp + availability pairs starting at
         * {@code firstQuery} into {@code outValuesAndAvailability} (length {@code >= queryCount * 2},
         * interleaved {@code [timestamp0, avail0, timestamp1, avail1, ...]}).
         *
         * @param firstQuery               first query index in the 108-query pool
         * @param queryCount               number of queries to read ({@link #QUERIES_PER_FRAME})
         * @param flags                    expected {@link #READBACK_FLAGS}
         * @param outValuesAndAvailability destination buffer of length {@code queryCount * 2}
         * @return {@code true} if the query call succeeded ({@code VK_SUCCESS} or {@code VK_NOT_READY})
         */
        boolean readQueryResults(int firstQuery, int queryCount, int flags, long[] outValuesAndAvailability);
    }

    /**
     * Immutable readback snapshot for one completed frame slot.
     *
     * @param readbackFrameIndex frame index whose GPU timestamps were read back ({@code -1} if none)
     * @param measuredPassesMask bitmask of passes with valid measurements
     * @param passTimingsMs      {@link FrameTelemetryRecord#PASS_COUNT}-element per-pass timings in ms
     *                           ({@code Double.NaN} for unmeasured passes)
     * @param gpuTotalMs         sum of measured disjoint passes ({@code Double.NaN} if none measured)
     * @param gpuSpanMs          enclosing {@link Pass#FRAME_SPAN} duration ({@code Double.NaN} if unmeasured)
     * @param hiZBuildMs         nested {@link Pass#HIZ_BUILD} duration ({@code Double.NaN} if unmeasured)
     * @param unattributedGpuMs  {@code max(0.0, gpuSpanMs - gpuTotalMs)} ({@code Double.NaN} if either unavailable)
     */
    public record Snapshot(
            long readbackFrameIndex,
            int measuredPassesMask,
            double[] passTimingsMs,
            double gpuTotalMs,
            double gpuSpanMs,
            double hiZBuildMs,
            double unattributedGpuMs
    ) {
        /** Empty snapshot returned before {@code frameIndex >= 3} or when no queries are available. */
        public static final Snapshot EMPTY = createEmpty(-1L);

        public Snapshot {
            Objects.requireNonNull(passTimingsMs, "passTimingsMs");
            if (passTimingsMs.length != FrameTelemetryRecord.PASS_COUNT) {
                throw new IllegalArgumentException("passTimingsMs must have length " + FrameTelemetryRecord.PASS_COUNT);
            }
            passTimingsMs = passTimingsMs.clone();
        }

        @Override
        public double[] passTimingsMs() {
            return passTimingsMs.clone();
        }

        /**
         * Returns whether {@code pass} was measured in this snapshot.
         *
         * @param pass target pass
         * @return {@code true} if measured
         */
        public boolean isMeasured(Pass pass) {
            Objects.requireNonNull(pass, "pass");
            return (measuredPassesMask & pass.bit()) != 0;
        }

        /**
         * Returns the timing in milliseconds for {@code pass}, or {@code Double.NaN} if unmeasured.
         *
         * @param pass target pass
         * @return duration in ms or {@code NaN}
         */
        public double timingMs(Pass pass) {
            Objects.requireNonNull(pass, "pass");
            return passTimingsMs[pass.ordinal()];
        }

        private static Snapshot createEmpty(long frameIndex) {
            double[] nanTimings = new double[FrameTelemetryRecord.PASS_COUNT];
            Arrays.fill(nanTimings, Double.NaN);
            return new Snapshot(frameIndex, 0, nanTimings, Double.NaN, Double.NaN, Double.NaN, Double.NaN);
        }
    }

    private static final double NANOS_PER_MS = 1_000_000.0;

    private final float timestampPeriodNs;
    private final long[] slotFrameIndex = new long[FRAMES_IN_FLIGHT];
    private final int[] slotWrittenPassMask = new int[FRAMES_IN_FLIGHT];
    private final boolean[] slotActive = new boolean[FRAMES_IN_FLIGHT];
    private final long[] scratchResults = new long[QUERIES_PER_FRAME * 2];

    /**
     * Creates a timestamp profiler with the physical device's {@code limits.timestampPeriod} (ns/tick).
     *
     * @param timestampPeriodNs nanoseconds per GPU timestamp tick ({@code > 0})
     */
    public VulkanTimestampProfiler(float timestampPeriodNs) {
        if (!Float.isFinite(timestampPeriodNs) || timestampPeriodNs <= 0.0f) {
            throw new IllegalArgumentException("timestampPeriodNs must be positive and finite, got " + timestampPeriodNs);
        }
        this.timestampPeriodNs = timestampPeriodNs;
        Arrays.fill(slotFrameIndex, -1L);
    }

    /**
     * Returns the base query pool index for {@code frameIndex} in {@code [0, 108)}.
     *
     * @param frameIndex monotonic frame index ({@code >= 0})
     * @return first query index for this frame's ring slot
     */
    public static int baseQueryIndex(long frameIndex) {
        if (frameIndex < 0L) {
            throw new IllegalArgumentException("frameIndex must be >= 0, got " + frameIndex);
        }
        return (int) (frameIndex % FRAMES_IN_FLIGHT) * QUERIES_PER_FRAME;
    }

    /**
     * Returns the absolute pool index for {@code pass}'s start query on {@code frameIndex}.
     *
     * @param frameIndex monotonic frame index
     * @param pass       target pass with hardware queries
     * @return absolute query index in {@code [0, 107]}
     */
    public static int startQueryIndex(long frameIndex, Pass pass) {
        Objects.requireNonNull(pass, "pass");
        if (!pass.hasHardwareQueries()) {
            throw new IllegalArgumentException("Pass " + pass + " does not have hardware query indices");
        }
        return baseQueryIndex(frameIndex) + pass.startQueryOffset();
    }

    /**
     * Returns the absolute pool index for {@code pass}'s end query on {@code frameIndex}.
     *
     * @param frameIndex monotonic frame index
     * @param pass       target pass with hardware queries
     * @return absolute query index in {@code [0, 107]}
     */
    public static int endQueryIndex(long frameIndex, Pass pass) {
        Objects.requireNonNull(pass, "pass");
        if (!pass.hasHardwareQueries()) {
            throw new IllegalArgumentException("Pass " + pass + " does not have hardware query indices");
        }
        return baseQueryIndex(frameIndex) + pass.endQueryOffset();
    }

    /**
     * Prepares the ring slot for {@code frameIndex}. Call once at frame start before recording queries.
     *
     * @param frameIndex monotonic frame index ({@code >= 0})
     * @param active     {@code true} if VoxelC GPU rendering is active on this frame; {@code false} for {@code OFF}
     */
    public void beginFrame(long frameIndex, boolean active) {
        int slot = slotIndex(frameIndex);
        slotFrameIndex[slot] = frameIndex;
        slotWrittenPassMask[slot] = 0;
        slotActive[slot] = active;
    }

    /**
     * Records that both start and end queries for {@code pass} were emitted into the command buffer on {@code frameIndex}.
     *
     * @param frameIndex monotonic frame index
     * @param pass       measured pass
     */
    public void markPassWritten(long frameIndex, Pass pass) {
        Objects.requireNonNull(pass, "pass");
        int slot = slotIndex(frameIndex);
        if (slotFrameIndex[slot] != frameIndex || !slotActive[slot]) {
            return;
        }
        slotWrittenPassMask[slot] |= pass.bit();
    }

    /**
     * Performs non-blocking readback of {@code frameIndex - 3}'s completed query slot before resetting it
     * for {@code frameIndex}. Returns {@link Snapshot#EMPTY} when {@code frameIndex < 3}, when the slot
     * was inactive ({@code OFF}), or when queries are not yet available.
     *
     * @param currentFrameIndex current monotonic frame index ({@code >= 0})
     * @param backend           query result readback backend
     * @return immutable timing snapshot
     */
    public Snapshot readback(long currentFrameIndex, TimestampQueryBackend backend) {
        Objects.requireNonNull(backend, "backend");
        if (currentFrameIndex < FRAMES_IN_FLIGHT) {
            return Snapshot.EMPTY;
        }
        long targetFrame = currentFrameIndex - FRAMES_IN_FLIGHT;
        int slot = slotIndex(targetFrame);
        if (!slotActive[slot] || slotFrameIndex[slot] != targetFrame || slotWrittenPassMask[slot] == 0) {
            return Snapshot.EMPTY;
        }

        int firstQuery = slot * QUERIES_PER_FRAME;
        Arrays.fill(scratchResults, 0L);
        if (!backend.readQueryResults(firstQuery, QUERIES_PER_FRAME, READBACK_FLAGS, scratchResults)) {
            return Snapshot.EMPTY;
        }

        int writtenMask = slotWrittenPassMask[slot];
        int measuredMask = 0;
        double[] timings = new double[FrameTelemetryRecord.PASS_COUNT];
        Arrays.fill(timings, Double.NaN);

        double disjointSumMs = 0.0;
        boolean anyDisjointMeasured = false;

        for (Pass pass : Pass.values()) {
            if (!pass.hasHardwareQueries() || (writtenMask & pass.bit()) == 0) {
                continue;
            }
            int sIdx = pass.startQueryOffset() * 2;
            int eIdx = pass.endQueryOffset() * 2;
            long startAvail = scratchResults[sIdx + 1];
            long endAvail = scratchResults[eIdx + 1];
            if (startAvail == 0L || endAvail == 0L) {
                continue;
            }
            long startTicks = scratchResults[sIdx];
            long endTicks = scratchResults[eIdx];
            long deltaTicks = Math.max(0L, endTicks - startTicks);
            double ms = (deltaTicks * (double) timestampPeriodNs) / NANOS_PER_MS;
            timings[pass.ordinal()] = ms;
            measuredMask |= pass.bit();

            if (pass.includedInGpuTotal()) {
                disjointSumMs += ms;
                anyDisjointMeasured = true;
            }
        }

        double gpuTotalMs = anyDisjointMeasured ? disjointSumMs : Double.NaN;
        double gpuSpanMs = timings[Pass.FRAME_SPAN.ordinal()];
        double hiZBuildMs = timings[Pass.HIZ_BUILD.ordinal()];
        double unattributedMs = (Double.isFinite(gpuSpanMs) && Double.isFinite(gpuTotalMs))
                ? Math.max(0.0, gpuSpanMs - gpuTotalMs)
                : Double.NaN;

        return new Snapshot(
                targetFrame,
                measuredMask,
                timings,
                gpuTotalMs,
                gpuSpanMs,
                hiZBuildMs,
                unattributedMs
        );
    }

    /**
     * Resets all ring slot tracking state (e.g. on device reset or world unload).
     */
    public void reset() {
        Arrays.fill(slotFrameIndex, -1L);
        Arrays.fill(slotWrittenPassMask, 0);
        Arrays.fill(slotActive, false);
    }

    private static int slotIndex(long frameIndex) {
        if (frameIndex < 0L) {
            throw new IllegalArgumentException("frameIndex must be >= 0, got " + frameIndex);
        }
        return (int) (frameIndex % FRAMES_IN_FLIGHT);
    }
}
