package dev.voxelc.core.arena;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for {@link VmaArenaCoarsenPolicy} and {@link VmaRegionArena} {@code 2%} net-reducing
 * coarsen reserve ({@code FR-3.4}).
 */
final class VmaArenaCoarsenReserveTest {

    @Test
    void productionCapacitiesReserve512SectionSlotsAnd384MiBVoxelQuads() {
        assertEquals(512, VmaArenaCoarsenPolicy.reservedSlotsForPool(
                VmaRegionArena.EvictionPoolKind.SECTION_SLOT, 25_600));
        assertEquals(480_000, VmaArenaCoarsenPolicy.reservedSlotsForPool(
                VmaRegionArena.EvictionPoolKind.VOXEL_QUADS, 24_000_000));
        assertEquals(0, VmaArenaCoarsenPolicy.reservedSlotsForPool(
                VmaRegionArena.EvictionPoolKind.LIGHT_GRID_SLOT, 25_600));
    }

    @Test
    void twoPercentSectionAndQuadReserveBlocksRegularUploadsButUnlocksForNetReducingCoarsen() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // 100 section slots -> 2% reserve = 2 slots; 3,200 voxel quads -> 2% reserve = 64 quads.
        VmaBufferFactory.ArenaCapacityConfig cfg = new VmaBufferFactory.ArenaCapacityConfig(
                3_200, 1_024, 100, 100, 100);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cfg)) {
            assertEquals(2, arena.coarsenReserveSectionSlots());
            assertEquals(64, arena.coarsenReserveVoxelQuads());

            ByteBuffer smallQuad = ByteBuffer.allocate(16 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            // Fill 98 in-frustum LOD 1 sections (each consuming 1 section slot & 16 voxel quads = 1,568/3,200).
            for (int i = 0; i < 98; i++) {
                var uploaded = arena.uploadSection(SectionUploadPayload.builder(
                                new VmaRegionArena.SectionKey(i & 7, 4, i >>> 3), 1L, _ -> true, _ -> 1)
                        .lodLevel(1)
                        .voxelQuads(smallQuad.duplicate(), 16)
                        .build());
                assertNotNull(uploaded, "Section " + i + " within 98% cap must succeed");
            }

            // 99th non-coarsen upload must NOT touch the 2% reserved section slots!
            var blocked99 = arena.uploadSection(SectionUploadPayload.builder(
                            new VmaRegionArena.SectionKey(30, 4, 30), 2L, _ -> true, _ -> 1)
                    .lodLevel(1)
                    .voxelQuads(smallQuad.duplicate(), 16)
                    .build());
            assertNull(blocked99, "Non-coarsen upload must never consume the 2% SECTION_SLOT coarsen reserve");

            // Non-net-reducing swap (retire 2 -> install 2, same quads) must ALSO remain blocked!
            long[] retireTwo = {
                    PackedNodeKey.packLod0(0, 4, 0),
                    PackedNodeKey.packLod0(1, 4, 0)
            };
            SectionUploadPayload[] equalInstall = {
                    SectionUploadPayload.builder(new VmaRegionArena.SectionKey(40, 4, 0), 3L, _ -> true, _ -> 2)
                            .lodLevel(2)
                            .voxelQuads(smallQuad.duplicate(), 16).build(),
                    SectionUploadPayload.builder(new VmaRegionArena.SectionKey(41, 4, 0), 3L, _ -> true, _ -> 2)
                            .lodLevel(2)
                            .voxelQuads(smallQuad.duplicate(), 16).build()
            };
            assertEquals(VmaRegionArena.SwapStatus.FAILED_CAPACITY,
                    arena.commitNodeSwap(3L, retireTwo, equalInstall).status(),
                    "Non-net-reducing swap (installSlots == retireSlots) must not unlock coarsen reserve");

            // Net-reducing swap (retire 4 slots / 64 quads -> install 1 slot / 16 quads) MUST unlock the 2% reserve!
            long[] retireFour = {
                    PackedNodeKey.packLod0(0, 4, 0),
                    PackedNodeKey.packLod0(1, 4, 0),
                    PackedNodeKey.packLod0(2, 4, 0),
                    PackedNodeKey.packLod0(3, 4, 0)
            };
            SectionUploadPayload[] coarseInstall = {
                    SectionUploadPayload.builder(new VmaRegionArena.SectionKey(42, 4, 0), 3L, _ -> true, _ -> 3)
                            .nodeShift(2).lodLevel(2)
                            .voxelQuads(smallQuad.duplicate(), 16).build()
            };
            VmaRegionArena.SwapResult coarsenRes = arena.commitNodeSwap(3L, retireFour, coarseInstall);
            assertEquals(VmaRegionArena.SwapStatus.COMMITTED, coarsenRes.status(),
                    "Net-reducing coarsen swap must unlock 2% reserve without deadlock");
            arena.drainDeferredFrees(6L);
            assertEquals(95, arena.residentCount(),
                    "Draining N+3 frees must replenish capacity below 98% after net-reducing coarsen");
            assertFalse(Arrays.stream(retireFour).anyMatch(k -> arena.findNodeSlot(k) >= 0));
        }
    }

    @Test
    void voxelQuadTwoPercentReserveBlocksNonReducingUploadAtNinetyEightPercentQuads() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // 3,200 voxel quads -> 2% reserve = 64 quads (usable normal limit = 3,136 quads).
        VmaBufferFactory.ArenaCapacityConfig cfg = new VmaBufferFactory.ArenaCapacityConfig(
                3_200, 1_024, 512, 512, 512);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cfg)) {
            ByteBuffer bulk = ByteBuffer.allocate(3_136 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            var ok = arena.uploadSection(SectionUploadPayload.builder(
                            new VmaRegionArena.SectionKey(0, 4, 0), 1L, _ -> true, _ -> 1)
                    .lodLevel(1)
                    .voxelQuads(bulk, 3_136)
                    .build());
            assertNotNull(ok, "Upload using exact 98% voxel quads must succeed");

            ByteBuffer extra = ByteBuffer.allocate(16 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            var blocked = arena.uploadSection(SectionUploadPayload.builder(
                            new VmaRegionArena.SectionKey(1, 4, 0), 2L, _ -> true, _ -> 1)
                    .lodLevel(1)
                    .voxelQuads(extra, 16)
                    .build());
            assertNull(blocked, "Non-coarsen upload must fail cleanly instead of eating 2% VOXEL_QUADS reserve");
            assertTrue(arena.allocatedVoxelQuadSlots() <= 3_136);
        }
    }
}
