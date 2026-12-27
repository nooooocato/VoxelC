package dev.voxelc.core.arena;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.arena.VmaRegionArena.SectionKey;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Phase 2 M2.1 red-lock contract tests for backward-flight {@code L0_LIVE} eviction in {@link
 * VmaRegionArena} / {@link ArenaResidentTracker}.
 *
 * <p>Reproduces {@code 75 m/s} backward flight ({@code ~7.5 m/step}, strictly below teleport
 * threshold, with the camera looking back at vacated chunks so {@code inFrustum == true} and {@code
 * !isTeleport}) moving vacated {@code L0_LIVE} sections well past {@code effectiveLiveRd + 2}
 * ({@code cheb = RD + 4 .. RD + 12}). Asserts timely eviction instead of {@link
 * VmaRegionArena#HOT_SECTION_PROTECTION_FRAMES} ({@code 180L}) frame pinning, while preserving
 * inside-RD sections, legitimate unbaked-handoff retention, and macro LOD 1 horizon nodes.
 */
final class ArenaBackwardFlightEvictionContractTest {

    private static final int EFFECTIVE_LIVE_RD = 12;
    private static final int MAX_LOD0_DIST = EFFECTIVE_LIVE_RD + 2;
    private static final int RETENTION_DIST = 128;

    private static void uploadLod0(VmaRegionArena arena, SectionKey key, long frameIndex) {
        arena.uploadSection(
                SectionUploadPayload.builder(
                                key,
                                frameIndex,
                                _ -> true,
                                k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())))
                        .voxelQuads(ByteBuffer.allocate(0), 0)
                        .generalQuads(ByteBuffer.allocate(0), 0)
                        .build());
    }

    private static void uploadLod1(VmaRegionArena arena, SectionKey key, long frameIndex) {
        arena.uploadSection(
                SectionUploadPayload.builder(
                                key,
                                frameIndex,
                                _ -> true,
                                k -> Math.max(Math.abs(k.sx()), Math.abs(k.sz())))
                        .residencyTier(ResidencyTier.L1_2M)
                        .lodLevel(1)
                        .voxelQuads(ByteBuffer.allocate(0), 0)
                        .generalQuads(ByteBuffer.allocate(0), 0)
                        .build());
    }

    @Test
    void backwardFlightLookingBackEvictsVacatedFarLod0Without180FramePinning() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 64)) {
            // Seed vacated trail L0_LIVE sections at sz = -2, -4, -6, -10 (all non-retained).
            List<SectionKey> trailKeys =
                    List.of(
                            new SectionKey(0, 4, -2),
                            new SectionKey(0, 4, -4),
                            new SectionKey(0, 4, -6),
                            new SectionKey(0, 4, -10));
            for (SectionKey k : trailKeys) {
                uploadLod0(arena, k, 1L);
            }

            // Simulate 75 m/s backward flight along +Z (7.5 m per step < teleport threshold,
            // camera looking back toward -Z so inFrustum == true every frame).
            // Over 30 frames (< 180L HOT_SECTION_PROTECTION_FRAMES), camZ advances to +225 m
            // (camSecZ = +14), placing the trail at cheb = 16, 18, 20, 24 (RD + 4 .. RD + 12).
            double camZ = 0.0;
            int totalEvicted = 0;
            int[] touchScratch = new int[trailKeys.size()];
            for (long frame = 2L; frame <= 31L; frame++) {
                camZ += 7.5;
                int camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);

                // Emulate SectionResidencyCoordinator strided LRU touch for visible sections
                // (refreshing every 4 frames while still in frustum).
                if ((frame & 3L) == 0L) {
                    int nTouch = 0;
                    for (SectionKey k : trailKeys) {
                        var opt = arena.findSection(k);
                        if (opt.isPresent()) {
                            touchScratch[nTouch++] = opt.get().sectionSlot();
                        }
                    }
                    if (nTouch > 0) {
                        arena.touchSectionSlots(touchScratch, nTouch, frame);
                    }
                }

                totalEvicted +=
                        arena.evictLod0OutOfRetentionWithGraceByNode(
                                RETENTION_DIST,
                                RETENTION_DIST,
                                RETENTION_DIST,
                                MAX_LOD0_DIST,
                                frame,
                                VmaRegionArena.HOT_SECTION_PROTECTION_FRAMES,
                                _ -> true,
                                (sx, sy, sz) -> Math.max(Math.abs(sx), Math.abs(sz - camSecZ)));
            }

            assertEquals(
                    trailKeys.size(),
                    totalEvicted,
                    "All vacated non-retained L0_LIVE sections at cheb = RD+4..RD+12 must be"
                            + " evicted promptly during backward flight instead of waiting"
                            + " HOT_SECTION_PROTECTION_FRAMES (180 frames)");
            for (SectionKey k : trailKeys) {
                assertFalse(
                        arena.containsSection(k.sx(), k.sy(), k.sz()),
                        "Far vacated L0_LIVE section " + k + " must not remain pinned in VRAM");
            }
        }
    }

    @Test
    void backwardFlightEvictsInFrustumOutsideRdLod0CoveredByLod1Immediately() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 64)) {
            SectionKey vacated = new SectionKey(0, 4, 0);
            uploadLod0(arena, vacated, 10L);
            uploadLod1(arena, vacated, 10L);
            long coLocatedL1Key =
                    PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 4, 0), ResidencyTier.L1_2M);

            // Camera has moved back to camSecZ = 16 -> cheb = 16 = RD + 4 (well past maxLod0Dist =
            // 14), looking back so inFrustum == true, only 5 frames elapsed (< 180L).
            int camSecZ = EFFECTIVE_LIVE_RD + 4;
            int evicted =
                    arena.evictLod0OutOfRetentionWithGraceByNode(
                            RETENTION_DIST,
                            RETENTION_DIST,
                            RETENTION_DIST,
                            MAX_LOD0_DIST,
                            15L,
                            VmaRegionArena.HOT_SECTION_PROTECTION_FRAMES,
                            _ -> true,
                            (sx, sy, sz) -> Math.max(Math.abs(sx), Math.abs(sz - camSecZ)));

            assertEquals(
                    1,
                    evicted,
                    "Outside-RD L0_LIVE at cheb=RD+4 already covered by resident LOD 1 must evict"
                            + " promptly despite inFrustum=true");
            assertFalse(
                    arena.containsSection(0, 4, 0),
                    "Stale L0_LIVE slot must be evicted once LOD 1 covers the section");
            assertTrue(
                    arena.findNodeSlot(coLocatedL1Key) >= 0,
                    "Co-located L1_2M horizon node must remain resident");
        }
    }

    @Test
    void backwardFlightRetainsInsideRdAndLegitimateUnbakedHandoffLod0AndMacroHorizon() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VmaRegionArena arena = new VmaRegionArena(backend, 1024, 64)) {
            int camSecZ = 20;
            // Inside effectiveLiveRd (cheb = 6, cheb = 12) and at maxLod0Dist boundary (cheb = 14).
            SectionKey nearLive = new SectionKey(0, 4, camSecZ - 6);
            SectionKey edgeLive = new SectionKey(0, 4, camSecZ - EFFECTIVE_LIVE_RD);
            SectionKey boundaryLive = new SectionKey(0, 4, camSecZ - MAX_LOD0_DIST);
            // Legitimate unbaked-handoff retained column at cheb = RD + 5 (17), clamped by
            // SectionResidencyCoordinator's retainedChecker distance function to maxLod0Dist.
            SectionKey retainedHandoff = new SectionKey(0, 4, camSecZ - (EFFECTIVE_LIVE_RD + 5));
            // Macro LOD 1 horizon node far outside RD (cheb = 22).
            SectionKey farLod1 = new SectionKey(0, 4, camSecZ - 22);

            uploadLod0(arena, nearLive, 1L);
            uploadLod0(arena, edgeLive, 1L);
            uploadLod0(arena, boundaryLive, 1L);
            uploadLod0(arena, retainedHandoff, 1L);
            uploadLod1(arena, farLod1, 1L);
            long farLod1Key =
                    PackedNodeKey.withTier(
                            PackedNodeKey.packLod0(farLod1.sx(), farLod1.sy(), farLod1.sz()),
                            ResidencyTier.L1_2M);

            int evicted = 0;
            for (long frame = 2L; frame <= 31L; frame++) {
                evicted +=
                        arena.evictLod0OutOfRetentionWithGraceByNode(
                                RETENTION_DIST,
                                RETENTION_DIST,
                                RETENTION_DIST,
                                MAX_LOD0_DIST,
                                frame,
                                VmaRegionArena.HOT_SECTION_PROTECTION_FRAMES,
                                _ -> true,
                                (sx, sy, sz) -> {
                                    int rawCheb = Math.max(Math.abs(sx), Math.abs(sz - camSecZ));
                                    if (sx == retainedHandoff.sx() && sz == retainedHandoff.sz()) {
                                        return MAX_LOD0_DIST;
                                    }
                                    return rawCheb;
                                });
            }

            assertEquals(
                    0,
                    evicted,
                    "Inside-RD, boundary, legitimate retained unbaked-handoff L0_LIVE, and macro"
                            + " LOD 1 must never be prematurely evicted");
            assertTrue(arena.containsSection(nearLive.sx(), nearLive.sy(), nearLive.sz()));
            assertTrue(arena.containsSection(edgeLive.sx(), edgeLive.sy(), edgeLive.sz()));
            assertTrue(
                    arena.containsSection(boundaryLive.sx(), boundaryLive.sy(), boundaryLive.sz()));
            assertTrue(
                    arena.containsSection(
                            retainedHandoff.sx(), retainedHandoff.sy(), retainedHandoff.sz()));
            assertTrue(arena.findNodeSlot(farLod1Key) >= 0);
        }
    }
}
