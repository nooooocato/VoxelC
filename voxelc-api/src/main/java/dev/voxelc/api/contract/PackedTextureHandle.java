package dev.voxelc.api.contract;

/**
 * Strongly-typed immutable 32-bit GPU dual-tier texture handle matching {@code v2_types.slang}.
 *
 * <p>Binary bit layout:
 *
 * <ul>
 *   <li>Tier A ({@code Sampler2DArray}): {@code [31]=0}, {@code [30]=0} (reserved), {@code
 *       [29:24]=poolId} ({@code 0..63}), {@code [23:0]=baseLayer} ({@code 0..16_777_215}).
 *   <li>Tier B ({@code Sampler2D}): {@code [31]=1}, {@code [30:24]=0}, {@code [23:0]=bindlessSlot}
 *       ({@code 0 = uBlockAtlas}, {@code 1..4095 = g_Tex2D}).
 *   <li>Alpha-none sentinel: {@code 0xFFFFFFFF} (valid only for {@code alphaTexHandle}; rejected by
 *       {@link #requireColorHandle()} so it can never be decoded as Tier B slot {@code
 *       16,777,215}).
 * </ul>
 *
 * <p>Private constructor guarantees illegal raw-integer handles (such as raw {@code 0} mistakenly
 * aliasing Tier A pool 0 layer 0 instead of {@link #blockAtlas()}) are unrepresentable at compile
 * time.
 */
public final class PackedTextureHandle {

    /** Bit 31 flag selecting Tier B {@code Sampler2D} ({@code g_Tex2D}). */
    public static final int TIER_B_FLAG = 0x8000_0000;

    /** Reserved bit 30 (must be {@code 0} for all non-sentinel handles). */
    public static final int RESERVED_BIT_30 = 0x4000_0000;

    /** Maximum Tier A {@code Sampler2DArray} pool count ({@code 64}). */
    public static final int MAX_TIER_A_POOLS = 64;

    /** Maximum Tier A base layer index ({@code 24}-bit unsigned). */
    public static final int MAX_TIER_A_BASE_LAYER = 0x00FF_FFFF;

    /** Maximum Tier B bindless {@code g_Tex2D} slot capacity ({@code 4,096}). */
    public static final int MAX_TIER_B_BINDLESS_SLOTS = 4_096;

    /** Wire bits for Tier B block atlas slot 0 ({@code 0x80000000}). */
    public static final int BLOCK_ATLAS_WIRE_BITS = TIER_B_FLAG;

    /** Wire bits for absent standalone alpha texture ({@code 0xFFFFFFFF}). */
    public static final int ALPHA_NONE_WIRE_BITS = 0xFFFF_FFFF;

    private static final PackedTextureHandle BLOCK_ATLAS =
            new PackedTextureHandle(BLOCK_ATLAS_WIRE_BITS);
    private static final PackedTextureHandle ALPHA_NONE =
            new PackedTextureHandle(ALPHA_NONE_WIRE_BITS);

    private final int wireBits;

    private PackedTextureHandle(int wireBits) {
        this.wireBits = wireBits;
    }

    /**
     * @return Tier B handle targeting slot {@code 0} ({@code uBlockAtlas}).
     */
    public static PackedTextureHandle blockAtlas() {
        return BLOCK_ATLAS;
    }

    /**
     * @return {@code ALPHA_HANDLE_NONE} ({@code 0xFFFFFFFF}) sentinel for {@code alphaTexHandle}.
     */
    public static PackedTextureHandle alphaNone() {
        return ALPHA_NONE;
    }

    /**
     * Constructs a Tier A {@code Sampler2DArray} handle.
     *
     * @param poolId pool index in {@code [0, 63]}
     * @param baseLayer base layer index in {@code [0, 16_777_215]}
     * @return immutable Tier A texture handle
     */
    public static PackedTextureHandle tierA(int poolId, int baseLayer) {
        if (poolId < 0 || poolId >= MAX_TIER_A_POOLS) {
            throw new IllegalArgumentException(
                    "poolId must be in [0, " + (MAX_TIER_A_POOLS - 1) + "], got " + poolId);
        }
        if (baseLayer < 0 || baseLayer > MAX_TIER_A_BASE_LAYER) {
            throw new IllegalArgumentException(
                    "baseLayer must be in [0, " + MAX_TIER_A_BASE_LAYER + "], got " + baseLayer);
        }
        return new PackedTextureHandle((poolId << 24) | baseLayer);
    }

