package dev.voxelc.core.arena;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.arena.VmaRegionArena.ResidentSection;
import dev.voxelc.core.arena.VmaRegionArena.SectionKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for FR-2 high-water (>92%) capacity protection and priority-protected eviction in
 * {@link VmaRegionArena}.
 */
class VmaRegionArenaHighWaterTest {

    private static ResidentSection upload(
            VmaRegionArena arena, SectionKey key, int voxelQuadCount, long frameIndex) {
        return arena.uploadSection(
                SectionUploadPayload.builder(
                                key,
                                frameIndex,
                                k -> k.sz() <= 0,
                                k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())))
                        .voxelQuads(
                                ByteBuffer.allocate(voxelQuadCount * QuadData.BYTE_SIZE),
                                voxelQuadCount)
                        .generalQuads(ByteBuffer.allocate(0), 0)
                        .build());
    }

    @Test
    void rejectsOutOfFrustumUploadAbove92PercentHighWaterWithoutEvictingInFrustum() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // maxSections = 25 -> 92% is 23.0; 24 residents is > 92%
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 25)) {
            for (int i = 0; i < 24; i++) {
                SectionKey key = new SectionKey(i, 0, 0); // inFrustum (sz <= 0)
                assertNotNull(upload(arena, key, 1, 10L));
            }
            assertEquals(24, arena.residentCount());

            SectionKey outOfFrustum = new SectionKey(100, 0, 5); // !inFrustum (sz > 0), dist > 2
            ResidentSection result = assertDoesNotThrow(() -> upload(arena, outOfFrustum, 1, 20L));
            assertNull(
                    result,
                    "Far out-of-frustum upload above 92% high-water must be rejected cleanly");
            assertEquals(24, arena.residentCount());
            assertTrue(arena.findSection(new SectionKey(0, 0, 0)).isPresent());

            // Immediate behind-camera section (dist <= 2) must STILL be admitted above 92% to
            // prevent turn-around holes
            SectionKey nearBehind = new SectionKey(0, 0, 1); // !inFrustum (sz > 0), dist = 1
            ResidentSection admittedNear =
                    assertDoesNotThrow(() -> upload(arena, nearBehind, 1, 21L));
            assertNotNull(
                    admittedNear,
                    "Near-camera (dist <= 2) out-of-frustum section must be admitted");
            assertEquals(25, arena.residentCount());
        }
    }

    @Test
    void rejectsFartherInFrustumUploadWhenAllResidentsAreCloserWithoutThrowing() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 10)) {
            // Fill all 10 slots with closer in-frustum sections at distances 0..9
            for (int i = 0; i < 10; i++) {
                assertNotNull(upload(arena, new SectionKey(i, 0, 0), 1, 10L));
            }
            assertEquals(10, arena.residentCount());

            // Farther in-frustum section (dist=20) must NOT evict any closer (dist 0..9) in-frustum
            // section
            SectionKey farther = new SectionKey(20, 0, 0);
            ResidentSection rejected = assertDoesNotThrow(() -> upload(arena, farther, 1, 20L));
            assertNull(
                    rejected,
                    "Farther upload must be rejected when all eviction candidates are closer in-frustum");
            assertEquals(10, arena.residentCount());
            for (int i = 0; i < 10; i++) {
                assertTrue(arena.findSection(new SectionKey(i, 0, 0)).isPresent());
            }

            // Even a closer section must NOT evict hot in-frustum sections (< 180f / in-frustum
            // protection)
            SectionKey closer = new SectionKey(-1, 0, 0);
            ResidentSection hotBlocked = assertDoesNotThrow(() -> upload(arena, closer, 1, 20L));
            assertNull(
                    hotBlocked,
                    "Hot in-frustum sections must never be evicted (prevents livelock)");
            assertEquals(10, arena.residentCount());
        }
    }

    @Test
    void returnsNullWithoutLeakingSlotWhenQuadCapacityExhaustedWithOnlyHigherPriorityResidents() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // quadCapacity = 4 quads total, maxSections = 10
        try (VmaRegionArena arena = new VmaRegionArena(backend, 4, 10)) {
            assertNotNull(upload(arena, new SectionKey(1, 0, 0), 2, 10L));
            assertNotNull(upload(arena, new SectionKey(2, 0, 0), 2, 10L));
            assertEquals(2, arena.residentCount());

            // Farther section needing 2 quads cannot evict dist 1 or 2 -> returns null cleanly, no
            // slot leak
            ResidentSection rejected =
                    assertDoesNotThrow(() -> upload(arena, new SectionKey(10, 0, 0), 2, 20L));
            assertNull(rejected);
            assertEquals(2, arena.residentCount());
            assertEquals(2, arena.activeSectionSlotBound());
        }
    }

    @Test
    void reuploadFailureOnExistingSectionDoesNotDoubleFreeOldQuadSpans() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // quadCapacity = 4 -> staticGeneralQuadCapacity = 1024
        try (VmaRegionArena arena = new VmaRegionArena(backend, 4, 10)) {
            SectionKey k1 = new SectionKey(1, 0, 0);
            SectionKey k2 = new SectionKey(2, 0, 0);
            assertNotNull(upload(arena, k1, 2, 10L));
            assertNotNull(upload(arena, k2, 2, 10L));

            // COW re-upload failure on k2 leaves existing k2 intact on GPU with zero double-free or
            // visual hole
            ResidentSection rejected = assertDoesNotThrow(() -> upload(arena, k2, 3, 20L));
            assertNull(rejected);
            assertTrue(arena.findSection(k2).isPresent());
            assertTrue(arena.findSection(k1).isPresent());
            assertEquals(2, arena.residentCount());
        }
    }
}
