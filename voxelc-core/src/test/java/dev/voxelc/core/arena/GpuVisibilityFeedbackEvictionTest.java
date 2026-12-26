package dev.voxelc.core.arena;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.SectionMetaLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

/**
 * L0/L1 tests for {@link GpuVisibilityFeedbackController} and GPU-occluded eviction priority in
 * {@link VmaRegionArena} / {@link ArenaResidentTracker} ({@code Track U3 FR-3}): verifies
 * continuation-slice folding, warmup/fast-turn/Hi-Z-bypass/recycled-slot guards, and {@code
 * Out-of-Frustum -> In-Frustum GPU-Occluded -> Visible LOD >= 1} ordering without ever evicting
 * visible in-frustum {@code LOD 0}.
 */
class GpuVisibilityFeedbackEvictionTest {

    private static final class NoOpBackend implements ArenaPoolBackend {
        @Override
        public void allocatePool(ArenaPoolId pool, long byteSize, int usageFlags) {}

        @Override
        public void writePool(ArenaPoolId pool, long dstByteOffset, ByteBuffer src) {}

        @Override
        public void destroyAll() {}
    }

    private static ByteBuffer bitsetForSlots(int... visibleSlots) {
        ByteBuffer buf = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN);
        for (int slot : visibleSlots) {
            int wordOff = (slot >>> 5) << 2;
            int prev = buf.getInt(wordOff);
            buf.putInt(wordOff, prev | (1 << (slot & 31)));
        }
        return buf;
    }

    private static SectionUploadPayload upload(
            int sx, int sy, int sz, int lod, int voxelQuads, int generalQuads, long frameIndex) {
        SectionUploadPayload.Builder b =
                SectionUploadPayload.builder(
                                new VmaRegionArena.SectionKey(sx, sy, sz),
                                frameIndex,
                                k -> k.sx() >= 0,
                                k -> Math.abs(k.sx()))
                        .lodLevel(lod);
        if (voxelQuads > 0) {
            b.voxelQuads(ByteBuffer.allocate(voxelQuads * QuadData.BYTE_SIZE), voxelQuads);
        }
        if (generalQuads > 0) {
            b.generalQuads(
                    ByteBuffer.allocate(generalQuads * GeneralQuadLayout.BYTE_SIZE), generalQuads);
        }
        return b.build();
    }

    @Test
    void continuationSlicesFoldToPrimaryAndFastTurnHiZBypassAndRecycledSlotsAreProtected() {
        VmaBufferFactory.ArenaCapacityConfig cfg =
                new VmaBufferFactory.ArenaCapacityConfig(131_072, 4_096, 64, 64, 64);
        try (VmaRegionArena arena = new VmaRegionArena(new NoOpBackend(), cfg)) {
            // Upload a multi-slice section (> MAX_QUADS_PER_SLICE = 4096 -> allocates 1 primary + 1
            // continuation slot).
            int multiSliceQuads = SectionMetaLayout.MAX_QUADS_PER_SLICE + 16;
            VmaRegionArena.ResidentSection multi =
                    arena.uploadSection(upload(0, 0, 0, 0, multiSliceQuads, 0, 10L));
            assertNotNull(multi);
            int primarySlot = multi.sectionSlot();
            // Continuation slot is primarySlot + 1 on fresh allocator.
            int contSlot = primarySlot + 1;

            GpuVisibilityFeedbackController controller = new GpuVisibilityFeedbackController();
            // Frame 12: normal Hi-Z frame; ONLY continuation slot bit is set (verifies continuation
            // -> primary folding).
            controller.recordFrameSubmission(12L, 1, 5.0, true);
            // Frame 13: hiZMode == 0 bypass frame (must disable feedback when polled on frame 16).
            controller.recordFrameSubmission(13L, 0, 5.0, true);
            // Frame 14: fast camera rotation (90 deg/s > 45 deg/s, must disable feedback when
            // polled on frame 17).
            controller.recordFrameSubmission(14L, 1, 90.0, true);

            // Poll at frame 15 -> reads frame 12 (latency = 3 = FRAMES_IN_FLIGHT, zero blocking
            // waits).
            int applied15 =
                    controller.pollCompletedReadback(15L, slot -> bitsetForSlots(contSlot), arena);
            assertEquals(1, applied15);
            assertTrue(controller.isFeedbackActive());
            assertEquals(12, arena.lastGpuVisibleFrameAt(primarySlot));
            // Newly uploaded warmup grace: frame 15 - uploadFrame 10 = 5 < 6 -> protected.
            assertFalse(arena.isGpuOccluded(primarySlot, 15L));

            // Poll at frame 16 -> frame 13 was hiZMode == 0 -> feedback disabled.
            assertEquals(0, controller.pollCompletedReadback(16L, slot -> bitsetForSlots(), arena));
            assertFalse(controller.isFeedbackActive());
            assertFalse(arena.isGpuOccluded(primarySlot, 25L));

            // Poll at frame 17 -> frame 14 was fast turn -> feedback disabled.
            assertEquals(0, controller.pollCompletedReadback(17L, slot -> bitsetForSlots(), arena));
            assertFalse(controller.isFeedbackActive());

            // Recycled-slot safety: evict section, drain after N+3, re-upload at frame 30 on same
            // slot,
            // then deliver a stale readback bit from frame 28 (< uploadFrame 30) -> MUST be
            // ignored!
            assertTrue(arena.evictSection(new VmaRegionArena.SectionKey(0, 0, 0)));
            arena.drainDeferredFrees(30L);
            VmaRegionArena.ResidentSection recycled =
                    arena.uploadSection(upload(1, 0, 0, 0, 32, 0, 30L));
            assertNotNull(recycled);
            int recycledSlot = recycled.sectionSlot();
            assertEquals(30, arena.lastGpuVisibleFrameAt(recycledSlot));
            arena.markGpuSectionVisible(recycledSlot, 28L);
            assertEquals(
                    30,
                    arena.lastGpuVisibleFrameAt(recycledSlot),
                    "Delayed readback bit from before slot upload frame must be ignored");
            // Newly uploaded recycled slot is protected during warmup grace (30..35).
            arena.setGpuVisibilityFeedbackActive(true);
            assertFalse(arena.isGpuOccluded(recycledSlot, 35L));
        }
    }

    @Test
    void evictionPrioritizesOutOfFrustumThenGpuOccludedThenVisibleLod1AndNeverEvictsVisibleLod0() {
        // 8 section slots so 7 sections = 87.5% >= 85% triggers admission pause.
        VmaBufferFactory.ArenaCapacityConfig cfg =
                new VmaBufferFactory.ArenaCapacityConfig(4_096, 1_024, 8, 8, 8);
        try (VmaRegionArena arena = new VmaRegionArena(new NoOpBackend(), cfg)) {
            // Upload 7 sections at frame 10:
            // (1) Out-of-frustum LOD 1 at x = -10
            // (2) In-frustum GPU-occluded LOD 1 at x = 10
            // (3) In-frustum GPU-occluded LOD 0 at x = 6 (dist > 2)
            // (4) In-frustum VISIBLE LOD 1 at x = 8
            // (5..7) In-frustum VISIBLE LOD 0 at x = 1, 2, 3
            VmaRegionArena.ResidentSection oofLod1 =
                    arena.uploadSection(upload(-10, 0, 0, 1, 32, 0, 10L));
            VmaRegionArena.ResidentSection occLod1 =
                    arena.uploadSection(upload(10, 0, 0, 1, 32, 0, 10L));
            VmaRegionArena.ResidentSection occLod0 =
                    arena.uploadSection(upload(6, 0, 0, 0, 32, 0, 10L));
            VmaRegionArena.ResidentSection visLod1 =
                    arena.uploadSection(upload(8, 0, 0, 1, 32, 0, 10L));
            VmaRegionArena.ResidentSection visLod0A =
                    arena.uploadSection(upload(1, 0, 0, 0, 32, 0, 10L));
            VmaRegionArena.ResidentSection visLod0B =
                    arena.uploadSection(upload(2, 0, 0, 0, 32, 0, 10L));
            VmaRegionArena.ResidentSection visLod0C =
                    arena.uploadSection(upload(3, 0, 0, 0, 32, 0, 10L));
            assertTrue(arena.isAdmissionPaused());

            // Simulate valid async readback at frame 30 (for GPU frame 27) where ONLY visLod1 and
            // visLod0A..C are visible!
            GpuVisibilityFeedbackController controller = new GpuVisibilityFeedbackController();
            controller.recordFrameSubmission(27L, 1, 0.0, true);
            controller.pollCompletedReadback(
                    30L,
                    slot ->
                            bitsetForSlots(
                                    visLod1.sectionSlot(),
                                    visLod0A.sectionSlot(),
                                    visLod0B.sectionSlot(),
                                    visLod0C.sectionSlot()),
                    arena);
            assertTrue(controller.isFeedbackActive());
            assertTrue(arena.isGpuOccluded(occLod1.sectionSlot(), 30L));
            assertTrue(arena.isGpuOccluded(occLod0.sectionSlot(), 30L));
            assertFalse(arena.isGpuOccluded(visLod1.sectionSlot(), 30L));
            assertFalse(arena.isGpuOccluded(visLod0A.sectionSlot(), 30L));

            // Evict 1 victim at a time (in-frustum iff sx >= 0) to verify exact priority order:
            // Step 1: Out-of-Frustum LOD 1 evicted FIRST.
            int e1 =
                    arena.evictPressureVictims(
                            30L, 1, (sx, sy, sz) -> sx >= 0, (sx, sy, sz) -> Math.abs(sx));
            assertEquals(1, e1);
            assertFalse(
                    arena.containsSection(-10, 0, 0),
                    "Out-of-frustum section must be evicted first");
            assertTrue(arena.containsSection(10, 0, 0));

            // Step 2: Re-trigger pressure via N+3 pending drain check -> force next eviction (slot
            // still paused at 6/8? wait:
            // drain pending frees after N+3 won't unpause if we add 1 visible LOD 0 back, OR
            // request maxVictimSections=3 in one call).
            // Let's upload 1 more visible LOD 0 at x=4 at frame 30 so pool is paused at 7/8 again,
            // then evict 3 victims at frame 38!
            arena.drainDeferredFrees(34L);
            VmaRegionArena.ResidentSection visLod0D =
                    arena.uploadSection(upload(4, 0, 0, 0, 32, 0, 34L));
            assertNotNull(visLod0D);
            assertTrue(arena.isAdmissionPaused());

            controller.recordFrameSubmission(39L, 1, 0.0, true);
            controller.pollCompletedReadback(
                    42L,
                    slot ->
                            bitsetForSlots(
                                    visLod1.sectionSlot(),
                                    visLod0A.sectionSlot(),
                                    visLod0B.sectionSlot(),
                                    visLod0C.sectionSlot(),
                                    visLod0D.sectionSlot()),
                    arena);

            // Evict 1 victim -> MUST pick In-Frustum GPU-Occluded LOD 1 (x=10) BEFORE visible LOD 1
            // (x=8) or visible LOD 0!
            int e2 =
                    arena.evictPressureVictims(
                            42L, 1, (sx, sy, sz) -> sx >= 0, (sx, sy, sz) -> Math.abs(sx));
            assertEquals(1, e2);
            assertFalse(
                    arena.containsSection(10, 0, 0),
                    "In-frustum GPU-occluded LOD 1 must be evicted before visible LOD 1");
            assertTrue(
                    arena.containsSection(8, 0, 0),
                    "Visible LOD 1 must survive ahead of GPU-occluded LOD 1");

            // Drain, re-push to 7/8 with one more visible LOD 0, then verify GPU-occluded LOD 0
            // (x=6) is evicted before visible LOD 1 (x=8)!
            arena.drainDeferredFrees(46L);
            VmaRegionArena.ResidentSection visLod0E =
                    arena.uploadSection(upload(5, 0, 0, 0, 32, 0, 46L));
            assertNotNull(visLod0E);
            assertTrue(arena.isAdmissionPaused());

            controller.recordFrameSubmission(51L, 1, 0.0, true);
            controller.pollCompletedReadback(
                    54L,
                    slot ->
                            bitsetForSlots(
                                    visLod1.sectionSlot(),
                                    visLod0A.sectionSlot(),
                                    visLod0B.sectionSlot(),
                                    visLod0C.sectionSlot(),
                                    visLod0D.sectionSlot(),
                                    visLod0E.sectionSlot()),
                    arena);

            int e3 =
                    arena.evictPressureVictims(
                            54L, 1, (sx, sy, sz) -> sx >= 0, (sx, sy, sz) -> Math.abs(sx));
            assertEquals(1, e3);
            assertFalse(
                    arena.containsSection(6, 0, 0),
                    "In-frustum GPU-occluded LOD 0 must be evicted before visible LOD 1");
            assertTrue(arena.containsSection(8, 0, 0), "Visible LOD 1 must still be resident");
            // All visible in-frustum LOD 0 sections MUST remain 100% resident!
            assertTrue(arena.containsSection(1, 0, 0));
            assertTrue(arena.containsSection(2, 0, 0));
            assertTrue(arena.containsSection(3, 0, 0));
            assertTrue(arena.containsSection(4, 0, 0));
            assertTrue(arena.containsSection(5, 0, 0));
        }
    }
}
