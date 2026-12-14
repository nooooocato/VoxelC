package dev.voxelc.core.lod;

/**
 * Lightweight {@code 16 m} chunk-section horizon summary emitted by
 * {@link CanonicalColumnSectionCarrier} during single-pass {@code LOD 1} extraction without
 * duplicate chunk scans (Track {@code U3.1} {@code FR-1.2} hook for deferred {@code Track U3.5}).
 */
public record HorizonColumnSample(
        long sectionKey,
        byte octantFullOpaque8,
        short visibilityMask,
        byte uniformLight,
        short minBlockY,
        short maxBlockY,
        boolean hasGeometry,
        boolean tombstone
) {

    /** Optional hook notified per {@code 16 m} section extracted by {@link CanonicalColumnSectionCarrier}. */
    @FunctionalInterface
    public interface Consumer {
        void accept(HorizonColumnSample sample);
    }
}
