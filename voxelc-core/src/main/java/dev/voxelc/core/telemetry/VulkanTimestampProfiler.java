package dev.voxelc.core.telemetry;

import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.GpuPassId;
import java.util.Arrays;
import java.util.Objects;
import org.lwjgl.vulkan.VK10;

/**
 * Triple-buffered Vulkan GPU timestamp profiler ({@code 3 frames x 38 queries = 114 queries})
 * driven directly from {@link GpuPassId}, tracking {@code measuredPassesMask} and excluding nested
 * {@link GpuPassId#HIZ_BUILD}, enclosing {@link GpuPassId#FRAME_SPAN}, and post-span {@link
 * GpuPassId#HAND_SUBFRAME} from {@code gpuTotalMs} (Spec Sections 3.3 &amp; 5.3).
 */
public final class VulkanTimestampProfiler {

    /** Number of buffered frame slots in the query ring. */
    public static final int FRAMES_IN_FLIGHT = 3;

    private static final int[] START_QUERY_OFFSETS;
    private static final int[] END_QUERY_OFFSETS;

    /** Number of timestamp queries per frame slot (dynamically derived from {@link GpuPassId}). */
    public static final int QUERIES_PER_FRAME;

    /** Total queries allocated in the Vulkan {@code VkQueryPool}. */
    public static final int TOTAL_QUERIES;

    /** Non-blocking 64-bit readback flags required by Spec Section 3.3. */
    public static final int READBACK_FLAGS =
            VK10.VK_QUERY_RESULT_64_BIT | VK10.VK_QUERY_RESULT_WITH_AVAILABILITY_BIT;

    static {
        GpuPassId[] passes = GpuPassId.values();
        START_QUERY_OFFSETS = new int[passes.length];
        END_QUERY_OFFSETS = new int[passes.length];
        int nextOffset = 0;
        for (GpuPassId pass : passes) {
            if (pass.hasHardwareQueries()) {
                START_QUERY_OFFSETS[pass.ordinal()] = nextOffset++;
                END_QUERY_OFFSETS[pass.ordinal()] = nextOffset++;
            } else {
                START_QUERY_OFFSETS[pass.ordinal()] = -1;
                END_QUERY_OFFSETS[pass.ordinal()] = -1;
            }
        }
        QUERIES_PER_FRAME = nextOffset;
        TOTAL_QUERIES = FRAMES_IN_FLIGHT * QUERIES_PER_FRAME;
    }

    /** Backend abstraction over {@code vkGetQueryPoolResults} for GPU-free unit testing. */
    @FunctionalInterface
    public interface TimestampQueryBackend {
        boolean readQueryResults(
                int firstQuery, int queryCount, int flags, long[] outValuesAndAvailability);
    }

