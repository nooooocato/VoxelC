package dev.voxelc.core.arena;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.function.IntUnaryOperator;
import java.util.function.LongPredicate;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * Single-authority flat compacted Structure-of-Arrays (SoA) residency tracker for {@link
 * VmaRegionArena}.
 *
 * <p>Replaces boxed {@code HashMap<SectionKey, ResidentSection>} graphs with primitive
 * open-addressed lookup ({@link SectionSlotIndex}), contiguous dense primary arrays ({@code
 * activeSlots}, {@code activePackedPosLod}, {@code activeLastUsedFrame} with {@code O(1)}
 * swap-remove), and bounded {@code O(K)} clock-hand pool eviction.
 */
final class ArenaResidentTracker {

    private static final int[] EMPTY_SLOTS = new int[0];
    private static final byte KIND_FREE = 0;
    private static final byte KIND_PRIMARY = 1;
    private static final byte KIND_CONTINUATION = 2;
    private static final int CLOCK_SCAN_BUDGET = 4096;
    private static final int MUTATION_DELTA_CAP = 256;
    private static final int MUTATION_DELTA_MASK = MUTATION_DELTA_CAP - 1;
    private static final int DELTA_CELL_AIR = -1;
    private static final int DELTA_CELL_OPAQUE_EMPTY = -2;
    private static final long DELTA_NOOP_KEY = Long.MIN_VALUE;

    private final SectionSlotIndex slotIndex = new SectionSlotIndex(1024);
    private final SectionSlotIndex opaqueEmptyIndex = new SectionSlotIndex(4096);
    private final ArenaRegionBuckets regionBuckets;

    // Dense primary arrays compacted to [0 .. residentCount - 1] via O(1) swap-remove.
    private final int[] activeSlots;
    private final long[] activePackedPosLod;
    private final long[] activeNodeKeys;
    private final int[] activeLastUsedFrame;
    private final int[] slotToDenseIdx;
    private int residentCount;
    private int continuationOwnerCount;
    private int evictionClockHand;
    private int rehydrateScanCursor;
    private int retentionMacroBucketCursor;

    // Flat per-slot primitive arrays indexed by ownerSlot [0 .. maxSections - 1].
    private final long[] slotPackedPosLod;
    private final long[] slotNodeKey;
    private final byte[] slotKind;
    private final int[] slotPrimaryOwner;
    private final int[] slotVoxelOffset;
    private final int[] slotVoxelCount;
    private final int[] slotGeneralOffset;
    private final int[] slotGeneralCount;
    private final short[] slotVisibilityMasks;
    private final short[] slotP0Count;
    private final byte[][] slotP0GeneralBytes;
    private final boolean[] slotNeedsP0Stream0Fallback;
    private final boolean[] slotStream1Stripped;
    private final int[] slotUploadFrame;
    private final int[] slotLastGpuVisibleFrame;
    private final int[][] primaryToContinuations;
    private final SectionMetaLayout.SectionMeta[] slotToMeta;
    private int lod0GeneralQuads;
    private int lod12GeneralQuads;
    private int stream1StrippedCount;
    private int residentFine1mSlots;

    // Reusable scratch for zero-allocation clock-hand / retention eviction.
    private final long[] clockScores;
    private final int[] clockContributions;
    private int[] evictionSlotScratch = new int[256];
    private long[] buddyBlockedBits = new long[0];
    private long[] buddyCandidateBits = new long[0];
    private long[] buddyHasLod0Bits = new long[0];
    private long[] buddyMinIdleInBlock = new long[0];

    private static final int Y_HIST_OFFSET = 256;
    private static final int Y_HIST_LEN = 512;
    private static final int Y_HIST_MASK = Y_HIST_LEN - 1;

    private final long[] deltaPackedPos = new long[MUTATION_DELTA_CAP];
    private final int[] deltaCellValue = new int[MUTATION_DELTA_CAP];
    private final int[] ySectionCounts = new int[Y_HIST_LEN];
    private int outOfRangeYCount;
    private long mutationVersion;
    private int minResidentY = Integer.MAX_VALUE;
    private int maxResidentY = Integer.MIN_VALUE;
    private boolean yBoundsDirty;

    ArenaResidentTracker(int maxSections) {
        this.regionBuckets = new ArenaRegionBuckets(maxSections);
        this.activeSlots = new int[maxSections];
        this.activePackedPosLod = new long[maxSections];
        this.activeNodeKeys = new long[maxSections];
        this.activeLastUsedFrame = new int[maxSections];
        this.slotToDenseIdx = new int[maxSections];
        Arrays.fill(this.slotToDenseIdx, -1);

        this.slotPackedPosLod = new long[maxSections];
        this.slotNodeKey = new long[maxSections];
        this.slotKind = new byte[maxSections];
        this.slotPrimaryOwner = new int[maxSections];
        Arrays.fill(this.slotPrimaryOwner, -1);
        this.slotVoxelOffset = new int[maxSections];
        this.slotVoxelCount = new int[maxSections];
        this.slotGeneralOffset = new int[maxSections];
        this.slotGeneralCount = new int[maxSections];
        this.slotVisibilityMasks = new short[maxSections];
        Arrays.fill(this.slotVisibilityMasks, SectionVisibilityBuilder.ALL_VISIBLE);
        this.slotP0Count = new short[maxSections];
        this.slotP0GeneralBytes = new byte[maxSections][];
        this.slotNeedsP0Stream0Fallback = new boolean[maxSections];
        this.slotStream1Stripped = new boolean[maxSections];
        this.slotUploadFrame = new int[maxSections];
        this.slotLastGpuVisibleFrame = new int[maxSections];
        Arrays.fill(this.slotLastGpuVisibleFrame, Integer.MIN_VALUE);
        this.primaryToContinuations = new int[maxSections][];
        this.slotToMeta = new SectionMetaLayout.SectionMeta[maxSections];
        this.clockScores = new long[128];
        this.clockContributions = new int[128];
    }

    static long packPosLod(int sx, int sy, int sz, int lod) {
        return (((long) sx & 0x3FFFFFL) << 42)
                | (((long) sz & 0x3FFFFFL) << 20)
                | (((long) sy & 0x1FFFFL) << 3)
                | ((long) lod & 0x7L);
    }

    static int unpackX(long packed) {
        return (int) (packed >> 42);
    }

    static int unpackY(long packed) {
        return (int) ((packed << 44) >> 47);
    }

    static int unpackZ(long packed) {
        return (int) ((packed << 22) >> 42);
    }

    static int unpackLod(long packed) {
        return (int) (packed & 0x7L);
    }

    int size() {
        return residentCount;
    }

    int residentFine1mSlots() {
        return residentFine1mSlots;
    }

    int[] activeSlotsArray() {
        return activeSlots;
    }

    long[] activePackedPosLodArray() {
        return activePackedPosLod;
    }

    long[] activeNodeKeysArray() {
        return activeNodeKeys;
    }

    short[] visibilityMasksArray() {
        return slotVisibilityMasks;
    }

    int p0CountAt(int primarySlot) {
        return (primarySlot >= 0 && primarySlot < slotP0Count.length)
                ? (slotP0Count[primarySlot] & 0xFFFF)
                : 0;
    }

    byte[] p0GeneralBytesAt(int primarySlot) {
        return (primarySlot >= 0 && primarySlot < slotP0GeneralBytes.length)
                ? slotP0GeneralBytes[primarySlot]
                : null;
    }

    boolean needsP0Stream0Fallback(int primarySlot) {
        return primarySlot >= 0
                && primarySlot < slotNeedsP0Stream0Fallback.length
                && slotNeedsP0Stream0Fallback[primarySlot];
    }

    void setP0Data(int primarySlot, int p0Count, byte[] p0Bytes) {
        if (primarySlot >= 0 && primarySlot < slotP0Count.length) {
            slotP0Count[primarySlot] = (short) Math.clamp(p0Count, 0, 0xFFFF);
            slotP0GeneralBytes[primarySlot] = p0Bytes;
            markNeedsP0Stream0Fallback(primarySlot, false);
        }
    }

    void markNeedsP0Stream0Fallback(int primarySlot, boolean needed) {
        if (primarySlot < 0 || primarySlot >= slotNeedsP0Stream0Fallback.length) {
            return;
        }
        slotNeedsP0Stream0Fallback[primarySlot] = needed;
    }

    void updateGeneralQuadsCompacted(
            int primarySlot,
            int newGenOffset,
            int newGenCount,
            SectionMetaLayout.SectionMeta updatedPrimaryMeta) {
        if (!isActive(primarySlot) || slotKind[primarySlot] != KIND_PRIMARY) {
            return;
        }
        int oldCount = slotGeneralCount[primarySlot];
        int lod = unpackLod(slotPackedPosLod[primarySlot]);
        slotGeneralOffset[primarySlot] = newGenOffset;
        slotGeneralCount[primarySlot] = newGenCount;
        setSlotStream1Stripped(primarySlot, true);
        if (updatedPrimaryMeta != null) {
            slotToMeta[primarySlot] = updatedPrimaryMeta;
        }
        int delta = Math.max(0, oldCount - newGenCount);
        if (lod == 0) {
            lod0GeneralQuads = Math.max(0, lod0GeneralQuads - delta);
        } else {
            lod12GeneralQuads = Math.max(0, lod12GeneralQuads - delta);
        }
    }

