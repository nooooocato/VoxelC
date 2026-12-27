package dev.voxelc.core.arena;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.Comparator;
import java.util.Objects;

/** Shared retention policy and allocate-with-eviction loop (Spec Sections 4.2 and 6.2). */
public final class ArenaEvictionHelper {

    /**
     * Bounded upload-age grace (frames) for non-retained, in-frustum {@code L0_LIVE} sections
     * drifted {@code >= 2} chunks past {@code effectiveMaxLod0Dist} ({@code cheb >= effectiveLiveRd
     * + 4}) without resident horizon coverage. Protects freshly uploaded sections from hard-rip
     * while preventing {@code HOT_SECTION_PROTECTION_FRAMES} (180-frame) backward-flight pinning
     * regardless of strided LRU touches.
     */
    static final long FAR_OUTSIDE_RD_LOD0_GRACE_FRAMES = 16L;

    /** Minimum excess chunks past {@code effectiveMaxLod0Dist} engaging bounded far-L0 grace. */
    static final int FAR_OUTSIDE_RD_LOD0_EXCESS_CHUNKS = 2;

    private ArenaEvictionHelper() {}

    /**
     * Eviction candidate metadata for one resident section.
     *
     * @param key section key
     * @param inFrustum whether the section is currently in the camera frustum
     * @param lastUsedFrame last frame index in which the section was visible/touched
     * @param chebyshevDistance Chebyshev section distance from camera
     * @param lodLevel Clipmap LOD level ({@code 0..3}; higher LOD evicted first)
     * @param <K> key type
     */
    public record ResidentCandidate<K>(
            K key, boolean inFrustum, long lastUsedFrame, int chebyshevDistance, int lodLevel) {
        public ResidentCandidate {
            Objects.requireNonNull(key, "key");
        }

        public ResidentCandidate(
                K key, boolean inFrustum, long lastUsedFrame, int chebyshevDistance) {
            this(key, inFrustum, lastUsedFrame, chebyshevDistance, 0);
        }
    }

    /**
     * Evaluates Spec Section 4.2's section retention rule: {@code (inFrustum && chebyshevDist <=
     * maxFrustumDist) || (chebyshevDist <= outOfFrustumRetentionDist)}.
     *
     * @param inFrustum whether section is inside view frustum
     * @param chebyshevDist Chebyshev distance in sections
     * @param maxFrustumDist maximum frustum distance in sections
     * @param outOfFrustumRetentionDist out-of-frustum retention distance in sections
     * @return {@code true} if the section should remain resident
     */
    public static boolean shouldRetain(
            boolean inFrustum,
            int chebyshevDist,
            int maxFrustumDist,
            int outOfFrustumRetentionDist) {
        return (inFrustum && chebyshevDist <= maxFrustumDist)
                || (chebyshevDist <= outOfFrustumRetentionDist);
    }

    /**
     * Evaluates whether an outside-{@code maxLod0Dist} {@code L0_LIVE} slot should be evicted on a
     * retention sweep without 180-frame backward-flight pinning.
     */
    static boolean shouldEvictOverLimitLod0(
            SectionSlotIndex slotIndex,
            ArenaRegionBuckets regionBuckets,
            long l0NodeKey,
            int ox,
            int oy,
            int oz,
            boolean inFrustum,
            int dist,
            int effectiveMaxLod0Dist,
            long idleFrames,
            long uploadAgeFrames,
            long outOfFrustumGraceFrames) {
        if (!inFrustum || idleFrames >= outOfFrustumGraceFrames) {
            return true;
        }
        if (hasResidentHorizonCoverage(slotIndex, regionBuckets, l0NodeKey, ox, oy, oz)) {
            return true;
        }
        if (dist >= effectiveMaxLod0Dist + FAR_OUTSIDE_RD_LOD0_EXCESS_CHUNKS) {
            long farGrace = Math.min(outOfFrustumGraceFrames, FAR_OUTSIDE_RD_LOD0_GRACE_FRAMES);
            return Math.max(idleFrames, uploadAgeFrames) >= farGrace;
        }
        return false;
    }

