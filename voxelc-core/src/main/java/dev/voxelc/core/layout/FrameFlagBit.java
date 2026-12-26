package dev.voxelc.core.layout;

/**
 * Authoritative registry of bit flags packed into {@code FrameUniforms.binAndDebug.z} bits {@code
 * [0..15]} (with bits {@code [16..31]} reserved for {@code heavyTileChunkQuads}).
 */
public enum FrameFlagBit {

    /** Bit 0: tile-gated {@code uCloudLayer} active for translucent cloud composition. */
    CLOUD_LAYER_ACTIVE(0, "FRAME_FLAG_CLOUD_LAYER_ACTIVE"),
    /** Bit 1: Nether dynamic entity dual-light orientation active. */
    NETHER_ENTITY_LIGHT(1, "FRAME_FLAG_NETHER_ENTITY_LIGHT"),
    /**
     * Bit 2: Vanilla solid fallback prepass color/depth seeded into {@code uOutColor}/{@code
     * uOutDepth}.
     */
    VANILLA_SOLID_FALLBACK(2, "FRAME_FLAG_VANILLA_SOLID_FALLBACK"),
    /** Bit 3: {@code HandTileRoi} bounds packed into {@code camSectionAndSlots.xy}. */
    TILE_ROI_ACTIVE(3, "FRAME_FLAG_TILE_ROI_ACTIVE"),
    /** Bit 4: camera is submerged in water/lava/powder-snow fog ({@code FogType != NONE}). */
    CAMERA_SUBMERGED(4, "FRAME_FLAG_CAMERA_SUBMERGED");

    /** Exclusive upper bound on available lower flag bits ({@code [0..15]}). */
    public static final int MAX_FLAG_BITS = 16;

    static {
        int used = 0;
        for (FrameFlagBit bit : values()) {
            if (bit.bitIndex < 0 || bit.bitIndex >= MAX_FLAG_BITS) {
                throw new IllegalStateException(
                        "FrameFlagBit index out of [0, " + (MAX_FLAG_BITS - 1) + "]: " + bit);
            }
            int mask = 1 << bit.bitIndex;
            if ((used & mask) != 0) {
                throw new IllegalStateException(
                        "Duplicate FrameFlagBit index " + bit.bitIndex + " on " + bit);
            }
            used |= mask;
        }
    }

    private final int bitIndex;
    private final int mask;
    private final String slangConstantName;

    FrameFlagBit(int bitIndex, String slangConstantName) {
        this.bitIndex = bitIndex;
        this.mask = 1 << bitIndex;
        this.slangConstantName = slangConstantName;
    }

    /**
     * @return zero-based bit index in {@code [0, 15]}.
     */
    public int bitIndex() {
        return bitIndex;
    }

    /**
     * @return single-bit integer mask {@code 1 << bitIndex}.
     */
    public int mask() {
        return mask;
    }

    /**
     * @return matching Slang {@code public static const uint} identifier in {@code v2_types.slang}.
     */
    public String slangConstantName() {
        return slangConstantName;
    }

    /**
     * @return {@code true} if this bit is set in {@code flags}.
     */
    public boolean isSet(int flags) {
        return (flags & mask) != 0;
    }

    /** Returns {@code flags} with this bit set or cleared according to {@code enabled}. */
    public int set(int flags, boolean enabled) {
        return enabled ? (flags | mask) : (flags & ~mask);
    }
}