    int regionBucketCount() {
        return regionBuckets.activeBucketCount();
    }

    ArenaRegionBuckets.RegionBucket[] regionBucketsArray() {
        return regionBuckets.activeBucketsArray();
    }

    boolean isSlotHidden(int primarySlot) {
        return regionBuckets.isSlotHidden(primarySlot);
    }

    int hiddenSlotCount() {
        return regionBuckets.hiddenSlotCount();
    }

    boolean hidePrimarySlot(int primarySlot) {
        if (!isActive(primarySlot) || slotKind[primarySlot] != KIND_PRIMARY) {
            return false;
        }
        if (!regionBuckets.hideSlot(primarySlot)) {
            return false;
        }
        long nk = slotNodeKey[primarySlot];
        if (ArenaTierKeys.isL0Live(nk)) {
            long packed = slotPackedPosLod[primarySlot];
            int emptyMask =
                    opaqueEmptyIndex.getSlot(unpackX(packed), unpackY(packed), unpackZ(packed));
            recordMutationDelta(
                    packed,
                    emptyMask == SectionVisibilityBuilder.NONE_VISIBLE
                            ? DELTA_CELL_OPAQUE_EMPTY
                            : DELTA_CELL_AIR);
        } else {
            recordNoopMutationVersion();
        }
        return true;
    }

    boolean unhidePrimarySlot(int primarySlot) {
        if (!isActive(primarySlot) || slotKind[primarySlot] != KIND_PRIMARY) {
            return false;
        }
        if (!regionBuckets.unhideSlot(primarySlot)) {
            return false;
        }
        long nk = slotNodeKey[primarySlot];
        if (ArenaTierKeys.isL0Live(nk)) {
            recordMutationDelta(slotPackedPosLod[primarySlot], primarySlot);
        } else {
            recordNoopMutationVersion();
        }
        return true;
    }

    boolean containsKey(VmaRegionArena.SectionKey key) {
        return slotIndex.getSlot(key.sx(), key.sy(), key.sz()) >= 0;
    }

    boolean containsSection(int sx, int sy, int sz) {
        return slotIndex.getSlot(sx, sy, sz) >= 0;
    }

    int findSectionSlot(int sx, int sy, int sz) {
        return slotIndex.getSlot(sx, sy, sz);
    }

    int findNodeSlot(long nodeKey) {
        return slotIndex.getSlot(nodeKey);
    }

    long nodeKeyAtSlot(int slot) {
        return slotNodeKey[slot];
    }

    int voxelOffsetAt(int primarySlot) {
        return slotVoxelOffset[primarySlot];
    }

    int voxelCountAt(int primarySlot) {
        return slotVoxelCount[primarySlot];
    }

    int generalOffsetAt(int primarySlot) {
        return slotGeneralOffset[primarySlot];
    }

    int generalCountAt(int primarySlot) {
        return slotGeneralCount[primarySlot];
    }

    int lod0GeneralQuads() {
        return lod0GeneralQuads;
    }

    int lod12GeneralQuads() {
        return lod12GeneralQuads;
    }

    void recordGpuVisibility(int slot, long frameIndex) {
        if (!isActive(slot)) {
            return;
        }
        int primary = slotPrimaryOwner[slot];
        if (primary >= 0 && slotKind[primary] == KIND_PRIMARY) {
            int rbFrame = (int) frameIndex;
            // Recycled-slot safety: ignore delayed readback bits from frames before this primary
            // was uploaded.
            if (rbFrame - slotUploadFrame[primary] < 0) {
                return;
            }
            int prev = slotLastGpuVisibleFrame[primary];
            if (prev == Integer.MIN_VALUE || (rbFrame - prev) > 0) {
                slotLastGpuVisibleFrame[primary] = rbFrame;
            }
        }
    }

    int lastGpuVisibleFrameAt(int primarySlot) {
        return primarySlot >= 0 && primarySlot < slotLastGpuVisibleFrame.length
                ? slotLastGpuVisibleFrame[primarySlot]
                : Integer.MIN_VALUE;
    }

    /**
     * Returns {@code true} when {@code primarySlot} has passed upload warmup grace and was NOT
     * observed visible by GPU Hi-Z feedback within the last {@code occlusionGraceFrames} frames.
     */
    boolean isGpuOccluded(
            int primarySlot, long currentFrame, int warmupGraceFrames, int occlusionGraceFrames) {
        if (!isActive(primarySlot)
                || slotKind[primarySlot] != KIND_PRIMARY
                || regionBuckets.isSlotHidden(primarySlot)) {
            return false;
        }
        int cur32 = (int) currentFrame;
        if (cur32 - slotUploadFrame[primarySlot] < warmupGraceFrames) {
            return false;
        }
        int lastVis = slotLastGpuVisibleFrame[primarySlot];
        if (lastVis == Integer.MIN_VALUE) {
            return true;
        }
        return (cur32 - lastVis) > occlusionGraceFrames;
    }

    private void setSlotStream1Stripped(int primarySlot, boolean stripped) {
        if (primarySlot < 0 || primarySlot >= slotStream1Stripped.length) {
            return;
        }
        boolean prev = slotStream1Stripped[primarySlot];
        if (prev != stripped) {
            slotStream1Stripped[primarySlot] = stripped;
            stream1StrippedCount = Math.max(0, stream1StrippedCount + (stripped ? 1 : -1));
        }
    }

    void markStream1Stripped(int primarySlot, boolean stripped) {
        setSlotStream1Stripped(primarySlot, stripped);
    }

    int clearGeneralQuadsInPlace(
            int primarySlot, SectionMetaLayout.SectionMeta updatedPrimaryMeta) {
        if (!isActive(primarySlot) || slotKind[primarySlot] != KIND_PRIMARY) {
            return 0;
        }
        int oldCount = slotGeneralCount[primarySlot];
        int lod = unpackLod(slotPackedPosLod[primarySlot]);
        slotGeneralOffset[primarySlot] = 0;
        slotGeneralCount[primarySlot] = 0;
        slotP0Count[primarySlot] = 0;
        slotP0GeneralBytes[primarySlot] = null;
        markNeedsP0Stream0Fallback(primarySlot, false);
        setSlotStream1Stripped(primarySlot, true);
        if (updatedPrimaryMeta != null) {
            slotToMeta[primarySlot] = updatedPrimaryMeta;
        }
        if (lod == 0) {
            lod0GeneralQuads = Math.max(0, lod0GeneralQuads - oldCount);
        } else {
            lod12GeneralQuads = Math.max(0, lod12GeneralQuads - oldCount);
        }
        return oldCount;
    }

    /**
     * Selects {@code LOD >= 1} primary slots carrying {@code generalCount > 0} in strict 5-tier
     * strip-before-evict order ({@code FR-2b.3}):
     *
     * <ol>
     *   <li>Out-of-frustum {@code LOD >= 2}
     *   <li>Out-of-frustum {@code LOD 1}
     *   <li>In-frustum GPU-occluded {@code LOD >= 1}
     *   <li>In-frustum {@code LOD >= 2}
     *   <li>In-frustum {@code LOD 1}
     * </ol>
     */
    int selectLodGeneralStripVictims(
            VmaRegionArena.SectionKey protectedKey,
            int protectedShift,
            long[] pinnedNodeKeys,
            int pinnedCount,
            long currentFrame,
            boolean gpuFeedbackActive,
            int warmupGraceFrames,
            int occlusionGraceFrames,
            LongPredicate inFrustumNodeFn,
            VmaRegionArena.SectionCoordToInt chebyshevDistFn,
            int[] outSlots) {
        return selectLodGeneralStripVictims(
                protectedKey,
                protectedShift,
                pinnedNodeKeys,
                pinnedCount,
                currentFrame,
                gpuFeedbackActive,
                warmupGraceFrames,
                occlusionGraceFrames,
                inFrustumNodeFn,
                chebyshevDistFn,
                false,
                outSlots);
    }

