package dev.voxelc.core.arena;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * Coordinates capacity-pressure pool allocation and eviction for {@link VmaRegionArena}.
 */
final class ArenaPoolEvictionSupport {

    enum EvictionPoolKind {
        SECTION_SLOT,
        VOXEL_QUADS,
        GENERAL_QUADS
    }

    private static final int MAX_EVICTIONS_PER_ALLOC = 128;

    private ArenaPoolEvictionSupport() {
    }

    static int allocatePoolWithEviction(
            EvictionPoolKind poolKind,
            int requestedCount,
            VmaRegionArena.SectionKey protectedKey,
            boolean incomingInFrustum,
            int incomingDist,
            Predicate<VmaRegionArena.SectionKey> inFrustumFn,
            ToIntFunction<VmaRegionArena.SectionKey> chebyshevDistFn,
            RegionArenaAllocator sectionSlotAllocator,
            RegionArenaAllocator voxelQuadAllocator,
            RegionArenaAllocator generalQuadAllocator,
            ArenaResidentTracker tracker,
            ArenaSectionPoolWriter poolWriter
    ) {
        RegionArenaAllocator allocator = switch (poolKind) {
            case SECTION_SLOT -> sectionSlotAllocator;
            case VOXEL_QUADS -> voxelQuadAllocator;
            case GENERAL_QUADS -> generalQuadAllocator;
        };
        int offset = allocator.allocate(requestedCount);
        if (offset >= 0 || requestedCount > allocator.capacity()) {
            return offset;
        }

        List<ArenaEvictionHelper.ResidentCandidate<VmaRegionArena.SectionKey>> candidates =
                new ArrayList<>(Math.min(tracker.size(), 1024));
        ToIntFunction<VmaRegionArena.ResidentSection> contributionFn = switch (poolKind) {
            case SECTION_SLOT -> _ -> 1;
            case VOXEL_QUADS -> VmaRegionArena.ResidentSection::voxelQuadCount;
            case GENERAL_QUADS -> VmaRegionArena.ResidentSection::generalQuadCount;
        };
        long totalEvictableSlots = tracker.collectEvictionCandidates(
                contributionFn, protectedKey, incomingInFrustum, incomingDist,
                inFrustumFn, chebyshevDistFn, candidates);

        if (candidates.isEmpty() || (long) allocator.freeSlots() + totalEvictableSlots < requestedCount) {
            return -1;
        }

        candidates.sort(ArenaEvictionHelper.evictionOrder());
        int limit = Math.min(candidates.size(), MAX_EVICTIONS_PER_ALLOC);
        for (int i = 0; i < limit; i++) {
            int mergedSpan = evictSectionAndMeasurePool(
                    candidates.get(i).key(), poolKind,
                    sectionSlotAllocator, voxelQuadAllocator, generalQuadAllocator,
                    tracker, poolWriter);
            if (mergedSpan >= requestedCount) {
                offset = allocator.allocate(requestedCount);
                if (offset >= 0) {
                    return offset;
                }
            }
        }
        return -1;
    }

    static int evictSectionAndMeasurePool(
            VmaRegionArena.SectionKey key,
            EvictionPoolKind measuredPool,
            RegionArenaAllocator sectionSlotAllocator,
            RegionArenaAllocator voxelQuadAllocator,
            RegionArenaAllocator generalQuadAllocator,
            ArenaResidentTracker tracker,
            ArenaSectionPoolWriter poolWriter
    ) {
        VmaRegionArena.ResidentSection removed = tracker.removeResident(key);
        if (removed == null) {
            return -1;
        }
        int voxelMerged = voxelQuadAllocator.freeAndMergedLength(
                removed.voxelQuadOffset(), removed.voxelQuadCount());
        int generalMerged = generalQuadAllocator.freeAndMergedLength(
                removed.generalQuadOffset(), removed.generalQuadCount());
        int slotMerged = sectionSlotAllocator.freeAndMergedLength(removed.sectionSlot(), 1);
        poolWriter.zeroSectionMetaSlot(removed.sectionSlot());

        if (measuredPool == null) {
            return 0;
        }
        return switch (measuredPool) {
            case SECTION_SLOT -> slotMerged;
            case VOXEL_QUADS -> voxelMerged;
            case GENERAL_QUADS -> generalMerged;
        };
    }
}
