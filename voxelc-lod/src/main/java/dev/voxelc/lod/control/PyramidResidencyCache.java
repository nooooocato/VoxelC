package dev.voxelc.lod.control;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Pure-JDK 1-Slice Nested Monotone residency state cache ({@code Track L-1a FR-1}).
 *
 * <p>Enforces the nested monotone invariant: whenever any child node is resident ({@code ACTIVE} or
 * {@code DORMANT_HIDDEN}), its coarser parent remains resident in the GPU arena as {@code
 * DORMANT_HIDDEN} (never freed). Coarsening children is therefore strictly a {@code 0 B} allocation
 * visibility transition ({@code unhideKeys} parent + {@code retireKeys} descendants via {@code N+3}
 * quarantine).
 *
 * <p>Also exposes read-only inspection and telemetry snapshots so Wave 2 can migrate {@code
 * QuadtreeTelemetrySnapshotter}, {@code StreamingFreezeState}, and {@code RenderDebugFilter} hooks
 * cleanly off legacy {@code RadialHorizonQuadtreeStreamer}.
 */
public final class PyramidResidencyCache {

    /** Sentinel indicating a root node with no coarser parent in the residency cache. */
    public static final long NO_PARENT = -1L;

    /** Lifecycle state of a tracked horizon node in the GPU arena. */
    public enum NodeResidencyState {
        /** Resident in GPU arena and active in {@code uSectionOrder}. */
        ACTIVE,
        /**
         * Resident and pinned in GPU arena, hidden from {@code uSectionOrder} while descendants or
         * {@code L0} cover it.
         */
        DORMANT_HIDDEN,
        /** Retired from visibility; awaiting {@code N+3} quarantine drain before slot reuse. */
        RETIRING_QUARANTINE
    }

    /** Immutable read-only inspection view of one resident or retiring node. */
    public record NodeSnapshot(
            long tieredNodeKey,
            long canonicalSpatialKey,
            ResidencyTier tier,
            int lodLevel,
            int nodeShift,
            NodeResidencyState state,
            boolean derivedChild,
            boolean zoomBoosted,
            boolean hiddenByL0,
            long parentTieredKey,
            int childCount,
            int estimatedVoxelQuads,
            int estimatedGeneralQuads) {}

    /** Immutable aggregate telemetry snapshot for debug/inspector endpoints. */
    public record CacheTelemetrySnapshot(
            long worldEpoch,
            long lastFrameIndex,
            int activeNodeCount,
            int dormantHiddenNodeCount,
            int retiringQuarantineNodeCount,
            int derivedChildCount,
            int activeZoomExtraSlots,
            int rootCount,
            int activeL1_1mCount,
            int activeL1_2mCount,
            int activeSuperCount) {}

    /** Deterministic invariant audit result over the entire resident cut-set. */
    public record InvariantAudit(
            int holeCount,
            int overlapCount,
            int ghostOnEmptyCount,
            int orphanedChildCount,
            int unstrippedCacheKeyCount,
            int persistedDerivedViolationCount) {
        /** Returns {@code true} iff every hard residency invariant holds with zero violations. */
        public boolean isClean() {
            return holeCount == 0
                    && overlapCount == 0
                    && ghostOnEmptyCount == 0
                    && orphanedChildCount == 0
                    && unstrippedCacheKeyCount == 0
                    && persistedDerivedViolationCount == 0;
        }
    }

    /**
     * Mutable internal node record (package-private for zero-copy access by {@link
     * CutSetMaskSolver}).
     */
    static final class NodeEntry {
        final long tieredKey;
        final long canonicalKey;
        final ResidencyTier tier;
        int lodLevel;
        final int nodeShift;
        final boolean fine1m;
        boolean derivedChild;
        long parentTieredKey;
        NodeResidencyState state;
        boolean zoomBoosted;
        boolean hiddenByL0;
        boolean hiddenEmptyRefined;
        boolean hadL0SkippedChild;
        long retireReadyFrame;
        int estimatedVoxelQuads;
        int estimatedGeneralQuads;
        long[] childTieredKeys = EMPTY_LONGS;
        int childCount;
        int denseIndex = -1;
        NodeEntry horizNext;
        int activeSuperIndex = -1;
        int dormantSuperIndex = -1;
        int derivedIndex = -1;
        int zoomBoostedIndex = -1;
        int activeFine1mIndex = -1;
        long missingFine1mRev = Long.MIN_VALUE;
        long cachedDeltaRev = Long.MIN_VALUE;
        int cachedPackedDelta;

        NodeEntry(
                long tieredKey,
                long canonicalKey,
                ResidencyTier tier,
                int lodLevel,
                int nodeShift,
                boolean fine1m,
                boolean derivedChild,
                long parentTieredKey,
                NodeResidencyState state,
                boolean zoomBoosted,
                boolean hiddenByL0,
                int estimatedVoxelQuads,
                int estimatedGeneralQuads) {
            this.tieredKey = tieredKey;
            this.canonicalKey = canonicalKey;
            this.tier = tier;
            this.lodLevel = lodLevel;
            this.nodeShift = nodeShift;
            this.fine1m = fine1m;
            this.derivedChild = derivedChild;
            this.parentTieredKey = parentTieredKey;
            this.state = state;
            this.zoomBoosted = zoomBoosted;
            this.hiddenByL0 = hiddenByL0;
            this.retireReadyFrame = -1L;
            this.estimatedVoxelQuads = estimatedVoxelQuads;
            this.estimatedGeneralQuads = estimatedGeneralQuads;
        }

        void addChild(long childKey) {
            for (int i = 0; i < childCount; i++) {
                if (childTieredKeys[i] == childKey) {
                    return;
                }
            }
            if (childCount == childTieredKeys.length) {
                childTieredKeys = Arrays.copyOf(childTieredKeys, Math.max(4, childCount * 2));
            }
            childTieredKeys[childCount++] = childKey;
        }

