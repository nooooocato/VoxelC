package dev.voxelc.core.arena;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import dev.voxelc.core.visibility.CameraView;
import dev.voxelc.core.visibility.SectionVisibilityTraverser;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.ResidencyTier;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.HardwareProbeFixtures;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * L0 tests for Track {@code L-1b} Phase 1 FR-1: runtime {@code PackedNodeKey[56:55]} {@link
 * ResidencyTier} isolation across {@link VmaRegionArena}, {@link ArenaResidentTracker}, and {@link
 * SectionVisibilityTraverser}.
 */
final class ArenaTierIsolationTest {

    private static float[] allPassFrustumPlanes() {
        float[] planes = new float[SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];
        for (int i = 0; i < 6; i++) {
            planes[i * 4 + 3] = 1_000_000.0f;
        }
        return planes;
    }

    private static SectionUploadPayload tieredPayload(
            int sx,
            int sy,
            int sz,
            int nodeShift,
            int lodLevel,
            ResidencyTier tier,
            short visMask,
            long frameIndex) {
        return SectionUploadPayload.builder(
                        new VmaRegionArena.SectionKey(sx, sy, sz), frameIndex, _ -> true, _ -> 0)
                .voxelQuads(ByteBuffer.allocate(QuadData.BYTE_SIZE), 1)
                .lodLevel(lodLevel)
                .nodeShift(nodeShift)
                .fine1mCells(tier == ResidencyTier.L1_1M)
                .visibilityMask(visMask)
                .residencyTier(tier)
                .build();
    }

