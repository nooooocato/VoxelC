package dev.voxelc.core.arena;

import dev.voxelc.core.arena.VmaRegionArena.EvictionPoolKind;
import dev.voxelc.core.arena.VmaRegionArena.EvictionReason;
import dev.voxelc.core.arena.VmaRegionArena.SectionCoordPredicate;
import dev.voxelc.core.arena.VmaRegionArena.SectionCoordToInt;
import dev.voxelc.core.arena.VmaRegionArena.SectionKey;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;
import java.util.function.IntUnaryOperator;
import java.util.function.LongPredicate;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * Stateful VRAM pressure, Schmidt-trigger watermark, Stream-1/P0 strip-and-rehydrate, and 9-tier
 * progressive eviction governor extracted from {@link VmaRegionArena}.
 *
 * <p>Operates strictly with zero per-frame heap allocations on the Render Thread over {@link
 * ArenaResidentTracker}'s flat SoA arrays and {@link SizeClassSlabAllocator} pools.
 */
final class ArenaPressureEvictionGovernor {

    private static final EvictionPoolKind[] EVICTION_POOLS = EvictionPoolKind.values();
    private static final int MAX_EVICTIONS_PER_ALLOC = 128;
    private static final double RETAINED_LOD0_RELIEF_TARGET_UTIL = 0.70;

    private final VmaRegionArena arena;
    private final ArenaResidentTracker tracker;
    private final ArenaSectionPoolWriter poolWriter;
    private final DeferredArenaFreeRing deferredFreeRing;
    private final BitsetSlotAllocator sectionSlotAllocator;
    private final SizeClassSlabAllocator voxelQuadAllocator;
    private final SizeClassSlabAllocator generalQuadAllocator;
    private final BitsetSlotAllocator lightGridSlotAllocator;
    private final BitsetSlotAllocator biomePaletteSlotAllocator;
    private final BiomePaletteDedupIndex biomePaletteDedup;

    private final QuarantineMetaBatchSorter immediateEvictMetaBatch =
            new QuarantineMetaBatchSorter(64);
    private final int[] clockVictimScratch = new int[MAX_EVICTIONS_PER_ALLOC];

    private int pausedPoolsMask;
    private boolean gpuVisibilityFeedbackActive;
    private long diagPausedRejects;
    private long diagLod0PressureEvictions;
    private long diagStream0OnlyAdmissions;
    private long diagVoxFails;
    private long diagGenFails;
    private long diagAuxFails;
    private int diagLastFailVoxSlab;
    private int diagLastFailGenSlab;
    private int diagLastFailInFrustum;
    private int diagLastFailLod;

    ArenaPressureEvictionGovernor(
            VmaRegionArena arena,
            ArenaResidentTracker tracker,
            ArenaSectionPoolWriter poolWriter,
            DeferredArenaFreeRing deferredFreeRing,
            BitsetSlotAllocator sectionSlotAllocator,
            SizeClassSlabAllocator voxelQuadAllocator,
            SizeClassSlabAllocator generalQuadAllocator,
            BitsetSlotAllocator lightGridSlotAllocator,
            BitsetSlotAllocator biomePaletteSlotAllocator,
            BiomePaletteDedupIndex biomePaletteDedup) {
        this.arena = arena;
        this.tracker = tracker;
        this.poolWriter = poolWriter;
        this.deferredFreeRing = deferredFreeRing;
        this.sectionSlotAllocator = sectionSlotAllocator;
        this.voxelQuadAllocator = voxelQuadAllocator;
        this.generalQuadAllocator = generalQuadAllocator;
        this.lightGridSlotAllocator = lightGridSlotAllocator;
        this.biomePaletteSlotAllocator = biomePaletteSlotAllocator;
        this.biomePaletteDedup = biomePaletteDedup;
    }

    QuarantineMetaBatchSorter immediateEvictMetaBatch() {
        return immediateEvictMetaBatch;
    }

    void reset() {
        pausedPoolsMask = 0;
    }

    void setGpuVisibilityFeedbackActive(boolean active) {
        this.gpuVisibilityFeedbackActive = active;
    }

    boolean isGpuOccluded(int primarySlot, long frameIndex) {
        return gpuVisibilityFeedbackActive
                && tracker.isGpuOccluded(
                        primarySlot,
                        frameIndex,
                        VmaRegionArena.GPU_VIS_WARMUP_GRACE_FRAMES,
                        VmaRegionArena.GPU_VIS_OCCLUSION_GRACE_FRAMES);
    }

    void recordPausedReject() {
        diagPausedRejects++;
    }

    void recordAuxFailure() {
        diagAuxFails++;
    }

    void recordVoxelFailure(int requestedQuads, boolean inFrustum, int lod) {
        diagVoxFails++;
        diagLastFailVoxSlab = voxelQuadAllocator.slabSizeFor(requestedQuads);
        diagLastFailInFrustum = inFrustum ? 1 : 0;
        diagLastFailLod = lod;
    }

    void recordGeneralFailure(int requestedQuads, boolean inFrustum, int lod) {
        diagGenFails++;
        diagLastFailGenSlab = generalQuadAllocator.slabSizeFor(requestedQuads);
        diagLastFailInFrustum = inFrustum ? 1 : 0;
        diagLastFailLod = lod;
    }

    void recordStream0OnlyAdmission() {
        diagStream0OnlyAdmissions++;
    }

    long nonPausedAllocationFailureCount() {
        return diagVoxFails + diagGenFails + diagAuxFails;
    }

    long pausedAdmissionRejectCount() {
        return diagPausedRejects;
    }

    long lod0PressureEvictionCount() {
        return diagLod0PressureEvictions;
    }