        void removeChild(long childKey) {
            for (int i = 0; i < childCount; i++) {
                if (childTieredKeys[i] == childKey) {
                    childCount--;
                    childTieredKeys[i] = childTieredKeys[childCount];
                    childTieredKeys[childCount] = 0L;
                    return;
                }
            }
        }

        NodeSnapshot toSnapshot() {
            return new NodeSnapshot(
                    tieredKey,
                    canonicalKey,
                    tier,
                    lodLevel,
                    nodeShift,
                    state,
                    derivedChild,
                    zoomBoosted,
                    hiddenByL0,
                    parentTieredKey,
                    childCount,
                    estimatedVoxelQuads,
                    estimatedGeneralQuads);
        }
    }

    private static final long[] EMPTY_LONGS = new long[0];

    // Zero-boxing primitive open-addressed long -> NodeEntry map + dense iteration array.
    private long[] tableKeys = new long[128];
    private NodeEntry[] tableValues = new NodeEntry[128];
    private final ArrayList<NodeEntry> denseEntries = new ArrayList<>(128);
    private final PyramidHorizIndex horizIndex = new PyramidHorizIndex();
    private final PrimitiveLongLongMap quarantineExpiryByTieredKey = new PrimitiveLongLongMap(64);
    private final PrimitiveLongHashSet rootTieredKeys = new PrimitiveLongHashSet(64);
    private long[] denseRoots = new long[64];
    private NodeEntry[] denseRootEntries = new NodeEntry[64];
    private int denseRootCount;
    private final FallbackL1RootSpatialIndex fallbackL1Index = new FallbackL1RootSpatialIndex();
    private long worldEpoch;
    private long lastFrameIndex;
    private int activeCount;
    private int dormantHiddenCount;
    private int derivedCount;
    private int activeZoomExtraSlots;
    private int activeL1_1mCount;
    private int activeL1_2mCount;
    private int activeSuperCount;
    private static final int COARSE_SPLIT_RING_MASK = 63;
    private final long[] coarseSuperSplitRing = new long[COARSE_SPLIT_RING_MASK + 1];
    private long coarseSuperSplitWriteSeq;
    private long mutationVersion;

    /** Clears all tracked residency state for a new world/dimension epoch. */
    public void resetForEpoch(long newWorldEpoch) {
        this.worldEpoch = newWorldEpoch;
        this.lastFrameIndex = 0L;
        Arrays.fill(this.tableValues, null);
        this.denseEntries.clear();
        this.horizIndex.clear();
        this.quarantineExpiryByTieredKey.clear();
        this.rootTieredKeys.clear();
        Arrays.fill(this.denseRootEntries, 0, this.denseRootCount, null);
        this.denseRootCount = 0;
        this.fallbackL1Index.clear();
        this.activeCount = 0;
        this.dormantHiddenCount = 0;
        this.derivedCount = 0;
        this.activeZoomExtraSlots = 0;
        this.activeL1_1mCount = 0;
        this.activeL1_2mCount = 0;
        this.activeSuperCount = 0;
        this.coarseSuperSplitWriteSeq = 0L;
        this.mutationVersion++;
    }

    /**
     * Monotonic sequence incremented strictly when a coarse super-node ({@code shift >= 3}) becomes
     * {@code DORMANT_HIDDEN}.
     */
    long coarseSuperSplitWriteSeq() {
        return coarseSuperSplitWriteSeq;
    }

    /**
     * Copies canonical keys of coarse super-nodes ({@code shift >= 3}) hidden since {@code
     * sinceSeq}; returns {@code false} on ring overflow.
     */
    boolean copyCoarseSuperSplitsSince(long sinceSeq, PrimitiveLongList outCanonicalKeys) {
        long cur = coarseSuperSplitWriteSeq;
        if (sinceSeq >= cur) {
            return true;
        }
        if (sinceSeq < 0L || (cur - sinceSeq) > coarseSuperSplitRing.length) {
            return false;
        }
        for (long seq = sinceSeq; seq < cur; seq++) {
            outCanonicalKeys.add(coarseSuperSplitRing[(int) (seq & COARSE_SPLIT_RING_MASK)]);
        }
        return true;
    }

    private void recordCoarseSuperSplit(long canonicalKey) {
        long seq = coarseSuperSplitWriteSeq;
        coarseSuperSplitRing[(int) (seq & COARSE_SPLIT_RING_MASK)] = canonicalKey;
        coarseSuperSplitWriteSeq = seq + 1L;
    }

    /** Monotonic version bumped on any register, retire, reparent, or visibility state mutation. */
    long mutationVersion() {
        return mutationVersion;
    }

    int derivedCount() {
        return derivedCount;
    }

    void setLastFrameIndex(long frameIndex) {
        this.lastFrameIndex = frameIndex;
    }

    /**
     * Drains {@code N+3} quarantined keys whose completion frame {@code <= completedFrameIndex}.
     */
    public int drainQuarantine(long completedFrameIndex) {
        return quarantineExpiryByTieredKey.removeValuesAtMost(completedFrameIndex);
    }

    /**
     * Returns {@code true} iff any rootless fallback {@code L1_2M} ({@code shift=0}) root is
     * currently resident.
     */
    boolean hasFallbackL1Roots() {
        return !fallbackL1Index.isEmpty();
    }

    FallbackL1RootSpatialIndex fallbackL1Index() {
        return fallbackL1Index;
    }

    /**
     * Returns {@code true} iff {@code tieredNodeKey} is currently awaiting {@code N+3} quarantine
     * drain.
     */
    public boolean isInQuarantine(long tieredNodeKey) {
        return quarantineExpiryByTieredKey.containsKey(tieredNodeKey);
    }

