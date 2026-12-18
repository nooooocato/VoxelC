package dev.voxelc.debug.core.watch;

/**
 * Immutable per-frame engine and LOD telemetry snapshot paired with each GPU slot in
 * {@link BlackBoxFlightRecorder}.
 */
public record BlackBoxFrameMeta(
        long frameIndex,
        long elapsedMs,
        long worldEpoch,
        double camX,
        double camY,
        double camZ,
        float yawDeg,
        float pitchDeg,
        int residentSections,
        int l0Approx,
        int l1_2m,
        int l1_1m,
        int l2,
        int l3,
        int l4,
        int dormantNodes,
        int quarantineNodes,
        int cutSetUploads,
        int cutSetHides,
        int cutSetUnhides,
        int cutSetRetires,
        long vclodDiskWrites,
        int vclodDirtyRegions,
        boolean asyncLoadsPending,
        long dataRevision,
        int l0LiveCols,
        int uploadFailedCount,
        boolean arenaPaused
) {
    /** Camera chunk X coordinate {@code floor(camX / 16)}. */
    public int camChunkX() {
        return Math.floorDiv((int) Math.floor(camX), 16);
    }

    /** Camera chunk Z coordinate {@code floor(camZ / 16)}. */
    public int camChunkZ() {
        return Math.floorDiv((int) Math.floor(camZ), 16);
    }

    /** Total active horizon LOD 1..4 nodes in the cut-set cache. */
    public int horizonActiveTotal() {
        return l1_2m + l1_1m + l2 + l3 + l4;
    }
}
