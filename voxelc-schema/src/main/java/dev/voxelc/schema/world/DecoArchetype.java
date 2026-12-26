package dev.voxelc.schema.world;

/**
 * Closed-domain decoration routing archetype ({@code 6} classifications) packed directly into the
 * reserved {@code flags64[63:36]} slice ({@link BlockStateFlagBit#DECO_ARCHETYPE_RESERVED_SHIFT})
 * with {@code 0 B/state} overhead in {@code BakeDictionary.bin} v3 (Track {@code L-2} {@code
 * FR-2}).
 */
public enum DecoArchetype {
    /** Standard terrain, air, fluid, canopy, or legacy flags-only descriptor. */
    NONE(0),
    /**
     * Ground-cover geometry ({@code crops, carpets, snow layers, moss}) routed strictly to
     * Stream-0.
     */
    SURFACE_COVER(1),
    /**
     * Open-sky linear infrastructure ({@code rails, redstone dust}) 1D chain-merged on {@code G1
     * P1}.
     */
    LINEAR_INFRASTRUCTURE(2),
    /**
     * Connected horizontal props ({@code fences, walls, panes, bars, grates, scaffolding}) using
     * baked {@code connMask}.
     */
    CONNECTED_PROP(3),
    /**
     * Tall vertical/cross flora ({@code bamboo, sugarcane, vines, tall grass, flowers}) routed to
     * {@code P2/P3}.
     */
    TALL_RIBBON(4),
    /**
     * Micro-decorations and beacons ({@code D3..D7}) absorbed into Stream-0 optics + sparse
     * Stream-2 beacons.
     */
    MICRO_ABSORB(5);

    /** Bit shift for the 3-bit {@link DecoArchetype} code inside {@code flags64[63:36]}. */
    public static final int ARCHETYPE_SHIFT = BlockStateFlagBit.DECO_ARCHETYPE_RESERVED_SHIFT;

    /** 3-bit mask at {@code flags64[38:36]} holding the encoded {@link DecoArchetype} ordinal. */
    public static final long ARCHETYPE_MASK = 0x7L << ARCHETYPE_SHIFT;

    /**
     * Sub-flag inside {@code flags64[63:36]} distinguishing redstone dust from rails within {@link
     * #LINEAR_INFRASTRUCTURE}.
     */
    public static final long FLAG_LINEAR_REDSTONE = 1L << (ARCHETYPE_SHIFT + 3);

    private static final DecoArchetype[] BY_CODE = values();

    private final int code;

    DecoArchetype(int code) {
        this.code = code;
    }

    /** Returns the stable 3-bit integer code ({@code 0..5}) encoded in {@code flags64[38:36]}. */
    public int code() {
        return code;
    }

    /**
     * Decodes the {@link DecoArchetype} packed in {@code flags64[38:36]} (defaults to {@link
     * #NONE}).
     */
    public static DecoArchetype fromFlags(long flags64) {
        int raw = (int) ((flags64 >>> ARCHETYPE_SHIFT) & 0x7L);
        return (raw >= 0 && raw < BY_CODE.length) ? BY_CODE[raw] : NONE;
    }

    /**
     * Packs {@code archetype} into {@code flags64[38:36]} without altering {@link
     * BlockStateFlagBit} bits {@code [35:0]}.
     */
    public static long packIntoFlags(long baseFlags64, DecoArchetype archetype) {
        int c = archetype != null ? archetype.code : 0;
        return (baseFlags64 & ~ARCHETYPE_MASK) | (((long) c) << ARCHETYPE_SHIFT);
    }

    /**
     * Returns {@code true} when {@link #FLAG_LINEAR_REDSTONE} is set inside {@code flags64[63:36]}.
     */
    public static boolean isLinearRedstone(long flags64) {
        return (flags64 & FLAG_LINEAR_REDSTONE) != 0L;
    }

    /** Sets or clears {@link #FLAG_LINEAR_REDSTONE} inside {@code flags64[63:36]}. */
    public static long packLinearRedstone(long flags64, boolean redstone) {
        return redstone ? (flags64 | FLAG_LINEAR_REDSTONE) : (flags64 & ~FLAG_LINEAR_REDSTONE);
    }

    /**
     * Extracts canonical 4-bit horizontal connection bits ({@code N=1, S=2, E=4, W=8}) for one
     * block-state property pair across fences/bars/panes ({@code "true"}), walls ({@code "low"},
     * {@code "tall"}), redstone dust ({@code "side"}, {@code "up"}), and rails ({@code "shape"}).
     */
    public static int extractHorizontalConnMask(String propName, String propValue) {
        if (propName == null || propValue == null) {
            return 0;
        }
        int dirBit =
                switch (propName) {
                    case "north" -> 1 << 0;
                    case "south" -> 1 << 1;
                    case "east" -> 1 << 2;
                    case "west" -> 1 << 3;
                    default -> 0;
                };
        if (dirBit != 0) {
            return isConnectedDirectionalValue(propValue) ? dirBit : 0;
        }
        if ("shape".equals(propName)) {
            return railShapeConnMask(propValue);
        }
        return 0;
    }

    private static boolean isConnectedDirectionalValue(String propValue) {
        return switch (propValue) {
            case "true", "low", "tall", "side", "up" -> true;
            default -> false;
        };
    }

    private static int railShapeConnMask(String shape) {
        return switch (shape) {
            case "north_south", "ascending_north", "ascending_south" -> (1 << 0) | (1 << 1);
            case "east_west", "ascending_east", "ascending_west" -> (1 << 2) | (1 << 3);
            case "south_east" -> (1 << 1) | (1 << 2);
            case "south_west" -> (1 << 1) | (1 << 3);
            case "north_west" -> (1 << 0) | (1 << 3);
            case "north_east" -> (1 << 0) | (1 << 2);
            default -> 0;
        };
    }
}
