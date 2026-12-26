package dev.voxelc.schema.layout;

/**
 * Frozen {@code C-0} runtime residency tier tags stored in {@link PackedNodeKey} bits {@code
 * [56:55]} for GPU arena isolation ({@code L-1a} / {@code L-1b}).
 *
 * <p>{@link #L0_LIVE} is strictly {@code 0} so all legacy 55-bit {@code PackedNodeKey} values
 * remain bit-identical. Storage/disk/cache boundaries MUST clear bits {@code [56:55]} via {@link
 * PackedNodeKey#stripTier(long)} prior to persistence.
 */
public enum ResidencyTier {
    /** Live vanilla chunk section ({@code tier == 0}, bit-identical with untiered 55-bit keys). */
    L0_LIVE(0),
    /** Native 1 m ({@code 16^3}) static horizon {@code LOD 1} proxy section ({@code tier == 1}). */
    L1_1M(1),
    /** Coarse 2 m ({@code 8^3}) horizon {@code LOD 1} proxy section ({@code tier == 2}). */
    L1_2M(2),
    /** Multi-section super-node ({@code LOD 2..4}, {@code nodeShift >= 1}, {@code tier == 3}). */
    SUPER(3);

    private final int bits;

    ResidencyTier(int bits) {
        this.bits = bits;
    }

    /** Returns the 2-bit tier encoding in {@code [0..3]}. */
    public int bits() {
        return bits;
    }

    /** Decodes a 2-bit tier value ({@code 0..3}) into its canonical {@link ResidencyTier}. */
    public static ResidencyTier fromBits(int bits) {
        return switch (bits) {
            case 0 -> L0_LIVE;
            case 1 -> L1_1M;
            case 2 -> L1_2M;
            case 3 -> SUPER;
            default ->
                    throw new IllegalArgumentException("ResidencyTier bits out of [0..3]: " + bits);
        };
    }
}
