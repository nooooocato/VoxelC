package dev.voxelc.core.layout;

import dev.voxelc.schema.layout.LayoutBuffers;

/**
 * 40-bit primitive payload ({@code VisPayload40}) and legacy 32-bit helper codec matching Stage 1
 * {@code VisBuffer64} ABI ({@code [DEC-20261207-02]}).
 *
 * <p>40-bit {@code VisPayload} layout ({@code [39:0]} inside {@link VisBuffer64}):
 *
 * <ul>
 *   <li>{@code [39:38]} {@code streamType}: 0 = static voxel 8B, 1 = static general 80B, 2 =
 *       dynamic general 80B, 3 = reserved
 *   <li>{@code [37:16]} {@code ownerSlot}: 22-bit ABI section slot ({@code 0..4,194,303}) for
 *       streams 0 and 1
 *   <li>{@code [15:0]} {@code localIndex}: 16-bit primitive index within the section ({@code
 *       0..65,535})
 *   <li>{@code [37:0]} {@code dynamicIndex}: dynamic primitive index into active dynamic ring slot
 *       (stream 2; GPU passes use the low 32 bits {@code lo32})
 * </ul>
 *
 * <p>Runtime resident-section capacity ({@link #MAX_RESIDENT_SECTIONS} = {@code 16,384} in Stage 1)
 * is intentionally decoupled from the 22-bit ABI ceiling ({@link #ABI_MAX_OWNER_SLOTS} = {@code
 * 4,194,304}) so host/GPU runtime allocations never blow up VRAM or Java heap.
 */
public final class PrimId {

    /** Stream 0: 8-byte greedy-meshed full solid opaque voxel quads. */
    public static final int STREAM_STATIC_VOXEL_8B = 0;

    /** Stream 1: 80-byte static non-full models, cutouts, and fluids. */
    public static final int STREAM_STATIC_GENERAL_80B = 1;

    /** Stream 2: 80-byte dynamic entities, block entities, hand, and particles. */
    public static final int STREAM_DYNAMIC_GENERAL_80B = 2;

    /** Reserved stream type tag (also present in {@link #EMPTY_VIS_PAYLOAD_40}). */
    public static final int STREAM_RESERVED = 3;

    /** Bit width of ABI {@code ownerSlot} inside 40-bit {@code VisPayload}. */
    public static final int OWNER_SLOT_BITS = 22;

    /** Hard 22-bit ABI ceiling for {@code ownerSlot} encoding ({@code 4,194,304}). */
    public static final int ABI_MAX_OWNER_SLOTS = 1 << OWNER_SLOT_BITS;

    /** Maximum valid 22-bit ABI {@code ownerSlot} value ({@code 4,194,303}). */
    public static final int ABI_MAX_OWNER_SLOT = ABI_MAX_OWNER_SLOTS - 1;

    /**
     * Stage-1 default runtime ceiling for resident sections ({@code 16,384}), decoupled from ABI
     * width.
     */
    public static final int DEFAULT_RUNTIME_MAX_RESIDENT_SECTIONS = 16_384;

    /** Stage-1 runtime ceiling for resident sections ({@code 16,384}). */
    public static final int MAX_RESIDENT_SECTIONS = DEFAULT_RUNTIME_MAX_RESIDENT_SECTIONS;

    /**
     * Arena V3 Clipmap runtime ceiling for resident sections ({@code 262,144}, well within 22-bit
     * ABI).
     */
    public static final int MAX_CLIPMAP_RESIDENT_SECTIONS = 262_144;

    /**
     * Maximum valid 14-bit runtime {@code ownerSlot} value for legacy 32-bit {@code PrimId} helpers
     * ({@code 16,383}).
     */
    public static final int MAX_OWNER_SLOT = MAX_RESIDENT_SECTIONS - 1;

    /** Maximum valid 16-bit {@code localIndex} value ({@code 65,535}). */
    public static final int MAX_LOCAL_INDEX = 0xFFFF;

    /** Maximum valid 30-bit legacy {@code dynamicIndex} value ({@code 1,073,741,823}). */
    public static final int MAX_DYNAMIC_INDEX = 0x3FFF_FFFF;

    /** Sky / background sentinel for 40-bit {@code VisPayload} APIs ({@code 0xFF_FFFF_FFFFL}). */
    public static final long EMPTY_VIS_PAYLOAD_40 = 0xFF_FFFF_FFFFL;

    /** High 8 bits of {@link #EMPTY_VIS_PAYLOAD_40} ({@code 0xFF}). */
    public static final int EMPTY_PAYLOAD_HI8 = 0xFF;

