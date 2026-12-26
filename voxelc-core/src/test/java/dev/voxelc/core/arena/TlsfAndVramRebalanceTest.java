package dev.voxelc.core.arena;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

/**
 * Verifies U2 Phase 1 per-pool {@code TLSF(16, SL=8)} allocator invariants and the Carbon 8 GB
 * {@code VOXEL_QUADS 384 MiB / BIOME_PALETTE 128 MiB} VRAM allocation budget.
 */
final class TlsfAndVramRebalanceTest {

    @Test
    void tlsf16Sl8EnforcesAtMost12Point5PercentRoundingAnd16MiBCombinedMetadata() {
        assertEquals(
                16,
                SizeClassSlabAllocator.MIN_SLAB_QUADS,
                "TLSF(16, SL=8) must use 16-quad minimum block granularity");
        SizeClassSlabAllocator voxelAlloc = new SizeClassSlabAllocator(33_554_432);
        SizeClassSlabAllocator generalAlloc = new SizeClassSlabAllocator(8_388_608);

        assertEquals(16, voxelAlloc.minSlabQuads());
        assertEquals(16, generalAlloc.minSlabQuads());

        long combinedMetaBytes =
                voxelAlloc.estimatedHostMetadataBytes() + generalAlloc.estimatedHostMetadataBytes();
        assertTrue(
                combinedMetaBytes <= 16L * 1024L * 1024L,
                "Combined host metadata must be <= 16 MiB, got " + combinedMetaBytes);

        // Above-min-block (req >= 128 quads) rounding overhead must never exceed 12.5%
        for (int req = 128; req <= 65_536; req += 17) {
            int rounded = voxelAlloc.slabSizeFor(req);
            assertTrue(rounded >= req, "Rounded size must cover requested count");
            assertEquals(0, rounded % 16, "Block size must align to 16-quad minBlock");
            double overhead = (rounded - req) / (double) req;
            assertTrue(
                    overhead <= 0.125 + 1e-9,
                    "Rounding overhead for req="
                            + req
                            + " was "
                            + (overhead * 100.0)
                            + "% (> 12.5%)");
        }
    }

    @Test
    void tlsfSustains100kChurnBelow80PctWithoutPrematureOomAndCoalesces100Pct() {
        int capacity = 1_048_576;
        SizeClassSlabAllocator alloc = new SizeClassSlabAllocator(capacity);
        SplittableRandom rng = new SplittableRandom(0xCAFE_BABE_1234L);

        record LiveBlock(int offset, int count) {}
        List<LiveBlock> live = new ArrayList<>(8_192);
        int logicalUsed = 0;

        for (int cycle = 0; cycle < 120_000; cycle++) {
            boolean shouldAlloc =
                    live.isEmpty()
                            || (logicalUsed < (int) (capacity * 0.72) && rng.nextInt(100) < 55);
            if (shouldAlloc) {
                int req = 16 + rng.nextInt(2_400);
                if (logicalUsed + req <= (int) (capacity * 0.79)) {
                    int off = alloc.allocate(req);
                    assertTrue(
                            off >= 0,
                            "Premature OOM at logicalLoad="
                                    + ((double) logicalUsed / capacity)
                                    + " cycle="
                                    + cycle
                                    + " req="
                                    + req);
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
            assertThrows(
                    IllegalArgumentException.class,
                    () -> alloc.free(sample.offset(), sample.count()),
                    "Double-free must throw IllegalArgumentException");
        }
        assertThrows(IndexOutOfBoundsException.class, () -> alloc.free(-16, 16));
        assertThrows(IndexOutOfBoundsException.class, () -> alloc.free(capacity, 16));

        for (LiveBlock b : live) {
            alloc.free(b.offset(), b.count());
        }
        assertEquals(0, alloc.usedSlots());
        assertEquals(capacity, alloc.freeSlots());
        assertEquals(
                capacity,
                alloc.largestContiguousFreeBlock(),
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
                30_000,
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
    void eightGbBiomePaletteUpgradesTo128MiBAndVoxelQuadsTo384MiBUnder2Point45GiBCap() {
        VulkanPhysicalDeviceInfo gtx1070 = HardwareProbeFixtures.pascal1070();
        VmaBufferFactory.ArenaCapacityConfig cap =
                AdaptiveParameterSolver.solveArenaCapacityConfig(gtx1070);
        Map<ArenaPoolId, VmaBufferFactory.PoolSpec> specs =
                VmaBufferFactory.createDecoupledArenaPoolSpecs(cap);
        assertEquals(
                384L * 1024L * 1024L,
                specs.get(ArenaPoolId.QUAD_DATA).byteSize(),
                "8 GB VOXEL_QUADS must be exactly 384 MiB");
        assertEquals(
                128L * 1024L * 1024L,
                specs.get(ArenaPoolId.BIOME_PALETTE).byteSize(),
                "8 GB BIOME_PALETTE must be exactly 128 MiB");
        assertEquals(
                131_072,
                cap.maxBiomePaletteSlots(),
                "8 GB BIOME_PALETTE slot count must match 128 MiB (131,072 slots)");
        assertEquals(
                50_331_648,
                cap.voxelQuadCapacity(),
                "8 GB VOXEL_QUADS slot count must match 384 MiB (50,331,648 slots)");

        long totalWithReserve =
                VmaBufferFactory.totalPoolBytes(specs)
                        + VmaBufferFactory.CLIPMAP_VOLUME_3D_BYTES
                        + (150L * 1024L
                                * 1024L); // Future U3.5 149.3 MiB dual-ring reserve headroom
        assertTrue(
                totalWithReserve <= VmaBufferFactory.VRAM_8GB_ARENA_AND_VOLUME_CAP_BYTES,
                "Arena + ClipmapVolume3D + 150 MiB U3.5 reserve must fit inside 2.45 GiB cap, got "
                        + totalWithReserve);
    }
}
