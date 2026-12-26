package dev.voxelc.core.arena;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceInfo;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

/**
 * Verifies FR-3 {@link SizeClassSlabAllocator} O(1) 2^n buddy slab allocation with 0 external
 * fragmentation across 100,000+ flight churn cycles, decoupled Arena V3 capacities, LOD-weighted
 * high-water protection, and the 8 GB GPU {@code <= 1.8 GiB} VRAM ceiling.
 */
final class SizeClassSlabAllocatorAndVramCapTest {

    @Test
    void sustains100000FlightChurnCyclesWithZeroExternalFragmentation() {
        int capacity = 1_048_576; // 1M quads
        SizeClassSlabAllocator alloc = new SizeClassSlabAllocator(capacity);
        SplittableRandom rng = new SplittableRandom(0x5EED_CAFE_1234L);

        record LiveBlock(int offset, int count) {}
        List<LiveBlock> live = new ArrayList<>(4096);

        for (int cycle = 0; cycle < 100_000; cycle++) {
            boolean doAlloc = live.size() < 512 || (live.size() < 2048 && rng.nextBoolean());
            if (doAlloc) {
                int req = 1 + rng.nextInt(1_500);
                int off = alloc.allocate(req);
                if (off >= 0) {
                    assertEquals(0, off % SizeClassSlabAllocator.MIN_SLAB_QUADS);
                    live.add(new LiveBlock(off, req));
                }
            } else {
                int idx = rng.nextInt(live.size());
                LiveBlock b = live.remove(idx);
                alloc.free(b.offset(), b.count());
            }
        }

        // Free every remaining live block -> buddy coalescing MUST restore 100% contiguous capacity
        for (LiveBlock b : live) {
            alloc.free(b.offset(), b.count());
        }
        assertEquals(0, alloc.usedSlots(), "All slots must be reclaimed");
        assertEquals(capacity, alloc.freeSlots(), "Free slots must equal full capacity");
        assertEquals(
                capacity,
                alloc.largestContiguousFreeBlock(),
                "0 external fragmentation: buddies must coalesce back to full contiguous capacity");
        assertEquals(
                0,
                alloc.allocate(capacity),
                "Must allocate entire capacity in one contiguous block");
        alloc.free(0, capacity);
        assertEquals(0, alloc.activeBound());
    }

    @Test
    void eightGbGpuArenaV3PlusClipmapVolume3DStaysStrictlyUnder1Point8GiB() {
        VulkanPhysicalDeviceInfo gtx1070 =
                VulkanPhysicalDeviceInfo.builder()
                        .deviceName("NVIDIA GeForce GTX 1070")
                        .vendorId(0x10DE)
                        .deviceId(0x1B81)
                        .deviceType(2)
                        .apiVersion((1 << 22) | (2 << 12))
                        .maxComputeSharedMemorySize(49_152)
                        .maxComputeWorkGroupInvocations(1024)
                        .subgroupSize(32)
                        .minSubgroupSize(32)
                        .maxSubgroupSize(32)
                        .computeUnits(15)
                        .dedicatedVramBytes(8L << 30)
                        .shaderInt64(true)
                        .shaderBufferInt64Atomics(true)
                        .bindlessTextures(true)
                        .build();
        VmaBufferFactory.ArenaCapacityConfig cap =
                AdaptiveParameterSolver.solveArenaCapacityConfig(gtx1070);
        Map<ArenaPoolId, VmaBufferFactory.PoolSpec> specs =
                VmaBufferFactory.createDecoupledArenaPoolSpecs(cap);

        long totalBytes =
                VmaBufferFactory.totalPoolBytes(specs) + VmaBufferFactory.CLIPMAP_VOLUME_3D_BYTES;
        assertTrue(
                totalBytes <= VmaBufferFactory.VRAM_8GB_ARENA_AND_VOLUME_CAP_BYTES,
                "8GB GPU Arena V3 + 24 MiB ClipmapVolume3D must stay <= 1.8 GiB, got "
                        + totalBytes);
        assertTrue(
                cap.maxSectionSlots() >= 16_384,
                "Clipmap horizons need >= 16,384 section slots while decoupling LightGrid capacity");
        assertTrue(
                cap.voxelQuadCapacity() > cap.generalQuadCapacity(),
                "Stream 0 (8B) and Stream 1 (80B) capacities must be decoupled");
        assertTrue(
                cap.maxLightGridSlots() <= cap.maxSectionSlots(),
                "LightGrid capacity must be decoupled for near-field LOD 0");
    }