    long stream0OnlyAdmissionCount() {
        return diagStream0OnlyAdmissions;
    }

    boolean shouldUseLightGridValve(int chebyshevDist) {
        return chebyshevDist > VmaRegionArena.LIGHT_GRID_VALVE_DISTANCE_CHUNKS
                || poolUtilization(EvictionPoolKind.LIGHT_GRID_SLOT)
                        >= VmaRegionArena.LIGHT_GRID_VALVE_OCCUPANCY;
    }

    double maxPoolUtilization() {
        double maxUtil = 0.0;
        for (EvictionPoolKind kind : EVICTION_POOLS) {
            maxUtil = Math.max(maxUtil, poolUtilization(kind));
        }
        return maxUtil;
    }

    double maxHorizonPoolUtilization() {
        return Math.max(
                poolUtilization(EvictionPoolKind.SECTION_SLOT),
                Math.max(
                        poolUtilization(EvictionPoolKind.VOXEL_QUADS),
                        poolUtilization(EvictionPoolKind.BIOME_PALETTE_SLOT)));
    }

    double poolUtilization(EvictionPoolKind kind) {
        int cap = poolCapacity(kind);
        return cap > 0 ? (double) (cap - poolFreeSlots(kind)) / cap : 0.0;
    }

    int poolUtilizationPct(EvictionPoolKind kind) {
        return (int) Math.round(poolUtilization(kind) * 100.0);
    }

    boolean isAdmissionPaused() {
        updateAdmissionPressureState();
        return pausedPoolsMask != 0;
    }

    boolean isHorizonAdmissionPaused() {
        updateAdmissionPressureState();
        int horizonMask =
                (1 << EvictionPoolKind.SECTION_SLOT.ordinal())
                        | (1 << EvictionPoolKind.VOXEL_QUADS.ordinal())
                        | (1 << EvictionPoolKind.BIOME_PALETTE_SLOT.ordinal());
        return (pausedPoolsMask & horizonMask) != 0;
    }

    boolean isRequestedPoolAdmissionPaused(
            boolean needsVoxel, boolean needsGeneral, boolean needsLight, boolean needsBiome) {
        updateAdmissionPressureState();
        int reqMask = 1 << EvictionPoolKind.SECTION_SLOT.ordinal();
        if (needsVoxel) {
            reqMask |= 1 << EvictionPoolKind.VOXEL_QUADS.ordinal();
        }
        if (needsGeneral) {
            reqMask |= 1 << EvictionPoolKind.GENERAL_QUADS.ordinal();
        }
        if (needsLight) {
            reqMask |= 1 << EvictionPoolKind.LIGHT_GRID_SLOT.ordinal();
        }
        if (needsBiome) {
            reqMask |= 1 << EvictionPoolKind.BIOME_PALETTE_SLOT.ordinal();
        }
        return (pausedPoolsMask & reqMask) != 0;
    }

    void updateAdmissionPressureState() {
        for (EvictionPoolKind kind : EVICTION_POOLS) {
            int bit = 1 << kind.ordinal();
            if (kind == EvictionPoolKind.LIGHT_GRID_SLOT) {
                pausedPoolsMask &= ~bit;
                continue;
            }
            double util = poolUtilization(kind);
            if ((pausedPoolsMask & bit) == 0 && util >= VmaRegionArena.PRESSURE_HIGH_WATER) {
                pausedPoolsMask |= bit;
            } else if ((pausedPoolsMask & bit) != 0 && util <= VmaRegionArena.PRESSURE_LOW_WATER) {
                pausedPoolsMask &= ~bit;
            }
        }
    }

    boolean needsProactivePressureRelief() {
        return isAdmissionPaused()
                || (poolUtilization(EvictionPoolKind.GENERAL_QUADS)
                                >= VmaRegionArena.STREAM1_STRIP_TRIGGER_UTIL
                        && tracker.lod12GeneralQuads() > 0);
    }

    int globalLod12GeneralQuota() {
        int freeAboveLod0 =
                Math.max(0, generalQuadAllocator.capacity() - tracker.lod0GeneralQuads());
        int dynamicShare =
                (int) Math.floor(freeAboveLod0 * VmaRegionArena.LOD12_GENERAL_QUOTA_FREE_RATIO);
        return Math.min(VmaRegionArena.LOD12_GENERAL_QUAD_CAP, dynamicShare);
    }

    boolean isStream1RehydrateEligible(boolean spyglassActive) {
        double util = poolUtilization(EvictionPoolKind.GENERAL_QUADS);
        return spyglassActive
                ? util < VmaRegionArena.STREAM1_STRIP_TRIGGER_UTIL
                : util <= VmaRegionArena.STREAM1_REHYDRATE_LOW_WATER;
    }

    int collectRehydratableStrippedSlots(int[] outSlots, boolean spyglassActive) {
        return isStream1RehydrateEligible(spyglassActive)
                ? tracker.collectRehydratableStrippedSlots(outSlots)
                : 0;
    }

