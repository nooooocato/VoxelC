package dev.voxelc.core.arena;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Red-phase L0 unit tests for Phase 1 Task 1: flat compacted SoA {@link ArenaResidentTracker}
 * ({@code activeSlots}, {@code packedPosLod}, {@code int[] lastUsedFrame}), swap-remove stability,
 * and bounded {@code O(K)} clock-hand pool eviction.
 */
final class ArenaResidentTrackerSoaTest {

    @Test
    void packsAndUnpacksFarLandsCoordinatesAndLodIntoSingleLong() {
        int[][] cases = {
            {0, 0, 0, 0},
            {1_875_000, -4, -1_875_000, 3},
            {-1_875_000, 24, 1_875_000, 2},
            {-1, -64, -1, 1},
            {42, 1024, -999, 5}
        };
        for (int[] c : cases) {
            long packed = ArenaResidentTracker.packPosLod(c[0], c[1], c[2], c[3]);
            assertEquals(c[0], ArenaResidentTracker.unpackX(packed));
            assertEquals(c[1], ArenaResidentTracker.unpackY(packed));
            assertEquals(c[2], ArenaResidentTracker.unpackZ(packed));
            assertEquals(c[3], ArenaResidentTracker.unpackLod(packed));
        }
    }

    @Test
    void denseActiveSlotsAndSwapRemoveStayConsistentAcrossUploadsAndEvictions() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 64)) {
            ByteBuffer q = ByteBuffer.allocate(QuadData.BYTE_SIZE);
            for (int i = 0; i < 12; i++) {
                var key = new VmaRegionArena.SectionKey(i * 3 - 10, (i % 5) - 2, i - 4);
                int dist = i;
                var uploaded =
                        arena.uploadSection(
                                SectionUploadPayload.builder(key, 10L + i, _ -> true, _ -> dist)
                                        .voxelQuads(q.duplicate(), 1)
                                        .lodLevel(i & 3)
                                        .build());
                assertNotNull(uploaded);
            }
            assertEquals(12, arena.activePrimaryCount());

            // Evict head, middle, and tail keys to exercise swap-remove in all 3 positions.
            assertTrue(arena.evictSection(new VmaRegionArena.SectionKey(-10, -2, -4)));
            assertTrue(arena.evictSection(new VmaRegionArena.SectionKey(5, -2, 1)));
            assertTrue(arena.evictSection(new VmaRegionArena.SectionKey(23, -1, 7)));
            assertEquals(9, arena.activePrimaryCount());
            assertEquals(9, arena.residentCount());

            int count = arena.activePrimaryCount();
            int[] slots = arena.activePrimarySlotsArray();
            long[] posLods = arena.activePrimaryPackedPosLodArray();
            Set<Integer> seenSlots = new HashSet<>();
            for (int i = 0; i < count; i++) {
                int slot = slots[i];
                long pl = posLods[i];
                assertTrue(seenSlots.add(slot), "Duplicate slot in dense activeSlots: " + slot);
                assertTrue(arena.isActive(slot));
                int sx = ArenaResidentTracker.unpackX(pl);
                int sy = ArenaResidentTracker.unpackY(pl);
                int sz = ArenaResidentTracker.unpackZ(pl);
                int lod = ArenaResidentTracker.unpackLod(pl);
                assertEquals(slot, arena.findSectionSlot(sx, sy, sz));
                assertEquals(sx, arena.sectionX(slot));
                assertEquals(sy, arena.sectionY(slot));
                assertEquals(sz, arena.sectionZ(slot));
                assertEquals(lod, arena.sectionLod(slot));
            }
            assertEquals(9, seenSlots.size());
        }
    }

    @Test
    void clockHandEvictionReclaimsColdSlotsInBoundedSweepsWithoutFullSort() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 512, 16)) {
            ByteBuffer q = ByteBuffer.allocate(QuadData.BYTE_SIZE);
            for (int i = 0; i < 16; i++) {
                var key = new VmaRegionArena.SectionKey(i + 10, 0, 0);
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(key, 1L, _ -> true, _ -> 0)
                                        .voxelQuads(q.duplicate(), 1)
                                        .lodLevel(2)
                                        .build()));
            }
            assertEquals(16, arena.residentCount());
            // Touch slots 0..7 recently at frame 250 so only 8..15 are cold (> 180 idle frames at
            // frame 300).
            int[] hotSlots = new int[8];
            for (int i = 0; i < 8; i++) {
                hotSlots[i] = arena.findSectionSlot(i + 10, 0, 0);
            }
            arena.touchSectionSlots(hotSlots, 8, 250L);

            // Admit 4 new near LOD-0 sections at frame 300; clock hand must evict from cold set
            // (18..25) and keep hot 10..17.
            for (int n = 0; n < 4; n++) {
                var nearKey = new VmaRegionArena.SectionKey(n, 0, 0);
                int dist = n;
                assertNotNull(
                        arena.uploadSection(
                                SectionUploadPayload.builder(
                                                nearKey, 300L + n, k -> k.sx() < 10, _ -> dist)
                                        .voxelQuads(q.duplicate(), 1)
                                        .lodLevel(0)
                                        .build()));
            }
            for (int i = 0; i < 8; i++) {
                assertTrue(
                        arena.containsSection(i + 10, 0, 0),
                        "Hot section must be protected from clock eviction");
            }
            int coldRemaining = 0;
            for (int i = 8; i < 16; i++) {
                if (arena.containsSection(i + 10, 0, 0)) {
                    coldRemaining++;
                }
            }
            assertEquals(
                    4,
                    coldRemaining,
                    "Clock-hand eviction must evict exactly 4 cold slots for 4 new admissions");
            assertFalse(arena.activePrimaryCount() > 16);
        }
    }

    @Test
    void regionBucketTableCompactsTombstonesWithoutUnboundedGrowth() {
        ArenaRegionBuckets buckets = new ArenaRegionBuckets(64);
        int initialCap = buckets.tableCapacityForTest();
        for (int step = 0; step < 5_000; step++) {
            int slot = step & 7;
            int sx = step * 8;
            if (step >= 8) {
                buckets.removePrimarySlot(slot);
            }
            buckets.addPrimarySlot(slot, ArenaResidentTracker.packPosLod(sx, 0, 0, 2), sx, 0, 0);
        }
        assertEquals(8, buckets.activeBucketCount());
        assertEquals(
                initialCap,
                buckets.tableCapacityForTest(),
                "Region churn with bounded active buckets must compact tombstones at current capacity instead of growing monotonically");
    }
}
