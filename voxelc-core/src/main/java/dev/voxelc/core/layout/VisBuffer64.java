package dev.voxelc.core.layout;

/**
 * Unified 64-bit visibility buffer ({@code uint64_t}) codec matching Stage 1 {@code VisBuffer64}
 * ({@code [DEC-20261207-02]}).
 *
 * <p>Bit layout:
 *
 * <ul>
 *   <li>{@code [63:40]} {@code revZ24}: top 24 significant bits of IEEE-754 {@code clamp(revZ, 0.0,
 *       1.0)} ({@code asuint(revZ) >>> 6}, preserving 17 mantissa bits / {@code ~7.6e-6} relative
 *       precision)
 *   <li>{@code [39:0]} {@code payload40}: 40-bit {@link PrimId} payload ({@code [39:38]
 *       streamType}, {@code [37:16] 22b ownerSlot}, {@code [15:0] 16b localIndex})
 * </ul>
 *
 * Because non-negative IEEE-754 floats preserve strict monotonic ordering under {@code >>> 6},
 * 64-bit unsigned {@code InterlockedMax} selects the nearest fragment atomically and tie-breaks
 * deterministically on the full 40-bit payload.
 */
public final class VisBuffer64 {

    /** Size in bytes of one visibility buffer pixel entry. */
    public static final int BYTE_SIZE = 8;

    /** Alignment in bytes of one visibility buffer pixel entry. */
    public static final int ALIGNMENT = 8;

    /** Sky / empty pixel sentinel ({@code revZ24 == 0}). */
    public static final long EMPTY_VIS_ENTRY = 0L;

    /** Bit width of {@code revZ24} in bits {@code [63:40]}. */
    public static final int REV_Z_BITS = 24;

    /** Bit shift of {@code revZ24} inside {@code uint64_t}. */
    public static final int REV_Z_SHIFT = 40;

    /** Right-shift applied to IEEE-754 {@code revZ in [0, 1]} bits to form {@code revZ24}. */
    public static final int REV_Z_QUANT_SHIFT = 6;

    /** Bit mask for the 40-bit {@code VisPayload} in bits {@code [39:0]}. */
    public static final long PAYLOAD_MASK = 0xFF_FFFF_FFFFL;

    private VisBuffer64() {}

    /**
     * Quantizes a Reversed-Z float in {@code [0.0, 1.0]} into 24-bit unsigned {@code revZ24}.
     * Subnormals with raw float bits {@code < 64} quantize to {@code 0} (guarded against sky
     * alias).
     *
     * @param revZ Reversed-Z depth
     * @return 24-bit unsigned {@code revZ24} in {@code [0, 0x00FE_0000]}
     */
    public static int quantizeRevZ24(float revZ) {
        float clamped = Float.isNaN(revZ) ? 0.0f : Math.clamp(revZ, 0.0f, 1.0f);
        return clamped == 0.0f ? 0 : (Float.floatToRawIntBits(clamped) >>> REV_Z_QUANT_SHIFT);
    }

    /**
     * Packs a Reversed-Z depth and 40-bit {@link PrimId} payload into a 64-bit visibility entry.
     * Returns {@link #EMPTY_VIS_ENTRY} when {@code quantizeRevZ24(revZ) == 0} (subnormal sky-alias
     * guard).
     *
     * @param revZ Reversed-Z depth (clamped to {@code [0.0, 1.0]})
     * @param payload40 40-bit {@link PrimId} payload
     * @return packed 64-bit visibility entry
     */
    public static long pack(float revZ, long payload40) {
        int revZ24 = quantizeRevZ24(revZ);
        if (revZ24 == 0) {
            return EMPTY_VIS_ENTRY;
        }
        return packBits(revZ24, payload40);
    }

    /**
     * Packs raw 24-bit {@code revZ24} and 40-bit {@code payload40} into a 64-bit visibility entry.
     *
     * @param revZ24 24-bit quantized Reversed-Z bits
     * @param payload40 40-bit payload
     * @return packed 64-bit visibility entry
     */
    public static long packBits(int revZ24, long payload40) {
        return (Integer.toUnsignedLong(revZ24 & 0xFF_FFFF) << REV_Z_SHIFT)
                | (payload40 & PAYLOAD_MASK);
    }

