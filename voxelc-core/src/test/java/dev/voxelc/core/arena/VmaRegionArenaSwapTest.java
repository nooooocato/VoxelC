package dev.voxelc.core.arena;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red-phase L0/L2 tests for Track {@code U1d}:
 * {@link PackedNodeKey} collision-free arena indexing and atomic {@link VmaRegionArena#commitNodeSwap}.
 */
final class VmaRegionArenaSwapTest {

    private static SectionUploadPayload quadPayload(
            int sx, int sy, int sz, int nodeShift, int lodLevel, int quadCount, long frameIndex) {
        ByteBuffer quads = ByteBuffer.allocate(quadCount * QuadData.BYTE_SIZE);
        return SectionUploadPayload.builder(
                        new VmaRegionArena.SectionKey(sx, sy, sz),
                        frameIndex,
                        _ -> false,
                        k -> Math.abs(k.sx()) + Math.abs(k.sz()))
                .voxelQuads(quads, quadCount)
                .lodLevel(lodLevel)
                .nodeShift(nodeShift)
                .build();
    }

    @Test
    void nodeKeyEliminatesParentChildOriginSlotAliasing() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 32)) {
            long parentKey = PackedNodeKey.pack(1, 0, 0, 0); // 32m parent covering origin (0,0,0)
            long childKey = PackedNodeKey.packLod0(0, 0, 0); // 16m child also at origin (0,0,0)

            var parentRes = arena.uploadSection(quadPayload(0, 0, 0, 1, 1, 2, 1L));
            var childRes = arena.uploadSection(quadPayload(0, 0, 0, 0, 0, 1, 2L));
            assertNotNull(parentRes);
            assertNotNull(childRes);

            int parentSlot = arena.findNodeSlot(parentKey);
            int childSlot = arena.findNodeSlot(childKey);
            assertTrue(parentSlot >= 0, "Parent NodeKey must be findable independently");
            assertTrue(childSlot >= 0, "Child NodeKey must be findable independently");
            assertNotEquals(parentSlot, childSlot,
                    "Parent nodeShift=1 and child nodeShift=0 at (0,0,0) must never alias the same slot");
            assertEquals(2, arena.residentCount());
        }
    }

    @Test
    void commitNodeSwapAtomicallySwapsParentToEightChildrenWithCowNPlus3Retire() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 2048, 32)) {
            long parentKey = PackedNodeKey.pack(1, 0, 0, 0);
            var parentRes = arena.uploadSection(quadPayload(0, 0, 0, 1, 1, 4, 10L));
            assertNotNull(parentRes);
            int parentSlot = parentRes.sectionSlot();

            SectionUploadPayload[] children = new SectionUploadPayload[8];
            for (int oct = 0; oct < 8; oct++) {
                long ck = PackedNodeKey.child(parentKey, oct);
                children[oct] = quadPayload(
                        PackedNodeKey.originSectionX(ck),
                        PackedNodeKey.originSectionY(ck),
                        PackedNodeKey.originSectionZ(ck),
                        0, 0, 2, 20L);
            }

            VmaRegionArena.SwapResult res = arena.commitNodeSwap(
                    20L, new long[]{parentKey}, children, VmaRegionArena.SwapBudget.UNLIMITED);
            assertEquals(VmaRegionArena.SwapStatus.COMMITTED, res.status());
            assertEquals(8, res.installedCount());
            assertEquals(1, res.retiredCount());

            assertEquals(-1, arena.findNodeSlot(parentKey),
                    "Retired parent must leave active tracking atomically upon commit");
            assertTrue(arena.deferredFreePendingCount() >= 1,
                    "Retired parent resources must wait in COW N+3 ring");
            // Frame N+2 (22): parent meta must still be protected (not freed yet).
            assertEquals(0, arena.drainDeferredFrees(22L));
            // Frame N+3 (23): parent meta zeroed and slot/quads reclaimed.
            assertEquals(1, arena.drainDeferredFrees(23L));
            assertFalse(arena.isActive(parentSlot));
            assertEquals(8, arena.residentCount());
        }
    }

    @Test
    void commitNodeSwapRollsBackCleanlyOnPartialShortageWithoutDroppingParent() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // Voxel quad slab allocator rounds to size classes (4 quads = 8 or 4); capacity 16 quads fits parent(4) + ~3 children(4)
        VmaBufferFactory.ArenaCapacityConfig tightCfg = new VmaBufferFactory.ArenaCapacityConfig(
                16, 16, 16, 16, 16);
        try (VmaRegionArena arena = new VmaRegionArena(backend, tightCfg)) {
            long parentKey = PackedNodeKey.pack(1, 0, 0, 0);
            var parentRes = arena.uploadSection(quadPayload(0, 0, 0, 1, 1, 4, 1L));
            assertNotNull(parentRes);
            int quadsBefore = arena.allocatedVoxelQuadSlots();

            SectionUploadPayload[] children = new SectionUploadPayload[8];
            for (int oct = 0; oct < 8; oct++) {
                long ck = PackedNodeKey.child(parentKey, oct);
                children[oct] = quadPayload(
                        PackedNodeKey.originSectionX(ck),
                        PackedNodeKey.originSectionY(ck),
                        PackedNodeKey.originSectionZ(ck),
                        0, 0, 4, 200L);
            }

            VmaRegionArena.SwapResult failed = arena.commitNodeSwap(
                    200L, new long[]{parentKey}, children, VmaRegionArena.SwapBudget.UNLIMITED);
            assertEquals(VmaRegionArena.SwapStatus.FAILED_CAPACITY, failed.status());
            assertEquals(0, failed.installedCount());
            assertEquals(0, failed.retiredCount());

            // Parent MUST still be active & intact (zero moat!), and zero slots leaked.
            assertEquals(parentRes.sectionSlot(), arena.findNodeSlot(parentKey));
            assertEquals(1, arena.residentCount());
            assertEquals(quadsBefore, arena.allocatedVoxelQuadSlots());
            assertEquals(0, arena.deferredFreePendingCount());
        }
    }

    @Test
    @Tag("integration")
    void commitNodeSwapRespectsPerFrameBudgetsAndPinsSwapSetFromSelfEviction() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 256, 12)) {
            // Fill arena with 10 cold far LOD-1 sections so swap needs bounded eviction for remaining room.
            for (int i = 0; i < 10; i++) {
                assertNotNull(arena.uploadSection(quadPayload(20 + i, 0, 0, 0, 1, 2, 1L)));
            }
            long parentKey = PackedNodeKey.pack(1, 0, 0, 0);
            assertNotNull(arena.uploadSection(quadPayload(0, 0, 0, 1, 1, 2, 1L)));
            assertEquals(11, arena.residentCount());

            SectionUploadPayload[] children = new SectionUploadPayload[4];
            for (int oct = 0; oct < 4; oct++) {
                long ck = PackedNodeKey.child(parentKey, oct);
                children[oct] = quadPayload(
                        PackedNodeKey.originSectionX(ck),
                        PackedNodeKey.originSectionY(ck),
                        PackedNodeKey.originSectionZ(ck),
                        0, 0, 2, 500L);
            }

            // Budget too small -> deferred BEFORE mutating any pools or retiring parent.
            VmaRegionArena.SwapResult deferredByCount = arena.commitNodeSwap(
                    500L, new long[]{parentKey}, children, new VmaRegionArena.SwapBudget(2, Long.MAX_VALUE));
            assertEquals(VmaRegionArena.SwapStatus.DEFERRED_BUDGET, deferredByCount.status());
            assertTrue(arena.findNodeSlot(parentKey) >= 0);

            VmaRegionArena.SwapResult deferredByBytes = arena.commitNodeSwap(
                    500L, new long[]{parentKey}, children, new VmaRegionArena.SwapBudget(16, 16L));
            assertEquals(VmaRegionArena.SwapStatus.DEFERRED_BUDGET, deferredByBytes.status());
            assertTrue(arena.findNodeSlot(parentKey) >= 0);

            // Budget sufficient -> evicts cold far sections, NEVER evicts pinned parent prematurely, then commits swap.
            VmaRegionArena.SwapResult committed = arena.commitNodeSwap(
                    500L, new long[]{parentKey}, children, new VmaRegionArena.SwapBudget(4, 4096L));
            assertEquals(VmaRegionArena.SwapStatus.COMMITTED, committed.status());
            assertEquals(4, committed.installedCount());
            assertEquals(1, committed.retiredCount());
            assertEquals(-1, arena.findNodeSlot(parentKey));
            for (int oct = 0; oct < 4; oct++) {
                assertTrue(arena.findNodeSlot(PackedNodeKey.child(parentKey, oct)) >= 0);
            }
        }
    }

    @Test
    void commitNodeSwapUsesExact80ByteGeneralMultiplier() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 2048, 32)) {
            ByteBuffer vq = ByteBuffer.allocate(2 * QuadData.BYTE_SIZE);
            ByteBuffer gq = ByteBuffer.allocate(3 * 80);
            SectionUploadPayload payload = SectionUploadPayload.builder(
                            new VmaRegionArena.SectionKey(0, 0, 0), 1L, _ -> true, _ -> 0)
                    .voxelQuads(vq, 2)
                    .generalQuads(gq, 3)
                    .build();
            VmaRegionArena.SwapResult res = arena.commitNodeSwap(
                    1L, new long[0], new SectionUploadPayload[]{payload}, VmaRegionArena.SwapBudget.UNLIMITED);
            assertEquals(VmaRegionArena.SwapStatus.COMMITTED, res.status());
            long expectedBytes = 2L * 8L + 3L * 80L + SectionMetaLayout.BYTE_SIZE;
            assertEquals(expectedBytes, res.stagingBytesUsed(),
                    "commitNodeSwap stagingBytesUsed must use 80L per GeneralQuad with zero sidecar overhead");
        }
    }
}
