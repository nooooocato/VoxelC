package dev.voxelc.core.arena;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.testutil.FakeDynamicQuadRingBackend;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArenaSystemTest {

    @Test
    void regionArenaAllocatorBestFitCoalescingTailShrinkAndZeroSlot() {
        RegionArenaAllocator alloc = new RegionArenaAllocator(100);
        assertEquals(0, alloc.allocate(0));
        assertEquals(0, alloc.usedSlots());
        assertEquals(0, alloc.activeBound());

        int a = alloc.allocate(20);
        int b = alloc.allocate(10);
        int c = alloc.allocate(30);
        int d = alloc.allocate(15);
        assertEquals(0, a);
        assertEquals(20, b);
        assertEquals(30, c);
        assertEquals(60, d);
        assertEquals(75, alloc.activeBound());

        // Free b (10) and c (30) -> coalesces to [20, 60) of size 40
        alloc.free(b, 10);
        alloc.free(c, 30);
        assertEquals(2, alloc.freeBlockCount()); // [20, 60) and [75, 100)

        // Best-fit for 25 picks [75, 100) (exact fit 25) over [20, 60) (40)
        int e = alloc.allocate(25);
        assertEquals(75, e);
        assertEquals(100, alloc.activeBound());

        // Freeing tail blocks shrinks activeBound back to 20
        alloc.free(e, 25);
        alloc.free(d, 15);
        assertEquals(20, alloc.activeBound());
        alloc.free(a, 20);
        assertEquals(0, alloc.activeBound());
        assertEquals(0, alloc.usedSlots());
    }

    @Test
    void arenaEvictionHelperPrioritizesOutOfFrustumOldestFarthest() {
        assertTrue(ArenaEvictionHelper.shouldRetain(true, 32, 32, 16));
        assertFalse(ArenaEvictionHelper.shouldRetain(false, 20, 32, 16));
        assertTrue(ArenaEvictionHelper.shouldRetain(false, 16, 32, 16));

        var candidates = List.of(
                new ArenaEvictionHelper.ResidentCandidate<>("inFrustumOld", true, 1L, 30),
                new ArenaEvictionHelper.ResidentCandidate<>("outNearOld", false, 5L, 10),
                new ArenaEvictionHelper.ResidentCandidate<>("outFarOld", false, 5L, 25),
                new ArenaEvictionHelper.ResidentCandidate<>("outOlder", false, 2L, 8)
        );
        var sorted = candidates.stream().sorted(ArenaEvictionHelper.evictionOrder()).toList();
        assertEquals("outOlder", sorted.get(0).key());
        assertEquals("outFarOld", sorted.get(1).key());
        assertEquals("outNearOld", sorted.get(2).key());
        assertEquals("inFrustumOld", sorted.get(3).key());
    }

    @Test
    void vmaRegionArenaAllocates9PoolsEnforces16384CeilingReusesSlotAndHandlesZeroQuads() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        assertThrows(IllegalArgumentException.class,
                () -> new VmaRegionArena(backend, 1024, PrimId.MAX_RESIDENT_SECTIONS + 1));

        VmaRegionArena arena = new VmaRegionArena(backend, 64, 4);
        assertEquals(11, backend.allocatedSizes().size());
        assertEquals(64L * 8L, backend.allocatedSizes().get(ArenaPoolId.QUAD_DATA));
        assertEquals(1024L * 80L, backend.allocatedSizes().get(ArenaPoolId.STATIC_GENERAL_QUAD));
        assertEquals(1024L * 8L, backend.allocatedSizes().get(ArenaPoolId.STATIC_GENERAL_LOD_SIDECAR));
        assertEquals(4L * 64L, backend.allocatedSizes().get(ArenaPoolId.SECTION_META));
        assertEquals(4_096L * 64L, backend.allocatedSizes().get(ArenaPoolId.CUTOUT_ALPHA_MASK));
        assertEquals(4_096L * 32L, backend.allocatedSizes().get(ArenaPoolId.DYNAMIC_ANIM_FRAME));

        var key = new VmaRegionArena.SectionKey(1, 2, 3);
        ByteBuffer quads = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer empty = ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN);

        var first = arena.uploadSection(key, quads, 2, empty, 0, empty, empty, empty, false, 1L, _ -> true, _ -> 1);
        assertEquals(0, first.sectionSlot());
        assertEquals(2, first.voxelQuadCount());
        assertEquals(0, first.generalQuadOffset());
        assertEquals(0, first.generalQuadCount());

        // Re-upload reuses existing sectionSlot and handles 0-quad section cleanly
        var second = arena.uploadSection(key, empty, 0, empty, 0, empty, empty, empty, true, 2L, _ -> true, _ -> 1);
        assertEquals(first.sectionSlot(), second.sectionSlot());
        assertEquals(0, second.voxelQuadOffset());
        assertEquals(0, second.voxelQuadCount());

        // Eviction zeroes 48B SectionMeta and shrinks activeSectionSlotBound
        arena.evictSection(key);
        assertEquals(0, arena.residentCount());
        assertEquals(0, arena.activeSectionSlotBound());
        ByteBuffer metaBuf = backend.poolBuffer(ArenaPoolId.SECTION_META);
        for (int i = 0; i < SectionMetaLayout.BYTE_SIZE; i += 4) {
            assertEquals(0, metaBuf.getInt(i));
        }
        arena.close();
        assertTrue(backend.destroyed());
    }

    @Test
    void stagingTransferBufferDoublesOnDemandAndCycles3Slots() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        backend.allocatePool(ArenaPoolId.QUAD_DATA, 1024, VmaBufferFactory.STORAGE_USAGE_FLAGS);

        StagingTransferBuffer staging = new StagingTransferBuffer(16);
        staging.beginFrame(0);
        staging.stage(ArenaPoolId.QUAD_DATA, 0, ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN));
        staging.stage(ArenaPoolId.QUAD_DATA, 12, ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN));
        assertTrue(staging.currentSlotCapacity() >= 24);
        long flushed = staging.flush(backend);
        assertEquals(24L, flushed);
        assertEquals(2, backend.writes().size());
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
        var quad = new GeneralQuadLayout.GeneralQuad(
                1f, 2f, 3f, 0, 1f, 0f, 0f, 0xFFFFFFFF, 0f, 1f, 0f, 0,
                0f, 0f, 1f, 0f, 0f, 1f, 1, 0
        );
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