    /**
     * Returns {@code true} iff {@code (ox, oy, oz)} already has a resident {@code L1_2M}/{@code
     * L1_1M} slot or an active (unhidden) covering {@code SUPER} node in {@code slotIndex}.
     */
    static boolean hasResidentHorizonCoverage(
            SectionSlotIndex slotIndex,
            ArenaRegionBuckets regionBuckets,
            long l0NodeKey,
            int ox,
            int oy,
            int oz) {
        if (slotIndex.getSlot(PackedNodeKey.withTier(l0NodeKey, ResidencyTier.L1_2M)) >= 0
                || slotIndex.getSlot(PackedNodeKey.withTier(l0NodeKey, ResidencyTier.L1_1M)) >= 0) {
            return true;
        }
        for (int shift = 2; shift <= PackedNodeKey.MAX_NODE_SHIFT; shift++) {
            int superSlot =
                    slotIndex.getSlot(
                            PackedNodeKey.withTier(
                                    PackedNodeKey.fromSection(shift, ox, oy, oz),
                                    ResidencyTier.SUPER));
            if (superSlot >= 0 && !regionBuckets.isSlotHidden(superSlot)) {
                return true;
            }
        }
        return false;
    }

    /** Computes minimum corner Chebyshev distance for a section or {@code nodeShift > 0} node. */
    static int computeNodeChebyshevDist(
            long nodeKey,
            int ox,
            int oy,
            int oz,
            VmaRegionArena.SectionCoordToInt chebyshevDistFn) {
        int dist = chebyshevDistFn.applyAsInt(ox, oy, oz);
        int nodeShift = PackedNodeKey.nodeShift(nodeKey);
        if (nodeShift <= 0) {
            return dist;
        }
        int e = (1 << nodeShift) - 1;
        int d10 = chebyshevDistFn.applyAsInt(ox + e, oy, oz);
        int d01 = chebyshevDistFn.applyAsInt(ox, oy, oz + e);
        int d11 = chebyshevDistFn.applyAsInt(ox + e, oy, oz + e);
        return Math.min(Math.min(dist, d10), Math.min(d01, d11));
    }

    /**
     * Returns {@code true} iff {@code nodeKey} appears in {@code pinnedNodeKeys[0..pinnedCount)}.
     */
    static boolean isNodePinned(long nodeKey, long[] pinnedNodeKeys, int pinnedCount) {
        if (pinnedNodeKeys == null || pinnedCount <= 0) {
            return false;
        }
        for (int i = 0; i < pinnedCount; i++) {
            if (pinnedNodeKeys[i] == nodeKey) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the canonical eviction priority comparator: out-of-frustum first, then highest
     * Clipmap {@code LOD >= 1} first (farthest distance first), then for {@code LOD 0} oldest
     * {@code lastUsedFrame} ascending and farthest distance descending.
     *
     * @param <K> key type
     * @return eviction order comparator
     */
    public static <K> Comparator<ResidentCandidate<K>> evictionOrder() {
        return (a, b) -> {
            int frustumCmp = Boolean.compare(a.inFrustum(), b.inFrustum());
            if (frustumCmp != 0) {
                return frustumCmp;
            }
            int lodCmp = Integer.compare(b.lodLevel(), a.lodLevel());
            if (lodCmp != 0) {
                return lodCmp;
            }
            if (a.lodLevel() > 0) {
                int distCmp = Integer.compare(b.chebyshevDistance(), a.chebyshevDistance());
                if (distCmp != 0) {
                    return distCmp;
                }
                return Long.compare(a.lastUsedFrame(), b.lastUsedFrame());
            }
            int ageCmp = Long.compare(a.lastUsedFrame(), b.lastUsedFrame());
            if (ageCmp != 0) {
                return ageCmp;
            }
            return Integer.compare(b.chebyshevDistance(), a.chebyshevDistance());
        };
    }
}
