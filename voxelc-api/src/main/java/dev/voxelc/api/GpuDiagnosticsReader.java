package dev.voxelc.api;

import java.lang.foreign.MemorySegment;

/**
 * SPI reader using Java 25 Foreign Function &amp; Memory ({@link MemorySegment}) to read native GPU
 * diagnostic counter and timestamp readback buffers without intermediate heap {@code byte[]}
 * copies.
 */
public interface GpuDiagnosticsReader {

    /** Number of 32-bit diagnostic counters in the {@code GpuDiagnosticCounters} SSBO. */
    int DIAGNOSTIC_COUNTER_COUNT = 20;

    /** Byte size of the {@code GpuDiagnosticCounters} SSBO ({@code 20 * 4 = 80} bytes). */
    long DIAGNOSTIC_BUFFER_BYTES = (long) DIAGNOSTIC_COUNTER_COUNT * Integer.BYTES;

    /** Zero-allocation no-op reader used when no {@code voxelc-agent} is attached. */
    GpuDiagnosticsReader NO_OP =
            new GpuDiagnosticsReader() {
                @Override
                public boolean isAvailable() {
                    return false;
                }

                @Override
                public int readCounter(MemorySegment segment, int counterIndex) {
                    return 0;
                }

                @Override
                public int readAllCounters(MemorySegment segment, int[] destination) {
                    return 0;
                }

                @Override
                public long readTimestamp(MemorySegment segment, int queryIndex) {
                    return 0L;
                }
            };

    /**
     * Returns whether native FFM diagnostic buffer reading is active.
     *
     * @return {@code true} when backed by an active reader
     */
    boolean isAvailable();

    /**
     * Reads a single 32-bit little-endian diagnostic counter from a mapped native buffer.
     *
     * @param segment mapped native diagnostic counter buffer
     * @param counterIndex counter index in {@code [0, 19]}
     * @return raw 32-bit counter value
     */
    int readCounter(MemorySegment segment, int counterIndex);

    /**
     * Bulk-reads diagnostic counters directly from a mapped native buffer into {@code destination}.
     *
     * @param segment mapped native diagnostic counter buffer
     * @param destination caller-owned destination array
     * @return number of counters written into {@code destination}
     */
    int readAllCounters(MemorySegment segment, int[] destination);

    /**
     * Reads a 64-bit little-endian GPU timestamp query result from a mapped native buffer.
     *
     * @param segment mapped native timestamp query buffer
     * @param queryIndex query slot index
     * @return raw 64-bit timestamp tick value
     */
    long readTimestamp(MemorySegment segment, int queryIndex);
}
