package dev.voxelc.schema.layout;

/**
 * Low-level bit-packing codec for the typed 55-bit octree/clipmap node coordinate key: {@code
 * [54:52] nodeShift (0..4) | [51:30] signed nx (22b) | [29:8] signed nz (22b) | [7:0] signed ny
 * (8b)}.
 *
 * <p>Lives in {@code dev.voxelc.core.layout} so lower-level arena, residency, and visibility
 * packages share one zero-dependency 55-bit key layout without package cycles.
 */
public final class PackedNodeKey {

    /** Maximum supported octree shift ({@code 16 << 4 = 256 m} super-node). */
    public static final int MAX_NODE_SHIFT = 4;

    /** Minimum signed horizontal node coordinate ({@code -2^21}). */
    public static final int MIN_NXZ = -(1 << 21);

    /** Maximum signed horizontal node coordinate ({@code 2^21 - 1}). */
    public static final int MAX_NXZ = (1 << 21) - 1;

    /** Minimum signed vertical node coordinate ({@code -128}). */
    public static final int MIN_NY = -128;

    /** Maximum signed vertical node coordinate ({@code 127}). */
    public static final int MAX_NY = 127;

    /**
     * Frozen {@code C-0} runtime {@link ResidencyTier} bit offset inside {@code
     * PackedNodeKey[56:55]}.
     */
    public static final int TIER_BIT_OFFSET = 55;

    /** 2-bit unshifted mask for {@link ResidencyTier} ({@code 0..3}). */
    public static final long TIER_MASK = 0x3L;

    /** Shifted bitmask covering runtime tier bits {@code [56:55]}. */
    public static final long TIER_BITS = TIER_MASK << TIER_BIT_OFFSET;

    /**
     * Bitmask preserving canonical 55-bit spatial key while clearing runtime tier bits {@code
     * [56:55]}.
     */
    public static final long SPATIAL_KEY_MASK = ~TIER_BITS;

    /**
     * Runtime tier constant: live vanilla {@code LOD 0} section ({@code 0}, bit-identical default).
     */
    public static final int TIER_L0_LIVE = 0;

    /** Runtime tier constant: 1 m static {@code LOD 1} horizon section ({@code 1}). */
    public static final int TIER_L1_1M = 1;

    /** Runtime tier constant: 2 m {@code LOD 1} horizon section ({@code 2}). */
    public static final int TIER_L1_2M = 2;

    /** Runtime tier constant: super-node {@code LOD 2..4} section ({@code 3}). */
    public static final int TIER_SUPER = 3;

    private static final long XZ_MASK = 0x3F_FFFFL;
    private static final long Y_MASK = 0xFFL;
    private static final int SHIFT_POS = 52;
    private static final int NX_POS = 30;
    private static final int NZ_POS = 8;

    private PackedNodeKey() {}

    /** Packs {@code (nodeShift, nx, nz, ny)} into a 55-bit key with bounds validation. */
    public static long pack(int nodeShift, int nx, int nz, int ny) {
        if (nodeShift < 0 || nodeShift > MAX_NODE_SHIFT) {
            throw new IllegalArgumentException("nodeShift out of [0..4]: " + nodeShift);
        }
        if (nx < MIN_NXZ || nx > MAX_NXZ || nz < MIN_NXZ || nz > MAX_NXZ) {
            throw new IllegalArgumentException(
                    "nx/nz out of 22-bit signed range: (" + nx + ", " + nz + ")");
        }
        if (ny < MIN_NY || ny > MAX_NY) {
            throw new IllegalArgumentException("ny out of 8-bit signed range: " + ny);
        }
        return ((long) nodeShift << SHIFT_POS)
                | ((nx & XZ_MASK) << NX_POS)
                | ((nz & XZ_MASK) << NZ_POS)
                | (ny & Y_MASK);
    }

    /** Packs a {@code LOD 0} ({@code nodeShift = 0}) section coordinate key. */
    public static long packLod0(int sx, int sy, int sz) {
        return pack(0, sx, sz, sy);
    }

    /** Converts a {@code LOD 0} section coordinate {@code (sx, sy, sz)} to {@code nodeShift}. */
    public static long fromSection(int nodeShift, int sx, int sy, int sz) {
        return pack(nodeShift, sx >> nodeShift, sz >> nodeShift, sy >> nodeShift);
    }

    /** Converts a world block coordinate {@code (bx, by, bz)} to {@code nodeShift}. */
    public static long fromBlock(int nodeShift, int bx, int by, int bz) {
        int shiftBits = 4 + nodeShift;
        return pack(nodeShift, bx >> shiftBits, bz >> shiftBits, by >> shiftBits);
    }