    @Test
    void decoupledArenaProtectsLod0SectionsUnderHighWaterAndSkipsLightGridForFarLodSections() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(16_384, 4_096, 10, 4, 4);
        VmaRegionArena arena = new VmaRegionArena(backend, cap);

        ByteBuffer voxelBuf =
                ByteBuffer.allocate(64 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer lightBuf =
                ByteBuffer.allocate(SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION)
                        .order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer biomeBuf =
                ByteBuffer.allocate(SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION)
                        .order(ByteOrder.LITTLE_ENDIAN);

        // Upload 4 near-field LOD 0 sections (consumes all 4 LightGrid slots)
        for (int i = 0; i < 4; i++) {
            var sec =
                    arena.uploadSection(
                            SectionUploadPayload.builder(
                                            new VmaRegionArena.SectionKey(i, 0, 0),
                                            i + 1L,
                                            _ -> true,
                                            _ -> 1)
                                    .voxelQuads(voxelBuf.duplicate(), 64)
                                    .lightGrid(lightBuf.duplicate())
                                    .biomePalette(biomeBuf.duplicate())
                                    .lodLevel(0)
                                    .build());
            assertNotNull(sec);
        }

        // Upload 5 far LOD 2 sections (total 9/10 slots = 90%, NO LightGrid allocated because LOD
        // >= 1!)
        for (int i = 0; i < 5; i++) {
            int dist = 20 + i;
            var sec =
                    arena.uploadSection(
                            SectionUploadPayload.builder(
                                            new VmaRegionArena.SectionKey(dist, 0, 0),
                                            10L + i,
                                            _ -> true,
                                            _ -> dist)
                                    .voxelQuads(voxelBuf.duplicate(), 64)
                                    .lodLevel(2)
                                    .build());
            assertNotNull(
                    sec, "Far LOD 2 section must succeed without consuming LOD 0 LightGrid slots");
            SectionMetaLayout.SectionMeta meta =
                    SectionMetaLayout.readFrom(
                            backend.poolBuffer(ArenaPoolId.SECTION_META),
                            sec.sectionSlot() * SectionMetaLayout.BYTE_SIZE);
            assertEquals(
                    0xFFFFFFFF,
                    meta.lightGridSlot(),
                    "LOD >= 1 without LightGrid must use 0xFFFFFFFF sentinel");
        }

        // At 9/10 slots (90% >= 85% Schmidt-trigger high-water), further far LOD >= 1 sections
        // pause admission
        // to preserve headroom for COW N+3 & near LOD 0 edits, and near LOD 0 sections stay 100%
        // protected.
        assertTrue(
                arena.isAdmissionPaused(),
                "90% section-slot occupancy must engage 85% Schmidt-trigger backpressure");
        var pausedFarLod2 =
                arena.uploadSection(
                        SectionUploadPayload.builder(
                                        new VmaRegionArena.SectionKey(30, 0, 0),
                                        20L,
                                        _ -> true,
                                        _ -> 30)
                                .voxelQuads(voxelBuf.duplicate(), 64)
                                .lodLevel(2)
                                .build());
        assertNull(
                pausedFarLod2,
                "85% Schmidt-trigger must pause far LOD 2 admission until pressure drops <= 75%");

        var rejectedFar =
                arena.uploadSection(
                        SectionUploadPayload.builder(
                                        new VmaRegionArena.SectionKey(99, 0, 0),
                                        21L,
                                        _ -> false,
                                        _ -> 99)
                                .voxelQuads(voxelBuf.duplicate(), 64)
                                .lodLevel(3)
                                .build());
        assertNull(
                rejectedFar,
                "Schmidt-trigger must reject out-of-frustum far LOD 3 when arena is above 85%");
        for (int i = 0; i < 4; i++) {
            assertTrue(arena.containsSection(i, 0, 0), "Near LOD 0 section must remain protected");
        }
    }

    @Test
    void reuploadDroppingLightGridRollbackNeverDoubleFreesAndLodGe1IgnoresLightGridPayload() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // Tiny voxelQuadCapacity (256) so an oversized re-upload fails after aux-slot phase
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(256, 256, 8, 4, 4);
        VmaRegionArena arena = new VmaRegionArena(backend, cap);

