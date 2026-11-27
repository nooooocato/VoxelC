package dev.voxelc.core.layout;

/**
 * 32-bit primitive identifier ({@code PrimId}) codec matching Spec Section 2.1.
 *
 * <p>Bit layout:
 * <ul>
 *   <li>{@code [31:30]} {@code streamType}: 0 = static voxel 8B, 1 = static general 80B,
 *       2 = dynamic general 80B, 3 = reserved</li>
 *   <li>{@code [29:16]} {@code ownerSlot}: 14-bit active section slot ({@code 0..16,383}) for streams 0 and 1</li>
 *   <li>{@code [15:0]} {@code localIndex}: 16-bit primitive index within the section ({@code 0..65,535})</li>
 *   <li>{@code [29:0]} {@code dynamicIndex}: 30-bit global index into active dynamic ring slot (stream 2)</li>
 * </ul>
 */
public final class PrimId {

    /** Stream 0: 8-byte greedy-meshed full solid opaque voxel quads. */
    public static final int STREAM_STATIC_VOXEL_8B = 0;
    /** Stream 1: 80-byte static non-full models, cutouts, and fluids. */
    public static final int STREAM_STATIC_GENERAL_80B = 1;
    /** Stream 2: 80-byte dynamic entities, block entities, hand, and particles. */
    public static final int STREAM_DYNAMIC_GENERAL_80B = 2;
    /** Reserved stream type tag (also present in {@link #EMPTY_PRIM_ID}). */
    public static final int STREAM_RESERVED = 3;

    /** Bit width of {@code ownerSlot}. */
    public static final int OWNER_SLOT_BITS = 14;
    /** Hard architectural ceiling for resident sections enforced by 14-bit {@code ownerSlot}. */
    public static final int MAX_RESIDENT_SECTIONS = 1 << OWNER_SLOT_BITS;
    /** Maximum valid 14-bit {@code ownerSlot} value ({@code 16,383}). */
    public static final int MAX_OWNER_SLOT = MAX_RESIDENT_SECTIONS - 1;
    /** Maximum valid 16-bit {@code localIndex} value ({@code 65,535}). */
    public static final int MAX_LOCAL_INDEX = 0xFFFF;
    /** Maximum valid 30-bit {@code dynamicIndex} value ({@code 1,073,741,823}). */
    public static final int MAX_DYNAMIC_INDEX = 0x3FFF_FFFF;

    /** Sky / background sentinel for standalone {@code PrimId} APIs. */
    public static final int EMPTY_PRIM_ID = 0xFFFFFFFF;

    private static final int STREAM_SHIFT = 30;
    private static final int OWNER_SLOT_SHIFT = 16;

    private PrimId() {
    }

    /**
     * Packs a Stream 0 (static 8B voxel quad) primitive identifier.
     *
     * @param ownerSlot  active section slot in {@code [0, 16_383]}
     * @param localIndex primitive index within section in {@code [0, 65_535]}
     * @return packed 32-bit {@code PrimId}
     */
    public static int packStaticVoxel(int ownerSlot, int localIndex) {
        return packStatic(STREAM_STATIC_VOXEL_8B, ownerSlot, localIndex);
    }

    /**
     * Packs a Stream 1 (static 80B general quad) primitive identifier.
     *
     * @param ownerSlot  active section slot in {@code [0, 16_383]}
     * @param localIndex primitive index within section in {@code [0, 65_535]}
     * @return packed 32-bit {@code PrimId}
     */
    public static int packStaticGeneral(int ownerSlot, int localIndex) {
        return packStatic(STREAM_STATIC_GENERAL_80B, ownerSlot, localIndex);
    }

    /**
     * Packs a static primitive identifier (Stream 0 or Stream 1).
     *
     * @param streamType {@link #STREAM_STATIC_VOXEL_8B} or {@link #STREAM_STATIC_GENERAL_80B}
     * @param ownerSlot  active section slot in {@code [0, 16_383]}
     * @param localIndex primitive index within section in {@code [0, 65_535]}
     * @return packed 32-bit {@code PrimId}
     */
    public static int packStatic(int streamType, int ownerSlot, int localIndex) {
        if (streamType != STREAM_STATIC_VOXEL_8B && streamType != STREAM_STATIC_GENERAL_80B) {
            throw new IllegalArgumentException("Static streamType must be 0 or 1, got " + streamType);
        }
        LayoutBuffers.requireRange("ownerSlot", ownerSlot, 0, MAX_OWNER_SLOT);
        LayoutBuffers.requireRange("localIndex", localIndex, 0, MAX_LOCAL_INDEX);
        return (streamType << STREAM_SHIFT) | (ownerSlot << OWNER_SLOT_SHIFT) | localIndex;
    }

    /**
     * Packs a Stream 2 (dynamic 80B general quad) primitive identifier.
     *
     * @param dynamicIndex global index in {@code [0, 1_073_741_823]}
     * @return packed 32-bit {@code PrimId}
     */
    public static int packDynamic(int dynamicIndex) {
        LayoutBuffers.requireRange("dynamicIndex", dynamicIndex, 0, MAX_DYNAMIC_INDEX);
        return (STREAM_DYNAMIC_GENERAL_80B << STREAM_SHIFT) | dynamicIndex;
    }

    /**
     * Extracts the 2-bit stream type from bits {@code [31:30]}.
     *
     * @param primId packed 32-bit {@code PrimId}
     * @return stream type in {@code [0, 3]}
     */
    public static int streamType(int primId) {
        return (primId >>> STREAM_SHIFT) & 0x3;
    }

    /**
     * Extracts the 14-bit section owner slot from bits {@code [29:16]}.
     *
     * @param primId packed 32-bit {@code PrimId}
     * @return owner slot in {@code [0, 16_383]}
     */
    public static int ownerSlot(int primId) {
        return (primId >>> OWNER_SLOT_SHIFT) & MAX_OWNER_SLOT;
    }

    /**
     * Extracts the 16-bit section-local primitive index from bits {@code [15:0]}.
     *
     * @param primId packed 32-bit {@code PrimId}
     * @return local index in {@code [0, 65_535]}
     */
    public static int localIndex(int primId) {
        return primId & MAX_LOCAL_INDEX;
    }

    /**
     * Extracts the 30-bit dynamic primitive index from bits {@code [29:0]}.
     *
     * @param primId packed 32-bit {@code PrimId}
     * @return dynamic index in {@code [0, 1_073_741_823]}
     */
    public static int dynamicIndex(int primId) {
        return primId & MAX_DYNAMIC_INDEX;
    }

    /**
     * Returns {@code true} if {@code primId} equals {@link #EMPTY_PRIM_ID}.
     *
     * @param primId packed 32-bit {@code PrimId}
     * @return {@code true} when empty
     */
    public static boolean isEmpty(int primId) {
        return primId == EMPTY_PRIM_ID;
    }

    /**
     * Returns {@code true} if {@code primId} belongs to Stream 2 (dynamic general quads).
     *
     * @param primId packed 32-bit {@code PrimId}
     * @return {@code true} when dynamic
     */
    public static boolean isDynamic(int primId) {
        return streamType(primId) == STREAM_DYNAMIC_GENERAL_80B;
    }
}