    /** Extracts {@code nodeShift ∈ [0..4]}. */
    public static int nodeShift(long key) {
        return (int) ((key >>> SHIFT_POS) & 0x7L);
    }

    /** Extracts sign-extended 22-bit {@code nx}. */
    public static int nx(long key) {
        return (int) ((key << 12) >> 42);
    }

    /** Extracts sign-extended 22-bit {@code nz}. */
    public static int nz(long key) {
        return (int) ((key << 34) >> 42);
    }

    /** Extracts sign-extended 8-bit {@code ny}. */
    public static int ny(long key) {
        return (byte) (key & Y_MASK);
    }

    /** Returns the origin section X coordinate ({@code nx << nodeShift}). */
    public static int originSectionX(long key) {
        return nx(key) << nodeShift(key);
    }

    /** Returns the origin section Y coordinate ({@code ny << nodeShift}). */
    public static int originSectionY(long key) {
        return ny(key) << nodeShift(key);
    }

    /** Returns the origin section Z coordinate ({@code nz << nodeShift}). */
    public static int originSectionZ(long key) {
        return nz(key) << nodeShift(key);
    }

    /** Returns node extent in 16 m sections ({@code 1 << nodeShift}). */
    public static int extentSections(long key) {
        return 1 << nodeShift(key);
    }

    /** Returns node extent in meters ({@code 16 << nodeShift}). */
    public static int extentMeters(long key) {
        return 16 << nodeShift(key);
    }

    /** Returns the parent octree node at {@code nodeShift + 1}. */
    public static long parent(long key) {
        int shift = nodeShift(key);
        if (shift >= MAX_NODE_SHIFT) {
            throw new IllegalArgumentException(
                    "Cannot ascend above MAX_NODE_SHIFT=" + MAX_NODE_SHIFT);
        }
        return pack(shift + 1, nx(key) >> 1, nz(key) >> 1, ny(key) >> 1);
    }

    /**
     * Returns octant child {@code oct in [0..7]} ({@code x + 2*z + 4*y}) at {@code nodeShift - 1}.
     */
    public static long child(long key, int octant) {
        int shift = nodeShift(key);
        if (shift <= 0) {
            throw new IllegalArgumentException("Cannot descend below nodeShift=0");
        }
        if (octant < 0 || octant > 7) {
            throw new IllegalArgumentException("octant must be in [0..7], got " + octant);
        }
        return pack(
                shift - 1,
                (nx(key) << 1) | (octant & 1),
                (nz(key) << 1) | ((octant >>> 1) & 1),
                (ny(key) << 1) | ((octant >>> 2) & 1));
    }

    /** Returns the neighbor node shifted by {@code (dx, dy, dz)} at the same {@code nodeShift}. */
    public static long neighbor(long key, int dx, int dy, int dz) {
        return pack(nodeShift(key), nx(key) + dx, nz(key) + dz, ny(key) + dy);
    }

    /** Packs a horizontal column key ({@code ny = 0}) at {@code nodeShift}. */
    public static long columnKey(int nodeShift, int nx, int nz) {
        return pack(nodeShift, nx, nz, 0);
    }

    /**
     * Stamps runtime {@link ResidencyTier} bits ({@code 0..3}) into {@code key[56:55]} without
     * altering the canonical 55-bit spatial key. Passing {@link #TIER_L0_LIVE} ({@code 0}) yields a
     * bit-identical key for untiered spatial keys.
     */
    public static long withTier(long key, int tier) {
        if (tier < 0 || tier > 3) {
            throw new IllegalArgumentException("tier out of [0..3]: " + tier);
        }
        return (key & SPATIAL_KEY_MASK) | ((tier & TIER_MASK) << TIER_BIT_OFFSET);
    }

    /** Stamps runtime {@link ResidencyTier} into {@code key[56:55]}. */
    public static long withTier(long key, ResidencyTier tier) {
        if (tier == null) {
            throw new NullPointerException("tier");
        }
        return withTier(key, tier.bits());
    }

    /**
     * Extracts the 2-bit runtime {@link ResidencyTier} code ({@code 0..3}) from {@code key[56:55]}.
     */
    public static int tier(long key) {
        return (int) ((key >>> TIER_BIT_OFFSET) & TIER_MASK);
    }

    /** Extracts the typed {@link ResidencyTier} from {@code key[56:55]}. */
    public static ResidencyTier residencyTier(long key) {
        return ResidencyTier.fromBits(tier(key));
    }

    /**
     * Strips runtime tier bits {@code [56:55]}, returning the canonical 55-bit disk/cache spatial
     * key.
     */
    public static long stripTier(long key) {
        return key & SPATIAL_KEY_MASK;
    }
}