    String poolUtilizationSummary() {
        return String.format(
                Locale.ROOT,
                "sec=%.3f(%d/%d) vox=%.3f gen=%.3f lgt=%.3f(%d/%d) bio=%.3f def=%d lv=%d lg=%d fail[p=%d,v=%d(%d),g=%d(%d,f%d,L%d),a=%d]",
                poolUtilization(EvictionPoolKind.SECTION_SLOT),
                sectionSlotAllocator.capacity() - sectionSlotAllocator.freeSlots(),
                sectionSlotAllocator.capacity(),
                poolUtilization(EvictionPoolKind.VOXEL_QUADS),
                poolUtilization(EvictionPoolKind.GENERAL_QUADS),
                poolUtilization(EvictionPoolKind.LIGHT_GRID_SLOT),
                lightGridSlotAllocator.capacity() - lightGridSlotAllocator.freeSlots(),
                lightGridSlotAllocator.capacity(),
                poolUtilization(EvictionPoolKind.BIOME_PALETTE_SLOT),
                arena.deferredFreePendingCount(),
                voxelQuadAllocator.largestContiguousFreeBlock(),
                generalQuadAllocator.largestContiguousFreeBlock(),
                diagPausedRejects,
                diagVoxFails,
                diagLastFailVoxSlab,
                diagGenFails,
                diagLastFailGenSlab,
                diagLastFailInFrustum,
                diagLastFailLod,
                diagAuxFails);
    }

    int stripLodGeneralQuadsInPlace(
            int targetQuads,
            boolean immediateReclaim,
            SectionKey protectedKey,
            int protectedShift,
            long[] pinnedNodeKeys,
            int pinnedCount,
            LongPredicate inFrustumNodeFn,
            SectionCoordToInt chebyshevDistFn) {
        if (targetQuads <= 0 || tracker.lod12GeneralQuads() <= 0) {
            return 0;
        }
        int strippedSections = 0;
        long reclaimedQuads = 0L;
        long currentFrame = arena.currentFrameIndex();

        // Tier-A: free slotP0Count == 0 slabs whole, protecting P0 see-through glass.
        int pickedA =
                tracker.selectLodGeneralStripVictims(
                        protectedKey,
                        protectedShift,
                        pinnedNodeKeys,
                        pinnedCount,
                        currentFrame,
                        gpuVisibilityFeedbackActive,
                        VmaRegionArena.GPU_VIS_WARMUP_GRACE_FRAMES,
                        VmaRegionArena.GPU_VIS_OCCLUSION_GRACE_FRAMES,
                        inFrustumNodeFn,
                        chebyshevDistFn,
                        false,
                        clockVictimScratch);
        for (int i = 0; i < pickedA && reclaimedQuads < targetQuads; i++) {
            long gain = stripWholeSlab(clockVictimScratch[i], immediateReclaim, inFrustumNodeFn);
            if (gain > 0L) {
                reclaimedQuads += gain;
                strippedSections++;
            }
        }

        // Tier-B (>= 78%) or >= 85% fallback: handle remaining slots carrying P0 cards.
        double genUtil = poolUtilization(EvictionPoolKind.GENERAL_QUADS);
        if (reclaimedQuads < targetQuads
                && genUtil >= VmaRegionArena.STREAM0_ONLY_ADMISSION_UTIL
                && tracker.lod12GeneralQuads() > 0) {
            int pickedB =
                    tracker.selectLodGeneralStripVictims(
                            protectedKey,
                            protectedShift,
                            pinnedNodeKeys,
                            pinnedCount,
                            currentFrame,
                            gpuVisibilityFeedbackActive,
                            VmaRegionArena.GPU_VIS_WARMUP_GRACE_FRAMES,
                            VmaRegionArena.GPU_VIS_OCCLUSION_GRACE_FRAMES,
                            inFrustumNodeFn,
                            chebyshevDistFn,
                            true,
                            clockVictimScratch);
            for (int i = 0; i < pickedB && reclaimedQuads < targetQuads; i++) {
                int slot = clockVictimScratch[i];
                int oldGenCount = tracker.generalCountAt(slot);
                int p0Count = tracker.p0CountAt(slot);
                if (oldGenCount <= 0) {
                    continue;
                }
                if (genUtil < VmaRegionArena.PRESSURE_HIGH_WATER
                        && p0Count > 0
                        && p0Count < oldGenCount) {
                    long gain = compactSlotToP0Only(slot, oldGenCount, p0Count);
                    if (gain > 0L) {
                        reclaimedQuads += gain;
                        strippedSections++;
                        continue;
                    }
                }
                if (p0Count > 0) {
                    tracker.markNeedsP0Stream0Fallback(slot, true);
                    if (genUtil >= VmaRegionArena.PRESSURE_HIGH_WATER) {
                        long gain = stripWholeSlab(slot, immediateReclaim, inFrustumNodeFn);
                        if (gain > 0L) {
                            reclaimedQuads += gain;
                            strippedSections++;
                        }
                    }
                } else {
                    long gain = stripWholeSlab(slot, immediateReclaim, inFrustumNodeFn);
                    if (gain > 0L) {
                        reclaimedQuads += gain;
                        strippedSections++;
                    }
                }
            }
        }
        if (strippedSections > 0) {
            updateAdmissionPressureState();
        }
        return strippedSections;
    }