    /**
     * Immutable readback snapshot for one completed frame slot.
     *
     * @param readbackFrameIndex monotonic frame index whose GPU timestamps were read back ({@code
     *     -1L} when empty)
     * @param measuredPassesMask bitmask of {@link GpuPassId#bit()} values with available start/end
     *     timestamps
     * @param passTimingsMs per-pass durations in milliseconds indexed by {@link
     *     GpuPassId#ordinal()} ({@code NaN} if unmeasured)
     * @param gpuTotalMs sum of disjoint GPU pass timings in milliseconds ({@code NaN} if none
     *     measured)
     * @param gpuSpanMs total World {@link GpuPassId#FRAME_SPAN} duration in milliseconds ({@code
     *     NaN} if unmeasured)
     * @param hiZBuildMs nested {@link GpuPassId#HIZ_BUILD} duration in milliseconds ({@code NaN} if
     *     unmeasured)
     * @param unattributedGpuMs non-negative difference {@code max(0, gpuSpanMs - gpuTotalMs)}
     *     ({@code NaN} if unavailable)
     */
    public record Snapshot(
            long readbackFrameIndex,
            int measuredPassesMask,
            double[] passTimingsMs,
            double gpuTotalMs,
            double gpuSpanMs,
            double hiZBuildMs,
            double unattributedGpuMs) {
        /**
         * Empty snapshot returned before {@code frameIndex >= 3} or when no queries are available.
         */
        public static final Snapshot EMPTY = createEmpty(-1L);

        public Snapshot {
            Objects.requireNonNull(passTimingsMs, "passTimingsMs");
            if (passTimingsMs.length != FrameTelemetryRecord.PASS_COUNT) {
                throw new IllegalArgumentException(
                        "passTimingsMs must have length " + FrameTelemetryRecord.PASS_COUNT);
            }
            passTimingsMs = passTimingsMs.clone();
        }

        @Override
        public double[] passTimingsMs() {
            return passTimingsMs.clone();
        }

        /** Returns whether {@code pass} was measured in this snapshot. */
        public boolean isMeasured(GpuPassId pass) {
            Objects.requireNonNull(pass, "pass");
            return (measuredPassesMask & pass.bit()) != 0;
        }

        /**
         * Returns the timing in milliseconds for {@code pass}, or {@code Double.NaN} if unmeasured.
         */
        public double timingMs(GpuPassId pass) {
            Objects.requireNonNull(pass, "pass");
            return passTimingsMs[pass.ordinal()];
        }

        private static Snapshot createEmpty(long frameIndex) {
            double[] nanTimings = new double[FrameTelemetryRecord.PASS_COUNT];
            Arrays.fill(nanTimings, Double.NaN);
            return new Snapshot(
                    frameIndex, 0, nanTimings, Double.NaN, Double.NaN, Double.NaN, Double.NaN);
        }
    }

    private static final double NANOS_PER_MS = 1_000_000.0;
    private static final GpuPassId[] ALL_PASSES = GpuPassId.values();

    private final float timestampPeriodNs;
    private final long[] slotFrameIndex = new long[FRAMES_IN_FLIGHT];
    private final int[] slotWrittenPassMask = new int[FRAMES_IN_FLIGHT];
    private final boolean[] slotActive = new boolean[FRAMES_IN_FLIGHT];
    private final long[] scratchResults = new long[QUERIES_PER_FRAME * 2];
    private final double[] scratchTimings = new double[FrameTelemetryRecord.PASS_COUNT];

    /**
     * Creates a timestamp profiler with the physical device's {@code limits.timestampPeriod}
     * (ns/tick).
     */
    public VulkanTimestampProfiler(float timestampPeriodNs) {
        if (!Float.isFinite(timestampPeriodNs) || timestampPeriodNs <= 0.0f) {
            throw new IllegalArgumentException(
                    "timestampPeriodNs must be positive and finite, got " + timestampPeriodNs);
        }
        this.timestampPeriodNs = timestampPeriodNs;
        Arrays.fill(slotFrameIndex, -1L);
    }

    /** Returns the per-frame start query offset for {@code pass}, or {@code -1} if unassigned. */
    public static int startQueryOffset(GpuPassId pass) {
        Objects.requireNonNull(pass, "pass");
        return START_QUERY_OFFSETS[pass.ordinal()];
    }

    /** Returns the per-frame end query offset for {@code pass}, or {@code -1} if unassigned. */
    public static int endQueryOffset(GpuPassId pass) {
        Objects.requireNonNull(pass, "pass");
        return END_QUERY_OFFSETS[pass.ordinal()];
    }

    /** Returns the base query pool index for {@code frameIndex} in {@code [0, TOTAL_QUERIES)}. */
    public static int baseQueryIndex(long frameIndex) {
        if (frameIndex < 0L) {
            throw new IllegalArgumentException("frameIndex must be >= 0, got " + frameIndex);
        }
        return (int) (frameIndex % FRAMES_IN_FLIGHT) * QUERIES_PER_FRAME;
    }