    int selectLodGeneralStripVictims(
            VmaRegionArena.SectionKey protectedKey,
            int protectedShift,
            long[] pinnedNodeKeys,
            int pinnedCount,
            long currentFrame,
            boolean gpuFeedbackActive,
            int warmupGraceFrames,
            int occlusionGraceFrames,
            LongPredicate inFrustumNodeFn,
            VmaRegionArena.SectionCoordToInt chebyshevDistFn,
            boolean includeP0MixedSlots,
            int[] outSlots) {
        int n = residentCount;
        if (n <= 0 || outSlots.length == 0) {
            return 0;
        }
        int maxPicked = Math.min(outSlots.length, clockScores.length);
        int protX = protectedKey != null ? protectedKey.sx() : Integer.MIN_VALUE;
        int protY = protectedKey != null ? protectedKey.sy() : Integer.MIN_VALUE;
        int protZ = protectedKey != null ? protectedKey.sz() : Integer.MIN_VALUE;
        int picked = 0;
        long worstScore = Long.MAX_VALUE;
        int worstIdx = 0;

        for (int i = 0; i < n; i++) {
            int slot = activeSlots[i];
            int genCount = slotGeneralCount[slot];
            if (genCount <= 0 || regionBuckets.isSlotHidden(slot)) {
                continue;
            }
            if (!includeP0MixedSlots && (slotP0Count[slot] & 0xFFFF) > 0) {
                continue; // Tier-A protects P0 glass/portals whole!
            }
            long packed = activePackedPosLod[i];
            int lod = unpackLod(packed);
            if (lod <= 0) {
                continue; // Never strip LOD 0 in LOD>=1 strip-before-evict!
            }
            long nk = activeNodeKeys[i];
            if (isNodePinned(nk, pinnedNodeKeys, pinnedCount)) {
                continue;
            }
            int sx = unpackX(packed), sy = unpackY(packed), sz = unpackZ(packed);
            if (protectedKey != null
                    && sx == protX
                    && sy == protY
                    && sz == protZ
                    && (protectedShift < 0 || PackedNodeKey.nodeShift(nk) == protectedShift)) {
                continue;
            }
            boolean inFrustum = inFrustumNodeFn != null && inFrustumNodeFn.test(nk);
            boolean gpuOccluded =
                    inFrustum
                            && gpuFeedbackActive
                            && isGpuOccluded(
                                    slot, currentFrame, warmupGraceFrames, occlusionGraceFrames);
            int tierPriority;
            if (!inFrustum && lod >= 2) {
                tierPriority = 5; // Tier 1: Out-of-Frustum LOD 2+
            } else if (!inFrustum) {
                tierPriority = 4; // Tier 2: Out-of-Frustum LOD 1
            } else if (gpuOccluded) {
                tierPriority = 3; // Tier 3: In-Frustum GPU-Occluded LOD >= 1
            } else if (lod >= 2) {
                tierPriority = 2; // Tier 4: In-Frustum LOD 2+
            } else {
                tierPriority = 1; // Tier 5: In-Frustum LOD 1
            }
            int dist =
                    chebyshevDistFn != null
                            ? Math.clamp(
                                    computeNodeChebyshevDist(nk, sx, sy, sz, chebyshevDistFn),
                                    0,
                                    0xFFFF)
                            : 0;
            long score =
                    ((long) tierPriority << 56)
                            | ((long) lod << 48)
                            | ((long) dist << 24)
                            | (genCount & 0xFFFFFFL);
            if (picked < maxPicked) {
                outSlots[picked] = slot;
                clockScores[picked] = score;
                if (score < worstScore) {
                    worstScore = score;
                    worstIdx = picked;
                }
                picked++;
            } else if (score > worstScore) {
                outSlots[worstIdx] = slot;
                clockScores[worstIdx] = score;
                long nextMin = Long.MAX_VALUE;
                int nextIdx = 0;
                for (int k = 0; k < maxPicked; k++) {
                    if (clockScores[k] < nextMin) {
                        nextMin = clockScores[k];
                        nextIdx = k;
                    }
                }
                worstScore = nextMin;
                worstIdx = nextIdx;
            }
        }
        // Sort descending by score (highest strip priority first).
        for (int i = 1; i < picked; i++) {
            long sc = clockScores[i];
            int sl = outSlots[i];
            int j = i - 1;
            while (j >= 0 && clockScores[j] < sc) {
                clockScores[j + 1] = clockScores[j];
                outSlots[j + 1] = outSlots[j];
                j--;
            }
            clockScores[j + 1] = sc;
            outSlots[j + 1] = sl;
        }
        return picked;
    }

    int collectRehydratableStrippedSlots(int[] outSlots) {
        int n = residentCount;
        if (stream1StrippedCount <= 0 || n <= 0 || outSlots == null || outSlots.length == 0) {
            return 0;
        }
        int start = Math.floorMod(rehydrateScanCursor, n);
        int count = 0;
        int scanned = 0;
        for (; scanned < n && count < outSlots.length; scanned++) {
            int i = start + scanned;
            if (i >= n) {
                i -= n;
            }
            int slot = activeSlots[i];
            int lod = unpackLod(activePackedPosLod[i]);
            if (!regionBuckets.isSlotHidden(slot)
                    && slotStream1Stripped[slot]
                    && slotGeneralCount[slot] == 0
                    && (lod == 1 || lod == 2)) {
                outSlots[count++] = slot;
            }
        }
        rehydrateScanCursor = (start + scanned) % n;
        return count;
    }

    void recordUpload(
            VmaRegionArena.SectionKey key,
            long nodeKey,
            int sectionSlot,
            int voxelOffset,
            int voxelCount,
            int generalOffset,
            int generalCount,
            int lodLevel,
            SectionMetaLayout.SectionMeta primaryMeta,
            int[] continuationSlots,
            SectionMetaLayout.SectionMeta[] continuationMetas,
            long frameIndex,
            short visibilityMask) {
        int prevSlot = slotIndex.getSlot(nodeKey);
        if (prevSlot >= 0) {
            removePrimarySlotInternal(prevSlot, false);
        }
        clearContinuationEntries(sectionSlot);

        long packed = packPosLod(key.sx(), key.sy(), key.sz(), lodLevel);
        int frame32 = (int) frameIndex;
        slotIndex.put(nodeKey, sectionSlot);
        if (ArenaTierKeys.isL0Live(nodeKey)) {
            opaqueEmptyIndex.remove(nodeKey);
        }

        int denseIdx = residentCount++;
        activeSlots[denseIdx] = sectionSlot;
        activePackedPosLod[denseIdx] = packed;
        activeNodeKeys[denseIdx] = nodeKey;
        activeLastUsedFrame[denseIdx] = frame32;
        slotToDenseIdx[sectionSlot] = denseIdx;
        boolean hasCont = continuationSlots != null && continuationSlots.length > 0;
        regionBuckets.addPrimarySlot(
                sectionSlot, packed, nodeKey, key.sx(), key.sy(), key.sz(), hasCont);

        slotPackedPosLod[sectionSlot] = packed;
        slotNodeKey[sectionSlot] = nodeKey;
        slotKind[sectionSlot] = KIND_PRIMARY;
        slotPrimaryOwner[sectionSlot] = sectionSlot;
        slotVoxelOffset[sectionSlot] = voxelOffset;
        slotVoxelCount[sectionSlot] = voxelCount;
        slotGeneralOffset[sectionSlot] = generalOffset;
        slotGeneralCount[sectionSlot] = generalCount;
        slotVisibilityMasks[sectionSlot] = visibilityMask;
        setSlotStream1Stripped(sectionSlot, false);
        slotUploadFrame[sectionSlot] = frame32;
        slotLastGpuVisibleFrame[sectionSlot] = frame32;
        slotToMeta[sectionSlot] = primaryMeta;
        if (primaryMeta != null && SectionMetaLayout.isFine1mCells(primaryMeta.lodAndFlags())) {
            residentFine1mSlots++;
        }
        if (lodLevel == 0) {
            lod0GeneralQuads += generalCount;
        } else {
            lod12GeneralQuads += generalCount;
        }

        int[] safeCont =
                (continuationSlots != null && continuationSlots.length > 0)
                        ? continuationSlots
                        : EMPTY_SLOTS;
        primaryToContinuations[sectionSlot] = safeCont;
        if (safeCont.length > 0) {
            continuationOwnerCount++;
        }
        for (int i = 0; i < safeCont.length; i++) {
            int cs = safeCont[i];
            slotPackedPosLod[cs] = packed;
            slotNodeKey[cs] = nodeKey;
            slotKind[cs] = KIND_CONTINUATION;
            slotPrimaryOwner[cs] = sectionSlot;
            slotVisibilityMasks[cs] = visibilityMask;
            slotToMeta[cs] = continuationMetas[i];
        }

        int addSy = key.sy();
        int addYIdx = addSy + Y_HIST_OFFSET;
        if ((addYIdx & ~Y_HIST_MASK) == 0) {
            ySectionCounts[addYIdx]++;
        } else {
            outOfRangeYCount++;
        }
        if (residentCount == 1) {
            minResidentY = addSy;
            maxResidentY = addSy;
            yBoundsDirty = false;
        } else if (!yBoundsDirty) {
            if (addSy < minResidentY) {
                minResidentY = addSy;
            }
            if (addSy > maxResidentY) {
                maxResidentY = addSy;
            }
        }
        if (ArenaTierKeys.isL0Live(nodeKey)) {
            recordMutationDelta(packed, sectionSlot);
        } else {
            recordNoopMutationVersion();
        }
    }

    boolean removePrimarySlot(int primarySlot) {
        if (primarySlot < 0
                || primarySlot >= slotKind.length
                || slotKind[primarySlot] != KIND_PRIMARY) {
            return false;
        }
        removePrimarySlotInternal(primarySlot, true);
        return true;
    }

