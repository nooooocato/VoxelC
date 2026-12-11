package dev.voxelc.core.arena;

import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceInfo;
import dev.voxelc.testutil.AllocationAssertions;
import dev.voxelc.testutil.HardwareProbeFixtures;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies U2 Phase 1 per-pool {@code TLSF(16, SL=8)} allocator invariants and the 8 GB
 * {@code BIOME_PALETTE 128 -> 64 MiB} VRAM rebalance.
 */
final class TlsfAndVramRebalanceTest {

    @Test
    void tlsf16Sl8EnforcesAtMost12Point5PercentRoundingAnd16MiBCombinedMetadata() {
        assertEquals(16, SizeClassSlabAllocator.MIN_SLAB_QUADS,
                "TLSF(16, SL=8) must use 16-quad minimum block granularity");
        SizeClassSlabAllocator voxelAlloc = new SizeClassSlabAllocator(33_554_432);
        SizeClassSlabAllocator generalAlloc = new SizeClassSlabAllocator(8_388_608);

        assertEquals(16, voxelAlloc.minSlabQuads());
        assertEquals(16, generalAlloc.minSlabQuads());

        long combinedMetaBytes = voxelAlloc.estimatedHostMetadataBytes()
                + generalAlloc.estimatedHostMetadataBytes();
        assertTrue(combinedMetaBytes <= 16L * 1024L * 1024L,
                "Combined host metadata must be <= 16 MiB, got " + combinedMetaBytes);

        // Above-min-block (req >= 128 quads) rounding overhead must never exceed 12.5%
        for (int req = 128; req <= 65_536; req += 17) {
            int rounded = voxelAlloc.slabSizeFor(req);
            assertTrue(rounded >= req, "Rounded size must cover requested count");
            assertEquals(0, rounded % 16, "Block size must align to 16-quad minBlock");
            double overhead = (rounded - req) / (double) req;
            assertTrue(overhead <= 0.125 + 1e-9,
                    "Rounding overhead for req=" + req + " was " + (overhead * 100.0) + "% (> 12.5%)");
        }
    }

    @Test
    void tlsfSustains100kChurnBelow80PctWithoutPrematureOomAndCoalesces100Pct() {
        int capacity = 1_048_576;
        SizeClassSlabAllocator alloc = new SizeClassSlabAllocator(capacity);
        SplittableRandom rng = new SplittableRandom(0xCAFE_BABE_1234L);

        record LiveBlock(int offset, int count) { }
        List<LiveBlock> live = new ArrayList<>(8_192);
        int logicalUsed = 0;

        for (int cycle = 0; cycle < 120_000; cycle++) {
            boolean shouldAlloc = live.isEmpty() || (logicalUsed < (int) (capacity * 0.72) && rng.nextInt(100) < 55);
            if (shouldAlloc) {
                int req = 16 + rng.nextInt(2_400);
                if (logicalUsed + req <= (int) (capacity * 0.79)) {
                    int off = alloc.allocate(req);
                    assertTrue(off >= 0,
                            "Premature OOM at logicalLoad=" + ((double) logicalUsed / capacity)
                                    + " cycle=" + cycle + " req=" + req);
                    assertEquals(0, off % 16);
                    live.add(new LiveBlock(off, req));
                    logicalUsed += req;
                }
            } else {
                int idx = rng.nextInt(live.size());
                LiveBlock removed = live.remove(idx);
                alloc.free(removed.offset(), removed.count());
                logicalUsed -= removed.count();
            }
        }

        // Strict double-free & OOB guards
        if (!live.isEmpty()) {
            LiveBlock sample = live.removeLast();
            alloc.free(sample.offset(), sample.count());
            assertThrows(IllegalArgumentException.class, () -> alloc.free(sample.offset(), sample.count()),
                    "Double-free must throw IllegalArgumentException");
        }
        assertThrows(IndexOutOfBoundsException.class, () -> alloc.free(-16, 16));
        assertThrows(IndexOutOfBoundsException.class, () -> alloc.free(capacity, 16));

        for (LiveBlock b : live) {
            alloc.free(b.offset(), b.count());
        }
        assertEquals(0, alloc.usedSlots());
        assertEquals(capacity, alloc.freeSlots());
        assertEquals(capacity, alloc.largestContiguousFreeBlock(),
                "100% boundary-tag coalescing must restore full contiguous capacity");
        assertEquals(0, alloc.allocate(capacity));
        alloc.free(0, capacity);
        assertEquals(0, alloc.activeBound());
    }

    @Test
    @Tag("integration")
    void tlsfSteadyStateAllocateAndFreeHaveZeroHeapAllocations() {
        SizeClassSlabAllocator alloc = new SizeClassSlabAllocator(1_048_576);
        int[] offsets = new int[256];
        for (int i = 0; i < offsets.length; i++) {
            offsets[i] = alloc.allocate(64 + (i % 13) * 37);
        }
        int[] cursor = {0};
        AllocationAssertions.assertZeroAllocations(
                12_000,
                10_000,
                () -> {
                    int idx = cursor[0] & 255;
                    alloc.free(offsets[idx], 64 + (idx % 13) * 37);
                    offsets[idx] = alloc.allocate(64 + (idx % 13) * 37);
                    cursor[0]++;
                },
                "SizeClassSlabAllocator.tlsfAllocateFree");
    }

    @Test
    void eightGbBiomePaletteResizeTo64MiBReservesU35HeadroomUnder1Point8GiBCap() {
        VulkanPhysicalDeviceInfo gtx1070 = HardwareProbeFixtures.pascal1070();
        VmaBufferFactory.ArenaCapacityConfig cap = AdaptiveParameterSolver.solveArenaCapacityConfig(gtx1070);
        assertEquals(65_536, cap.maxBiomePaletteSlots(),
                "8 GB BIOME_PALETTE must resize 131,072 -> 65,536 slots (64 MiB)");
        assertTrue(cap.voxelQuadCapacity() >= 25_165_824,
                "VOXEL_QUADS must remain >= 192 MiB (24M quads), got " + cap.voxelQuadCapacity());

        Map<ArenaPoolId, VmaBufferFactory.PoolSpec> specs = VmaBufferFactory.createDecoupledArenaPoolSpecs(cap);
        assertEquals(64L * 1024L * 1024L, specs.get(ArenaPoolId.BIOME_PALETTE).byteSize(),
                "BIOME_PALETTE must be exactly 64 MiB");

        long totalWithReserve = VmaBufferFactory.totalPoolBytes(specs)
                + VmaBufferFactory.CLIPMAP_VOLUME_3D_BYTES
                + (64L * 1024L * 1024L); // U3.5 64 MiB reserve headroom
        assertTrue(totalWithReserve <= VmaBufferFactory.VRAM_8GB_ARENA_AND_VOLUME_CAP_BYTES,
                "Arena + ClipmapVolume3D + 64 MiB U3.5 reserve must fit inside 1.8 GiB cap, got " + totalWithReserve);
    }
}
