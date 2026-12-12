package dev.voxelc.core.arena;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L0/L2 governance tests for Track {@code U3} {@code FR-2b.3} {@link VmaRegionArena} strip-before-evict:
 * <ul>
 *   <li>Global {@code LOD 1..2} quota {@code min(1.50M, 0.70 * freeAboveLod0)}.</li>
 *   <li>{@code GENERAL_QUADS >= 72%} in-place Stream-1-only strip across {@code LOD >= 1} in exact 5-tier order
 *       ({@code Out-of-Frustum LOD2 -> Out-of-Frustum LOD1 -> GPU-Occluded -> In-Frustum LOD2 -> In-Frustum LOD1})
 *       strictly BEFORE Tier 2–3 ({@code out-of-frustum LOD 0}) eviction.</li>
 *   <li>Stream-0 terrain is NEVER rejected or evicted due to {@code GENERAL_QUADS} pressure ({@code >= 78%} admits
 *       Stream-0-only; {@code <= 62%} re-enables lazy re-hydration).</li>
 * </ul>
 */
final class StripBeforeEvictGovernanceTest {

    private static SectionUploadPayload makePayload(
            int sx, int sy, int sz, int lod, int voxelQuads, int generalQuads, long frame, boolean inFrustum) {
        ByteBuffer vBuf = ByteBuffer.allocate(voxelQuads * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer gBuf = generalQuads > 0
                ? ByteBuffer.allocate(generalQuads * GeneralQuadLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN)
                : null;
        return new SectionUploadPayload(
                new VmaRegionArena.SectionKey(sx, sy, sz),
                vBuf, voxelQuads,
                gBuf, generalQuads,
                null, null,
                false,
                frame,
                _ -> inFrustum,
                k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())),
                dev.voxelc.core.visibility.SectionVisibilityBuilder.ALL_VISIBLE,
                SectionMetaLayout.Stream1Bounds.EMPTY,
                SectionMetaLayout.Stream0LayoutHints.EMPTY,
                lod,
                0);
    }

    @Test
    void stripsLod12Stream1InExactFiveTierOrderBeforeTouchingLod0AndNeverBlocksStream0() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // Compact arena: 1,000 general quad capacity so utilization thresholds (62%, 72%, 78%) trigger deterministically.
        VmaBufferFactory.ArenaCapacityConfig cfg = new VmaBufferFactory.ArenaCapacityConfig(
                10_000, 1_000, 256, 256, 256);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cfg)) {
            arena.setGpuVisibilityFeedbackActive(true);

            // 1. Upload 1 out-of-frustum LOD 0 section (400 general quads -> 40% used; freeAboveLod0 = 600 -> quota = 420).
            VmaRegionArena.ResidentSection lod0Out = arena.uploadSection(
                    makePayload(20, 4, 0, 0, 100, 400, 1L, false));
            assertNotNull(lod0Out);
            assertEquals(420, arena.globalLod12GeneralQuota(),
                    "Global LOD 1..2 quota must equal floor(0.70 * (1000 - 400)) = 420");

            // 2. Upload 5 LOD 1..2 sections representing all 5 strip priority tiers (each 70 general quads = 350 total -> 75% util >= 72%):
            //   Tier 1: Out-of-Frustum LOD 2 at sx=40
            //   Tier 2: Out-of-Frustum LOD 1 at sx=30
            //   Tier 3: In-Frustum GPU-Occluded LOD 1 at sx=10
            //   Tier 4: In-Frustum Visible LOD 2 at sx=12
            //   Tier 5: In-Frustum Visible LOD 1 at sx=8
            VmaRegionArena.ResidentSection t1OutLod2 = arena.uploadSection(makePayload(40, 4, 0, 2, 50, 70, 2L, false));
            VmaRegionArena.ResidentSection t2OutLod1 = arena.uploadSection(makePayload(30, 4, 0, 1, 50, 70, 2L, false));
            VmaRegionArena.ResidentSection t3OccLod1 = arena.uploadSection(makePayload(10, 4, 0, 1, 50, 70, 2L, true));
            VmaRegionArena.ResidentSection t4VisLod2 = arena.uploadSection(makePayload(12, 4, 0, 2, 50, 70, 2L, true));
            VmaRegionArena.ResidentSection t5VisLod1 = arena.uploadSection(makePayload(8, 4, 0, 1, 50, 70, 2L, true));
            assertNotNull(t1OutLod2);
            assertNotNull(t2OutLod1);
            assertNotNull(t3OccLod1);
            assertNotNull(t4VisLod2);
            assertNotNull(t5VisLod1);

            // Advance past warmup grace (frame 20): mark t4VisLod2 and t5VisLod1 visible on GPU, leave t3OccLod1 unseen (GPU-occluded!).
            arena.drainDeferredFrees(20L);
            arena.markGpuSectionVisible(t4VisLod2.sectionSlot(), 20L);
            arena.markGpuSectionVisible(t5VisLod1.sectionSlot(), 20L);

            VmaRegionArena.SectionCoordPredicate frustumFn = (sx, sy, sz) -> sx <= 15;
            VmaRegionArena.SectionCoordToInt distFn = (sx, sy, sz) -> Math.abs(sx);

            // Strip 1 section at a time and verify exact 5-tier priority order, keeping Stream-0 100% resident!
            assertEquals(1, arena.stripLodGeneralQuadsInPlace(1, true, null, null, 0, frustumFn, distFn));
            assertEquals(0, arena.findSection(t1OutLod2.key()).orElseThrow().generalQuadCount(),
                    "Tier 1 (Out-of-Frustum LOD 2) must strip first");
            assertEquals(50, arena.findSection(t1OutLod2.key()).orElseThrow().voxelQuadCount(),
                    "Stripped LOD 2 section must retain Stream-0 terrain intact");

            assertEquals(1, arena.stripLodGeneralQuadsInPlace(1, true, null, null, 0, frustumFn, distFn));
            assertEquals(0, arena.findSection(t2OutLod1.key()).orElseThrow().generalQuadCount(),
                    "Tier 2 (Out-of-Frustum LOD 1) must strip second");

            assertEquals(1, arena.stripLodGeneralQuadsInPlace(1, true, null, null, 0, frustumFn, distFn));
            assertEquals(0, arena.findSection(t3OccLod1.key()).orElseThrow().generalQuadCount(),
                    "Tier 3 (In-Frustum GPU-Occluded LOD >= 1) must strip third");

            assertEquals(1, arena.stripLodGeneralQuadsInPlace(1, true, null, null, 0, frustumFn, distFn));
            assertEquals(0, arena.findSection(t4VisLod2.key()).orElseThrow().generalQuadCount(),
                    "Tier 4 (In-Frustum Visible LOD 2) must strip fourth");

            assertEquals(1, arena.stripLodGeneralQuadsInPlace(1, true, null, null, 0, frustumFn, distFn));
            assertEquals(0, arena.findSection(t5VisLod1.key()).orElseThrow().generalQuadCount(),
                    "Tier 5 (In-Frustum Visible LOD 1) must strip fifth");

            // LOD 0 section MUST remain completely untouched (0 LOD 0 cannibalization)!
            assertEquals(400, arena.findSection(lod0Out.key()).orElseThrow().generalQuadCount(),
                    "LOD 0 section must NEVER be touched by LOD >= 1 strip-before-evict");
            assertEquals(0L, arena.lod0PressureEvictionCount());

            // Hot/in-frustum stripped slabs must remain COW-deferred in N+3 ring until frame 23 (zero GPU data race)!
            assertTrue(arena.deferredFreePendingCount() >= 3,
                    "Hot/in-frustum stripped LOD 1..2 slabs must retire via N+3 deferredFreeRing instead of immediate free");
            arena.drainDeferredFrees(23L);
            assertEquals(0, arena.deferredFreePendingCount(),
                    "N+3 fence expiration must reclaim all stripped general-quad slabs cleanly");

            // Now GENERAL_QUADS utilization is 40% (<= 62%): lazy re-hydration MUST be eligible and report all 5 stripped slots!
            assertTrue(arena.isStream1RehydrateEligible(), "At 40% (<= 62%) lazy re-hydration must be enabled");
            int[] rehydrate = new int[16];
            assertEquals(5, arena.collectRehydratableStrippedSlots(rehydrate),
                    "All 5 stripped LOD 1..2 slots must be reported for lazy re-hydration at <= 62%");

            // Now push GENERAL_QUADS to 80% (>= 78%) using LOD 0 sections, then upload a new LOD 1 terrain+proxy section:
            // It MUST NOT be rejected — it must admit Stream-0-only (0 sky moats)!
            VmaRegionArena.ResidentSection lod0Fill = arena.uploadSection(
                    makePayload(2, 4, 0, 0, 100, 400, 21L, true));
            assertNotNull(lod0Fill);
            assertFalse(arena.isStream1RehydrateEligible());
            VmaRegionArena.ResidentSection stream0OnlyLod1 = arena.uploadSection(
                    makePayload(14, 4, 0, 1, 80, 120, 22L, true));
            assertNotNull(stream0OnlyLod1,
                    "At >= 78% GENERAL_QUADS utilization, incoming LOD 1 section must admit Stream-0-only instead of failing");
            assertEquals(80, stream0OnlyLod1.voxelQuadCount(), "Stream-0 terrain quads must be preserved");
            assertEquals(0, stream0OnlyLod1.generalQuadCount(), "Incoming Stream-1 quads must be shed at >= 78%");
            assertTrue(arena.stream0OnlyAdmissionCount() >= 1L);
        }
    }
}