    private void removePrimarySlotInternal(int primarySlot, boolean removeFromIndex) {
        long packed = slotPackedPosLod[primarySlot];
        long removedNk = slotNodeKey[primarySlot];
        int sx = unpackX(packed);
        int sy = unpackY(packed);
        int sz = unpackZ(packed);
        if (removeFromIndex) {
            slotIndex.remove(removedNk);
        }

        int denseIdx = slotToDenseIdx[primarySlot];
        boolean hadCont = continuationSlots(primarySlot).length > 0;
        regionBuckets.removePrimarySlot(primarySlot, hadCont);
        if (denseIdx >= 0) {
            int lastIdx = --residentCount;
            if (denseIdx != lastIdx) {
                int movedSlot = activeSlots[lastIdx];
                activeSlots[denseIdx] = movedSlot;
                activePackedPosLod[denseIdx] = activePackedPosLod[lastIdx];
                activeNodeKeys[denseIdx] = activeNodeKeys[lastIdx];
                activeLastUsedFrame[denseIdx] = activeLastUsedFrame[lastIdx];
                slotToDenseIdx[movedSlot] = denseIdx;
            }
            slotToDenseIdx[primarySlot] = -1;
            if (evictionClockHand >= residentCount) {
                evictionClockHand = 0;
            }
        }

        if (continuationSlots(primarySlot).length > 0) {
            continuationOwnerCount = Math.max(0, continuationOwnerCount - 1);
        }
        clearContinuationEntries(primarySlot);
        clearPrimaryMetadata(primarySlot);
        markYBoundsAfterRemoval(sy);
        if (removeFromIndex && ArenaTierKeys.isL0Live(removedNk)) {
            int emptyMask = opaqueEmptyIndex.getSlot(sx, sy, sz);
            recordMutationDelta(
                    packed,
                    emptyMask == SectionVisibilityBuilder.NONE_VISIBLE
                            ? DELTA_CELL_OPAQUE_EMPTY
                            : DELTA_CELL_AIR);
        } else {
            recordNoopMutationVersion();
        }
    }

    private void clearPrimaryMetadata(int slot) {
        int oldGen = slotGeneralCount[slot];
        int oldLod = unpackLod(slotPackedPosLod[slot]);
        SectionMetaLayout.SectionMeta prevMeta = slotToMeta[slot];
        if (prevMeta != null && SectionMetaLayout.isFine1mCells(prevMeta.lodAndFlags())) {
            residentFine1mSlots = Math.max(0, residentFine1mSlots - 1);
        }
        if (oldGen > 0) {
            if (oldLod == 0) {
                lod0GeneralQuads = Math.max(0, lod0GeneralQuads - oldGen);
            } else {
                lod12GeneralQuads = Math.max(0, lod12GeneralQuads - oldGen);
            }
        }
        primaryToContinuations[slot] = null;
        slotToDenseIdx[slot] = -1;
        slotVoxelOffset[slot] = 0;
        slotVoxelCount[slot] = 0;
        slotGeneralOffset[slot] = 0;
        slotGeneralCount[slot] = 0;
        slotP0Count[slot] = 0;
        slotP0GeneralBytes[slot] = null;
        markNeedsP0Stream0Fallback(slot, false);
        setSlotStream1Stripped(slot, false);
        slotUploadFrame[slot] = 0;
        slotLastGpuVisibleFrame[slot] = Integer.MIN_VALUE;
        clearSlotHeader(slot);
    }

    private void clearSlotHeader(int slot) {
        slotKind[slot] = KIND_FREE;
        slotPrimaryOwner[slot] = -1;
        slotPackedPosLod[slot] = 0L;
        slotNodeKey[slot] = 0L;
        slotToMeta[slot] = null;
        slotVisibilityMasks[slot] = SectionVisibilityBuilder.ALL_VISIBLE;
    }

    private void clearContinuationEntries(int primarySlot) {
        for (int oldCs : continuationSlots(primarySlot)) {
            if (oldCs >= 0 && oldCs < slotKind.length) {
                clearSlotHeader(oldCs);
            }
        }
    }

    boolean hasAnyContinuations() {
        return continuationOwnerCount > 0;
    }

    int[] continuationSlots(int primarySlot) {
        if (primarySlot < 0 || primarySlot >= primaryToContinuations.length) {
            return EMPTY_SLOTS;
        }
        int[] slots = primaryToContinuations[primarySlot];
        return slots != null ? slots : EMPTY_SLOTS;
    }

    SectionMetaLayout.SectionMeta metaAtSlot(int slot) {
        return (slot >= 0 && slot < slotToMeta.length) ? slotToMeta[slot] : null;
    }

    void updateSlotMeta(int slot, SectionMetaLayout.SectionMeta meta, long frameIndex) {
        if (slot < 0 || slot >= slotToMeta.length) {
            return;
        }
        slotToMeta[slot] = meta;
        int owner = slotPrimaryOwner[slot];
        int dense = owner >= 0 ? slotToDenseIdx[owner] : -1;
        if (dense >= 0) {
            int f32 = (int) frameIndex;
            if (activeLastUsedFrame[dense] - f32 < 0) {
                activeLastUsedFrame[dense] = f32;
            }
        }
    }

    void recordEmptyMask(VmaRegionArena.SectionKey key, short visibilityMask) {
        if (visibilityMask != SectionVisibilityBuilder.ALL_VISIBLE) {
            opaqueEmptyIndex.put(key.sx(), key.sy(), key.sz(), visibilityMask & 0x7FFF);
            if (slotIndex.getSlot(key.sx(), key.sy(), key.sz()) < 0) {
                recordMutationDelta(
                        packPosLod(key.sx(), key.sy(), key.sz(), 0),
                        visibilityMask == SectionVisibilityBuilder.NONE_VISIBLE
                                ? DELTA_CELL_OPAQUE_EMPTY
                                : DELTA_CELL_AIR);
            } else {
                recordNoopMutationVersion();
            }
        } else if (opaqueEmptyIndex.getSlot(key.sx(), key.sy(), key.sz()) >= 0) {
            opaqueEmptyIndex.remove(key.sx(), key.sy(), key.sz());
            if (slotIndex.getSlot(key.sx(), key.sy(), key.sz()) < 0) {
                recordMutationDelta(packPosLod(key.sx(), key.sy(), key.sz(), 0), DELTA_CELL_AIR);
            } else {
                recordNoopMutationVersion();
            }
        }
    }

    private void recordNoopMutationVersion() {
        recordMutationDelta(DELTA_NOOP_KEY, DELTA_CELL_AIR);
    }

    private void recordMutationDelta(long packedPos, int cellValue) {
        long nextVer = ++mutationVersion;
        int idx = (int) (nextVer & MUTATION_DELTA_MASK);
        deltaPackedPos[idx] = packedPos;
        deltaCellValue[idx] = cellValue;
    }

    boolean applyMutationDeltasToWindow(
            long fromVersionExclusive,
            int winMinX,
            int winMinY,
            int winMinZ,
            int dimXz,
            int dimY,
            int[] slotWindow) {
        long delta = mutationVersion - fromVersionExclusive;
        if (delta < 0L || delta > MUTATION_DELTA_CAP) {
            return false;
        }
        int sliceXz = dimXz * dimXz;
        for (long v = fromVersionExclusive + 1L; v <= mutationVersion; v++) {
            int idx = (int) (v & MUTATION_DELTA_MASK);
            long packed = deltaPackedPos[idx];
            if (packed == DELTA_NOOP_KEY) {
                continue;
            }
            int lx = unpackX(packed) - winMinX;
            int ly = unpackY(packed) - winMinY;
            int lz = unpackZ(packed) - winMinZ;
            if ((lx | ly | lz) >= 0 && lx < dimXz && ly < dimY && lz < dimXz) {
                slotWindow[ly * sliceXz + lz * dimXz + lx] = deltaCellValue[idx];
            }
        }
        return true;
    }

    int emptySectionVisibilityMask(int sx, int sy, int sz) {
        return opaqueEmptyIndex.getSlot(sx, sy, sz);
    }

    int opaqueEmptyCount() {
        return opaqueEmptyIndex.size();
    }

    void stampOpaqueEmptyIntoWindow(
            int winMinX,
            int winMinY,
            int winMinZ,
            int dimXz,
            int dimY,
            int[] outWindow,
            int sentinel) {
        opaqueEmptyIndex.stampValuesIntoWindow(
                winMinX,
                winMinY,
                winMinZ,
                dimXz,
                dimY,
                SectionVisibilityBuilder.NONE_VISIBLE,
                outWindow,
                sentinel);
    }

    void touchSectionSlots(int[] slots, int count, long frameIndex) {
        touchSectionSlotsStrided(slots, count, frameIndex, 1, 0);
    }

    void touchSectionSlotsStrided(int[] slots, int count, long frameIndex, int stride, int phase) {
        Objects.requireNonNull(slots, "slots");
        int limit = Math.min(count, slots.length);
        int step = Math.max(1, stride);
        int start = Math.floorMod(phase, step);
        int f32 = (int) frameIndex;
        int maxSlots = slotToDenseIdx.length;
        int[] denseLookup = slotToDenseIdx;
        int[] lastUsed = activeLastUsedFrame;
        if (continuationOwnerCount == 0) {
            for (int i = start; i < limit; i += step) {
                int slot = slots[i];
                if (slot >= 0 && slot < maxSlots) {
                    int dense = denseLookup[slot];
                    if (dense >= 0 && (lastUsed[dense] - f32) < 0) {
                        lastUsed[dense] = f32;
                    }
                }
            }
            return;
        }
        int[] owners = slotPrimaryOwner;
        for (int i = start; i < limit; i += step) {
            int slot = slots[i];
            if (slot < 0 || slot >= maxSlots) {
                continue;
            }
            int owner = owners[slot];
            if (owner >= 0) {
                int dense = denseLookup[owner];
                if (dense >= 0 && (lastUsed[dense] - f32) < 0) {
                    lastUsed[dense] = f32;
                }
            }
        }
    }

