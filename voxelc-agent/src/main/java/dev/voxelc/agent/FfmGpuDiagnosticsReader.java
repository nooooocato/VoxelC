package dev.voxelc.agent;

import dev.voxelc.api.GpuDiagnosticsReader;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.Objects;

/**
 * JDK 25 Foreign Function &amp; Memory ({@link MemorySegment}) implementation of {@link
 * GpuDiagnosticsReader} reading little-endian 80-byte {@code GpuDiagnosticCounters} and 64-bit GPU
 * timestamp buffers without intermediate heap {@code byte[]} copies.
 */
public final class FfmGpuDiagnosticsReader implements GpuDiagnosticsReader {

    /** Unset sentinel written by {@code clear.slang} to counters {@code [15]} and {@code [16]}. */
    public static final int UNSET_SENTINEL = 0xFFFFFFFF;

    private static final ValueLayout.OfInt LE_INT =
            ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfLong LE_LONG =
            ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    @Override
    public boolean isAvailable() {
        return true;
    }

    @Override
    public int readCounter(MemorySegment segment, int counterIndex) {
        Objects.requireNonNull(segment, "segment");
        if (counterIndex < 0 || counterIndex >= DIAGNOSTIC_COUNTER_COUNT) {
            throw new IllegalArgumentException(
                    "counterIndex must be in [0, "
                            + (DIAGNOSTIC_COUNTER_COUNT - 1)
                            + "], got "
                            + counterIndex);
        }
        long byteOffset = (long) counterIndex * Integer.BYTES;
        if (segment.byteSize() < byteOffset + Integer.BYTES) {
            throw new IllegalArgumentException(
                    "MemorySegment too small for counter "
                            + counterIndex
                            + ": "
                            + segment.byteSize());
        }
        return segment.get(LE_INT, byteOffset);
    }

    @Override
    public int readAllCounters(MemorySegment segment, int[] destination) {
        Objects.requireNonNull(segment, "segment");
        Objects.requireNonNull(destination, "destination");
        int count = Math.min(destination.length, DIAGNOSTIC_COUNTER_COUNT);
        long requiredBytes = (long) count * Integer.BYTES;
        if (segment.byteSize() < requiredBytes) {
            throw new IllegalArgumentException(
                    "MemorySegment too small for " + count + " counters: " + segment.byteSize());
        }
        for (int i = 0; i < count; i++) {
            destination[i] = segment.get(LE_INT, (long) i * Integer.BYTES);
        }
        return count;
    }

    @Override
    public long readTimestamp(MemorySegment segment, int queryIndex) {
        Objects.requireNonNull(segment, "segment");
        if (queryIndex < 0) {
            throw new IllegalArgumentException("queryIndex must be >= 0, got " + queryIndex);
        }
        long byteOffset = (long) queryIndex * Long.BYTES;
        if (segment.byteSize() < byteOffset + Long.BYTES) {
            throw new IllegalArgumentException(
                    "MemorySegment too small for timestamp "
                            + queryIndex
                            + ": "
                            + segment.byteSize());
        }
        return segment.get(LE_LONG, byteOffset);
    }

    /**
     * Returns whether a raw counter value equals {@link #UNSET_SENTINEL} ({@code 0xFFFFFFFF}).
     *
     * @param rawCounter raw 32-bit counter word
     * @return {@code true} if unset
     */
    public static boolean isSentinelUnset(int rawCounter) {
        return rawCounter == UNSET_SENTINEL;
    }

    /**
     * Decodes counter {@code [15]} ({@code minActiveTileQuads}), mapping {@code 0xFFFFFFFF} to
     * {@code 0}.
     *
     * @param rawCounter raw counter {@code [15]} value
     * @return decoded minimum active tile quad count
     */
    public static int decodeMinActiveTileQuads(int rawCounter) {
        return rawCounter == UNSET_SENTINEL ? 0 : rawCounter;
    }

    /**
     * Decodes counter {@code [16]} ({@code heaviestTileId}), mapping {@code 0xFFFFFFFF} to {@code
     * -1} while preserving valid tile {@code 0}.
     *
     * @param rawCounter raw counter {@code [16]} value
     * @return decoded tile id, or {@code -1} if unset
     */
    public static int decodeHeaviestTileId(int rawCounter) {
        return rawCounter == UNSET_SENTINEL ? -1 : rawCounter;
    }
}