    /** Sky / background sentinel for 32-bit {@code quadIdx} / low-word APIs. */
    public static final int EMPTY_PRIM_ID = 0xFFFFFFFF;

    private static final int STREAM_SHIFT_40 = 38;
    private static final int OWNER_SLOT_SHIFT = 16;
    private static final long PAYLOAD_40_MASK = 0xFF_FFFF_FFFFL;
    private static final long OWNER_SLOT_40_MASK = ABI_MAX_OWNER_SLOT;

    private static final int LEGACY_STREAM_SHIFT = 30;

    private PrimId() {}

    // -------------------------------------------------------------------------
    // 40-bit VisPayload API (Stage 1+ authoritative contract)
    // -------------------------------------------------------------------------

    /**
     * Packs a 40-bit Stream 0 (static 8B voxel quad) payload.
     *
     * @param ownerSlot section owner slot in {@code [0, 4_194_303]}
     * @param localIndex primitive index within section in {@code [0, 65_535]}
     * @return packed 40-bit payload in low 40 bits of {@code long}
     */
    public static long packStaticVoxel40(int ownerSlot, int localIndex) {
        return packStatic40(STREAM_STATIC_VOXEL_8B, ownerSlot, localIndex);
    }

    /**
     * Packs a 40-bit Stream 1 (static 80B general quad) payload.
     *
     * @param ownerSlot section owner slot in {@code [0, 4_194_303]}
     * @param localIndex primitive index within section in {@code [0, 65_535]}
     * @return packed 40-bit payload in low 40 bits of {@code long}
     */
    public static long packStaticGeneral40(int ownerSlot, int localIndex) {
        return packStatic40(STREAM_STATIC_GENERAL_80B, ownerSlot, localIndex);
    }

    /**
     * Packs a 40-bit static payload (Stream 0 or Stream 1).
     *
     * @param streamType {@link #STREAM_STATIC_VOXEL_8B} or {@link #STREAM_STATIC_GENERAL_80B}
     * @param ownerSlot section owner slot in {@code [0, 4_194_303]}
     * @param localIndex primitive index within section in {@code [0, 65_535]}
     * @return packed 40-bit payload in low 40 bits of {@code long}
     */
    public static long packStatic40(int streamType, int ownerSlot, int localIndex) {
        if (streamType != STREAM_STATIC_VOXEL_8B && streamType != STREAM_STATIC_GENERAL_80B) {
            throw new IllegalArgumentException(
                    "Static streamType must be 0 or 1, got " + streamType);
        }
        LayoutBuffers.requireRange("ownerSlot", ownerSlot, 0, ABI_MAX_OWNER_SLOT);
        LayoutBuffers.requireRange("localIndex", localIndex, 0, MAX_LOCAL_INDEX);
        return ((long) streamType << STREAM_SHIFT_40)
                | ((long) ownerSlot << OWNER_SLOT_SHIFT)
                | Integer.toUnsignedLong(localIndex);
    }

    /**
     * Packs a 40-bit Stream 2 (dynamic 80B general quad) payload.
     *
     * @param dynamicIndex non-negative global dynamic index
     * @return packed 40-bit payload in low 40 bits of {@code long}
     */
    public static long packDynamic40(int dynamicIndex) {
        if (dynamicIndex < 0) {
            throw new IllegalArgumentException("dynamicIndex must be >= 0, got " + dynamicIndex);
        }
        return ((long) STREAM_DYNAMIC_GENERAL_80B << STREAM_SHIFT_40)
                | Integer.toUnsignedLong(dynamicIndex);
    }

    /** Reconstructs a 40-bit payload from split {@code (lo32, hi8)} words. */
    public static long fromLo32Hi8(int lo32, int hi8) {
        return (Integer.toUnsignedLong(hi8 & 0xFF) << 32) | Integer.toUnsignedLong(lo32);
    }

    /** Returns the low 32 bits {@code [31:0]} of a 40-bit payload. */
    public static int payloadLo32(long payload40) {
        return (int) payload40;
    }

    /** Returns the high 8 bits {@code [39:32]} of a 40-bit payload. */
    public static int payloadHi8(long payload40) {
        return (int) ((payload40 >>> 32) & 0xFFL);
    }

    /** Extracts the 2-bit {@code streamType} from bits {@code [39:38]}. */
    public static int streamType40(long payload40) {
        return (int) ((payload40 >>> STREAM_SHIFT_40) & 0x3L);
    }