    long slotLastUsedFrame(int slot) {
        if (slot < 0 || slot >= slotPrimaryOwner.length) {
            return 0L;
        }
        int owner = slotPrimaryOwner[slot];
        int dense = owner >= 0 ? slotToDenseIdx[owner] : -1;
        return dense >= 0 ? Integer.toUnsignedLong(activeLastUsedFrame[dense]) : 0L;
    }

    long mutationVersion() {
        return mutationVersion;
    }

    short visibilityMask(int slot) {
        return (slot < 0 || slot >= slotVisibilityMasks.length || slotKind[slot] == KIND_FREE)
                ? SectionVisibilityBuilder.ALL_VISIBLE
                : slotVisibilityMasks[slot];
    }

    int minResidentY() {
        ensureYBounds();
        return minResidentY;
    }

    int maxResidentY() {
        ensureYBounds();
        return maxResidentY;
    }

    boolean isActive(int slot) {
        return slot >= 0 && slot < slotKind.length && slotKind[slot] != KIND_FREE;
    }

    int sectionX(int slot) {
        return slotKind[slot] != KIND_FREE ? unpackX(slotPackedPosLod[slot]) : 0;
    }

    int sectionY(int slot) {
        return slotKind[slot] != KIND_FREE ? unpackY(slotPackedPosLod[slot]) : 0;
    }

    int sectionZ(int slot) {
        return slotKind[slot] != KIND_FREE ? unpackZ(slotPackedPosLod[slot]) : 0;
    }

    int sectionLod(int slot) {
        return isActive(slot) ? unpackLod(slotPackedPosLod[slot]) : 0;
    }

    VmaRegionArena.ResidentSection residentAtSlot(int slot) {
        if (!isActive(slot)) return null;
        int primary = slotPrimaryOwner[slot];
        if (primary < 0 || slotKind[primary] != KIND_PRIMARY) return null;
        long packed = slotPackedPosLod[primary];
        int dense = slotToDenseIdx[primary];
        long lastUsed = dense >= 0 ? Integer.toUnsignedLong(activeLastUsedFrame[dense]) : 0L;
        return new VmaRegionArena.ResidentSection(
                new VmaRegionArena.SectionKey(unpackX(packed), unpackY(packed), unpackZ(packed)),
                primary,
                slotVoxelOffset[primary],
                slotVoxelCount[primary],
                slotGeneralOffset[primary],
                slotGeneralCount[primary],
                lastUsed);
    }

    Optional<VmaRegionArena.ResidentSection> findSection(VmaRegionArena.SectionKey key) {
        int slot = slotIndex.getSlot(key.sx(), key.sy(), key.sz());
        return slot >= 0 ? Optional.ofNullable(residentAtSlot(slot)) : Optional.empty();
    }

    /**
     * Bounded {@code O(K)} clock-hand eviction selector scanning contiguous dense arrays ({@code
     * activeSlots}, {@code activePackedPosLod}, {@code activeLastUsedFrame}) without full {@code
     * HashMap} traversal or {@code ArrayList.sort}.
     *
     * @return number of evictable primary slots written into {@code outSlots} (ordered
     *     oldest/coarsest first)
     */
    int selectClockEvictionSlots(
            IntUnaryOperator slotContributionFn,
            VmaRegionArena.SectionKey protectedKey,
            int incomingLodLevel,
            long currentFrame,
            long minIdleProtectionFrames,
            int neededPoolUnits,
            Predicate<VmaRegionArena.SectionKey> inFrustumFn,
            ToIntFunction<VmaRegionArena.SectionKey> chebyshevDistFn,
            int[] outSlots) {
        return selectClockEvictionSlots(
                slotContributionFn,
                protectedKey,
                null,
                0,
                incomingLodLevel,
                currentFrame,
                minIdleProtectionFrames,
                neededPoolUnits,
                inFrustumFn,
                chebyshevDistFn,
                outSlots);
    }

    int selectClockEvictionSlots(
            IntUnaryOperator slotContributionFn,
            VmaRegionArena.SectionKey protectedKey,
            long[] pinnedNodeKeys,
            int pinnedCount,
            int incomingLodLevel,
            long currentFrame,
            long minIdleProtectionFrames,
            int neededPoolUnits,
            Predicate<VmaRegionArena.SectionKey> inFrustumFn,
            ToIntFunction<VmaRegionArena.SectionKey> chebyshevDistFn,
            int[] outSlots) {
        return selectClockEvictionSlots(
                slotContributionFn,
                protectedKey,
                pinnedNodeKeys,
                pinnedCount,
                incomingLodLevel,
                currentFrame,
                minIdleProtectionFrames,
                neededPoolUnits,
                true,
                (sx, sy, sz) -> inFrustumFn.test(new VmaRegionArena.SectionKey(sx, sy, sz)),
                (sx, sy, sz) ->
                        chebyshevDistFn.applyAsInt(new VmaRegionArena.SectionKey(sx, sy, sz)),
                outSlots);
    }

    int selectClockEvictionSlots(
            IntUnaryOperator slotContributionFn,
            VmaRegionArena.SectionKey protectedKey,
            long[] pinnedNodeKeys,
            int pinnedCount,
            int incomingLodLevel,
            long currentFrame,
            long minIdleProtectionFrames,
            int neededPoolUnits,
            boolean requireFullDeficit,
            VmaRegionArena.SectionCoordPredicate inFrustumFn,
            VmaRegionArena.SectionCoordToInt chebyshevDistFn,
            int[] outSlots) {
        LongPredicate nodeFrustum =
                inFrustumFn != null
                        ? nk ->
                                inFrustumFn.test(
                                        PackedNodeKey.originSectionX(nk),
                                        PackedNodeKey.originSectionY(nk),
                                        PackedNodeKey.originSectionZ(nk))
                        : nk -> false;
        return selectClockEvictionSlots(
                slotContributionFn,
                protectedKey,
                -1,
                pinnedNodeKeys,
                pinnedCount,
                incomingLodLevel,
                currentFrame,
                minIdleProtectionFrames,
                neededPoolUnits,
                requireFullDeficit,
                false,
                0,
                0,
                nodeFrustum,
                chebyshevDistFn,
                outSlots);
    }