    /**
     * Constructs a Tier B {@code Sampler2D} handle.
     *
     * @param bindlessSlot bindless slot index in {@code [0, 4095]} ({@code 0 = uBlockAtlas})
     * @return immutable Tier B texture handle
     */
    public static PackedTextureHandle tierB(int bindlessSlot) {
        if (bindlessSlot < 0 || bindlessSlot >= MAX_TIER_B_BINDLESS_SLOTS) {
            throw new IllegalArgumentException(
                    "bindlessSlot must be in [0, "
                            + (MAX_TIER_B_BINDLESS_SLOTS - 1)
                            + "], got "
                            + bindlessSlot);
        }
        return bindlessSlot == 0
                ? BLOCK_ATLAS
                : new PackedTextureHandle(TIER_B_FLAG | bindlessSlot);
    }

    /**
     * Decodes and validates a 32-bit GPU wire handle from {@code std430} buffers.
     *
     * @param rawBits raw 32-bit GPU handle bits
     * @return validated {@link PackedTextureHandle}
     * @throws IllegalArgumentException if reserved bit 30 is non-zero, Tier B bits {@code [30:24]}
     *     are non-zero, or Tier B slot {@code >= 4096}
     */
    public static PackedTextureHandle fromWireBits(int rawBits) {
        if (rawBits == ALPHA_NONE_WIRE_BITS) {
            return ALPHA_NONE;
        }
        if ((rawBits & TIER_B_FLAG) != 0) {
            if ((rawBits & 0x7F00_0000) != 0) {
                throw new IllegalArgumentException(
                        "Invalid Tier B wire handle (bits [30:24] must be 0): 0x"
                                + Integer.toHexString(rawBits));
            }
            return tierB(rawBits & 0x00FF_FFFF);
        }
        if ((rawBits & RESERVED_BIT_30) != 0) {
            throw new IllegalArgumentException(
                    "Invalid Tier A wire handle (reserved bit 30 must be 0): 0x"
                            + Integer.toHexString(rawBits));
        }
        return new PackedTextureHandle(rawBits);
    }

    /**
     * @return raw 32-bit GPU wire representation for {@code std430} serialization.
     */
    public int wireBits() {
        return wireBits;
    }

    /**
     * @return {@code true} if this handle is {@link #alphaNone()} ({@code 0xFFFFFFFF}).
     */
    public boolean isAlphaNone() {
        return wireBits == ALPHA_NONE_WIRE_BITS;
    }

    /**
     * @return {@code true} if this handle targets Tier A {@code Sampler2DArray}.
     */
    public boolean isTierA() {
        return (wireBits & TIER_B_FLAG) == 0;
    }

    /**
     * @return {@code true} if this handle targets Tier B {@code Sampler2D} (excluding {@link
     *     #alphaNone()}).
     */
    public boolean isTierB() {
        return !isAlphaNone() && (wireBits & TIER_B_FLAG) != 0;
    }

    /**
     * @return Tier A pool index in {@code [0, 63]}
     * @throws IllegalStateException if this handle is not Tier A
     */
    public int tierAPoolId() {
        if (!isTierA()) {
            throw new IllegalStateException("Not a Tier A handle: " + this);
        }
        return (wireBits >>> 24) & 0x3F;
    }

    /**
     * @return Tier A base layer index in {@code [0, 16_777_215]}
     * @throws IllegalStateException if this handle is not Tier A
     */
    public int tierABaseLayer() {
        if (!isTierA()) {
            throw new IllegalStateException("Not a Tier A handle: " + this);
        }
        return wireBits & 0x00FF_FFFF;
    }

    /**
     * @return Tier B bindless slot index in {@code [0, 4095]}
     * @throws IllegalStateException if this handle is not Tier B
     */
    public int tierBBindlessSlot() {
        if (!isTierB()) {
            throw new IllegalStateException("Not a Tier B handle: " + this);
        }
        return wireBits & 0x00FF_FFFF;
    }

    /**
     * Verifies this handle is a valid color handle (never {@link #alphaNone()}).
     *
     * @return {@code this}
     * @throws IllegalArgumentException if this handle is {@link #alphaNone()}
     */
    public PackedTextureHandle requireColorHandle() {
        if (isAlphaNone()) {
            throw new IllegalArgumentException(
                    "ALPHA_HANDLE_NONE (0xFFFFFFFF) is not valid as a colorTexHandle");
        }
        return this;
    }

    @Override
    public boolean equals(Object o) {
        return this == o
                || (o instanceof PackedTextureHandle other && this.wireBits == other.wireBits);
    }

    @Override
    public int hashCode() {
        return Integer.hashCode(wireBits);
    }

    @Override
    public String toString() {
        if (isAlphaNone()) {
            return "PackedTextureHandle[ALPHA_NONE]";
        }
        if (isTierB()) {
            return "PackedTextureHandle[TierB, slot=" + tierBBindlessSlot() + "]";
        }
        return "PackedTextureHandle[TierA, pool="
                + tierAPoolId()
                + ", baseLayer="
                + tierABaseLayer()
                + "]";
    }
}
