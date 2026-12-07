package dev.voxelc.core.layout;

/**
 * Unified 64-bit visibility buffer ({@code uint64_t}) codec matching Spec Section 2.1.
 *
 * <p>Bit layout:
 * <ul>
 *   <li>{@code [63:32]} {@code revZBits}: IEEE-754 bits of {@code clamp(revZ, 0.0, 1.0)} (near = 1.0, far = 0.0)</li>
 *   <li>{@code [31:0]} {@code primId}: 32-bit {@link PrimId}</li>
 * </ul>
 * Because non-negative IEEE-754 floats preserve strict monotonic ordering as unsigned integers,
 * 64-bit unsigned {@code InterlockedMax} selects the nearest fragment atomically.
 */
public final class VisBuffer64 {

    /** Size in bytes of one visibility buffer pixel entry. */
    public static final int BYTE_SIZE = 8;
    /** Alignment in bytes of one visibility buffer pixel entry. */
    public static final int ALIGNMENT = 8;
    /** Sky / empty pixel sentinel ({@code revZBits == 0}). */
    public static final long EMPTY_VIS_ENTRY = 0L;

    private VisBuffer64() {
    }

    /**
     * Packs a Reversed-Z depth and 32-bit {@link PrimId} into a 64-bit visibility entry.
     *
     * @param revZ   Reversed-Z depth (clamped to {@code [0.0, 1.0]}; NaN and negative zero map to {@code +0.0})
     * @param primId 32-bit {@link PrimId}
     * @return packed 64-bit visibility entry
     */
    public static long pack(float revZ, int primId) {
        float clamped = Float.isNaN(revZ) ? 0.0f : Math.clamp(revZ, 0.0f, 1.0f);
        int revZBits = clamped == 0.0f ? 0 : Float.floatToRawIntBits(clamped);
        return packBits(revZBits, primId);
    }

    /**
     * Packs raw 32-bit {@code revZBits} and {@code primId} into a 64-bit visibility entry.
     *
     * @param revZBits raw IEEE-754 bits of non-negative {@code revZ}
     * @param primId   32-bit {@link PrimId}
     * @return packed 64-bit visibility entry
     */
    public static long packBits(int revZBits, int primId) {
        return (Integer.toUnsignedLong(revZBits) << 32) | Integer.toUnsignedLong(primId);
    }

    /**
     * Extracts the raw 32-bit {@code revZBits} from bits {@code [63:32]}.
     *
     * @param packed 64-bit visibility entry
     * @return raw {@code revZBits}
     */
    public static int unpackRevZBits(long packed) {
        return (int) (packed >>> 32);
    }

    /**
     * Extracts the floating-point Reversed-Z depth from bits {@code [63:32]}.
     *
     * @param packed 64-bit visibility entry
     * @return Reversed-Z depth in {@code [0.0, 1.0]}
     */
    public static float unpackRevZ(long packed) {
        return Float.intBitsToFloat(unpackRevZBits(packed));
    }

    /**
     * Extracts the 32-bit {@link PrimId} from bits {@code [31:0]}.
     *
     * @param packed 64-bit visibility entry
     * @return 32-bit {@link PrimId}
     */
    public static int unpackPrimId(long packed) {
        return (int) packed;
    }

    /**
     * Returns {@code true} if the entry represents sky / background ({@code revZBits == 0}).
     *
     * @param packed 64-bit visibility entry
     * @return {@code true} for sky pixels
     */
    public static boolean isSkyVis(long packed) {
        return (packed >>> 32) == 0L;
    }

    /**
     * Computes the exact 32x32 tile + 8x4 subblock swizzled SSBO element index for screen pixel
     * {@code (x, y)}, matching {@code backend_interfaces.slang::visPixelTileSubblockIndex}.
     *
     * @param x     screen X in {@code [0, width)}
     * @param y     screen Y in {@code [0, height)}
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
     * Compares two 64-bit visibility entries using unsigned 64-bit ordering (matching GPU {@code InterlockedMax}).
     *
     * @param a first packed visibility entry
     * @param b second packed visibility entry
     * @return negative if {@code a < b}, zero if equal, positive if {@code a > b} (unsigned)
     */
    public static int compareUnsigned(long a, long b) {
        return Long.compareUnsigned(a, b);
    }

    /**
     * Returns the unsigned maximum of two 64-bit visibility entries (matching GPU {@code InterlockedMax}).
     *
     * @param a first packed visibility entry
     * @param b second packed visibility entry
     * @return winning visibility entry
     */
    public static long maxUnsigned(long a, long b) {
        return Long.compareUnsigned(a, b) >= 0 ? a : b;
    }
}