    /** Extracts the 22-bit {@code ownerSlot} from bits {@code [37:16]}. */
    public static int ownerSlot40(long payload40) {
        return (int) ((payload40 >>> OWNER_SLOT_SHIFT) & OWNER_SLOT_40_MASK);
    }

    /** Extracts the 16-bit {@code localIndex} from bits {@code [15:0]}. */
    public static int localIndex40(long payload40) {
        return (int) (payload40 & MAX_LOCAL_INDEX);
    }

    /** Extracts the 32-bit {@code dynamicIndex} from bits {@code [31:0]}. */
    public static int dynamicIndex40(long payload40) {
        return (int) payload40;
    }

    /** Returns {@code true} if {@code payload40} equals {@link #EMPTY_VIS_PAYLOAD_40}. */
    public static boolean isEmpty40(long payload40) {
        return (payload40 & PAYLOAD_40_MASK) == EMPTY_VIS_PAYLOAD_40;
    }

    /** Returns {@code true} if {@code payload40} belongs to Stream 2 (dynamic general quads). */
    public static boolean isDynamic40(long payload40) {
        return streamType40(payload40) == STREAM_DYNAMIC_GENERAL_80B;
    }

    // -------------------------------------------------------------------------
    // Legacy 32-bit PrimId helpers (14-bit ownerSlot compatibility)
    // -------------------------------------------------------------------------

    /** Packs a legacy 32-bit Stream 0 primitive identifier ({@code ownerSlot <= 16,383}). */
    public static int packStaticVoxel(int ownerSlot, int localIndex) {
        return packStatic(STREAM_STATIC_VOXEL_8B, ownerSlot, localIndex);
    }

    /** Packs a legacy 32-bit Stream 1 primitive identifier ({@code ownerSlot <= 16,383}). */
    public static int packStaticGeneral(int ownerSlot, int localIndex) {
        return packStatic(STREAM_STATIC_GENERAL_80B, ownerSlot, localIndex);
    }

    /** Packs a legacy 32-bit static primitive identifier ({@code ownerSlot <= 16,383}). */
    public static int packStatic(int streamType, int ownerSlot, int localIndex) {
        if (streamType != STREAM_STATIC_VOXEL_8B && streamType != STREAM_STATIC_GENERAL_80B) {
            throw new IllegalArgumentException(
                    "Static streamType must be 0 or 1, got " + streamType);
        }
        LayoutBuffers.requireRange("ownerSlot", ownerSlot, 0, MAX_OWNER_SLOT);
        LayoutBuffers.requireRange("localIndex", localIndex, 0, MAX_LOCAL_INDEX);
        return (streamType << LEGACY_STREAM_SHIFT) | (ownerSlot << OWNER_SLOT_SHIFT) | localIndex;
    }

    /** Packs a legacy 32-bit Stream 2 primitive identifier. */
    public static int packDynamic(int dynamicIndex) {
        LayoutBuffers.requireRange("dynamicIndex", dynamicIndex, 0, MAX_DYNAMIC_INDEX);
        return (STREAM_DYNAMIC_GENERAL_80B << LEGACY_STREAM_SHIFT) | dynamicIndex;
    }

    /** Extracts the 2-bit stream type from legacy 32-bit {@code primId[31:30]}. */
    public static int streamType(int primId) {
        return (primId >>> LEGACY_STREAM_SHIFT) & 0x3;
    }

    /** Extracts the 14-bit owner slot from legacy 32-bit {@code primId[29:16]}. */
    public static int ownerSlot(int primId) {
        return (primId >>> OWNER_SLOT_SHIFT) & MAX_OWNER_SLOT;
    }

    /** Extracts the 16-bit local index from legacy 32-bit {@code primId[15:0]}. */
    public static int localIndex(int primId) {
        return primId & MAX_LOCAL_INDEX;
    }

    /** Extracts the 30-bit dynamic index from legacy 32-bit {@code primId[29:0]}. */
    public static int dynamicIndex(int primId) {
        return primId & MAX_DYNAMIC_INDEX;
    }

    /** Returns {@code true} if {@code primId} equals {@link #EMPTY_PRIM_ID}. */
    public static boolean isEmpty(int primId) {
        return primId == EMPTY_PRIM_ID;
    }

    /** Returns {@code true} if {@code primId} belongs to Stream 2 (dynamic general quads). */
    public static boolean isDynamic(int primId) {
        return streamType(primId) == STREAM_DYNAMIC_GENERAL_80B;
    }
}
