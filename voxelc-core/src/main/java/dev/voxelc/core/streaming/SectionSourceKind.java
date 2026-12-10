package dev.voxelc.core.streaming;

/**
 * Authoritative origin/provenance of a section's residency and geometry payload.
 *
 * <p>Replaces sentinel {@code compileStartNanos == 0L / -1L} overloading across
 * scheduling, worker packing, upload arbitration, and GPU arena eviction.
 */
public enum SectionSourceKind {
    /** No source assigned or unloaded slot. */
    NONE((byte) 0),
    /** Live Minecraft chunk data extracted at {@code LOD 0} (highest authority). */
    LIVE_WORLD((byte) 1),
    /** Disk/RAM cached {@code .vclod} horizon proxy ({@code LOD >= 1}). */
    VCLOD_CACHE((byte) 2),
    /** Confirmed all-air tombstone requiring zero GPU allocation. */
    EMPTY_TOMBSTONE((byte) 3);

    private final byte code;

    SectionSourceKind(byte code) {
        this.code = code;
    }

    /** Compact primitive byte representation for SoA tables and binary payloads. */
    public byte code() {
        return code;
    }

    /** Decodes a compact {@link #code()} byte back into {@link SectionSourceKind}. */
    public static SectionSourceKind fromCode(byte code) {
        return switch (code) {
            case 1 -> LIVE_WORLD;
            case 2 -> VCLOD_CACHE;
            case 3 -> EMPTY_TOMBSTONE;
            default -> NONE;
        };
    }
}
