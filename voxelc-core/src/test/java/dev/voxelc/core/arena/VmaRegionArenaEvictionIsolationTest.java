package dev.voxelc.core.arena;

import dev.voxelc.core.arena.VmaRegionArena.ResidentSection;
import dev.voxelc.core.arena.VmaRegionArena.SectionKey;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests verifying that Stream 0/1 pool-pressure eviction only targets sections
 * holding slots in the exhausted pool and never wipes out unrelated sections (jungle flight fix).
 */
class VmaRegionArenaEvictionIsolationTest {

    private static ResidentSection upload(
            VmaRegionArena arena,
            SectionKey key,
            int voxelQuadCount,
            int generalQuadCount,
            long frameIndex
    ) {
        return arena.uploadSection(
                key,
                ByteBuffer.allocate(voxelQuadCount * QuadData.BYTE_SIZE),
                voxelQuadCount,
                ByteBuffer.allocate(generalQuadCount * GeneralQuadLayout.BYTE_SIZE),
                generalQuadCount,
                null,
                null,
                null,
                false,
                frameIndex,
                _ -> true,
                k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz()))
        );
    }

    @Test
    void regionArenaAllocatorFreeAndMergedLengthReportsCoalescedSpanSize() {
        RegionArenaAllocator alloc = new RegionArenaAllocator(100);
        int a = alloc.allocate(20);
        int b = alloc.allocate(30);
        int c = alloc.allocate(15);
        assertEquals(0, a);
        assertEquals(20, b);
        assertEquals(50, c);

        // Tail free block is [65, 100) of size 35; freeing c merges into [50, 100) = 50
        assertEquals(50, alloc.freeAndMergedLength(c, 15));
        assertEquals(20, alloc.freeAndMergedLength(a, 20));
        // Freeing b bridges [0, 20) + [20, 50) + [50, 100) = 100
        assertEquals(100, alloc.freeAndMergedLength(b, 30));
    }

    @Test
    void generalQuadEvictionNeverWipesZeroGeneralQuadSectionsAndFastRejectsImpossibleRequests() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // quadCapacity = 512 => staticGeneralQuadCapacity = 1024
        try (VmaRegionArena arena = new VmaRegionArena(backend, 512, 200)) {
            // Upload 100 far underground sections with voxel quads ONLY (generalQuadCount == 0)
            for (int i = 0; i < 100; i++) {
                SectionKey stoneKey = new SectionKey(30, i, 0);
                assertNotNull(upload(arena, stoneKey, 2, 0, 1L));
            }
            // Upload 2 far jungle sections consuming 900 of 1024 general quad slots (dist=20)
            SectionKey farJungle1 = new SectionKey(20, 0, 0);
            SectionKey farJungle2 = new SectionKey(21, 0, 0);
            assertNotNull(upload(arena, farJungle1, 0, 500, 1L));
            assertNotNull(upload(arena, farJungle2, 0, 400, 1L));
            assertEquals(102, arena.residentCount());

            // Upload a closer jungle section needing 500 general quads (available free = 124).
            // Must evict farJungle2/farJungle1 (which actually hold general quads), NOT any stone sections!
            SectionKey nearJungle = new SectionKey(2, 0, 0);
            ResidentSection admitted = upload(arena, nearJungle, 0, 500, 2L);
            assertNotNull(admitted);
            assertTrue(arena.findSection(nearJungle).isPresent());
            assertFalse(arena.findSection(farJungle2).isPresent());

            // All 100 zero-general-quad stone sections must remain completely untouched
            for (int i = 0; i < 100; i++) {
                assertTrue(arena.findSection(new SectionKey(30, i, 0)).isPresent(),
                        "Zero-general-quad section must never be evicted for generalQuad pressure");
            }

            // Requesting 1100 general quads (> capacity 1024) must fast-reject with zero evictions
            int countBefore = arena.residentCount();
            assertNull(upload(arena, new SectionKey(1, 0, 0), 0, 1100, 3L));
            assertEquals(countBefore, arena.residentCount());
        }
    }
}