    int selectClockEvictionSlots(
            IntUnaryOperator slotContributionFn,
            VmaRegionArena.SectionKey protectedKey,
            int protectedShift,
            long[] pinnedNodeKeys,
            int pinnedCount,
            int incomingLodLevel,
            long currentFrame,
            long minIdleProtectionFrames,
            int neededPoolUnits,
            boolean requireFullDeficit,
            boolean requireGpuOccluded,
            int gpuWarmupGraceFrames,
            int gpuOcclusionGraceFrames,
            LongPredicate inFrustumNodeFn,
            VmaRegionArena.SectionCoordToInt chebyshevDistFn,
            int[] outSlots) {
        int n = residentCount;
        if (n <= 0 || outSlots.length == 0) {
            return 0;
        }
        int maxPicked = Math.min(outSlots.length, clockScores.length);
        int curFrame32 = (int) currentFrame;
        int minIdle32 = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, minIdleProtectionFrames));
        int protX = protectedKey != null ? protectedKey.sx() : Integer.MIN_VALUE;
        int protY = protectedKey != null ? protectedKey.sy() : Integer.MIN_VALUE;
        int protZ = protectedKey != null ? protectedKey.sz() : Integer.MIN_VALUE;

        int picked = 0;
        long retainedContribution = 0L;
        long worstPickedScore = Long.MAX_VALUE;
        int worstPickedIdx = 0;

        int start = evictionClockHand % n;
        int firstPassLimit = Math.min(n, CLOCK_SCAN_BUDGET);
        int cursor = start;
        for (int pass = 0; pass < 2; pass++) {
            int steps = (pass == 0) ? firstPassLimit : (n - firstPassLimit);
            for (int step = 0; step < steps; step++) {
                int slot = activeSlots[cursor];
                long packed = activePackedPosLod[cursor];
                long nk = activeNodeKeys[cursor];
                int lastUsed = activeLastUsedFrame[cursor];
                cursor++;
                if (cursor == n) {
                    cursor = 0;
                }
                if (regionBuckets.isSlotHidden(slot)
                        || isNodePinned(nk, pinnedNodeKeys, pinnedCount)) {
                    continue;
                }
                int idle = curFrame32 - lastUsed;
                if (idle < minIdle32) {
                    continue;
                }
                int secLod = unpackLod(packed);
                if (secLod == 0 && incomingLodLevel > 0) {
                    continue;
                }
                if (requireGpuOccluded
                        && !isGpuOccluded(
                                slot,
                                currentFrame,
                                gpuWarmupGraceFrames,
                                gpuOcclusionGraceFrames)) {
                    continue;
                }
                int contribution = slotContributionFn.applyAsInt(slot);
                if (contribution <= 0) {
                    continue;
                }
                int sx = unpackX(packed);
                int sy = unpackY(packed);
                int sz = unpackZ(packed);
                if (protectedKey != null
                        && sx == protX
                        && sy == protY
                        && sz == protZ
                        && (protectedShift < 0 || PackedNodeKey.nodeShift(nk) == protectedShift)) {
                    continue;
                }
                if (inFrustumNodeFn != null && inFrustumNodeFn.test(nk)) {
                    continue;
                }
                int dist = computeNodeChebyshevDist(nk, sx, sy, sz, chebyshevDistFn);
                // Higher score = better eviction victim (higher LOD, farther distance, older idle
                // frame).
                long score =
                        ((long) secLod << 56)
                                | ((long) Math.clamp(dist, 0, 0xFFFFFF) << 32)
                                | Integer.toUnsignedLong(Math.max(0, idle));
                if (picked < maxPicked) {
                    outSlots[picked] = slot;
                    clockScores[picked] = score;
                    clockContributions[picked] = contribution;
                    retainedContribution += contribution;
                    if (score < worstPickedScore) {
                        worstPickedScore = score;
                        worstPickedIdx = picked;
                    }
                    picked++;
                } else if (score > worstPickedScore) {
                    retainedContribution +=
                            (long) contribution - clockContributions[worstPickedIdx];
                    outSlots[worstPickedIdx] = slot;
                    clockScores[worstPickedIdx] = score;
                    clockContributions[worstPickedIdx] = contribution;
                    long nextMin = Long.MAX_VALUE;
                    int nextIdx = 0;
                    for (int i = 0; i < maxPicked; i++) {
                        if (clockScores[i] < nextMin) {
                            nextMin = clockScores[i];
                            nextIdx = i;
                        }
                    }
                    worstPickedScore = nextMin;
                    worstPickedIdx = nextIdx;
                }
            }
            if (retainedContribution >= neededPoolUnits
                    || (!requireFullDeficit && picked >= maxPicked)
                    || firstPassLimit == n) {
                break;
            }
        }
        evictionClockHand = cursor;
        if (picked == 0 || (requireFullDeficit && retainedContribution < neededPoolUnits)) {
            return 0;
        }
        // Sort only the tiny picked K <= 128 victim list descending by score (insertion sort, 0
        // alloc).
        for (int i = 1; i < picked; i++) {
            long sc = clockScores[i];
            int sl = outSlots[i];
            int j = i - 1;
            while (j >= 0 && clockScores[j] < sc) {
                clockScores[j + 1] = clockScores[j];
                outSlots[j + 1] = outSlots[j];
                j--;
            }
            clockScores[j + 1] = sc;
            outSlots[j + 1] = sl;
        }
        return picked;
    }

    /**
     * Selects all active primary slots overlapping a single {@code blockSizeQuads}-aligned buddy
     * block whose occupants are 100% cold-evictable (no pinned/protected/hot/in-frustum sections,
     * and no {@code LOD 0} sections when {@code incomingLodLevel > 0}) and free of retired-pending
     * bundles. Prefers blocks holding only {@code LOD >= 1} horizon sections before touching {@code
     * LOD 0}.
     */
    int selectBuddyBlockEvictionSlots(
            boolean generalPool,
            SizeClassSlabAllocator alloc,
            int blockSizeQuads,
            DeferredArenaFreeRing deferredFreeRing,
            VmaRegionArena.SectionKey protectedKey,
            long[] pinnedNodeKeys,
            int pinnedCount,
            int incomingLodLevel,
            long currentFrame,
            long minIdleProtectionFrames,
            VmaRegionArena.SectionCoordPredicate inFrustumFn) {
        return selectBuddyBlockEvictionSlots(
                generalPool,
                alloc,
                blockSizeQuads,
                deferredFreeRing,
                protectedKey,
                pinnedNodeKeys,
                pinnedCount,
                incomingLodLevel,
                currentFrame,
                minIdleProtectionFrames,
                false,
                false,
                inFrustumFn);
    }

    int selectBuddyBlockEvictionSlots(
            boolean generalPool,
            SizeClassSlabAllocator alloc,
            int blockSizeQuads,
            DeferredArenaFreeRing deferredFreeRing,
            VmaRegionArena.SectionKey protectedKey,
            long[] pinnedNodeKeys,
            int pinnedCount,
            int incomingLodLevel,
            long currentFrame,
            long minIdleProtectionFrames,
            boolean allowHorizonYield,
            VmaRegionArena.SectionCoordPredicate inFrustumFn) {
        return selectBuddyBlockEvictionSlots(
                generalPool,
                alloc,
                blockSizeQuads,
                deferredFreeRing,
                protectedKey,
                pinnedNodeKeys,
                pinnedCount,
                incomingLodLevel,
                currentFrame,
                minIdleProtectionFrames,
                allowHorizonYield,
                false,
                inFrustumFn);
    }

    int selectBuddyBlockEvictionSlots(
            boolean generalPool,
            SizeClassSlabAllocator alloc,
            int blockSizeQuads,
            DeferredArenaFreeRing deferredFreeRing,
            VmaRegionArena.SectionKey protectedKey,
            long[] pinnedNodeKeys,
            int pinnedCount,
            int incomingLodLevel,
            long currentFrame,
            long minIdleProtectionFrames,
            boolean allowHorizonYield,
            boolean allowOutOfFrustumAgeBypass,
            VmaRegionArena.SectionCoordPredicate inFrustumFn) {
        int n = residentCount;
        if (n <= 0 || blockSizeQuads <= 0 || Integer.bitCount(blockSizeQuads) != 1) {
            return 0;
        }
        int blockShift = Integer.numberOfTrailingZeros(blockSizeQuads);
        int numBlocks = alloc.capacity() >>> blockShift;
        if (numBlocks <= 0) {
            return 0;
        }
        int words = (numBlocks + 63) >>> 6;
        if (buddyBlockedBits.length < words) {
            buddyBlockedBits = new long[words];
            buddyCandidateBits = new long[words];
            buddyHasLod0Bits = new long[words];
        } else {
            Arrays.fill(buddyBlockedBits, 0, words, 0L);
            Arrays.fill(buddyCandidateBits, 0, words, 0L);
            Arrays.fill(buddyHasLod0Bits, 0, words, 0L);
        }
        if (allowOutOfFrustumAgeBypass) {
            if (buddyMinIdleInBlock.length < numBlocks) {
                buddyMinIdleInBlock = new long[numBlocks];
            }
            Arrays.fill(buddyMinIdleInBlock, 0, numBlocks, Long.MAX_VALUE);
        }
        if (deferredFreeRing != null) {
            deferredFreeRing.markRetiredBlocksBlocked(
                    generalPool, blockShift, alloc, buddyBlockedBits, numBlocks);
        }
        int curFrame32 = (int) currentFrame;
        int minIdle32 = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, minIdleProtectionFrames));
        int protX = protectedKey != null ? protectedKey.sx() : Integer.MIN_VALUE;
        int protY = protectedKey != null ? protectedKey.sy() : Integer.MIN_VALUE;
        int protZ = protectedKey != null ? protectedKey.sz() : Integer.MIN_VALUE;

        for (int i = 0; i < n; i++) {
            int slot = activeSlots[i];
            int count = generalPool ? slotGeneralCount[slot] : slotVoxelCount[slot];
            int offset = generalPool ? slotGeneralOffset[slot] : slotVoxelOffset[slot];
            if (count <= 0 || offset < 0) {
                continue;
            }
            int slab = alloc.slabSizeFor(count);
            int bStart = offset >>> blockShift;
            int bEnd = Math.min(numBlocks - 1, (offset + slab - 1) >>> blockShift);
            long packed = activePackedPosLod[i];
            int secLod = unpackLod(packed);
            int sx = unpackX(packed);
            int sy = unpackY(packed);
            int sz = unpackZ(packed);
            long idle = Integer.toUnsignedLong(curFrame32 - activeLastUsedFrame[i]);
            boolean horizonCanYield = allowHorizonYield && incomingLodLevel == 0 && secLod > 0;
            boolean outOfFrustumAgeOk = allowOutOfFrustumAgeBypass && incomingLodLevel == 0;
            boolean ageBlocked = !horizonCanYield && !outOfFrustumAgeOk && idle < minIdle32;
            boolean frustumBlocked = !horizonCanYield && inFrustumFn.test(sx, sy, sz);
            boolean blocked =
                    regionBuckets.isSlotHidden(slot)
                            || isNodePinned(activeNodeKeys[i], pinnedNodeKeys, pinnedCount)
                            || (secLod == 0 && incomingLodLevel > 0)
                            || (protectedKey != null && sx == protX && sy == protY && sz == protZ)
                            || ageBlocked
                            || frustumBlocked;
            for (int blk = bStart; blk <= bEnd; blk++) {
                int w = blk >>> 6;
                long bit = 1L << (blk & 63);
                if (blocked) {
                    buddyBlockedBits[w] |= bit;
                } else {
                    buddyCandidateBits[w] |= bit;
                    if (secLod == 0) {
                        buddyHasLod0Bits[w] |= bit;
                    }
                    if (allowOutOfFrustumAgeBypass && idle < buddyMinIdleInBlock[blk]) {
                        buddyMinIdleInBlock[blk] = idle;
                    }
                }
            }
        }

        int startBlock = Math.floorMod(evictionClockHand, numBlocks);
        int chosenBlock =
                findCleanBuddyBlock(startBlock, numBlocks, true, allowOutOfFrustumAgeBypass);
        if (chosenBlock < 0) {
            chosenBlock =
                    findCleanBuddyBlock(startBlock, numBlocks, false, allowOutOfFrustumAgeBypass);
        }
        if (chosenBlock < 0) {
            return 0;
        }
        evictionClockHand = (chosenBlock + 1) % numBlocks;

        int outCount = 0;
        for (int i = 0; i < n; i++) {
            int slot = activeSlots[i];
            int count = generalPool ? slotGeneralCount[slot] : slotVoxelCount[slot];
            int offset = generalPool ? slotGeneralOffset[slot] : slotVoxelOffset[slot];
            if (count <= 0 || offset < 0) {
                continue;
            }
            int slab = alloc.slabSizeFor(count);
            int bStart = offset >>> blockShift;
            int bEnd = (offset + slab - 1) >>> blockShift;
            if (bStart <= chosenBlock && chosenBlock <= bEnd) {
                outCount = appendEvictionSlot(outCount, slot);
            }
        }
        return outCount;
    }

    private int findCleanBuddyBlock(
            int startBlock, int numBlocks, boolean requireNoLod0, boolean preferOldestIdle) {
        int bestBlock = -1;
        long bestMinIdle = -1L;
        for (int pass = 0; pass < 2; pass++) {
            int from = (pass == 0) ? startBlock : 0;
            int to = (pass == 0) ? numBlocks : startBlock;
            for (int blk = from; blk < to; blk++) {
                int w = blk >>> 6;
                long bit = 1L << (blk & 63);
                if ((buddyBlockedBits[w] & bit) == 0L
                        && (buddyCandidateBits[w] & bit) != 0L
                        && (!requireNoLod0 || (buddyHasLod0Bits[w] & bit) == 0L)) {
                    if (!preferOldestIdle) {
                        return blk;
                    }
                    long minIdle = buddyMinIdleInBlock[blk];
                    if (minIdle > bestMinIdle) {
                        bestMinIdle = minIdle;
                        bestBlock = blk;
                    }
                }
            }
        }
        return bestBlock;
    }

    /**
     * Selects retained {@code L0_LIVE} primary slots strictly beyond {@code liveRdDist} ordered
     * out-of-frustum farthest-first, then in-frustum farthest-first (zero allocation, never touches
     * {@code HORIZON_STATIC}/{@code SUPER} tiers or live within-RD {@code L0_LIVE}).
     */
    int selectRetainedLod0PressureVictims(
            IntUnaryOperator slotContributionFn,
            int liveRdDist,
            long currentFrame,
            LongPredicate inFrustumNodeFn,
            VmaRegionArena.SectionCoordToInt chebyshevDistFn,
            int[] outSlots) {
        int n = residentCount;
        if (n <= 0 || outSlots.length == 0) {
            return 0;
        }
        int maxPicked = Math.min(outSlots.length, clockScores.length);
        int curFrame32 = (int) currentFrame;
        int picked = 0;
        long worstScore = Long.MAX_VALUE;
        int worstIdx = 0;

        for (int i = 0; i < n; i++) {
            int slot = activeSlots[i];
            long nk = activeNodeKeys[i];
            if (!ArenaTierKeys.isL0Live(nk) || regionBuckets.isSlotHidden(slot)) {
                continue;
            }
            long packed = activePackedPosLod[i];
            int sx = unpackX(packed);
            int sy = unpackY(packed);
            int sz = unpackZ(packed);
            int dist = chebyshevDistFn.applyAsInt(sx, sy, sz);
            if (dist <= liveRdDist) {
                continue;
            }
            if (slotContributionFn.applyAsInt(slot) <= 0) {
                continue;
            }
            boolean inFrustum = inFrustumNodeFn != null && inFrustumNodeFn.test(nk);
            int idle = Math.max(0, curFrame32 - activeLastUsedFrame[i]);
            long score =
                    ((inFrustum ? 0L : 1L) << 56)
                            | ((long) Math.clamp(dist, 0, 0xFFFFFF) << 32)
                            | Integer.toUnsignedLong(idle);
            if (picked < maxPicked) {
                outSlots[picked] = slot;
                clockScores[picked] = score;
                if (score < worstScore) {
                    worstScore = score;
                    worstIdx = picked;
                }
                picked++;
            } else if (score > worstScore) {
                outSlots[worstIdx] = slot;
                clockScores[worstIdx] = score;
                long nextMin = Long.MAX_VALUE;
                int nextIdx = 0;
                for (int k = 0; k < maxPicked; k++) {
                    if (clockScores[k] < nextMin) {
                        nextMin = clockScores[k];
                        nextIdx = k;
                    }
                }
                worstScore = nextMin;
                worstIdx = nextIdx;
            }
        }
        for (int i = 1; i < picked; i++) {
            long sc = clockScores[i];
            int sl = outSlots[i];
            int j = i - 1;
            while (j >= 0 && clockScores[j] < sc) {
                clockScores[j + 1] = clockScores[j];
                outSlots[j + 1] = outSlots[j];
                j--;
            }
            clockScores[j + 1] = sc;
            outSlots[j + 1] = sl;
        }
        return picked;
    }

    int collectOutOfRetentionWithGraceSlots(
            int maxFrustumDist,
            int outOfFrustumRetentionDist,
            int minRetentionFloorDist,
            long currentFrame,
            long outOfFrustumGraceFrames,
            Predicate<VmaRegionArena.SectionKey> inFrustumFn,
            ToIntFunction<VmaRegionArena.SectionKey> chebyshevDistFn) {
        return collectOutOfRetentionWithGraceSlots(
                maxFrustumDist,
                outOfFrustumRetentionDist,
                minRetentionFloorDist,
                maxFrustumDist,
                currentFrame,
                outOfFrustumGraceFrames,
                inFrustumFn,
                chebyshevDistFn);
    }

    int collectOutOfRetentionWithGraceSlots(
            int maxFrustumDist,
            int outOfFrustumRetentionDist,
            int minRetentionFloorDist,
            int maxLod0Dist,
            long currentFrame,
            long outOfFrustumGraceFrames,
            Predicate<VmaRegionArena.SectionKey> inFrustumFn,
            ToIntFunction<VmaRegionArena.SectionKey> chebyshevDistFn) {
        return collectOutOfRetentionWithGraceSlots(
                maxFrustumDist,
                outOfFrustumRetentionDist,
                minRetentionFloorDist,
                maxLod0Dist,
                currentFrame,
                outOfFrustumGraceFrames,
                (sx, sy, sz) -> inFrustumFn.test(new VmaRegionArena.SectionKey(sx, sy, sz)),
                (sx, sy, sz) ->
                        chebyshevDistFn.applyAsInt(new VmaRegionArena.SectionKey(sx, sy, sz)));
    }

    /** Zero-allocation primitive retention sweep plus distant {@code opaqueEmptyIndex} pruning. */
    int collectOutOfRetentionWithGraceSlots(
            int maxFrustumDist,
            int outOfFrustumRetentionDist,
            int minRetentionFloorDist,
            int maxLod0Dist,
            long currentFrame,
            long outOfFrustumGraceFrames,
            VmaRegionArena.SectionCoordPredicate inFrustumFn,
            VmaRegionArena.SectionCoordToInt chebyshevDistFn) {
        LongPredicate nodeFrustum =
                inFrustumFn != null
                        ? nk ->
                                inFrustumFn.test(
                                        PackedNodeKey.originSectionX(nk),
                                        PackedNodeKey.originSectionY(nk),
                                        PackedNodeKey.originSectionZ(nk))
                        : nk -> false;
        return collectOutOfRetentionWithGraceSlots(
                maxFrustumDist,
                outOfFrustumRetentionDist,
                minRetentionFloorDist,
                maxLod0Dist,
                currentFrame,
                outOfFrustumGraceFrames,
                nodeFrustum,
                chebyshevDistFn);
    }

    /**
     * Zero-allocation node-aware retention sweep testing full super-node AABBs ({@code 16 <<
     * nodeShift}).
     */
    int collectOutOfRetentionWithGraceSlots(
            int maxFrustumDist,
            int outOfFrustumRetentionDist,
            int minRetentionFloorDist,
            int maxLod0Dist,
            long currentFrame,
            long outOfFrustumGraceFrames,
            LongPredicate inFrustumNodeFn,
            VmaRegionArena.SectionCoordToInt chebyshevDistFn) {
        return collectOutOfRetentionWithGraceSlots(
                maxFrustumDist,
                outOfFrustumRetentionDist,
                minRetentionFloorDist,
                maxLod0Dist,
                currentFrame,
                outOfFrustumGraceFrames,
                inFrustumNodeFn,
                chebyshevDistFn,
                false);
    }

    /**
     * Zero-allocation node-aware retention sweep; when {@code lod0Only} is {@code true}, strictly
     * sweeps {@code L0_LIVE} slots so {@code CutSetMaskSolver} retains single-writer ownership over
     * {@code SUPER} and {@code L1} residency lifetimes without silent Arena/cache desync.
     */
    int collectOutOfRetentionWithGraceSlots(
            int maxFrustumDist,
            int outOfFrustumRetentionDist,
            int minRetentionFloorDist,
            int maxLod0Dist,
            long currentFrame,
            long outOfFrustumGraceFrames,
            LongPredicate inFrustumNodeFn,
            VmaRegionArena.SectionCoordToInt chebyshevDistFn,
            boolean lod0Only) {
        int effectiveRetentionDist =
                Math.min(
                        maxFrustumDist,
                        Math.max(outOfFrustumRetentionDist, Math.max(0, minRetentionFloorDist)));
        int effectiveMaxLod0Dist =
                maxLod0Dist > 0 ? Math.min(maxFrustumDist, maxLod0Dist) : maxFrustumDist;
        if (opaqueEmptyIndex.size() > 0) {
            opaqueEmptyIndex.pruneOutsideChebyshev(chebyshevDistFn, effectiveMaxLod0Dist + 4);
        }
        int curFrame32 = (int) currentFrame;
        int regionCount = regionBuckets.activeBucketCount();
        ArenaRegionBuckets.RegionBucket[] buckets = regionBuckets.activeBucketsArray();
        boolean sliceMacroBuckets = regionCount > 64 && outOfFrustumGraceFrames > 0L;
        int macroBudget = sliceMacroBuckets ? 32 : regionCount;
        int startBucket =
                sliceMacroBuckets ? Math.floorMod(retentionMacroBucketCursor, regionCount) : 0;
        int macroScanned = 0;
        int nextMacroCursor = startBucket;
        int count = 0;
        for (int b = 0; b < regionCount; b++) {
            int bucketIdx = startBucket + b;
            if (bucketIdx >= regionCount) {
                bucketIdx -= regionCount;
            }
            ArenaRegionBuckets.RegionBucket bucket = buckets[bucketIdx];
            int bCount = bucket.count;
            if (bCount <= 0) {
                continue;
            }
            boolean hasLod0 = bucket.lod0Count > 0;
            if (lod0Only && !hasLod0) {
                continue;
            }
            if (!hasLod0) {
                if (macroScanned >= macroBudget) {
                    continue;
                }
                macroScanned++;
                nextMacroCursor = bucketIdx + 1;
                if (nextMacroCursor >= regionCount) {
                    nextMacroCursor = 0;
                }
            }
            int[] bSlots = bucket.slots;
            long[] bPacked = bucket.packedPosLod;
            long[] bNodeKeys = bucket.nodeKeys;
            for (int i = 0; i < bCount; i++) {
                int slot = bSlots[i];
                long packed = bPacked[i];
                long nk = bNodeKeys[i];
                if (lod0Only && !ArenaTierKeys.isL0Live(nk)) {
                    continue;
                }
                int ox = unpackX(packed);
                int oy = unpackY(packed);
                int oz = unpackZ(packed);
                int dist = computeNodeChebyshevDist(nk, ox, oy, oz, chebyshevDistFn);
                if (dist > maxFrustumDist) {
                    count = appendEvictionSlot(count, slot);
                    continue;
                }
                boolean lod0OverLimit =
                        hasLod0 && unpackLod(packed) == 0 && dist > effectiveMaxLod0Dist;
                if (!lod0OverLimit && dist <= effectiveRetentionDist) {
                    continue;
                }
                int denseIdx = slotToDenseIdx[slot];
                long idleFrames =
                        denseIdx >= 0
                                ? Integer.toUnsignedLong(curFrame32 - activeLastUsedFrame[denseIdx])
                                : outOfFrustumGraceFrames;
                boolean inFrustum = inFrustumNodeFn != null && inFrustumNodeFn.test(nk);
                if (lod0OverLimit && (!inFrustum || idleFrames >= outOfFrustumGraceFrames)) {
                    count = appendEvictionSlot(count, slot);
                    continue;
                }
                if (ArenaEvictionHelper.shouldRetain(
                        inFrustum, dist, maxFrustumDist, effectiveRetentionDist)) {
                    continue;
                }
                if (idleFrames >= outOfFrustumGraceFrames) {
                    count = appendEvictionSlot(count, slot);
                }
            }
        }
        if (sliceMacroBuckets) {
            retentionMacroBucketCursor = nextMacroCursor;
        }
        return count;
    }

    private static int computeNodeChebyshevDist(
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

    int collectChunkColumnSlots(int chunkX, int chunkZ) {
        if (residentCount == 0) {
            return 0;
        }
        ensureYBounds();
        int count = 0;
        int ySpan = maxResidentY - minResidentY + 1;
        if (maxResidentY >= minResidentY && ySpan <= 256 && residentCount > (ySpan << 1)) {
            for (int sy = minResidentY; sy <= maxResidentY; sy++) {
                int slot = slotIndex.getSlot(ArenaTierKeys.packL0LiveKey(chunkX, sy, chunkZ));
                if (slot >= 0 && isActive(slot)) {
                    count = appendEvictionSlot(count, slot);
                }
            }
            return count;
        }
        for (int i = 0; i < residentCount; i++) {
            if (!ArenaTierKeys.isL0Live(activeNodeKeys[i])) {
                continue;
            }
            long packed = activePackedPosLod[i];
            if (unpackX(packed) == chunkX && unpackZ(packed) == chunkZ) {
                count = appendEvictionSlot(count, activeSlots[i]);
            }
        }
        return count;
    }

    private static boolean isNodePinned(long nodeKey, long[] pinnedNodeKeys, int pinnedCount) {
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

    int[] evictionSlotScratch() {
        return evictionSlotScratch;
    }

    private int appendEvictionSlot(int count, int slot) {
        if (count == evictionSlotScratch.length) {
            evictionSlotScratch =
                    Arrays.copyOf(evictionSlotScratch, evictionSlotScratch.length * 2);
        }
        evictionSlotScratch[count] = slot;
        return count + 1;
    }

    void clear() {
        for (int i = 0; i < residentCount; i++) {
            int slot = activeSlots[i];
            clearContinuationEntries(slot);
            clearPrimaryMetadata(slot);
        }
        residentCount =
                continuationOwnerCount =
                        evictionClockHand = rehydrateScanCursor = retentionMacroBucketCursor = 0;
        lod0GeneralQuads = lod12GeneralQuads = stream1StrippedCount = residentFine1mSlots = 0;
        Arrays.fill(slotP0Count, (short) 0);
        Arrays.fill(slotP0GeneralBytes, null);
        Arrays.fill(slotNeedsP0Stream0Fallback, false);
        Arrays.fill(slotStream1Stripped, false);
        Arrays.fill(slotUploadFrame, 0);
        Arrays.fill(slotLastGpuVisibleFrame, Integer.MIN_VALUE);
        regionBuckets.clear();
        slotIndex.clear();
        opaqueEmptyIndex.clear();
        Arrays.fill(ySectionCounts, 0);
        outOfRangeYCount = 0;
        minResidentY = Integer.MAX_VALUE;
        maxResidentY = Integer.MIN_VALUE;
        yBoundsDirty = false;
        mutationVersion += MUTATION_DELTA_CAP + 1L;
    }

    private void markYBoundsAfterRemoval(int removedSy) {
        int remYIdx = removedSy + Y_HIST_OFFSET;
        boolean stillPresent = false;
        if ((remYIdx & ~Y_HIST_MASK) == 0) {
            int rem = ySectionCounts[remYIdx] - 1;
            ySectionCounts[remYIdx] = Math.max(0, rem);
            stillPresent = rem > 0;
        } else {
            outOfRangeYCount = Math.max(0, outOfRangeYCount - 1);
        }
        if (residentCount == 0) {
            minResidentY = Integer.MAX_VALUE;
            maxResidentY = Integer.MIN_VALUE;
            yBoundsDirty = false;
        } else if (!stillPresent && (removedSy == minResidentY || removedSy == maxResidentY)) {
            yBoundsDirty = true;
        }
    }

    private void ensureYBounds() {
        if (!yBoundsDirty) {
            return;
        }
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        if (outOfRangeYCount == 0) {
            for (int i = 0; i < Y_HIST_LEN; i++) {
                if (ySectionCounts[i] > 0) {
                    int sy = i - Y_HIST_OFFSET;
                    if (min == Integer.MAX_VALUE) {
                        min = sy;
                    }
                    max = sy;
                }
            }
        } else {
            for (int i = 0; i < residentCount; i++) {
                int sy = unpackY(activePackedPosLod[i]);
                if (sy < min) {
                    min = sy;
                }
                if (sy > max) {
                    max = sy;
                }
            }
        }
        minResidentY = min;
        maxResidentY = max;
        yBoundsDirty = false;
    }
}