    private long stripWholeSlab(int slot, boolean immediateReclaim, LongPredicate inFrustumNodeFn) {
        int oldGenCount = tracker.generalCountAt(slot);
        int oldGenOffset = tracker.generalOffsetAt(slot);
        if (oldGenCount <= 0) {
            return 0L;
        }
        SectionMetaLayout.SectionMeta oldMeta = tracker.metaAtSlot(slot);
        SectionMetaLayout.SectionMeta strippedMeta =
                oldMeta == null
                        ? null
                        : new SectionMetaLayout.SectionMeta(
                                oldMeta.sectionX(),
                                oldMeta.sectionY(),
                                oldMeta.sectionZ(),
                                oldMeta.voxelQuadOffset(),
                                oldMeta.voxelQuadCount(),
                                0,
                                0,
                                oldMeta.packedModifyStamps(),
                                oldMeta.lodAndFlags() & ~SectionMetaLayout.FLAG_HAS_STREAM1_BOUNDS,
                                oldMeta.lightGridSlot(),
                                0,
                                0,
                                oldMeta.voxelDirEnd01(),
                                oldMeta.voxelDirEnd23(),
                                oldMeta.voxelDirEnd45(),
                                oldMeta.uniformLightAndReserved());
        if (strippedMeta != null) {
            poolWriter.writeSectionMeta(slot, strippedMeta);
        }
        tracker.clearGeneralQuadsInPlace(slot, strippedMeta);
        arena.decrementLogicalGeneralQuads(oldGenCount);
        long nk = tracker.nodeKeyAtSlot(slot);
        boolean inFrustum = inFrustumNodeFn != null && inFrustumNodeFn.test(nk);
        long currentFrame = arena.currentFrameIndex();
        boolean coldOutOfFrustum =
                !inFrustum
                        && (currentFrame - tracker.slotLastUsedFrame(slot))
                                >= VmaRegionArena.HOT_SECTION_PROTECTION_FRAMES;
        if (immediateReclaim && coldOutOfFrustum) {
            generalQuadAllocator.free(oldGenOffset, oldGenCount);
        } else {
            deferredFreeRing.enqueue(
                    -1,
                    null,
                    0,
                    0,
                    oldGenOffset,
                    oldGenCount,
                    VmaRegionArena.NO_LIGHT_GRID_SLOT,
                    SectionMetaLayout.BIOME_PALETTE_SLOT_NONE,
                    currentFrame);
        }
        int slabGain = generalQuadAllocator.slabSizeFor(oldGenCount);
        return Math.max(oldGenCount, slabGain);
    }

    private long compactSlotToP0Only(int slot, int oldGenCount, int p0Count) {
        byte[] p0Bytes = tracker.p0GeneralBytesAt(slot);
        if (p0Bytes == null || p0Bytes.length < p0Count * GeneralQuadLayout.BYTE_SIZE) {
            return 0L;
        }
        int newGenOffset = generalQuadAllocator.allocate(p0Count);
        if (newGenOffset < 0) {
            return 0L;
        }
        int oldGenOffset = tracker.generalOffsetAt(slot);
        poolWriter.writeGeneralQuads(
                newGenOffset, ByteBuffer.wrap(p0Bytes).order(ByteOrder.LITTLE_ENDIAN));
        SectionMetaLayout.SectionMeta oldMeta = tracker.metaAtSlot(slot);
        SectionMetaLayout.SectionMeta compactMeta =
                oldMeta == null
                        ? null
                        : new SectionMetaLayout.SectionMeta(
                                oldMeta.sectionX(),
                                oldMeta.sectionY(),
                                oldMeta.sectionZ(),
                                oldMeta.voxelQuadOffset(),
                                oldMeta.voxelQuadCount(),
                                newGenOffset,
                                p0Count,
                                oldMeta.packedModifyStamps(),
                                oldMeta.lodAndFlags() & ~SectionMetaLayout.FLAG_HAS_STREAM1_BOUNDS,
                                oldMeta.lightGridSlot(),
                                0,
                                0,
                                oldMeta.voxelDirEnd01(),
                                oldMeta.voxelDirEnd23(),
                                oldMeta.voxelDirEnd45(),
                                oldMeta.uniformLightAndReserved());
        if (compactMeta != null) {
            poolWriter.writeSectionMeta(slot, compactMeta);
        }
        tracker.updateGeneralQuadsCompacted(slot, newGenOffset, p0Count, compactMeta);
        arena.decrementLogicalGeneralQuads(oldGenCount - p0Count);
        deferredFreeRing.enqueue(
                -1,
                null,
                0,
                0,
                oldGenOffset,
                oldGenCount,
                VmaRegionArena.NO_LIGHT_GRID_SLOT,
                SectionMetaLayout.BIOME_PALETTE_SLOT_NONE,
                arena.currentFrameIndex());
        int oldSlab = generalQuadAllocator.slabSizeFor(oldGenCount);
        int newSlab = generalQuadAllocator.slabSizeFor(p0Count);
        return Math.max(oldGenCount - p0Count, Math.max(0, oldSlab - newSlab));
    }

    static byte[] extractP0PrefixBytes(ByteBuffer generalQuads, int p0Count) {
        if (p0Count <= 0 || generalQuads == null) {
            return null;
        }
        int bytesNeeded = p0Count * GeneralQuadLayout.BYTE_SIZE;
        if (generalQuads.remaining() < bytesNeeded) {
            return null;
        }
        byte[] prefix = new byte[bytesNeeded];
        ByteBuffer dup = generalQuads.slice().order(ByteOrder.LITTLE_ENDIAN);
        dup.get(prefix, 0, bytesNeeded);
        return prefix;
    }

