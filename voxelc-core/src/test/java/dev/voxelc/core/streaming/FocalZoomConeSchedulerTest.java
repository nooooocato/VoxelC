package dev.voxelc.core.streaming;

import dev.voxelc.core.arena.ArenaPoolBackend;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaBufferFactory;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.PackedNodeKey;
import dev.voxelc.core.layout.QuadData;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L0 tests for {@link FocalZoomConeScheduler} ({@code Track U3 FR-3}):
 * verifies {@code px/cell <= 3.5} Stage-1 ({@code LOD 2}) and Stage-2 ({@code LOD 1} crosshair)
 * promotion, strict front-to-back ordering (CE-3 barrier), {@code <= 4,096} extra GPU slot cap,
 * coarse parent retention until atomic {@code commitNodeSwap}, and graceful disk ceiling.
 */
class FocalZoomConeSchedulerTest {

    private static final class NoOpBackend implements ArenaPoolBackend {
        @Override public void allocatePool(ArenaPoolId pool, long byteSize, int usageFlags) { }
        @Override public void writePool(ArenaPoolId pool, long dstByteOffset, ByteBuffer src) { }
        @Override public void destroyAll() { }
    }

    private static SectionUploadPayload dummyPayload(long nodeKey, int lod, int quadCount, long frameIndex) {
        int sx = PackedNodeKey.originSectionX(nodeKey);
        int sy = PackedNodeKey.originSectionY(nodeKey);
        int sz = PackedNodeKey.originSectionZ(nodeKey);
        return SectionUploadPayload.builder(
                        new VmaRegionArena.SectionKey(sx, sy, sz), frameIndex, _ -> true, k -> Math.abs(k.sz()))
                .nodeShift(PackedNodeKey.nodeShift(nodeKey))
                .lodLevel(lod)
                .voxelQuads(ByteBuffer.allocate(quadCount * QuadData.BYTE_SIZE), quadCount)
                .build();
    }

    @Test
    void twoStageZoomPromotesFrontToBackAndRespectsCe3Barrier() {
        FocalZoomConeScheduler scheduler = new FocalZoomConeScheduler();
        // 10x Spyglass zoom at 1440p: absProjM11 = 14.28148 -> focalPx = 10,282.66 px
        scheduler.updateZoomView(
                0.0, 64.0, 0.0,
                0.0f, 0.0f, -1.0f,
                null,
                1440, 14.28148f, 10.0f, 192.0);
        assertTrue(scheduler.isZoomActive());

        // Far LOD 4 tile at z = -1536..-1280, nearer LOD 4 tile at z = -768..-512,
        // plus an already-LOD-2 crosshair tile behind the nearer LOD 4 tile (at z = -1024..-960).
        long farLod4 = PackedNodeKey.pack(4, 0, -6, 0);     // originSecZ = -96 -> z = -1536..-1280
        long nearLod4 = PackedNodeKey.pack(4, 0, -3, 0);    // originSecZ = -48 -> z = -768..-512
        long behindLod2 = PackedNodeKey.pack(2, 0, -16, 1); // originSecZ = -64 -> z = -1024..-960 (behind nearLod4!)
        long frontLod2 = PackedNodeKey.pack(2, 0, -8, 1);   // originSecZ = -32 -> z = -512..-448 (in front of nearLod4!)

        List<FocalZoomConeScheduler.CoarseTileEnvelope> tiles = List.of(
                new FocalZoomConeScheduler.CoarseTileEnvelope(farLod4, 4, 60, 100),
                new FocalZoomConeScheduler.CoarseTileEnvelope(nearLod4, 4, 60, 100),
                new FocalZoomConeScheduler.CoarseTileEnvelope(behindLod2, 2, 60, 100),
                new FocalZoomConeScheduler.CoarseTileEnvelope(frontLod2, 2, 60, 100)
        );

        List<FocalZoomConeScheduler.ZoomRefinementPlan> plans = scheduler.planRefinements(
                tiles, (pk, desired) -> desired, 4, 4);

        // Expect Stage-1 plans strictly front-to-back (nearLod4 before farLod4).
        List<FocalZoomConeScheduler.ZoomRefinementPlan> stage1 = plans.stream()
                .filter(p -> p.stage() == 1).toList();
        assertEquals(2, stage1.size());
        assertEquals(nearLod4, stage1.get(0).parentNodeKey());
        assertEquals(farLod4, stage1.get(1).parentNodeKey());
        assertEquals(2, stage1.get(0).targetLod());
        assertTrue(stage1.get(0).distanceMeters() < stage1.get(1).distanceMeters());

        // Stage-2 crosshair: frontLod2 is closer than nearLod4 so it promotes to LOD 1,
        // while behindLod2 is behind unpromoted nearLod4 and MUST be blocked by the CE-3 barrier!
        List<FocalZoomConeScheduler.ZoomRefinementPlan> stage2 = plans.stream()
                .filter(p -> p.stage() == 2).toList();
        assertEquals(1, stage2.size());
        assertEquals(frontLod2, stage2.get(0).parentNodeKey());
        assertEquals(1, stage2.get(0).targetLod());
        // Y-envelope [60..100] spans only 2 of the 4 vertical LOD-1 slices (y=[64..95] and [96..127] plus [32..63]=3 slices -> <= 64*3 or 4*3).
        assertTrue(stage2.get(0).childNodeKeys().length > 0 && stage2.get(0).childNodeKeys().length <= 8);
    }

