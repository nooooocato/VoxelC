package dev.voxelc.core.arena;

/**
 * Pure stateless policy governing the {@code 2%} net-reducing coarsen reserve in
 * {@link VmaRegionArena} (Track {@code U3.1} {@code FR-3.4}).
 *
 * <p>Reserves up to {@code 2%} of {@code SECTION_META} slots (capped at {@code 512}) and
 * {@code VOXEL_QUADS} slots (capped at {@code 480,000} quads {@code = 3.84 MiB}), unlocking that
 * reserve exclusively for net-reducing swaps where {@code installVoxelQuads < retireVoxelQuads &&
 * installSlots < retireSlots}.
 */
public final class VmaArenaCoarsenPolicy {

    /** Reserve fraction ({@code 2%}) protected from non-coarsen uploads. */
    public static final int COARSEN_RESERVE_PERCENT = 2;
    /** Maximum section slot reserve ({@code 2%} of {@code 25,600} slots). */
    public static final int MAX_SECTION_RESERVE_SLOTS = 512;
    /** Maximum Stream-0 quad reserve ({@code 2%} of {@code 24M} quads {@code = 3.84 MiB}). */
    public static final int MAX_VOXEL_QUAD_RESERVE_SLOTS = 480_000;
    /** Minimum section-slot capacity below which tiny synthetic unit-test arenas omit reserve carving. */
    public static final int MIN_CAPACITY_FOR_RESERVE = 50;
    /** Minimum quad capacity below which tiny synthetic unit-test arenas omit {@code VOXEL_QUADS} reserve carving. */
    public static final int MIN_VOXEL_QUAD_CAPACITY_FOR_RESERVE = 2_048;

    private VmaArenaCoarsenPolicy() {
    }

    /** Summary of net slot & Stream-0 quad deltas for one {@link VmaRegionArena#commitNodeSwap}. */
    public record SwapDelta(
            int installVoxelQuads,
            int retireVoxelQuads,
            int installSlots,
            int retireSlots,
            boolean netReducing
    ) {
    }

    /** Returns the reserved slot/quad count held exclusively for net-reducing coarsen swaps. */
    public static int reservedSlotsForPool(VmaRegionArena.EvictionPoolKind kind, int capacity) {
        int raw = (int) (((long) capacity * COARSEN_RESERVE_PERCENT) / 100L);
        return switch (kind) {
            case SECTION_SLOT -> capacity >= MIN_CAPACITY_FOR_RESERVE
                    ? Math.min(MAX_SECTION_RESERVE_SLOTS, raw) : 0;
            case VOXEL_QUADS -> capacity >= MIN_VOXEL_QUAD_CAPACITY_FOR_RESERVE
                    ? Math.min(MAX_VOXEL_QUAD_RESERVE_SLOTS, raw) : 0;
            default -> 0;
        };
    }

    /** Returns {@code true} iff an allocation leaving {@code freeAfterAlloc} slots respects reserve policy. */
    public static boolean canAllocateWithinReserve(
            VmaRegionArena.EvictionPoolKind kind,
            int freeAfterAlloc,
            int capacity,
            boolean allowCoarsenReserve) {
        if (allowCoarsenReserve) {
            return freeAfterAlloc >= 0;
        }
        return freeAfterAlloc >= reservedSlotsForPool(kind, capacity);
    }

    /** Evaluates whether {@code retireNodeKeys -> installPayloads} strictly frees both slots and Stream-0 quads. */
    public static SwapDelta evaluateSwapDelta(
            ArenaResidentTracker tracker,
            long[] retireNodeKeys,
            SectionUploadPayload[] installPayloads) {
        int retireQuads = 0;
        int retireSlots = 0;
        if (tracker != null && retireNodeKeys != null) {
            for (long nk : retireNodeKeys) {
                int slot = tracker.findNodeSlot(nk);
                if (slot >= 0) {
                    retireQuads += tracker.voxelCountAt(slot);
                    retireSlots += 1 + tracker.continuationSlots(slot).length;
                }
            }
        }
        int installQuads = 0;
        int installSlots = 0;
        if (installPayloads != null) {
            for (SectionUploadPayload p : installPayloads) {
                if (p == null) {
                    continue;
                }
                installQuads += p.voxelQuadCount();
                int slices = Math.max(1, Math.max(
                        VmaRegionArena.sliceCountFor(p.voxelQuadCount()),
                        VmaRegionArena.sliceCountFor(p.generalQuadCount())));
                installSlots += slices;
            }
        }
        boolean netReducing = retireSlots > 0 && installQuads < retireQuads && installSlots < retireSlots;
        return new SwapDelta(installQuads, retireQuads, installSlots, retireSlots, netReducing);
    }
}
