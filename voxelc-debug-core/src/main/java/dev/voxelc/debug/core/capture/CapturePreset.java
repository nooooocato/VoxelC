package dev.voxelc.debug.core.capture;

/** Cold-path frame capture detail preset matching FR-4. */
public enum CapturePreset {
    /**
     * Phase 1 &amp; Phase 2 counters, indirect args, tile counts, and final color/depth summary.
     */
    SUMMARY,
    /**
     * {@link #SUMMARY} plus all 5 pre-composite stage color/depth images, VisBuffer64, and Hi-Z
     * pyramid mips.
     */
    STAGE_STRIP,
    /**
     * Targeted numerical slice readback of a single {@code (passId, EngineGraphResource,
     * byteOffset, byteLength)}.
     */
    RAW_SLICE,
    /**
     * Pure zero-copy hardware timestamp profiling (no staging image/buffer copies or readback
     * barriers).
     */
    PROFILE_ONLY
}