    int allocatePoolWithEviction(
            EvictionPoolKind poolKind,
            int requestedCount,
            SectionKey protectedKey,
            long[] pinnedNodeKeys,
            int pinnedCount,
            int incomingLod,
            Predicate<SectionKey> inFrustumFn,
            ToIntFunction<SectionKey> chebyshevDistFn) {
        int poolCap = poolCapacity(poolKind);
        int offset = tryAllocateFromPoolOrEmpty(poolKind, requestedCount);
        if (offset >= 0 || requestedCount > poolCap) {
            return offset;
        }

        // FR-2b.3: Strip LOD >= 1 Stream-1 proxies in-place STRICTLY BEFORE any LOD 0 eviction!
        if (poolKind == EvictionPoolKind.GENERAL_QUADS && tracker.lod12GeneralQuads() > 0) {
            int neededSlabFirst = neededSlabForPool(poolKind, requestedCount);
            LongPredicate nodeFrustum =
                    inFrustumFn != null
                            ? nk ->
                                    inFrustumFn.test(
                                            new SectionKey(
                                                    PackedNodeKey.originSectionX(nk),
                                                    PackedNodeKey.originSectionY(nk),
                                                    PackedNodeKey.originSectionZ(nk)))
                            : null;
            SectionCoordToInt primDist =
                    chebyshevDistFn != null
                            ? (sx, sy, sz) -> chebyshevDistFn.applyAsInt(new SectionKey(sx, sy, sz))
                            : null;
            int stripped =
                    stripLodGeneralQuadsInPlace(
                            Math.max(neededSlabFirst * 2, requestedCount),
                            true,
                            protectedKey,
                            -1,
                            pinnedNodeKeys,
                            pinnedCount,
                            nodeFrustum,
                            primDist);
            if (stripped > 0) {
                offset = tryAllocateFromPoolOrEmpty(poolKind, requestedCount);
                if (offset >= 0) {
                    return offset;
                }
            }
        }

        long currentFrame = arena.currentFrameIndex();
        IntUnaryOperator contributionFn = contributionFnForPool(poolKind);
        int neededSlab = neededSlabForPool(poolKind, requestedCount);
        int effectiveFree = Math.max(0, poolFreeSlots(poolKind));
        int targetGather = neededSlab > 1 ? Math.min(poolCap, neededSlab * 4) : neededSlab;
        int deficit = Math.max(targetGather, neededSlab - effectiveFree);
        int picked =
                tracker.selectClockEvictionSlots(
                        contributionFn,
                        protectedKey,
                        pinnedNodeKeys,
                        pinnedCount,
                        incomingLod,
                        currentFrame,
                        VmaRegionArena.HOT_SECTION_PROTECTION_FRAMES,
                        deficit,
                        inFrustumFn,
                        chebyshevDistFn,
                        clockVictimScratch);
        if (picked <= 0 && targetGather > neededSlab) {
            deficit = Math.max(neededSlab, neededSlab - effectiveFree);
            picked =
                    tracker.selectClockEvictionSlots(
                            contributionFn,
                            protectedKey,
                            pinnedNodeKeys,
                            pinnedCount,
                            incomingLod,
                            currentFrame,
                            VmaRegionArena.HOT_SECTION_PROTECTION_FRAMES,
                            deficit,
                            inFrustumFn,
                            chebyshevDistFn,
                            clockVictimScratch);
        }
        if (picked > 0) {
            immediateEvictMetaBatch.clear();
            for (int i = 0; i < picked; i++) {
                int victimSlot = clockVictimScratch[i];
                boolean wasLod0 = isSlotLodZero(victimSlot);
                int mergedSpan =
                        arena.evictSlotInternal(
                                victimSlot,
                                poolKind,
                                true,
                                EvictionReason.PRESSURE,
                                immediateEvictMetaBatch);
                if (mergedSpan >= 0 && wasLod0) {
                    diagLod0PressureEvictions++;
                }
                if (mergedSpan >= neededSlab) {
                    offset = tryAllocateFromPoolOrEmpty(poolKind, requestedCount);
                    if (offset >= 0) {
                        immediateEvictMetaBatch.flushZeroedSectionMeta(poolWriter);
                        return offset;
                    }
                }
            }
            immediateEvictMetaBatch.flushZeroedSectionMeta(poolWriter);
            offset = tryAllocateFromPoolOrEmpty(poolKind, requestedCount);
            if (offset >= 0) {
                return offset;
            }
        }
        SizeClassSlabAllocator quadAlloc = slabAllocatorForQuadPool(poolKind);
        int blockPow2 =
                neededSlab <= 0
                        ? 0
                        : (Integer.bitCount(neededSlab) == 1
                                ? neededSlab
                                : Integer.highestOneBit(neededSlab) << 1);
        if (quadAlloc != null && blockPow2 > quadAlloc.minSlabQuads() && blockPow2 <= poolCap) {
            SectionCoordPredicate safeInFrustum =
                    (sx, sy, sz) ->
                            inFrustumFn != null && inFrustumFn.test(new SectionKey(sx, sy, sz));
            int buddyCount =
                    tracker.selectBuddyBlockEvictionSlots(
                            poolKind == EvictionPoolKind.GENERAL_QUADS,
                            quadAlloc,
                            blockPow2,
                            deferredFreeRing,
                            protectedKey,
                            pinnedNodeKeys,
                            pinnedCount,
                            incomingLod,
                            currentFrame,
                            VmaRegionArena.HOT_SECTION_PROTECTION_FRAMES,
                            false,
                            safeInFrustum);
            if (buddyCount == 0
                    && incomingLod == 0
                    && inFrustumFn != null
                    && protectedKey != null
                    && inFrustumFn.test(protectedKey)) {
                buddyCount =
                        tracker.selectBuddyBlockEvictionSlots(
                                poolKind == EvictionPoolKind.GENERAL_QUADS,
                                quadAlloc,
                                blockPow2,
                                deferredFreeRing,
                                protectedKey,
                                pinnedNodeKeys,
                                pinnedCount,
                                incomingLod,
                                currentFrame,
                                VmaRegionArena.HOT_SECTION_PROTECTION_FRAMES,
                                true,
                                false,
                                safeInFrustum);
                if (buddyCount == 0 && blockPow2 >= quadAlloc.minSlabQuads() * 4) {
                    buddyCount =
                            tracker.selectBuddyBlockEvictionSlots(
                                    poolKind == EvictionPoolKind.GENERAL_QUADS,
                                    quadAlloc,
                                    blockPow2,
                                    deferredFreeRing,
                                    protectedKey,
                                    pinnedNodeKeys,
                                    pinnedCount,
                                    incomingLod,
                                    currentFrame,
                                    VmaRegionArena.HOT_SECTION_PROTECTION_FRAMES,
                                    true,
                                    true,
                                    safeInFrustum);
                }
            }
            if (buddyCount > 0) {
                int[] victims = tracker.evictionSlotScratch();
                immediateEvictMetaBatch.clear();
                for (int i = 0; i < buddyCount; i++) {
                    int victimSlot = victims[i];
                    boolean wasLod0 = isSlotLodZero(victimSlot);
                    if (arena.evictSlotInternal(
                                            victimSlot,
                                            poolKind,
                                            true,
                                            EvictionReason.PRESSURE,
                                            immediateEvictMetaBatch)
                                    >= 0
                            && wasLod0) {
                        diagLod0PressureEvictions++;
                    }
                }
                immediateEvictMetaBatch.flushZeroedSectionMeta(poolWriter);
                return tryAllocateFromPoolOrEmpty(poolKind, requestedCount);
            }
        }
        return -1;
    }

