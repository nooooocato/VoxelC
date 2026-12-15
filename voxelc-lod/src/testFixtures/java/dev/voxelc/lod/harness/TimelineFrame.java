package dev.voxelc.lod.harness;

import java.util.Arrays;

/**
 * Immutable single-frame stressor input emitted by {@link ResidencyTimelineGenerator} for
 * headless 10,000-frame {@link ResidencyFuzzOracle} verification.
 *
 * @param frameIndex             monotonic simulation frame index ({@code >= 0})
 * @param worldEpoch             active dimension/world epoch ({@code >= 0})
 * @param dimensionSwitch        {@code true} on the first frame of a new {@code worldEpoch}
 * @param camX                   camera world X coordinate in meters
 * @param camY                   camera world Y coordinate in meters
 * @param camZ                   camera world Z coordinate in meters
 * @param yawDeg                 camera horizontal yaw in degrees
 * @param pitchDeg               camera vertical pitch in degrees
 * @param renderDistanceChunks   live Vanilla render distance in chunks ({@code 2..32})
 * @param arrivedL0Sections      55-bit {@code PackedNodeKey} array of newly arrived {@code L0} sections
 * @param unloadedL0Sections     55-bit {@code PackedNodeKey} array of unloaded {@code L0} sections
 * @param demolishedEmptyColumns packed {@code (cx, cz)} column keys mined to {@code EMPTY_RESIDENT}
 * @param requiredHorizonColumns packed {@code (cx, cz)} column keys that MUST be covered this frame
 * @param forcedCapacityBurst    {@code true} when arena admission must survive a transient capacity burst
 */
public record TimelineFrame(
        long frameIndex,
        long worldEpoch,
        boolean dimensionSwitch,
        double camX,
        double camY,
        double camZ,
        float yawDeg,
        float pitchDeg,
        int renderDistanceChunks,
        long[] arrivedL0Sections,
        long[] unloadedL0Sections,
        long[] demolishedEmptyColumns,
        long[] requiredHorizonColumns,
        boolean forcedCapacityBurst
) {
    private static final long[] EMPTY_LONGS = new long[0];

    public TimelineFrame {
        arrivedL0Sections = copyOrEmpty(arrivedL0Sections);
        unloadedL0Sections = copyOrEmpty(unloadedL0Sections);
        demolishedEmptyColumns = copyOrEmpty(demolishedEmptyColumns);
        requiredHorizonColumns = copyOrEmpty(requiredHorizonColumns);
    }

    /** Packs chunk column coordinates {@code (cx, cz)} into a signed 64-bit column key. */
    public static long packColumnKey(int cx, int cz) {
        return (((long) cx) << 32) | (cz & 0xFFFF_FFFFL);
    }

    /** Unpacks chunk X coordinate from a {@link #packColumnKey(int, int)} value. */
    public static int unpackColumnX(long columnKey) {
        return (int) (columnKey >> 32);
    }

    /** Unpacks chunk Z coordinate from a {@link #packColumnKey(int, int)} value. */
    public static int unpackColumnZ(long columnKey) {
        return (int) columnKey;
    }

    private static long[] copyOrEmpty(long[] src) {
        return (src == null || src.length == 0) ? EMPTY_LONGS : Arrays.copyOf(src, src.length);
    }
}