    @Test
    void hardCapsExtraZoomSlotsAt4096AndEnforcesGracefulDiskCeiling() {
        FocalZoomConeScheduler scheduler = new FocalZoomConeScheduler();
        scheduler.updateZoomView(
                0.0, 64.0, 0.0,
                0.0f, 0.0f, -1.0f,
                null,
                1440, 14.28148f, 10.0f, 192.0);

        // 400 LOD-4 tiles within 8.2 km (20x20 grid along -Z), each spanning 1 vertical LOD-2 slice
        // = 16 children (+15 extra slots each = 6,000 > 4,096 hard cap).
        List<FocalZoomConeScheduler.CoarseTileEnvelope> tiles = new ArrayList<>();
        for (int iz = 2; iz < 22; iz++) {
            for (int ix = -10; ix < 10; ix++) {
                long pk = PackedNodeKey.pack(4, ix, -iz, 0);
                tiles.add(new FocalZoomConeScheduler.CoarseTileEnvelope(pk, 4, 64, 120));
            }
        }

        List<FocalZoomConeScheduler.ZoomRefinementPlan> plans = scheduler.planRefinements(
                tiles, (pk, desired) -> desired, 400, 0);
        int totalExtra = plans.stream().mapToInt(FocalZoomConeScheduler.ZoomRefinementPlan::extraSlotsRequired).sum();
        assertTrue(totalExtra <= FocalZoomConeScheduler.MAX_EXTRA_ZOOM_SLOTS,
                "Planned extra zoom slots must stay <= 4,096, got " + totalExtra);
        assertTrue(totalExtra > 4_000, "Should utilize available zoom budget up to <= 4,096 cap");

        // Graceful disk ceiling: when disk only has LOD 3 available for a tile, plan clamps to LOD 3 with 0 stalls.
        long singleLod4 = PackedNodeKey.pack(4, 0, -3, 0);
        List<FocalZoomConeScheduler.ZoomRefinementPlan> clamped = scheduler.planRefinements(
                List.of(new FocalZoomConeScheduler.CoarseTileEnvelope(singleLod4, 4, 64, 120)),
                (pk, desired) -> 3,
                4, 4);
        assertEquals(1, clamped.size());
        assertEquals(3, clamped.get(0).targetLod());

        // When disk lacks any finer tier (only LOD 4 available), plan returns empty cleanly.
        List<FocalZoomConeScheduler.ZoomRefinementPlan> noFiner = scheduler.planRefinements(
                List.of(new FocalZoomConeScheduler.CoarseTileEnvelope(singleLod4, 4, 64, 120)),
                (pk, desired) -> 4,
                4, 4);
        assertTrue(noFiner.isEmpty());
    }