    int evictPressureVictimsByNode(
            long frameIndex,
            int maxVictimSections,
            LongPredicate inFrustumNodeFn,
            SectionCoordToInt chebyshevDistFn) {
        arena.advanceFrameIndex(frameIndex);
        if (maxVictimSections <= 0) {
            return 0;
        }
        LongPredicate safeFrustum = inFrustumNodeFn != null ? inFrustumNodeFn : nk -> false;
        SectionCoordToInt safeDist = chebyshevDistFn != null ? chebyshevDistFn : (_, _, _) -> 0;
        // FR-2b.3: At GENERAL_QUADS >= 72%, run in-place Stream-1-only strip across LOD >= 1
        // strictly BEFORE Tier 2-3 (out-of-frustum LOD 0) eviction and BEFORE admission pauses!
        if (poolUtilization(EvictionPoolKind.GENERAL_QUADS)
                        >= VmaRegionArena.STREAM1_STRIP_TRIGGER_UTIL
                && tracker.lod12GeneralQuads() > 0) {
            int genCap = poolCapacity(EvictionPoolKind.GENERAL_QUADS);
            int stripTarget =
                    Math.max(
                            1,
                            (int)
                                    Math.ceil(
                                            (poolUtilization(EvictionPoolKind.GENERAL_QUADS)
                                                            - VmaRegionArena
                                                                    .STREAM1_REHYDRATE_LOW_WATER)
                                                    * genCap));
            int stripped =
                    stripLodGeneralQuadsInPlace(
                            stripTarget, false, null, -1, null, 0, safeFrustum, safeDist);
            if (stripped > 0 && !isAdmissionPaused()) {
                return stripped;
            }
        }
        if (!isAdmissionPaused()) {
            return 0;
        }
        EvictionPoolKind targetPool = mostPressuredPausedPool();
        int cap = poolCapacity(targetPool);
        int rawDeficit =
                Math.max(
                        1,
                        (int)
                                Math.ceil(
                                        (poolUtilization(targetPool)
                                                        - VmaRegionArena.PRESSURE_LOW_WATER)
                                                * cap));
        long pendingUnits =
                deferredFreeRing.pendingPoolUnits(
                        targetPool,
                        voxelQuadAllocator,
                        generalQuadAllocator,
                        VmaRegionArena.NO_LIGHT_GRID_SLOT,
                        SectionMetaLayout.BIOME_PALETTE_SLOT_NONE);
        long deficit = rawDeficit - pendingUnits;
        if (deficit <= 0L) {
            return 0;
        }
        IntUnaryOperator contrib = contributionFnForPool(targetPool);
        LongPredicate allowInFrustum = nk -> false;
        LongPredicate nearGuardOrInFrustum =
                nk ->
                        safeFrustum.test(nk)
                                || safeDist.applyAsInt(
                                                PackedNodeKey.originSectionX(nk),
                                                PackedNodeKey.originSectionY(nk),
                                                PackedNodeKey.originSectionZ(nk))
                                        <= 12;
        LongPredicate nearChamberGuard =
                nk ->
                        safeDist.applyAsInt(
                                        PackedNodeKey.originSectionX(nk),
                                        PackedNodeKey.originSectionY(nk),
                                        PackedNodeKey.originSectionZ(nk))
                                <= 2;

        long currentFrame = arena.currentFrameIndex();
        int evicted = 0;
        long reclaimedUnits = 0L;
        for (int tier = 0;
                tier < 9 && evicted < maxVictimSections && reclaimedUnits < deficit;
                tier++) {
            boolean requireGpuOccluded = (tier == 4 || tier == 5);
            if (requireGpuOccluded && !gpuVisibilityFeedbackActive) {
                continue;
            }
            int tierLod = (tier <= 1 || tier == 4 || tier == 6) ? 1 : 0;
            long tierMinIdle =
                    (tier == 0 || tier == 2 || tier == 7)
                            ? VmaRegionArena.HOT_SECTION_PROTECTION_FRAMES
                            : 0L;
            LongPredicate tierFrustum =
                    switch (tier) {
                        case 2, 3 -> nearGuardOrInFrustum;
                        case 4, 6 -> allowInFrustum;
                        case 5 -> nearChamberGuard;
                        default -> safeFrustum;
                    };
            while (evicted < maxVictimSections && reclaimedUnits < deficit) {
                int remainingDeficit = (int) Math.min(Integer.MAX_VALUE, deficit - reclaimedUnits);
                int picked =
                        tracker.selectClockEvictionSlots(
                                contrib,
                                null,
                                -1,
                                null,
                                0,
                                tierLod,
                                currentFrame,
                                tierMinIdle,
                                remainingDeficit,
                                false,
                                requireGpuOccluded,
                                VmaRegionArena.GPU_VIS_WARMUP_GRACE_FRAMES,
                                VmaRegionArena.GPU_VIS_OCCLUSION_GRACE_FRAMES,
                                tierFrustum,
                                safeDist,
                                clockVictimScratch);
                if (picked <= 0) {
                    break;
                }
                int evictedThisPass = 0;
                for (int i = 0;
                        i < picked && evicted < maxVictimSections && reclaimedUnits < deficit;
                        i++) {
                    int slot = clockVictimScratch[i];
                    int slotContrib = contrib.applyAsInt(slot);
                    boolean wasLod0 = isSlotLodZero(slot);
                    if (arena.evictSlotInternal(slot, null, false, EvictionReason.PRESSURE, null)
                            >= 0) {
                        if (wasLod0) {
                            diagLod0PressureEvictions++;
                        }
                        evicted++;
                        evictedThisPass++;
                        reclaimedUnits += Math.max(0, slotContrib);
                    }
                }
                if (evictedThisPass == 0 || picked < clockVictimScratch.length) {
                    break;
                }
            }
        }
        // Deadlock breaker when 100% of remaining targetPool occupants are live in-frustum LOD 0.
        if (evicted == 0) {
            double curUtil = poolUtilization(targetPool);
            if (curUtil >= VmaRegionArena.PRESSURE_HIGH_WATER) {
                int emergencyDeficit = Math.max(1, (int) Math.ceil((curUtil - 0.82) * cap));
                SectionCoordPredicate protectNearOnly =
                        (sx, sy, sz) -> safeDist.applyAsInt(sx, sy, sz) <= 16;
                while (evicted < maxVictimSections && reclaimedUnits < emergencyDeficit) {
                    int remaining =
                            (int) Math.min(Integer.MAX_VALUE, emergencyDeficit - reclaimedUnits);
                    int picked =
                            tracker.selectClockEvictionSlots(
                                    contrib,
                                    null,
                                    null,
                                    0,
                                    0,
                                    currentFrame,
                                    0L,
                                    remaining,
                                    false,
                                    protectNearOnly,
                                    safeDist,
                                    clockVictimScratch);
                    if (picked <= 0) {
                        break;
                    }
                    int evictedThisPass = 0;
                    for (int i = 0;
                            i < picked
                                    && evicted < maxVictimSections
                                    && reclaimedUnits < emergencyDeficit;
                            i++) {
                        int slot = clockVictimScratch[i];
                        int slotContrib = contrib.applyAsInt(slot);
                        boolean wasLod0 = isSlotLodZero(slot);
                        if (arena.evictSlotInternal(
                                        slot, null, false, EvictionReason.PRESSURE, null)
                                >= 0) {
                            if (wasLod0) {
                                diagLod0PressureEvictions++;
                            }
                            evicted++;
                            evictedThisPass++;
                            reclaimedUnits += Math.max(0, slotContrib);
                        }
                    }
                    if (evictedThisPass == 0 || picked < clockVictimScratch.length) {
                        break;
                    }
                }
            }
            if (evicted == 0 && poolUtilization(targetPool) < VmaRegionArena.PRESSURE_HIGH_WATER) {
                pausedPoolsMask &= ~(1 << targetPool.ordinal());
            }
        }
        return evicted;
    }