    /** Returns the absolute pool index for {@code pass}'s start query on {@code frameIndex}. */
    public static int startQueryIndex(long frameIndex, GpuPassId pass) {
        Objects.requireNonNull(pass, "pass");
        if (!pass.hasHardwareQueries()) {
            throw new IllegalArgumentException(
                    "Pass " + pass + " does not have hardware query indices");
        }
        return baseQueryIndex(frameIndex) + START_QUERY_OFFSETS[pass.ordinal()];
    }

    /** Returns the absolute pool index for {@code pass}'s end query on {@code frameIndex}. */
    public static int endQueryIndex(long frameIndex, GpuPassId pass) {
        Objects.requireNonNull(pass, "pass");
        if (!pass.hasHardwareQueries()) {
            throw new IllegalArgumentException(
                    "Pass " + pass + " does not have hardware query indices");
        }
        return baseQueryIndex(frameIndex) + END_QUERY_OFFSETS[pass.ordinal()];
    }

    /**
     * Prepares the ring slot for {@code frameIndex}. Call once at frame start before recording
     * queries.
     */
    public void beginFrame(long frameIndex, boolean active) {
        int slot = slotIndex(frameIndex);
        slotFrameIndex[slot] = frameIndex;
        slotWrittenPassMask[slot] = 0;
        slotActive[slot] = active;
    }

    /**
     * Records that both start and end queries for {@code pass} were emitted into the command
     * buffer.
     */
    public void markPassWritten(long frameIndex, GpuPassId pass) {
        Objects.requireNonNull(pass, "pass");
        int slot = slotIndex(frameIndex);
        if (slotFrameIndex[slot] != frameIndex || !slotActive[slot]) {
            return;
        }
        slotWrittenPassMask[slot] |= pass.bit();
    }

    /** Performs non-blocking readback of {@code frameIndex - 3}'s completed query slot. */
    public Snapshot readback(long currentFrameIndex, TimestampQueryBackend backend) {
        Objects.requireNonNull(backend, "backend");
        if (currentFrameIndex < FRAMES_IN_FLIGHT) {
            return Snapshot.EMPTY;
        }
        long targetFrame = currentFrameIndex - FRAMES_IN_FLIGHT;
        int slot = slotIndex(targetFrame);
        if (!slotActive[slot]
                || slotFrameIndex[slot] != targetFrame
                || slotWrittenPassMask[slot] == 0) {
            return Snapshot.EMPTY;
        }

        int firstQuery = slot * QUERIES_PER_FRAME;
        Arrays.fill(scratchResults, 0L);
        if (!backend.readQueryResults(
                firstQuery, QUERIES_PER_FRAME, READBACK_FLAGS, scratchResults)) {
            return Snapshot.EMPTY;
        }

        int writtenMask = slotWrittenPassMask[slot];
        int measuredMask = 0;
        double[] timings = scratchTimings;
        Arrays.fill(timings, Double.NaN);

        double disjointSumMs = 0.0;
        boolean anyDisjointMeasured = false;

        for (GpuPassId pass : ALL_PASSES) {
            if (!pass.hasHardwareQueries() || (writtenMask & pass.bit()) == 0) {
                continue;
            }
            int sIdx = START_QUERY_OFFSETS[pass.ordinal()] * 2;
            int eIdx = END_QUERY_OFFSETS[pass.ordinal()] * 2;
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
        double gpuSpanMs = timings[GpuPassId.FRAME_SPAN.ordinal()];
        double hiZBuildMs = timings[GpuPassId.HIZ_BUILD.ordinal()];
        double unattributedMs =
                (Double.isFinite(gpuSpanMs) && Double.isFinite(gpuTotalMs))
                        ? Math.max(0.0, gpuSpanMs - gpuTotalMs)
                        : Double.NaN;

        return new Snapshot(
                targetFrame,
                measuredMask,
                timings,
                gpuTotalMs,
                gpuSpanMs,
                hiZBuildMs,
                unattributedMs);
    }

    /** Resets all ring slot tracking state (e.g. on device reset or world unload). */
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