    @Test
    void coarseParentRemainsResidentUntilChildrenCommitAtomicallyViaCommitNodeSwap() {
        VmaBufferFactory.ArenaCapacityConfig cfg = new VmaBufferFactory.ArenaCapacityConfig(
                1024, 512, 32, 32, 32);
        try (VmaRegionArena arena = new VmaRegionArena(new NoOpBackend(), cfg)) {
            long parentKey = PackedNodeKey.pack(2, 0, -8, 1); // LOD 2 64m node
            assertTrue(arena.uploadSection(dummyPayload(parentKey, 2, 16, 1L)) != null);
            assertTrue(arena.findNodeSlot(parentKey) >= 0);

            FocalZoomConeScheduler scheduler = new FocalZoomConeScheduler();
            scheduler.updateZoomView(
                    0.0, 64.0, 0.0,
                    0.0f, 0.0f, -1.0f,
                    null,
                    1440, 14.28148f, 10.0f, 192.0);
            List<FocalZoomConeScheduler.ZoomRefinementPlan> plans = scheduler.planRefinements(
                    List.of(new FocalZoomConeScheduler.CoarseTileEnvelope(parentKey, 2, 64, 90)),
                    (pk, desired) -> desired,
                    4, 4);
            assertEquals(1, plans.size());
            FocalZoomConeScheduler.ZoomRefinementPlan plan = plans.get(0);
            assertEquals(4, plan.childNodeKeys().length); // 2x2x1 LOD-1 children in [64..90]

            // 1. Simulate failed capacity swap (1 child asks for 2048 quads > 1024 pool): parent MUST stay resident!
            SectionUploadPayload[] failingChildren = new SectionUploadPayload[plan.childNodeKeys().length];
            for (int i = 0; i < failingChildren.length; i++) {
                failingChildren[i] = dummyPayload(plan.childNodeKeys()[i], 1, i == 3 ? 2048 : 8, 2L);
            }
            VmaRegionArena.SwapResult failed = scheduler.commitRefinementSwap(arena, plan, failingChildren, 2L);
            assertEquals(VmaRegionArena.SwapStatus.FAILED_CAPACITY, failed.status());
            assertTrue(arena.findNodeSlot(parentKey) >= 0,
                    "Coarse parent must remain resident on GPU when child swap fails (0 zoom holes)");
            assertEquals(0, scheduler.activeExtraZoomSlots());

            // 2. Valid swap commits all 4 LOD-1 children atomically and retires coarse parent.
            SectionUploadPayload[] validChildren = new SectionUploadPayload[plan.childNodeKeys().length];
            for (int i = 0; i < validChildren.length; i++) {
                validChildren[i] = dummyPayload(plan.childNodeKeys()[i], 1, 8, 3L);
            }
            VmaRegionArena.SwapResult ok = scheduler.commitRefinementSwap(arena, plan, validChildren, 3L);
            assertEquals(VmaRegionArena.SwapStatus.COMMITTED, ok.status());
            assertEquals(-1, arena.findNodeSlot(parentKey));
            for (long childKey : plan.childNodeKeys()) {
                assertTrue(arena.findNodeSlot(childKey) >= 0);
            }
            assertEquals(3, scheduler.activeExtraZoomSlots());

            // Exiting zoom resets extra-slot budget cleanly.
            scheduler.updateZoomView(0.0, 64.0, 0.0, 0.0f, 0.0f, -1.0f, null, 1440, 1.428148f, 1.0f, 192.0);
            assertFalse(scheduler.isZoomActive());
            assertEquals(0, scheduler.activeExtraZoomSlots());
        }
    }

    @Test
    void narrowTargetConeExcludesOffAxisTilesAndZoomAllowedFalseImmediatelyDisablesZoom() {
        FocalZoomConeScheduler scheduler = new FocalZoomConeScheduler();
        double narrowCos = FocalZoomConeScheduler.targetConeCosForProjM11(14.28148f, 16.0 / 9.0);
        assertTrue(narrowCos > 0.98 && narrowCos < 0.995, "16:9 10x Spyglass cone cos should be ~0.988, got " + narrowCos);

        scheduler.updateZoomView(
                0.0, 64.0, 0.0,
                0.0f, 0.0f, -1.0f,
                null,
                1440, 14.28148f, 10.0f, 192.0,
                true, narrowCos);
        assertTrue(scheduler.isZoomActive());

        // Directly ahead along -Z at z=-1024..-768: inside narrow Spyglass cone -> refines!
        int onAxisLod = scheduler.desiredZoomLodForTile(-128.0, -1024.0, 128.0, -768.0, 60, 100, 4);
        assertTrue(onAxisLod <= 2, "On-axis target tile must refine inside Spyglass cone, got LOD " + onAxisLod);

        // Off-axis 45-degree side tile (x=768..1024, z=-1024..-768): MUST stay at LOD 4 (no wide frustum leak!).
        int offAxisLod = scheduler.desiredZoomLodForTile(768.0, -1024.0, 1024.0, -768.0, 60, 100, 4);
        assertEquals(4, offAxisLod, "Off-axis tile outside narrow Spyglass cone must remain untouched at LOD 4");

        // Releasing Spyglass sets zoomAllowed=false even while transient FOV lerp gain is still 4.0x!
        scheduler.updateZoomView(
                0.0, 64.0, 0.0,
                0.0f, 0.0f, -1.0f,
                null,
                1440, 5.7126f, 4.0f, 192.0,
                false, narrowCos);
        assertFalse(scheduler.isZoomActive(), "zoomAllowed=false must disable zoom immediately during zoom-out lerp");
        assertEquals(4, scheduler.desiredZoomLodForTile(-128.0, -1024.0, 128.0, -768.0, 60, 100, 4));
    }
}