    /**
     * Evicts farthest/out-of-frustum retained {@code L0_LIVE} sections beyond {@code liveRdDist}
     * once pool pressure reaches {@link VmaRegionArena#PRESSURE_LOW_WATER} ({@code 75%}), keeping
     * in-RD {@code L0_LIVE} and all {@code HORIZON_STATIC}/{@code SUPER} tiers intact.
     */
    int evictRetainedLod0UnderPressure(
            long frameIndex,
            int liveRdDist,
            int maxVictimSections,
            LongPredicate inFrustumNodeFn,
            SectionCoordToInt chebyshevDistFn) {
        arena.advanceFrameIndex(frameIndex);
        if (maxVictimSections <= 0 || maxPoolUtilization() < VmaRegionArena.PRESSURE_LOW_WATER) {
            return 0;
        }
        EvictionPoolKind targetPool = mostPressuredPool();
        double util = poolUtilization(targetPool);
        if (util < VmaRegionArena.PRESSURE_LOW_WATER) {
            return 0;
        }
        int cap = poolCapacity(targetPool);
        int rawDeficit =
                Math.max(1, (int) Math.ceil((util - RETAINED_LOD0_RELIEF_TARGET_UTIL) * cap));
        long pendingUnits =
                deferredFreeRing.pendingPoolUnits(
                        targetPool,
                        voxelQuadAllocator,
                        generalQuadAllocator,
                        VmaRegionArena.NO_LIGHT_GRID_SLOT,
                        SectionMetaLayout.BIOME_PALETTE_SLOT_NONE);
        long deficit = rawDeficit - pendingUnits;
        if (deficit <= 0L) {
            return 0;
        }
        IntUnaryOperator contrib = contributionFnForPool(targetPool);
        LongPredicate safeFrustum = inFrustumNodeFn != null ? inFrustumNodeFn : nk -> false;
        SectionCoordToInt safeDist = chebyshevDistFn != null ? chebyshevDistFn : (_, _, _) -> 0;
        long currentFrame = arena.currentFrameIndex();
        int evicted = 0;
        long reclaimedUnits = 0L;
        while (evicted < maxVictimSections && reclaimedUnits < deficit) {
            int picked =
                    tracker.selectRetainedLod0PressureVictims(
                            contrib,
                            liveRdDist,
                            currentFrame,
                            safeFrustum,
                            safeDist,
                            clockVictimScratch);
            if (picked <= 0) {
                break;
            }
            int evictedThisPass = 0;
            for (int i = 0;
                    i < picked && evicted < maxVictimSections && reclaimedUnits < deficit;
                    i++) {
                int slot = clockVictimScratch[i];
                int slotContrib = contrib.applyAsInt(slot);
                if (arena.evictSlotInternal(slot, null, false, EvictionReason.RETENTION_SWEEP, null)
                        >= 0) {
                    evicted++;
                    evictedThisPass++;
                    reclaimedUnits += Math.max(0, slotContrib);
                }
            }
            if (evictedThisPass == 0 || picked < clockVictimScratch.length) {
                break;
            }
        }
        return evicted;
    }