    @Test
    void
            allFourResidencyTiersCoexistAtSameCoordinateWithoutKeyCollisionAndFindSectionSlotIsL0LiveOnly() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 64)) {
            var l0 =
                    arena.uploadSection(
                            tieredPayload(
                                    0,
                                    0,
                                    0,
                                    0,
                                    0,
                                    ResidencyTier.L0_LIVE,
                                    SectionVisibilityBuilder.ALL_VISIBLE,
                                    1L));
            var l1m =
                    arena.uploadSection(
                            tieredPayload(
                                    0,
                                    0,
                                    0,
                                    0,
                                    1,
                                    ResidencyTier.L1_1M,
                                    SectionVisibilityBuilder.ALL_VISIBLE,
                                    2L));
            var l2m =
                    arena.uploadSection(
                            tieredPayload(
                                    0,
                                    0,
                                    0,
                                    0,
                                    1,
                                    ResidencyTier.L1_2M,
                                    SectionVisibilityBuilder.ALL_VISIBLE,
                                    3L));
            var sup =
                    arena.uploadSection(
                            tieredPayload(
                                    0,
                                    0,
                                    0,
                                    1,
                                    2,
                                    ResidencyTier.SUPER,
                                    SectionVisibilityBuilder.ALL_VISIBLE,
                                    4L));

            assertNotNull(l0);
            assertNotNull(l1m);
            assertNotNull(l2m);
            assertNotNull(sup);
            assertEquals(
                    4,
                    arena.residentCount(),
                    "All 4 residency tiers must coexist at (0,0,0) without overwriting each other");

            long kL0 = ArenaTierKeys.packTieredKey(0, 0, 0, 0, ResidencyTier.L0_LIVE);
            long k1m = ArenaTierKeys.packTieredKey(0, 0, 0, 0, ResidencyTier.L1_1M);
            long k2m = ArenaTierKeys.packTieredKey(0, 0, 0, 0, ResidencyTier.L1_2M);
            long kSup = ArenaTierKeys.packTieredKey(1, 0, 0, 0, ResidencyTier.SUPER);

            assertEquals(l0.sectionSlot(), arena.findNodeSlot(kL0));
            assertEquals(l1m.sectionSlot(), arena.findNodeSlot(k1m));
            assertEquals(l2m.sectionSlot(), arena.findNodeSlot(k2m));
            assertEquals(sup.sectionSlot(), arena.findNodeSlot(kSup));
            assertEquals(
                    4,
                    Set.of(
                                    l0.sectionSlot(),
                                    l1m.sectionSlot(),
                                    l2m.sectionSlot(),
                                    sup.sectionSlot())
                            .size());

            // findSectionSlot MUST return strictly tier == L0_LIVE
            assertEquals(l0.sectionSlot(), arena.findSectionSlot(0, 0, 0));

            // Coordinate with ONLY L1_1M & L1_2M (no L0_LIVE): findSectionSlot & containsSection
            // MUST return absent!
            var onlyL1m =
                    arena.uploadSection(
                            tieredPayload(
                                    3,
                                    2,
                                    1,
                                    0,
                                    1,
                                    ResidencyTier.L1_1M,
                                    SectionVisibilityBuilder.ALL_VISIBLE,
                                    5L));
            var onlyL2m =
                    arena.uploadSection(
                            tieredPayload(
                                    3,
                                    2,
                                    1,
                                    0,
                                    1,
                                    ResidencyTier.L1_2M,
                                    SectionVisibilityBuilder.ALL_VISIBLE,
                                    6L));
            assertNotNull(onlyL1m);
            assertNotNull(onlyL2m);
            assertEquals(
                    -1,
                    arena.findSectionSlot(3, 2, 1),
                    "findSectionSlot must never return L1_1M/L1_2M slots");
            assertFalse(arena.containsSection(3, 2, 1), "containsSection must be strictly L0_LIVE");
            assertEquals(
                    onlyL1m.sectionSlot(),
                    arena.findNodeSlot(
                            ArenaTierKeys.packTieredKey(0, 3, 2, 1, ResidencyTier.L1_1M)));
            assertEquals(
                    onlyL2m.sectionSlot(),
                    arena.findNodeSlot(
                            ArenaTierKeys.packTieredKey(0, 3, 2, 1, ResidencyTier.L1_2M)));
        }
    }

    @Test
    void evictChunkColumnEvictsStrictlyL0LiveWithoutWipingResidentL1OrSuper() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 64)) {
            for (int sy = 0; sy < 3; sy++) {
                assertNotNull(
                        arena.uploadSection(
                                tieredPayload(
                                        4,
                                        sy,
                                        -2,
                                        0,
                                        0,
                                        ResidencyTier.L0_LIVE,
                                        SectionVisibilityBuilder.ALL_VISIBLE,
                                        1L)));
                assertNotNull(
                        arena.uploadSection(
                                tieredPayload(
                                        4,
                                        sy,
                                        -2,
                                        0,
                                        1,
                                        ResidencyTier.L1_1M,
                                        SectionVisibilityBuilder.ALL_VISIBLE,
                                        1L)));
                assertNotNull(
                        arena.uploadSection(
                                tieredPayload(
                                        4,
                                        sy,
                                        -2,
                                        0,
                                        1,
                                        ResidencyTier.L1_2M,
                                        SectionVisibilityBuilder.ALL_VISIBLE,
                                        1L)));
            }
            var sup =
                    arena.uploadSection(
                            tieredPayload(
                                    4,
                                    0,
                                    -2,
                                    1,
                                    2,
                                    ResidencyTier.SUPER,
                                    SectionVisibilityBuilder.ALL_VISIBLE,
                                    1L));
            assertNotNull(sup);
            assertEquals(10, arena.residentCount());

            int evicted = arena.evictChunkColumn(4, -2);
            assertEquals(3, evicted, "evictChunkColumn must evict strictly the 3 L0_LIVE sections");
            assertEquals(
                    7,
                    arena.residentCount(),
                    "All L1_1M, L1_2M, and SUPER slots in the column must survive");

            for (int sy = 0; sy < 3; sy++) {
                assertEquals(-1, arena.findSectionSlot(4, sy, -2));
                assertTrue(
                        arena.findNodeSlot(
                                        ArenaTierKeys.packTieredKey(
                                                0, 4, sy, -2, ResidencyTier.L1_1M))
                                >= 0,
                        "L1_1M slot at sy=" + sy + " must survive L0 chunk column unload");
                assertTrue(
                        arena.findNodeSlot(
                                        ArenaTierKeys.packTieredKey(
                                                0, 4, sy, -2, ResidencyTier.L1_2M))
                                >= 0,
                        "L1_2M slot at sy=" + sy + " must survive L0 chunk column unload");
            }
            assertTrue(
                    arena.findNodeSlot(
                                    ArenaTierKeys.packTieredKey(1, 4, 0, -2, ResidencyTier.SUPER))
                            >= 0);
        }
    }

    @Test
    void evictionCallbacksFireStrictlyForL0LiveNeverForHorizonTiers() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 64)) {
            List<VmaRegionArena.SectionKey> legacyEvents = new ArrayList<>();
            List<String> detailedEvents = new ArrayList<>();
            arena.setEvictionListener(legacyEvents::add);
            arena.setDetailedEvictionListener((sx, sy, sz, lod, reason) ->
                    detailedEvents.add(sx + "," + sy + "," + sz + ":L" + lod + ":" + reason));

            assertNotNull(
                    arena.uploadSection(
                            tieredPayload(
                                    2,
                                    1,
                                    3,
                                    0,
                                    0,
                                    ResidencyTier.L0_LIVE,
                                    SectionVisibilityBuilder.ALL_VISIBLE,
                                    1L)));
            assertNotNull(
                    arena.uploadSection(
                            tieredPayload(
                                    2,
                                    1,
                                    3,
                                    0,
                                    1,
                                    ResidencyTier.L1_1M,
                                    SectionVisibilityBuilder.ALL_VISIBLE,
                                    1L)));
            assertNotNull(
                    arena.uploadSection(
                            tieredPayload(
                                    2,
                                    1,
                                    3,
                                    0,
                                    1,
                                    ResidencyTier.L1_2M,
                                    SectionVisibilityBuilder.ALL_VISIBLE,
                                    1L)));
            assertNotNull(
                    arena.uploadSection(
                            tieredPayload(
                                    2,
                                    1,
                                    3,
                                    1,
                                    2,
                                    ResidencyTier.SUPER,
                                    SectionVisibilityBuilder.ALL_VISIBLE,
                                    1L)));

            // Evict all 3 horizon tiers first: ZERO callbacks allowed!
            assertTrue(
                    arena.evictNode(ArenaTierKeys.packTieredKey(0, 2, 1, 3, ResidencyTier.L1_1M)));
            assertTrue(
                    arena.evictNode(ArenaTierKeys.packTieredKey(0, 2, 1, 3, ResidencyTier.L1_2M)));
            assertTrue(
                    arena.evictNode(ArenaTierKeys.packTieredKey(1, 2, 1, 3, ResidencyTier.SUPER)));
            assertEquals(
                    0,
                    legacyEvents.size(),
                    "Legacy evictionListener must never fire for horizon tiers");
            assertEquals(
                    0,
                    detailedEvents.size(),
                    "DetailedEvictionListener must never fire for horizon tiers");

            // Now evict L0_LIVE: MUST fire both callbacks!
            assertTrue(
                    arena.evictNode(
                            ArenaTierKeys.packTieredKey(0, 2, 1, 3, ResidencyTier.L0_LIVE)));
            assertEquals(1, legacyEvents.size());
            assertEquals(new VmaRegionArena.SectionKey(2, 1, 3), legacyEvents.getFirst());
            assertEquals(1, detailedEvents.size());
            assertEquals("2,1,3:L0:EXPLICIT", detailedEvents.getFirst());
        }
    }

    @Test
    void slotWindowAndMutationDeltaAreStrictlyL0LiveNeverContaminatedByL1UploadOrEvict() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 128)) {
            // Sealed cave box around camera at (0,0,0): solid L0_LIVE roof/floor/walls
            // (NONE_VISIBLE)
            for (int x = -1; x <= 1; x++) {
                for (int z = -1; z <= 1; z++) {
                    arena.uploadSection(
                            tieredPayload(
                                    x,
                                    1,
                                    z,
                                    0,
                                    0,
                                    ResidencyTier.L0_LIVE,
                                    SectionVisibilityBuilder.NONE_VISIBLE,
                                    1L));
                    arena.uploadSection(
                            tieredPayload(
                                    x,
                                    -1,
                                    z,
                                    0,
                                    0,
                                    ResidencyTier.L0_LIVE,
                                    SectionVisibilityBuilder.NONE_VISIBLE,
                                    1L));
                    if (Math.abs(x) == 1 || Math.abs(z) == 1) {
                        arena.uploadSection(
                                tieredPayload(
                                        x,
                                        0,
                                        z,
                                        0,
                                        0,
                                        ResidencyTier.L0_LIVE,
                                        SectionVisibilityBuilder.NONE_VISIBLE,
                                        1L));
                    }
                }
            }
            int camL0 =
                    arena.uploadSection(
                                    tieredPayload(
                                            0,
                                            0,
                                            0,
                                            0,
                                            0,
                                            ResidencyTier.L0_LIVE,
                                            SectionVisibilityBuilder.ALL_VISIBLE,
                                            1L))
                            .sectionSlot();
            int sealedPocket =
                    arena.uploadSection(
                                    tieredPayload(
                                            0,
                                            0,
                                            -3,
                                            0,
                                            0,
                                            ResidencyTier.L0_LIVE,
                                            SectionVisibilityBuilder.ALL_VISIBLE,
                                            1L))
                            .sectionSlot();

            SectionVisibilityTraverser incremental = new SectionVisibilityTraverser();
            int[] out = new int[128];
            CameraView view = CameraView.of(8.0, 8.0, 8.0, allPassFrustumPlanes(), 6, 6);

            // Warm incremental slotWindow cache
            int c0 = incremental.traverse(arena, view, out);
            assertTrue(contains(out, c0, camL0));
            assertFalse(contains(out, c0, sealedPocket), "Baseline sealed pocket must be culled");

            // Upload L1_1M with ALL_VISIBLE at the rock wall (0,0,-1) AND roof (0,1,0) AND camera
            // (0,0,0),
            // then evict L1_1M at (0,0,0). If L1 wrote into mutationDelta or slotWindow, either the
            // rock wall
            // would turn ALL_VISIBLE (leaking sealedPocket) or (0,0,0) would turn CELL_AIR!
            arena.uploadSection(
                    tieredPayload(
                            0,
                            0,
                            -1,
                            0,
                            1,
                            ResidencyTier.L1_1M,
                            SectionVisibilityBuilder.ALL_VISIBLE,
                            2L));
            arena.uploadSection(
                    tieredPayload(
                            0,
                            1,
                            0,
                            0,
                            1,
                            ResidencyTier.L1_2M,
                            SectionVisibilityBuilder.ALL_VISIBLE,
                            2L));
            arena.uploadSection(
                    tieredPayload(
                            0,
                            0,
                            0,
                            0,
                            1,
                            ResidencyTier.L1_1M,
                            SectionVisibilityBuilder.ALL_VISIBLE,
                            2L));
            arena.evictNode(ArenaTierKeys.packTieredKey(0, 0, 0, 0, ResidencyTier.L1_1M));

            // Incremental refresh via mutationDelta ring buffer:
            int cInc = incremental.traverse(arena, view, out);
            assertTrue(
                    contains(out, cInc, camL0),
                    "Evicting L1_1M at (0,0,0) must not wipe L0_LIVE from slotWindow");
            assertFalse(
                    contains(out, cInc, sealedPocket),
                    "Uploading ALL_VISIBLE L1 at rock wall/roof must not contaminate incremental mutationDelta / slotWindow");

            // Fresh full-rebuild traverser:
            SectionVisibilityTraverser fresh = new SectionVisibilityTraverser();
            int cFresh = fresh.traverse(arena, view, out);
            assertTrue(contains(out, cFresh, camL0));
            assertFalse(
                    contains(out, cFresh, sealedPocket),
                    "Full slotWindow rebuild must strictly ignore L1_1M/L1_2M slots");
        }
    }

    @Test
    void upgradedVramPoolBudgetsMatch640MiBGeneral384MiBVoxelAnd128MiBBiomePalette() {
        VmaBufferFactory.ArenaCapacityConfig cap =
                AdaptiveParameterSolver.solveArenaCapacityConfig(
                        HardwareProbeFixtures.pascal1070());
        Map<ArenaPoolId, VmaBufferFactory.PoolSpec> specs =
                VmaBufferFactory.createDecoupledArenaPoolSpecs(cap);

        assertEquals(
                384L << 20,
                specs.get(ArenaPoolId.QUAD_DATA).byteSize(),
                "Upgraded 8 GB VOXEL_QUADS budget must be exactly 384 MiB");
        assertEquals(
                640L << 20,
                specs.get(ArenaPoolId.STATIC_GENERAL_QUAD).byteSize(),
                "Frozen STATIC_GENERAL_QUAD budget must stay exactly 640 MiB");
        assertEquals(
                128L << 20,
                specs.get(ArenaPoolId.BIOME_PALETTE).byteSize(),
                "Upgraded 8 GB BIOME_PALETTE budget must be exactly 128 MiB");
        long total =
                VmaBufferFactory.totalPoolBytes(specs) + VmaBufferFactory.CLIPMAP_VOLUME_3D_BYTES;
        assertTrue(total <= VmaBufferFactory.VRAM_8GB_ARENA_AND_VOLUME_CAP_BYTES);
    }

    private static boolean contains(int[] arr, int count, int target) {
        for (int i = 0; i < count; i++) {
            if (arr[i] == target) {
                return true;
            }
        }
        return false;
    }
}
