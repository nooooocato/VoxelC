package dev.voxelc.core.arena;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.layout.PrimId;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.testutil.FakeDynamicQuadRingBackend;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import org.junit.jupiter.api.Test;

class ArenaSystemTest {

    @Test
    void sizeClassSlabAllocatorBuddyCoalescingTailShrinkAndZeroSlot() {
        SizeClassSlabAllocator alloc = new SizeClassSlabAllocator(128, 1);
        assertEquals(0, alloc.allocate(0));
        assertEquals(0, alloc.usedSlots());
        assertEquals(0, alloc.activeBound());

        int a = alloc.allocate(16);
        int b = alloc.allocate(16);
        int c = alloc.allocate(32);
        int d = alloc.allocate(16);
        assertEquals(0, a);
        assertEquals(16, b);
        assertEquals(32, c);
        assertEquals(64, d);
        assertEquals(80, alloc.activeBound());

        // Free b (16) and c (32) and d (16) -> tail shrinks cleanly back to 16
        alloc.free(b, 16);
        alloc.free(c, 32);
        alloc.free(d, 16);
        assertEquals(16, alloc.activeBound());
        alloc.free(a, 16);
        assertEquals(0, alloc.activeBound());
        assertEquals(0, alloc.usedSlots());
        assertEquals(128, alloc.largestContiguousFreeBlock());
    }

    @Test
    void arenaEvictionHelperPrioritizesOutOfFrustumOldestFarthest() {
        assertTrue(ArenaEvictionHelper.shouldRetain(true, 32, 32, 16));
        assertFalse(ArenaEvictionHelper.shouldRetain(false, 20, 32, 16));
        assertTrue(ArenaEvictionHelper.shouldRetain(false, 16, 32, 16));

        var candidates =
                List.of(
                        new ArenaEvictionHelper.ResidentCandidate<>("inFrustumOld", true, 1L, 30),
                        new ArenaEvictionHelper.ResidentCandidate<>("outNearOld", false, 5L, 10),
                        new ArenaEvictionHelper.ResidentCandidate<>("outFarOld", false, 5L, 25),
                        new ArenaEvictionHelper.ResidentCandidate<>("outOlder", false, 2L, 8));
        var sorted = candidates.stream().sorted(ArenaEvictionHelper.evictionOrder()).toList();
        assertEquals("outOlder", sorted.get(0).key());
        assertEquals("outFarOld", sorted.get(1).key());
        assertEquals("outNearOld", sorted.get(2).key());
        assertEquals("inFrustumOld", sorted.get(3).key());
    }

    @Test
    void vmaRegionArenaAllocates9PoolsEnforces16384CeilingReusesSlotAndHandlesZeroQuads() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        assertThrows(
                IllegalArgumentException.class,
                () -> new VmaRegionArena(backend, 1024, PrimId.MAX_RESIDENT_SECTIONS + 1));

        VmaRegionArena arena = new VmaRegionArena(backend, 64, 4);
        assertEquals(10, backend.allocatedSizes().size());
        assertEquals(64L * 8L, backend.allocatedSizes().get(ArenaPoolId.QUAD_DATA));
        assertEquals(1024L * 80L, backend.allocatedSizes().get(ArenaPoolId.STATIC_GENERAL_QUAD));
        assertEquals(4L * 64L, backend.allocatedSizes().get(ArenaPoolId.SECTION_META));
        assertEquals(262_144L * 4L, backend.allocatedSizes().get(ArenaPoolId.MACRO_MASK_WORD));
        assertEquals(16_384L * 16L, backend.allocatedSizes().get(ArenaPoolId.MACRO_MASK_HEADER));
        assertEquals(4_096L * 32L, backend.allocatedSizes().get(ArenaPoolId.DYNAMIC_ANIM_FRAME));

        var key = new VmaRegionArena.SectionKey(1, 2, 3);
        ByteBuffer quads = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer empty = ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN);

        var first =
                arena.uploadSection(
                        SectionUploadPayload.builder(key, 1L, _ -> true, _ -> 1)
                                .voxelQuads(quads, 2)
                                .generalQuads(empty, 0)
                                .lightGrid(empty)
                                .biomePalette(empty)
                                .build());
        assertEquals(0, first.sectionSlot());
        assertEquals(2, first.voxelQuadCount());
        assertEquals(0, first.generalQuadOffset());
        assertEquals(0, first.generalQuadCount());

        // COW N+3 re-upload allocates a fresh sectionSlot and defers freeing old slot until
        // frameIndex + 3
        var second =
                arena.uploadSection(
                        SectionUploadPayload.builder(key, 2L, _ -> true, _ -> 1)
                                .voxelQuads(empty, 0)
                                .generalQuads(empty, 0)
                                .lightGrid(empty)
                                .biomePalette(empty)
                                .hasTranslucent(true)
                                .build());
        assertTrue(
                first.sectionSlot() != second.sectionSlot(),
                "COW N+3 re-upload must allocate a new ownerSlot while old slot remains readable for in-flight GPU frames");
        assertEquals(1, arena.deferredFreePendingCount());
        assertEquals(0, second.voxelQuadOffset());
        assertEquals(0, second.voxelQuadCount());

        // Eviction removes from CPU residency immediately and retires GPU SectionMeta at frameIndex
        // + 3
        arena.evictSection(key);
        assertEquals(0, arena.residentCount());
        assertEquals(2, arena.deferredFreePendingCount());
        assertEquals(2, arena.drainDeferredFrees(5L));
        assertEquals(0, arena.deferredFreePendingCount());
        assertEquals(0, arena.activeSectionSlotBound());
        ByteBuffer metaBuf = backend.poolBuffer(ArenaPoolId.SECTION_META);
        for (int i = 0; i < SectionMetaLayout.BYTE_SIZE * 2; i += 4) {
            assertEquals(0, metaBuf.getInt(i));
        }
        arena.close();
        assertTrue(backend.destroyed());
    }

    @Test
    void dynamicQuadRingBufferSkipsZeroCopyAndSupportsRollback() {
        FakeDynamicQuadRingBackend backend = new FakeDynamicQuadRingBackend();
        DynamicQuadRingBuffer ring = new DynamicQuadRingBuffer(backend, 16);

        // Frame 0: 0 quads -> skips upload completely
        ring.beginFrame(0);
        assertEquals(0, ring.flushAndUpload());
        assertTrue(backend.uploads().isEmpty());

        // Frame 1: append 2 quads, rollback 2nd -> only 1 quad (80B) uploaded to ring slot 1
        ring.beginFrame(1);
        var quad =
                new GeneralQuadLayout.GeneralQuad(
                        1f,
                        2f,
                        3f,
                        0,
                        1f,
                        0f,
                        0f,
                        0xFFFFFFFF,
                        0f,
                        1f,
                        0f,
                        0,
                        0f,
                        0f,
                        1f,
                        0f,
                        0f,
                        1f,
                        1,
                        0);
        assertEquals(0, ring.appendQuad(quad));
        assertEquals(1, ring.appendQuad(quad));
        ring.rollbackLastQuad();
        assertEquals(1, ring.quadCount());
        assertEquals(GeneralQuadLayout.BYTE_SIZE, ring.flushAndUpload());
        assertEquals(1, backend.uploads().size());
        assertEquals(1, backend.uploads().getFirst().ringSlot());
        assertEquals(GeneralQuadLayout.BYTE_SIZE, backend.uploads().getFirst().byteLength());
    }
}
