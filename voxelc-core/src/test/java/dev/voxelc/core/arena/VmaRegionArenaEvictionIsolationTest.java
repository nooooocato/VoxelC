package dev.voxelc.core.arena;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.arena.VmaRegionArena.ResidentSection;
import dev.voxelc.core.arena.VmaRegionArena.SectionKey;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

/**
 * Regression tests verifying that Stream 0/1 pool-pressure eviction only targets sections holding
 * slots in the exhausted pool and never wipes out unrelated sections (jungle flight fix).
 */
class VmaRegionArenaEvictionIsolationTest {

    private static ResidentSection upload(
            VmaRegionArena arena,
            SectionKey key,
            int voxelQuadCount,
            int generalQuadCount,
            long frameIndex) {
        return upload(arena, key, voxelQuadCount, generalQuadCount, frameIndex, true);
    }

    private static ResidentSection upload(
            VmaRegionArena arena,
            SectionKey key,
            int voxelQuadCount,
            int generalQuadCount,
            long frameIndex,
            boolean inFrustum) {
        return arena.uploadSection(
                SectionUploadPayload.builder(
                                key,
                                frameIndex,
                                k -> inFrustum && k.sx() < 20,
                                k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())))
                        .voxelQuads(
                                ByteBuffer.allocate(voxelQuadCount * QuadData.BYTE_SIZE),
                                voxelQuadCount)
                        .generalQuads(
                                ByteBuffer.allocate(generalQuadCount * GeneralQuadLayout.BYTE_SIZE),
                                generalQuadCount)
                        .build());
    }

    @Test
    void sizeClassSlabAllocatorFreeAndMergedLengthReportsCoalescedBuddySize() {
        SizeClassSlabAllocator alloc = new SizeClassSlabAllocator(128, 1);
        int a = alloc.allocate(32);
        int b = alloc.allocate(32);
        int c = alloc.allocate(64);
        assertEquals(0, a);
        assertEquals(32, b);
        assertEquals(64, c);

        assertEquals(64, alloc.freeAndMergedLength(c, 64));
        assertEquals(32, alloc.freeAndMergedLength(a, 32));
        // Freeing b coalesces [0,32) + [32,64) = [0,64) + [64,128) = 128
        assertEquals(128, alloc.freeAndMergedLength(b, 32));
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

            // Upload a closer in-frustum jungle section after >= 180 idle frames (available free =
            // 124).
            // Must evict cold out-of-frustum farJungle2/farJungle1 (which hold general quads), NOT
            // any stone sections!
            SectionKey nearJungle = new SectionKey(2, 0, 0);
            ResidentSection admitted = upload(arena, nearJungle, 0, 500, 200L);
            assertNotNull(admitted);
            assertTrue(arena.findSection(nearJungle).isPresent());
            assertFalse(arena.findSection(farJungle2).isPresent());

            // All 100 zero-general-quad stone sections must remain completely untouched
            for (int i = 0; i < 100; i++) {
                assertTrue(
                        arena.findSection(new SectionKey(30, i, 0)).isPresent(),
                        "Zero-general-quad section must never be evicted for generalQuad pressure");
            }

            // Requesting 1100 general quads (> capacity 1024) must fast-reject with zero evictions
            int countBefore = arena.residentCount();
            assertNull(upload(arena, new SectionKey(1, 0, 0), 0, 1100, 201L));
            assertEquals(countBefore, arena.residentCount());
        }
    }
}