        ByteBuffer smallVoxel =
                ByteBuffer.allocate(64 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer lightBuf =
                ByteBuffer.allocate(SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION)
                        .order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer biomeBuf =
                ByteBuffer.allocate(SectionMetaLayout.BIOME_PALETTE_BYTES_PER_SECTION)
                        .order(ByteOrder.LITTLE_ENDIAN);

        // 1. Defensive M3: LOD >= 1 with non-null lightGrid payload must STILL skip LightGrid
        // (0xFFFFFFFF)
        var farWithLight =
                arena.uploadSection(
                        SectionUploadPayload.builder(
                                        new VmaRegionArena.SectionKey(10, 0, 0),
                                        1L,
                                        _ -> true,
                                        _ -> 10)
                                .voxelQuads(smallVoxel.duplicate(), 64)
                                .lightGrid(lightBuf.duplicate())
                                .lodLevel(1)
                                .build());
        assertNotNull(farWithLight);
        SectionMetaLayout.SectionMeta farMeta =
                SectionMetaLayout.readFrom(
                        backend.poolBuffer(ArenaPoolId.SECTION_META),
                        farWithLight.sectionSlot() * SectionMetaLayout.BYTE_SIZE);
        assertEquals(
                0xFFFFFFFF,
                farMeta.lightGridSlot(),
                "LOD >= 1 must unconditionally skip LightGrid even if caller supplies a non-null buffer");

        // 2. B2 regression: resident LOD 0 section (holding LightGrid + BiomePalette) re-uploads as
        // LOD 1
        //    (dropping LightGrid & BiomePalette) while another section occupies 192 quads and the
        // re-upload
        //    requests 200 quads (fails voxel allocation -> rollback must NOT double-free
        // prevLight/prevBiome!)
        var anchor =
                arena.uploadSection(
                        SectionUploadPayload.builder(
                                        new VmaRegionArena.SectionKey(0, 0, 0),
                                        2L,
                                        _ -> true,
                                        _ -> 0)
                                .voxelQuads(smallVoxel.duplicate(), 64)
                                .lightGrid(lightBuf.duplicate())
                                .biomePalette(biomeBuf.duplicate())
                                .lodLevel(0)
                                .build());
        assertNotNull(anchor);

        // Fill remaining 128 quads with an in-frustum LOD 0 blocker that cannot be evicted by a
        // farther LOD 1
        ByteBuffer blockerVoxel =
                ByteBuffer.allocate(128 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        var blocker =
                arena.uploadSection(
                        SectionUploadPayload.builder(
                                        new VmaRegionArena.SectionKey(1, 0, 0),
                                        3L,
                                        _ -> true,
                                        _ -> 0)
                                .voxelQuads(blockerVoxel, 128)
                                .lodLevel(0)
                                .build());
        assertNotNull(blocker);

        // Re-upload anchor (slot 0,0,0) as LOD 1 (dropping light+biome) requesting 192 quads while
        // 128 remain locked
        // by blocker -> allocation fails, rollback runs, must return null cleanly with ZERO
        // Double-free exception!
        ByteBuffer tooBigVoxel =
                ByteBuffer.allocate(192 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        var rolledBack =
                arena.uploadSection(
                        SectionUploadPayload.builder(
                                        new VmaRegionArena.SectionKey(0, 0, 0),
                                        4L,
                                        _ -> true,
                                        _ -> 5)
                                .voxelQuads(tooBigVoxel, 192)
                                .lodLevel(1)
                                .build());
        assertNull(
                rolledBack,
                "Failed re-upload rollback must return null without double-freeing aux slots");

        // 3. m3 regression: requesting Integer.MAX_VALUE must return -1 without signed int overflow
        SizeClassSlabAllocator slab = new SizeClassSlabAllocator(1024, 64);
        assertEquals(-1, slab.allocate(Integer.MAX_VALUE));

        // 4. TLSF(16, SL=8) preserves large contiguous 1024-quad block under mixed small churn
        SizeClassSlabAllocator mixed = new SizeClassSlabAllocator(2048, 64);
        int s1 = mixed.allocate(64);
        int s2 = mixed.allocate(64);
        int s3 = mixed.allocate(64);
        int b1 = mixed.allocate(1024);
        assertTrue(s1 >= 0 && s2 >= 0 && s3 >= 0, "Small 64-quad allocations must succeed");
        assertTrue(
                b1 >= 0,
                "Contiguous 1024-quad block must remain unfragmented under small allocations");

        // 5. TLSF(16, SL=8) preserves contiguous 16,384-quad block under mixed 64 + 512 allocations
        SizeClassSlabAllocator tiered = new SizeClassSlabAllocator(32_768, 16);
        for (int i = 0; i < 10; i++) {
            assertTrue(tiered.allocate(64) >= 0);
        }
        for (int i = 0; i < 6; i++) {
            assertTrue(tiered.allocate(512) >= 0);
        }
        assertTrue(tiered.allocate(8_192) >= 0, "8192-quad allocation must succeed");
        assertTrue(
                tiered.allocate(16_384) >= 0,
                "16384-quad block must stay unfragmented under TLSF splitting");
    }
}