    /**
     * Packs a Reversed-Z depth and split {@code (payloadLo32, payloadHi8)} into a 64-bit visibility
     * entry.
     */
    public static long pack(float revZ, int payloadLo32, int payloadHi8) {
        return pack(revZ, PrimId.fromLo32Hi8(payloadLo32, payloadHi8));
    }

    /**
     * Extracts the raw 24-bit {@code revZ24} from bits {@code [63:40]}.
     *
     * @param packed 64-bit visibility entry
     * @return raw 24-bit {@code revZ24}
     */
    public static int unpackRevZ24(long packed) {
        return (int) (packed >>> REV_Z_SHIFT);
    }

    /**
     * Extracts the reconstructed 32-bit IEEE-754 {@code revZBits} ({@code revZ24 << 6}).
     *
     * @param packed 64-bit visibility entry
     * @return reconstructed IEEE-754 float bits
     */
    public static int unpackRevZBits(long packed) {
        return unpackRevZ24(packed) << REV_Z_QUANT_SHIFT;
    }

    /**
     * Extracts the floating-point Reversed-Z depth from bits {@code [63:40]}.
     *
     * @param packed 64-bit visibility entry
     * @return Reversed-Z depth in {@code [0.0, 1.0]}
     */
    public static float unpackRevZ(long packed) {
        return Float.intBitsToFloat(unpackRevZBits(packed));
    }

    /**
     * Extracts the full 40-bit {@link PrimId} payload from bits {@code [39:0]}.
     *
     * @param packed 64-bit visibility entry
     * @return 40-bit payload in low 40 bits of {@code long}
     */
    public static long unpackPayload40(long packed) {
        return packed & PAYLOAD_MASK;
    }

    /** Extracts the low 32 bits {@code [31:0]} of the 40-bit payload. */
    public static int unpackPayloadLo32(long packed) {
        return (int) packed;
    }

    /** Extracts the high 8 bits {@code [39:32]} of the 40-bit payload. */
    public static int unpackPayloadHi8(long packed) {
        return (int) ((packed >>> 32) & 0xFFL);
    }

    /**
     * Returns {@code true} if the entry represents sky / background ({@code revZ24 == 0}).
     *
     * @param packed 64-bit visibility entry
     * @return {@code true} for sky pixels
     */
    public static boolean isSkyVis(long packed) {
        return (packed >>> REV_Z_SHIFT) == 0L;
    }

    /**
     * Computes the exact 32x32 tile + 8x4 subblock swizzled SSBO element index for screen pixel
     * {@code (x, y)}, matching {@code backend_interfaces.slang::visPixelTileSubblockIndex}.
     *
     * @param x screen X in {@code [0, width)}
     * @param y screen Y in {@code [0, height)}
     * @param width viewport width in pixels
     * @return element index into {@code VIS_BUFFER} ({@code uint64_t[]})
     */
    public static int tileSubblockIndex(int x, int y, int width) {
        int numTilesX = (width + 31) >>> 5;
        int tx = x >>> 5;
        int ty = y >>> 5;
        int lx = x & 31;
        int ly = y & 31;
        int sb = (ly & 0x1C) | (lx >>> 3);
        int lane = ((ly & 3) << 3) | (lx & 7);
        return ((ty * numTilesX + tx) << 10) | (sb << 5) | lane;
    }

    /**
     * Compares two 64-bit visibility entries using unsigned 64-bit ordering (matching GPU {@code
     * InterlockedMax}).
     */
    public static int compareUnsigned(long a, long b) {
        return Long.compareUnsigned(a, b);
    }

    /**
     * Returns the unsigned maximum of two 64-bit visibility entries (matching GPU {@code
     * InterlockedMax}).
     */
    public static long maxUnsigned(long a, long b) {
        return Long.compareUnsigned(a, b) >= 0 ? a : b;
    }
}