    private boolean isSlotLodZero(int slot) {
        SectionMetaLayout.SectionMeta m = tracker.metaAtSlot(slot);
        return m != null && SectionMetaLayout.unpackLod(m.lodAndFlags()) == 0;
    }

    private EvictionPoolKind mostPressuredPausedPool() {
        EvictionPoolKind best = null;
        double bestUtil = -1.0;
        for (EvictionPoolKind k : EVICTION_POOLS) {
            if ((pausedPoolsMask & (1 << k.ordinal())) != 0) {
                double u = poolUtilization(k);
                if (u > bestUtil) {
                    bestUtil = u;
                    best = k;
                }
            }
        }
        return best != null ? best : mostPressuredPool();
    }

    private EvictionPoolKind mostPressuredPool() {
        EvictionPoolKind best = EVICTION_POOLS[0];
        double bestUtil = poolUtilization(best);
        for (int i = 1; i < EVICTION_POOLS.length; i++) {
            EvictionPoolKind k = EVICTION_POOLS[i];
            double u = poolUtilization(k);
            if (u > bestUtil) {
                bestUtil = u;
                best = k;
            }
        }
        return best;
    }

    private IntUnaryOperator contributionFnForPool(EvictionPoolKind poolKind) {
        return switch (poolKind) {
            case SECTION_SLOT -> slot -> 1 + tracker.continuationSlots(slot).length;
            case VOXEL_QUADS -> slot -> voxelQuadAllocator.slabSizeFor(tracker.voxelCountAt(slot));
            case GENERAL_QUADS ->
                    slot -> generalQuadAllocator.slabSizeFor(tracker.generalCountAt(slot));
            case LIGHT_GRID_SLOT ->
                    slot -> {
                        SectionMetaLayout.SectionMeta m = tracker.metaAtSlot(slot);
                        return (m != null && m.lightGridSlot() != VmaRegionArena.NO_LIGHT_GRID_SLOT)
                                ? 1
                                : 0;
                    };
            case BIOME_PALETTE_SLOT ->
                    slot -> {
                        SectionMetaLayout.SectionMeta m = tracker.metaAtSlot(slot);
                        if (m == null) {
                            return 0;
                        }
                        int bSlot =
                                SectionMetaLayout.unpackBiomePaletteSlot(
                                        m.uniformLightAndReserved());
                        return (bSlot != SectionMetaLayout.BIOME_PALETTE_SLOT_NONE
                                        && biomePaletteDedup.willReclaimOnRelease(bSlot))
                                ? 1
                                : 0;
                    };
        };
    }

    private int tryAllocateFromPoolOrEmpty(EvictionPoolKind kind, int req) {
        if (req <= 0
                && (kind == EvictionPoolKind.VOXEL_QUADS
                        || kind == EvictionPoolKind.GENERAL_QUADS)) {
            return 0;
        }
        return switch (kind) {
            case SECTION_SLOT -> sectionSlotAllocator.allocateOne();
            case VOXEL_QUADS -> voxelQuadAllocator.allocate(req);
            case GENERAL_QUADS -> generalQuadAllocator.allocate(req);
            case LIGHT_GRID_SLOT -> lightGridSlotAllocator.allocateOne();
            case BIOME_PALETTE_SLOT -> biomePaletteSlotAllocator.allocateOne();
        };
    }

    private int poolCapacity(EvictionPoolKind k) {
        return switch (k) {
            case SECTION_SLOT -> sectionSlotAllocator.capacity();
            case VOXEL_QUADS -> voxelQuadAllocator.capacity();
            case GENERAL_QUADS -> generalQuadAllocator.capacity();
            case LIGHT_GRID_SLOT -> lightGridSlotAllocator.capacity();
            case BIOME_PALETTE_SLOT -> biomePaletteSlotAllocator.capacity();
        };
    }

    private int poolFreeSlots(EvictionPoolKind k) {
        return switch (k) {
            case SECTION_SLOT -> sectionSlotAllocator.freeSlots();
            case VOXEL_QUADS -> voxelQuadAllocator.freeSlots();
            case GENERAL_QUADS -> generalQuadAllocator.freeSlots();
            case LIGHT_GRID_SLOT -> lightGridSlotAllocator.freeSlots();
            case BIOME_PALETTE_SLOT -> biomePaletteSlotAllocator.freeSlots();
        };
    }

    private int neededSlabForPool(EvictionPoolKind k, int req) {
        return switch (k) {
            case VOXEL_QUADS -> voxelQuadAllocator.slabSizeFor(req);
            case GENERAL_QUADS -> generalQuadAllocator.slabSizeFor(req);
            default -> 1;
        };
    }

    private SizeClassSlabAllocator slabAllocatorForQuadPool(EvictionPoolKind k) {
        return switch (k) {
            case VOXEL_QUADS -> voxelQuadAllocator;
            case GENERAL_QUADS -> generalQuadAllocator;
            default -> null;
        };
    }
}
