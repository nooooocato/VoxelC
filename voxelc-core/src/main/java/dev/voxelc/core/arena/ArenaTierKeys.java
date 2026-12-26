package dev.voxelc.core.arena;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;

/**
 * Pure stateless helper encapsulating runtime {@code PackedNodeKey[56:55]} {@link ResidencyTier}
 * predicates and horizontal node-bound queries shared across {@link VmaRegionArena}, {@link
 * ArenaResidentTracker}, and {@code SectionVisibilityTraverser}.
 */
public final class ArenaTierKeys {

    private ArenaTierKeys() {}

    /**
     * Returns {@code true} iff {@code tieredNodeKey} belongs to the live vanilla {@code L0_LIVE}
     * tier ({@code tier == 0}) at section granularity ({@code nodeShift == 0}).
     */
    public static boolean isL0Live(long tieredNodeKey) {
        return PackedNodeKey.tier(tieredNodeKey) == PackedNodeKey.TIER_L0_LIVE
                && PackedNodeKey.nodeShift(tieredNodeKey) == 0;
    }

    /**
     * Returns {@code true} iff {@code tieredNodeKey} carries {@link PackedNodeKey#TIER_L0_LIVE}.
     */
    public static boolean isL0LiveTier(long tieredNodeKey) {
        return PackedNodeKey.tier(tieredNodeKey) == PackedNodeKey.TIER_L0_LIVE;
    }

    /**
     * Returns {@code true} iff {@code tieredNodeKey} carries any non-live horizon tier ({@code
     * L1_1M/L1_2M/SUPER}).
     */
    public static boolean isHorizonTier(long tieredNodeKey) {
        return PackedNodeKey.tier(tieredNodeKey) != PackedNodeKey.TIER_L0_LIVE;
    }

    /**
     * Returns {@code true} iff {@code tieredNodeKey} is a runtime {@code L1_1M} or {@code L1_2M}
     * proxy key.
     */
    public static boolean isL1Tier(long tieredNodeKey) {
        int tier = PackedNodeKey.tier(tieredNodeKey);
        return tier == PackedNodeKey.TIER_L1_1M || tier == PackedNodeKey.TIER_L1_2M;
    }

    /**
     * Returns {@code true} iff {@code tieredNodeKey} is a super-node ({@code TIER_SUPER} or {@code
     * nodeShift > 0}).
     */
    public static boolean isSuperTier(long tieredNodeKey) {
        return PackedNodeKey.tier(tieredNodeKey) == PackedNodeKey.TIER_SUPER
                || PackedNodeKey.nodeShift(tieredNodeKey) > 0;
    }

    /**
     * Packs a canonical {@code L0_LIVE} section key (bit-identical to {@link
     * PackedNodeKey#packLod0}).
     */
    public static long packL0LiveKey(int sx, int sy, int sz) {
        return PackedNodeKey.withTier(PackedNodeKey.packLod0(sx, sy, sz), ResidencyTier.L0_LIVE);
    }

    /** Packs a runtime tiered node key for {@code (nodeShift, sx, sy, sz, tier)}. */
    public static long packTieredKey(int nodeShift, int sx, int sy, int sz, ResidencyTier tier) {
        ResidencyTier safeTier = tier != null ? tier : ResidencyTier.L0_LIVE;
        return PackedNodeKey.withTier(PackedNodeKey.fromSection(nodeShift, sx, sy, sz), safeTier);
    }

    /**
     * Returns {@code true} iff the horizontal section bounds {@code [originSx .. originSx + (1 <<
     * shift) - 1] x [originSz .. originSz + (1 << shift) - 1]} intersect the Chebyshev square of
     * radius {@code radius} centered at {@code (camSecX, camSecZ)}.
     */
    public static boolean horizontalBoundsIntersectRadius(
            long tieredNodeKey, int camSecX, int camSecZ, int radius) {
        if (radius < 0) {
            return false;
        }
        int ox = PackedNodeKey.originSectionX(tieredNodeKey);
        int oz = PackedNodeKey.originSectionZ(tieredNodeKey);
        int shift = PackedNodeKey.nodeShift(tieredNodeKey);
        return horizontalBoundsIntersectRadius(ox, oz, shift, camSecX, camSecZ, radius);
    }

    /** Overload operating on pre-unpacked origin section coordinates and {@code nodeShift}. */
    public static boolean horizontalBoundsIntersectRadius(
            int originSx, int originSz, int nodeShift, int camSecX, int camSecZ, int radius) {
        if (radius < 0) {
            return false;
        }
        int extMinus1 = (1 << nodeShift) - 1;
        int ndx =
                camSecX < originSx
                        ? (originSx - camSecX)
                        : (camSecX > originSx + extMinus1 ? (camSecX - (originSx + extMinus1)) : 0);
        int ndz =
                camSecZ < originSz
                        ? (originSz - camSecZ)
                        : (camSecZ > originSz + extMinus1 ? (camSecZ - (originSz + extMinus1)) : 0);
        return Math.max(ndx, ndz) <= radius;
    }
}