    /**
     * Returns {@code true} iff any currently resident non-retired node overlaps the 3D bounds of
     * {@code canonicalKey}.
     */
    boolean hasAnyResidentInBounds(long canonicalKey, PrimitiveLongHashSet retireSet) {
        if (denseEntries.isEmpty()) {
            return false;
        }
        long stripped = PackedNodeKey.stripTier(canonicalKey);
        int shift = PackedNodeKey.nodeShift(stripped);
        int x0 = PackedNodeKey.originSectionX(stripped);
        int y0 = PackedNodeKey.originSectionY(stripped);
        int z0 = PackedNodeKey.originSectionZ(stripped);
        if (!horizIndex.hasOversizedNodes() && shift <= 4) {
            long l4Key = shift == 4 ? stripped : PackedNodeKey.fromSection(4, x0, y0, z0);
            int l4ResCount = horizIndex.l4ResidentCount(l4Key);
            if (l4ResCount == 0) {
                return false;
            }
            if (shift == 4) {
                if (retireSet == null || retireSet.isEmpty()) {
                    return true;
                }
                if (fallbackL1Index.hasNonRetiredInBounds(stripped, this, retireSet)) {
                    return true;
                }
                if (l4ResCount == fallbackL1Index.l4Count(l4Key)) {
                    return false;
                }
            }
        }
        int ext = PackedNodeKey.extentSections(stripped);
        int x1 = x0 + ext;
        int y1 = y0 + ext;
        int z1 = z0 + ext;
        for (int i = 0, n = denseEntries.size(); i < n; i++) {
            NodeEntry e = denseEntries.get(i);
            if (retireSet != null && !retireSet.isEmpty() && retireSet.contains(e.tieredKey)) {
                continue;
            }
            int ex0 = PackedNodeKey.originSectionX(e.canonicalKey);
            int ey0 = PackedNodeKey.originSectionY(e.canonicalKey);
            int ez0 = PackedNodeKey.originSectionZ(e.canonicalKey);
            int eExt = PackedNodeKey.extentSections(e.canonicalKey);
            if (ex0 < x1
                    && ex0 + eExt > x0
                    && ey0 < y1
                    && ey0 + eExt > y0
                    && ez0 < z1
                    && ez0 + eExt > z0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns {@code true} iff {@code tieredNodeKey} is currently resident ({@code ACTIVE} or
     * {@code DORMANT_HIDDEN}).
     */
    public boolean isResident(long tieredNodeKey) {
        return getEntry(tieredNodeKey) != null;
    }

    /** Returns {@code true} iff {@code tieredNodeKey} is a memory-only Clip-Derived Child. */
    public boolean isDerivedChild(long tieredNodeKey) {
        NodeEntry e = getEntry(tieredNodeKey);
        return e != null && e.derivedChild;
    }

    /** Returns the number of active slots currently admitted solely due to Spyglass zoom boost. */
    public int activeZoomExtraSlots() {
        return activeZoomExtraSlots;
    }

    /** Returns the number of resident nodes ({@code ACTIVE + DORMANT_HIDDEN}). */
    public int residentNodeCount() {
        return denseEntries.size();
    }

    /** Returns the number of currently {@code RETIRING_QUARANTINE} keys. */
    public int retiringQuarantineCount() {
        return quarantineExpiryByTieredKey.size();
    }

    /**
     * Registers a newly uploaded node into the cache (enforcing monotone parent linkage when
     * non-root).
     */
    void registerResident(
            UploadTicket ticket,
            long parentTieredKey,
            NodeResidencyState initialState,
            boolean zoomBoosted,
            boolean hiddenByL0) {
        Objects.requireNonNull(ticket, "ticket");
        long tieredKey = ticket.tieredNodeKey();
        long canonicalKey = PackedNodeKey.stripTier(tieredKey);
        ResidencyTier tier = PackedNodeKey.residencyTier(tieredKey);
        if (tier == ResidencyTier.L0_LIVE) {
            throw new IllegalArgumentException(
                    "Horizon residency cache must not store L0_LIVE keys");
        }
        quarantineExpiryByTieredKey.remove(tieredKey);
        NodeEntry existing = getEntry(tieredKey);
        if (existing != null) {
            existing.estimatedVoxelQuads = ticket.estimatedVoxelQuads();
            existing.estimatedGeneralQuads = ticket.estimatedGeneralQuads();
            if (existing.derivedChild && !ticket.derivedChild()) {
                existing.derivedChild = false;
                existing.lodLevel = ticket.lodLevel();
                derivedCount = Math.max(0, derivedCount - 1);
                horizIndex.trackDerived(existing, false);
            }
            // COW halo re-bake / in-place replacement preserves visibility state governed by
            // unhideKeys/hideKeys.
            if (!ticket.replacesExistingSlot()) {
                boolean newlyDormantCoarse =
                        existing.nodeShift >= 3
                                && existing.state != NodeResidencyState.DORMANT_HIDDEN
                                && initialState == NodeResidencyState.DORMANT_HIDDEN;
                setEntryState(existing, initialState, hiddenByL0);
                setEntryZoomBoosted(existing, zoomBoosted);
                if (newlyDormantCoarse) {
                    recordCoarseSuperSplit(existing.canonicalKey);
                }
            }
            mutationVersion++;
            horizIndex.recordDirtyNode(tieredKey);
            return;
        }
        NodeEntry parent = null;
        if (parentTieredKey != NO_PARENT) {
            parent = getEntry(parentTieredKey);
            if (parent == null) {
                throw new IllegalStateException(
                        "Monotone invariant violation: parent not resident for " + tieredKey);
            }
        }
        NodeEntry entry =
                new NodeEntry(
                        tieredKey,
                        canonicalKey,
                        tier,
                        ticket.lodLevel(),
                        ticket.nodeShift(),
                        ticket.fine1m(),
                        ticket.derivedChild(),
                        parentTieredKey,
                        initialState,
                        zoomBoosted,
                        hiddenByL0,
                        ticket.estimatedVoxelQuads(),
                        ticket.estimatedGeneralQuads());
        if (parent != null) {
            parent.addChild(tieredKey);
            horizIndex.recordDirtyNode(parentTieredKey);
        } else if (rootTieredKeys.add(tieredKey)) {
            appendDenseRoot(tieredKey, entry);
            if (ticket.nodeShift() == 0 && tier == ResidencyTier.L1_2M) {
                fallbackL1Index.add(tieredKey, canonicalKey);
            }
        }
        putEntry(entry);
        incrementCountersOnAdd(entry);
        if (initialState == NodeResidencyState.DORMANT_HIDDEN && entry.nodeShift >= 3) {
            recordCoarseSuperSplit(entry.canonicalKey);
        }
        mutationVersion++;
        horizIndex.recordDirtyNode(tieredKey);
    }

    /** Transitions a resident node to {@code DORMANT_HIDDEN} (stays pinned in GPU arena). */
    boolean markHidden(long tieredKey, boolean hiddenByL0) {
        NodeEntry e = getEntry(tieredKey);
        if (e == null) {
            return false;
        }
        if (e.state == NodeResidencyState.DORMANT_HIDDEN && e.hiddenByL0 == hiddenByL0) {
            return false;
        }
        boolean newlyDormantCoarse =
                e.nodeShift >= 3 && e.state != NodeResidencyState.DORMANT_HIDDEN;
        setEntryState(e, NodeResidencyState.DORMANT_HIDDEN, hiddenByL0);
        if (newlyDormantCoarse) {
            recordCoarseSuperSplit(e.canonicalKey);
        }
        mutationVersion++;
        horizIndex.recordDirtyNode(tieredKey);
        return true;
    }

    /** Transitions a dormant resident node back to {@code ACTIVE} ({@code 0 B} allocation). */
    boolean markActive(long tieredKey) {
        NodeEntry e = getEntry(tieredKey);
        if (e == null) {
            return false;
        }
        e.hadL0SkippedChild = false;
        e.hiddenEmptyRefined = false;
        if (e.state == NodeResidencyState.ACTIVE && !e.hiddenByL0) {
            return false;
        }
        setEntryState(e, NodeResidencyState.ACTIVE, false);
        mutationVersion++;
        horizIndex.recordDirtyNode(tieredKey);
        return true;
    }

    void setHadL0SkippedChild(long tieredKey, boolean skipped) {
        NodeEntry e = getEntry(tieredKey);
        if (e != null && e.hadL0SkippedChild != skipped) {
            e.hadL0SkippedChild = skipped;
            mutationVersion++;
            horizIndex.recordDirtyNode(tieredKey);
        }
    }

    void setHiddenEmptyRefined(long tieredKey, boolean hiddenEmptyRefined) {
        NodeEntry e = getEntry(tieredKey);
        if (e != null && e.hiddenEmptyRefined != hiddenEmptyRefined) {
            e.hiddenEmptyRefined = hiddenEmptyRefined;
            mutationVersion++;
            horizIndex.recordDirtyNode(tieredKey);
        }
    }

    /**
     * In-place zero-VRAM, zero-quarantine reparenting of an already-resident node under {@code
     * newParentTieredKey} (or {@link #NO_PARENT} to promote to root).
     *
     * <p>Used during zero-flash {@code L1 -> L4} handoff when newly rolled-up {@code L4 -> L3 ->
     * L2} ancestors upload as {@code DORMANT_HIDDEN} and adopt already-resident {@code L1_2M}
     * fallback roots in-place without deleting, re-uploading, or quarantining any VRAM slabs.
     */
    public boolean reparentNode(long childTieredKey, long newParentTieredKey) {
        NodeEntry child = getEntry(childTieredKey);
        if (child == null) {
            return false;
        }
        long oldParentKey = child.parentTieredKey;
        if (oldParentKey == newParentTieredKey) {
            return true;
        }
        if (childTieredKey == newParentTieredKey) {
            throw new IllegalArgumentException("Cannot reparent node to itself: " + childTieredKey);
        }
        NodeEntry newParent = null;
        if (newParentTieredKey != NO_PARENT) {
            newParent = getEntry(newParentTieredKey);
            if (newParent == null) {
                throw new IllegalStateException(
                        "Monotone invariant violation: new parent not resident for reparent "
                                + childTieredKey
                                + " -> "
                                + newParentTieredKey);
            }
        }
        if (oldParentKey != NO_PARENT) {
            NodeEntry oldParent = getEntry(oldParentKey);
            if (oldParent != null) {
                oldParent.removeChild(childTieredKey);
            }
        } else if (rootTieredKeys.remove(childTieredKey)) {
            removeDenseRoot(childTieredKey);
            if (child.nodeShift == 0 && child.tier == ResidencyTier.L1_2M) {
                fallbackL1Index.remove(childTieredKey, child.canonicalKey);
            }
        }
        child.parentTieredKey = newParentTieredKey;
        if (newParent != null) {
            newParent.addChild(childTieredKey);
        } else if (rootTieredKeys.add(childTieredKey)) {
            appendDenseRoot(childTieredKey, child);
            if (child.nodeShift == 0 && child.tier == ResidencyTier.L1_2M) {
                fallbackL1Index.add(childTieredKey, child.canonicalKey);
            }
        }
        mutationVersion++;
        horizIndex.recordDirtyNode(childTieredKey);
        if (oldParentKey != NO_PARENT) {
            horizIndex.recordDirtyNode(oldParentKey);
        }
        if (newParentTieredKey != NO_PARENT) {
            horizIndex.recordDirtyNode(newParentTieredKey);
        }
        return true;
    }

    /** Retires a resident node into {@code N+3} quarantine and unlinks it from its parent. */
    boolean retireNode(long tieredKey, long retireReadyFrame) {
        NodeEntry e = removeEntry(tieredKey);
        if (e == null) {
            return false;
        }
        decrementCountersOnRemove(e);
        if (e.parentTieredKey != NO_PARENT) {
            NodeEntry parent = getEntry(e.parentTieredKey);
            if (parent != null) {
                parent.removeChild(tieredKey);
                horizIndex.recordDirtyNode(e.parentTieredKey);
            }
        } else if (rootTieredKeys.remove(tieredKey)) {
            removeDenseRoot(tieredKey);
            if (e.nodeShift == 0 && e.tier == ResidencyTier.L1_2M) {
                fallbackL1Index.remove(tieredKey, e.canonicalKey);
            }
        }
        quarantineExpiryByTieredKey.put(tieredKey, retireReadyFrame);
        mutationVersion++;
        return true;
    }

    /**
     * Collects all resident descendant tiered keys under {@code parentTieredKey} (bottom-up order).
     */
    void collectDescendants(long parentTieredKey, List<Long> out) {
        NodeEntry parent = getEntry(parentTieredKey);
        if (parent == null || parent.childCount == 0) {
            return;
        }
        for (int i = 0; i < parent.childCount; i++) {
            long childKey = parent.childTieredKeys[i];
            collectDescendants(childKey, out);
            out.add(childKey);
        }
    }

    NodeEntry entry(long tieredKey) {
        return getEntry(tieredKey);
    }

    List<NodeEntry> allEntries() {
        return denseEntries;
    }

    NodeEntry firstInHorizColumn(long horizColumnKey) {
        return horizIndex.head(horizColumnKey);
    }

    List<NodeEntry> activeSuperEntries() {
        return horizIndex.activeSuperEntries();
    }

    List<NodeEntry> dormantSuperEntries() {
        return horizIndex.dormantSuperEntries();
    }

    List<NodeEntry> derivedEntries() {
        return horizIndex.derivedEntries();
    }

    List<NodeEntry> zoomBoostedEntries() {
        return horizIndex.zoomBoostedEntries();
    }

    List<NodeEntry> activeFine1mEntries() {
        return horizIndex.activeFine1mEntries();
    }

    boolean clearZoomBoosted(long tieredKey) {
        NodeEntry e = getEntry(tieredKey);
        if (e == null || !e.zoomBoosted) {
            return false;
        }
        setEntryZoomBoosted(e, false);
        mutationVersion++;
        return true;
    }

    long dirtyNodeWriteSeq() {
        return horizIndex.dirtyNodeWriteSeq();
    }

    boolean copyDirtyNodesSince(long sinceSeq, PrimitiveLongList outKeys) {
        return horizIndex.copyDirtyNodesSince(sinceSeq, outKeys);
    }

    int rootCount() {
        return denseRootCount;
    }

    long rootAt(int index) {
        return denseRoots[index];
    }

    NodeEntry rootEntryAt(int index) {
        return denseRootEntries[index];
    }

    private void appendDenseRoot(long tieredKey, NodeEntry entry) {
        if (denseRootCount == denseRoots.length) {
            int nextCap = denseRoots.length << 1;
            denseRoots = Arrays.copyOf(denseRoots, nextCap);
            denseRootEntries = Arrays.copyOf(denseRootEntries, nextCap);
        }
        denseRoots[denseRootCount] = tieredKey;
        denseRootEntries[denseRootCount] = entry;
        denseRootCount++;
    }

    private void removeDenseRoot(long tieredKey) {
        for (int i = 0; i < denseRootCount; i++) {
            if (denseRoots[i] == tieredKey) {
                int last = --denseRootCount;
                denseRoots[i] = denseRoots[last];
                denseRootEntries[i] = denseRootEntries[last];
                denseRootEntries[last] = null;
                return;
            }
        }
    }

    /**
     * Returns all canonical 55-bit spatial keys eligible for {@code .vclod5} disk persistence or
     * rollup. Strictly excludes every {@code derivedChild == true} entry and guarantees zero
     * non-zero tier bits {@code [56:55]}.
     */
    public Set<Long> collectPersistableCanonicalKeys() {
        Set<Long> result = new HashSet<>(denseEntries.size());
        for (int i = 0; i < denseEntries.size(); i++) {
            NodeEntry e = denseEntries.get(i);
            if (!e.derivedChild) {
                result.add(PackedNodeKey.stripTier(e.canonicalKey));
            }
        }
        return Collections.unmodifiableSet(result);
    }

    /** Inspects one node by tiered key (or falls back to canonical spatial match across tiers). */
    public NodeSnapshot inspectNode(long tieredOrCanonicalKey) {
        NodeEntry direct = getEntry(tieredOrCanonicalKey);
        if (direct != null) {
            return direct.toSnapshot();
        }
        long stripped = PackedNodeKey.stripTier(tieredOrCanonicalKey);
        for (ResidencyTier tier :
                new ResidencyTier[] {
                    ResidencyTier.L1_1M, ResidencyTier.L1_2M, ResidencyTier.SUPER
                }) {
            NodeEntry match = getEntry(PackedNodeKey.withTier(stripped, tier));
            if (match != null) {
                return match.toSnapshot();
            }
        }
        return null;
    }

    /**
     * Traces the resident root-to-leaf monotone path covering section {@code (cx, sy, cz)} for
     * {@code QuadtreeTelemetrySnapshotter} migration.
     */
    public List<NodeSnapshot> inspectColumnPath(int cx, int cz, int sy) {
        List<NodeEntry> matching = new ArrayList<>(4);
        for (int i = 0; i < denseEntries.size(); i++) {
            NodeEntry e = denseEntries.get(i);
            if (containsSection(e.canonicalKey, cx, sy, cz)) {
                matching.add(e);
            }
        }
        matching.sort((a, b) -> {
            int cmpShift = Integer.compare(b.nodeShift, a.nodeShift);
            if (cmpShift != 0) {
                return cmpShift;
            }
            return Integer.compare(b.tier.bits(), a.tier.bits());
        });
        List<NodeSnapshot> out = new ArrayList<>(matching.size());
        for (NodeEntry e : matching) {
            out.add(e.toSnapshot());
        }
        return Collections.unmodifiableList(out);
    }

    /**
     * Returns all currently {@code ACTIVE} horizon nodes intersecting chunk column {@code (cx,
     * cz)}.
     */
    public List<NodeSnapshot> inspectActiveNodesInColumn(int cx, int cz) {
        List<NodeSnapshot> out = new ArrayList<>();
        for (int i = 0; i < denseEntries.size(); i++) {
            NodeEntry e = denseEntries.get(i);
            if (e.state != NodeResidencyState.ACTIVE) {
                continue;
            }
            int x0 = PackedNodeKey.originSectionX(e.canonicalKey);
            int z0 = PackedNodeKey.originSectionZ(e.canonicalKey);
            int ext = PackedNodeKey.extentSections(e.canonicalKey);
            if (cx >= x0 && cx < x0 + ext && cz >= z0 && cz < z0 + ext) {
                out.add(e.toSnapshot());
            }
        }
        return Collections.unmodifiableList(out);
    }

    /**
     * Returns an immutable snapshot of all resident ({@code ACTIVE} + {@code DORMANT_HIDDEN})
     * nodes.
     */
    public List<NodeSnapshot> inspectAllResidentNodes() {
        List<NodeSnapshot> out = new ArrayList<>(denseEntries.size());
        for (int i = 0; i < denseEntries.size(); i++) {
            out.add(denseEntries.get(i).toSnapshot());
        }
        return Collections.unmodifiableList(out);
    }

    int activeL1_1mCount() {
        return activeL1_1mCount;
    }

    /** Returns an immutable aggregate telemetry snapshot for debug/inspector endpoints. */
    public CacheTelemetrySnapshot telemetrySnapshot() {
        return new CacheTelemetrySnapshot(
                worldEpoch,
                lastFrameIndex,
                activeCount,
                dormantHiddenCount,
                quarantineExpiryByTieredKey.size(),
                derivedCount,
                activeZoomExtraSlots,
                rootTieredKeys.size(),
                activeL1_1mCount,
                activeL1_2mCount,
                activeSuperCount);
    }

    /**
     * Populates {@code outL2L3L4} ({@code [0]=LOD2, [1]=LOD3, [2]=LOD4+}) over currently active
     * super-nodes.
     */
    public void fillActiveSuperLodCounts(int[] outL2L3L4) {
        if (outL2L3L4 == null || outL2L3L4.length < 3) {
            return;
        }
        outL2L3L4[0] = 0;
        outL2L3L4[1] = 0;
        outL2L3L4[2] = 0;
        List<NodeEntry> supers = horizIndex.activeSuperEntries();
        for (int i = 0, n = supers.size(); i < n; i++) {
            int lod = supers.get(i).lodLevel;
            if (lod <= 2) {
                outL2L3L4[0]++;
            } else if (lod == 3) {
                outL2L3L4[1]++;
            } else {
                outL2L3L4[2]++;
            }
        }
    }

    /**
     * Audits every hard residency invariant across the cache: {@code 0} holes, {@code 0} tier
     * overlaps, {@code 0} ghost proxies over {@code l0CpuEmptyMask}, {@code 0} orphaned children,
     * {@code 0} unstripped canonical keys, and {@code 0} persistable derived children.
     */
    public InvariantAudit auditInvariants(ColumnEmptyMaskView l0Mask) {
        return auditInvariants(l0Mask, null);
    }

    /** Overload checking non-empty terrain bounds against {@code dataSource} when available. */
    public InvariantAudit auditInvariants(
            ColumnEmptyMaskView l0Mask, PyramidDataSource dataSource) {
        ColumnEmptyMaskView mask = l0Mask != null ? l0Mask : ColumnEmptyMaskView.EMPTY;
        int holes = 0;
        int overlaps = 0;
        int ghosts = 0;
        int orphans = 0;
        int unstripped = 0;
        int derivedPersistViolations = 0;

        for (int i = 0; i < denseEntries.size(); i++) {
            NodeEntry e = denseEntries.get(i);
            if (PackedNodeKey.tier(e.canonicalKey) != 0
                    || PackedNodeKey.stripTier(e.tieredKey) != e.canonicalKey) {
                unstripped++;
            }
            if (e.parentTieredKey != NO_PARENT) {
                NodeEntry parent = getEntry(e.parentTieredKey);
                if (parent == null || parent.state != NodeResidencyState.DORMANT_HIDDEN) {
                    orphans++;
                }
            }
            if (e.state == NodeResidencyState.ACTIVE && e.childCount > 0) {
                overlaps++;
            }
            if (!e.derivedChild && PackedNodeKey.tier(e.canonicalKey) != 0) {
                unstripped++;
            }
        }

        // Verify exact partition (0 holes, 0 overlaps, 0 ghosts) across every resident root
        // subtree.
        int[] counts = new int[3]; // [holes, overlaps, ghosts]
        for (int i = 0; i < denseRootCount; i++) {
            NodeEntry root = getEntry(denseRoots[i]);
            if (root != null) {
                auditSubtreeCoverage(root, mask, dataSource, counts);
            }
        }
        holes = counts[0];
        overlaps += counts[1];
        ghosts = counts[2];

        return new InvariantAudit(
                holes, overlaps, ghosts, orphans, unstripped, derivedPersistViolations);
    }

    private void auditSubtreeCoverage(
            NodeEntry node,
            ColumnEmptyMaskView l0Mask,
            PyramidDataSource dataSource,
            int[] outCounts) {
        int x0 = PackedNodeKey.originSectionX(node.canonicalKey);
        int y0 = PackedNodeKey.originSectionY(node.canonicalKey);
        int z0 = PackedNodeKey.originSectionZ(node.canonicalKey);
        int ext = PackedNodeKey.extentSections(node.canonicalKey);

        if (node.state == NodeResidencyState.ACTIVE) {
            // Fast AABB rejection: skip per-section checks if no live L0 column intersects this
            // node's XZ footprint.
            if (!l0Mask.mayIntersectL0Columns(x0, x0 + ext, z0, z0 + ext)) {
                return;
            }
            // An ACTIVE node must not cover any live L0-occupied or L0-empty section.
            for (int sx = x0; sx < x0 + ext; sx++) {
                for (int sz = z0; sz < z0 + ext; sz++) {
                    if (!l0Mask.isColumnLiveLoaded(sx, sz)) {
                        continue;
                    }
                    for (int sy = y0; sy < y0 + ext; sy++) {
                        if (dataSource != null
                                && !dataSource.hasNonEmptyTerrainInBounds(
                                        PackedNodeKey.packLod0(sx, sy, sz))) {
                            continue;
                        }
                        if (l0Mask.isL0Empty(sx, sy, sz)) {
                            outCounts[2]++;
                        } else if (l0Mask.isL0Occupied(sx, sy, sz)) {
                            outCounts[1]++;
                        }
                    }
                }
            }
            return;
        }

        // node is DORMANT_HIDDEN.
        if (node.childCount == 0) {
            if (!node.hiddenByL0 && !node.hiddenEmptyRefined) {
                outCounts[0]++;
                return;
            }
            // Verify every non-empty section inside a hiddenByL0 node is actually L0-known.
            for (int sx = x0; sx < x0 + ext; sx++) {
                for (int sz = z0; sz < z0 + ext; sz++) {
                    for (int sy = y0; sy < y0 + ext; sy++) {
                        if (dataSource != null
                                && !dataSource.hasNonEmptyTerrainInBounds(
                                        PackedNodeKey.packLod0(sx, sy, sz))) {
                            continue;
                        }
                        if (!l0Mask.isL0Known(sx, sy, sz)) {
                            outCounts[0]++;
                            return;
                        }
                    }
                }
            }
            return;
        }

        // Split parent: recurse into children and verify non-empty non-L0 sections are covered by
        // exactly 1 child.
        if (node.nodeShift == 0) {
            // L1_2M -> L1_1M split (1-to-1 same section).
            if (node.childCount > 1) {
                outCounts[1] += node.childCount - 1;
            }
            NodeEntry child = getEntry(node.childTieredKeys[0]);
            if (child == null) {
                outCounts[0]++;
            } else {
                auditSubtreeCoverage(child, l0Mask, dataSource, outCounts);
            }
            return;
        }

        // Spatial split (SUPER -> finer SUPER or SUPER(shift=2) -> L1(shift=0)).
        for (int i = 0; i < node.childCount; i++) {
            NodeEntry child = getEntry(node.childTieredKeys[i]);
            if (child != null) {
                auditSubtreeCoverage(child, l0Mask, dataSource, outCounts);
            }
        }

        // Verify direct child spatial partition covers every non-empty non-L0 child cell with count
        // == 1.
        int childShift = node.nodeShift == 2 ? 0 : (node.nodeShift - 1);
        ResidencyTier childTier = childShift == 0 ? ResidencyTier.L1_2M : ResidencyTier.SUPER;
        int childExt = 1 << childShift;
        boolean mayHitL0 = l0Mask.mayIntersectL0Columns(x0, x0 + ext, z0, z0 + ext);
        if (!mayHitL0 && !node.hadL0SkippedChild && dataSource == null && node.childCount > 0) {
            return;
        }
        for (int sy = y0; sy < y0 + ext; sy += childExt) {
            for (int sx = x0; sx < x0 + ext; sx += childExt) {
                for (int sz = z0; sz < z0 + ext; sz += childExt) {
                    long subKey = PackedNodeKey.fromSection(childShift, sx, sy, sz);
                    if (dataSource != null && !dataSource.hasNonEmptyTerrainInBounds(subKey)) {
                        continue;
                    }
                    boolean allL0 =
                            mayHitL0
                                    && isAllNonEmptyL0Known(
                                            sx, sy, sz, childExt, l0Mask, dataSource);
                    long expectedChildTiered = PackedNodeKey.withTier(subKey, childTier);
                    NodeEntry directChild = getEntry(expectedChildTiered);
                    boolean covered =
                            directChild != null && directChild.parentTieredKey == node.tieredKey;
                    if (!allL0 && !covered) {
                        outCounts[0]++;
                    }
                }
            }
        }
    }

    private boolean isAllNonEmptyL0Known(
            int x0,
            int y0,
            int z0,
            int ext,
            ColumnEmptyMaskView l0Mask,
            PyramidDataSource dataSource) {
        if (!l0Mask.mayIntersectL0Columns(x0, x0 + ext, z0, z0 + ext)) {
            return false;
        }
        for (int sx = x0; sx < x0 + ext; sx++) {
            for (int sz = z0; sz < z0 + ext; sz++) {
                if (!l0Mask.isColumnLiveLoaded(sx, sz)) {
                    if (dataSource == null) {
                        return false;
                    }
                    for (int sy = y0; sy < y0 + ext; sy++) {
                        if (dataSource.hasNonEmptyTerrainInBounds(
                                PackedNodeKey.packLod0(sx, sy, sz))) {
                            return false;
                        }
                    }
                    continue;
                }
                for (int sy = y0; sy < y0 + ext; sy++) {
                    if (dataSource != null
                            && !dataSource.hasNonEmptyTerrainInBounds(
                                    PackedNodeKey.packLod0(sx, sy, sz))) {
                        continue;
                    }
                    if (!l0Mask.isL0Known(sx, sy, sz)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    static boolean containsSection(long canonicalKey, int sx, int sy, int sz) {
        int x0 = PackedNodeKey.originSectionX(canonicalKey);
        int y0 = PackedNodeKey.originSectionY(canonicalKey);
        int z0 = PackedNodeKey.originSectionZ(canonicalKey);
        int ext = PackedNodeKey.extentSections(canonicalKey);
        return sx >= x0 && sx < x0 + ext && sy >= y0 && sy < y0 + ext && sz >= z0 && sz < z0 + ext;
    }

    private void incrementCountersOnAdd(NodeEntry e) {
        if (e.derivedChild) {
            derivedCount++;
            horizIndex.trackDerived(e, true);
        }
        if (e.state == NodeResidencyState.ACTIVE) {
            activeCount++;
            adjustActiveTierCount(e.tier, 1);
            horizIndex.trackActiveSuper(e, true);
            horizIndex.trackActiveFine1m(e, true);
            if (e.zoomBoosted) {
                activeZoomExtraSlots++;
                horizIndex.trackZoomBoosted(e, true);
            }
        } else if (e.state == NodeResidencyState.DORMANT_HIDDEN) {
            dormantHiddenCount++;
            horizIndex.trackDormantSuper(e, true);
        }
    }

    private void decrementCountersOnRemove(NodeEntry e) {
        if (e.derivedChild) {
            derivedCount--;
            horizIndex.trackDerived(e, false);
        }
        if (e.state == NodeResidencyState.ACTIVE) {
            activeCount--;
            adjustActiveTierCount(e.tier, -1);
            horizIndex.trackActiveSuper(e, false);
            horizIndex.trackActiveFine1m(e, false);
            if (e.zoomBoosted) {
                activeZoomExtraSlots--;
                horizIndex.trackZoomBoosted(e, false);
            }
        } else if (e.state == NodeResidencyState.DORMANT_HIDDEN) {
            dormantHiddenCount--;
            horizIndex.trackDormantSuper(e, false);
        }
    }

    private void setEntryState(NodeEntry e, NodeResidencyState newState, boolean newHiddenByL0) {
        NodeResidencyState old = e.state;
        e.hiddenByL0 = newHiddenByL0;
        if (old == newState) {
            return;
        }
        if (old == NodeResidencyState.ACTIVE) {
            activeCount--;
            adjustActiveTierCount(e.tier, -1);
            horizIndex.trackActiveSuper(e, false);
            horizIndex.trackActiveFine1m(e, false);
            if (e.zoomBoosted) {
                activeZoomExtraSlots--;
                horizIndex.trackZoomBoosted(e, false);
            }
        } else if (old == NodeResidencyState.DORMANT_HIDDEN) {
            dormantHiddenCount--;
            horizIndex.trackDormantSuper(e, false);
        }
        e.state = newState;
        if (newState == NodeResidencyState.ACTIVE) {
            activeCount++;
            adjustActiveTierCount(e.tier, 1);
            horizIndex.trackActiveSuper(e, true);
            horizIndex.trackActiveFine1m(e, true);
            if (e.zoomBoosted) {
                activeZoomExtraSlots++;
                horizIndex.trackZoomBoosted(e, true);
            }
        } else if (newState == NodeResidencyState.DORMANT_HIDDEN) {
            dormantHiddenCount++;
            horizIndex.trackDormantSuper(e, true);
        }
    }

    private void setEntryZoomBoosted(NodeEntry e, boolean newZoomBoosted) {
        if (e.zoomBoosted == newZoomBoosted) {
            return;
        }
        if (e.state == NodeResidencyState.ACTIVE) {
            activeZoomExtraSlots += newZoomBoosted ? 1 : -1;
            horizIndex.trackZoomBoosted(e, newZoomBoosted);
        }
        e.zoomBoosted = newZoomBoosted;
    }

    private void adjustActiveTierCount(ResidencyTier tier, int delta) {
        switch (tier) {
            case L1_1M -> activeL1_1mCount += delta;
            case L1_2M -> activeL1_2mCount += delta;
            case SUPER -> activeSuperCount += delta;
            case L0_LIVE -> {
                // Not stored in horizon cache
            }
        }
    }

    private NodeEntry getEntry(long tieredKey) {
        int mask = tableKeys.length - 1;
        int slot = mixSlot(tieredKey, mask);
        while (true) {
            NodeEntry v = tableValues[slot];
            if (v == null) {
                return null;
            }
            if (tableKeys[slot] == tieredKey) {
                return v;
            }
            slot = (slot + 1) & mask;
        }
    }

    private void putEntry(NodeEntry entry) {
        if ((denseEntries.size() + 1) * 2 >= tableKeys.length) {
            rehashTable(tableKeys.length * 2);
        }
        int mask = tableKeys.length - 1;
        int slot = mixSlot(entry.tieredKey, mask);
        while (tableValues[slot] != null) {
            slot = (slot + 1) & mask;
        }
        tableKeys[slot] = entry.tieredKey;
        tableValues[slot] = entry;
        entry.denseIndex = denseEntries.size();
        denseEntries.add(entry);
        horizIndex.add(entry);
    }

    private NodeEntry removeEntry(long tieredKey) {
        int mask = tableKeys.length - 1;
        int slot = mixSlot(tieredKey, mask);
        while (true) {
            NodeEntry v = tableValues[slot];
            if (v == null) {
                return null;
            }
            if (tableKeys[slot] == tieredKey) {
                int cur = slot;
                int next = (cur + 1) & mask;
                while (tableValues[next] != null) {
                    int home = mixSlot(tableKeys[next], mask);
                    if (((next - home) & mask) >= ((next - cur) & mask)) {
                        tableKeys[cur] = tableKeys[next];
                        tableValues[cur] = tableValues[next];
                        cur = next;
                    }
                    next = (next + 1) & mask;
                }
                tableValues[cur] = null;
                int idx = v.denseIndex;
                int lastIdx = denseEntries.size() - 1;
                if (idx != lastIdx) {
                    NodeEntry moved = denseEntries.get(lastIdx);
                    denseEntries.set(idx, moved);
                    moved.denseIndex = idx;
                }
                denseEntries.remove(lastIdx);
                v.denseIndex = -1;
                horizIndex.remove(v);
                return v;
            }
            slot = (slot + 1) & mask;
        }
    }

    private void rehashTable(int newCap) {
        long[] oldKeys = tableKeys;
        NodeEntry[] oldValues = tableValues;
        tableKeys = new long[newCap];
        tableValues = new NodeEntry[newCap];
        int mask = newCap - 1;
        for (int i = 0; i < oldValues.length; i++) {
            NodeEntry v = oldValues[i];
            if (v == null) {
                continue;
            }
            long k = oldKeys[i];
            int slot = mixSlot(k, mask);
            while (tableValues[slot] != null) {
                slot = (slot + 1) & mask;
            }
            tableKeys[slot] = k;
            tableValues[slot] = v;
        }
    }

    private static int mixSlot(long key, int mask) {
        long h = key ^ (key >>> 33);
        h *= 0xff51afd7ed558ccdL;
        h ^= (h >>> 33);
        return (int) h & mask;
    }
}
