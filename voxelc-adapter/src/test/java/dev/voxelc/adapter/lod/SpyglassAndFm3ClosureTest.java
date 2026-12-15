package dev.voxelc.adapter.lod;

import dev.voxelc.core.streaming.*;

import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaBufferFactory;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.lod.QuadtreeCutSetSolver;
import dev.voxelc.lod.QuadtreeTileNode;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TDD contract tests for Track U3.1 Task 5.3 core closure:
 * <ul>
 *   <li>Aspect-aware full-lens {@code 7.25 deg} Spyglass cosine ({@code 1.02x} margin on 16:9 &amp; 21:9);</li>
 *   <li>{@code zoomDriven} and {@code <= r2} exemption from {@code restrictToLiveLod0Only};</li>
 *   <li>Spyglass {@code 62-72%} rehydration borrow with {@code pinnedNodeKeys} protection.</li>
 * </ul>
 */
final class SpyglassAndFm3ClosureTest {

    private static SectionUploadPayload makeGeneralPayload(
            int sx, int sy, int sz, int lod, int generalCount, boolean inFrustum, long frame) {
        ByteBuffer vBuf = ByteBuffer.allocate(QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        vBuf.putInt(QuadData.packWord0Raw(0, 0, 0, 1, 1, QuadDirection.UP.dir(), 0xF0, false));
        vBuf.putInt(1);
        vBuf.flip();
        ByteBuffer gBuf = ByteBuffer.allocate(Math.max(1, generalCount) * GeneralQuadLayout.BYTE_SIZE)
                .order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < generalCount; i++) {
            GeneralQuadLayout.GeneralQuad q = new GeneralQuadLayout.GeneralQuad(
                    i + 1.0f, 4.0f, 4.0f, GeneralQuadLayout.LAYER_CUTOUT,
                    2.0f, 0f, 0f, 0xFFFFFFFF,
                    0f, 2.0f, 0f, 0xF0,
                    0f, 0f, 1f, 0f, 0f, 1f,
                    0, 0);
            GeneralQuadLayout.writeTo(q, gBuf, i * GeneralQuadLayout.BYTE_SIZE);
        }
        gBuf.limit(generalCount * GeneralQuadLayout.BYTE_SIZE);
        return SectionUploadPayload.builder(
                        new VmaRegionArena.SectionKey(sx, sy, sz),
                        frame,
                        _ -> inFrustum,
                        k -> inFrustum ? 20 : 120)
                .lodLevel(lod)
                .nodeShift(0)
                .voxelQuads(vBuf, 1)
                .generalQuads(gBuf, generalCount)
                .p0GeneralQuadCount(0)
                .visibilityMask(SectionVisibilityBuilder.ALL_VISIBLE)
                .build();
    }

    @Test
    void crosshairConeCosScalesByAspectAndCoversFull725DegLens() {
        double cos16x9 = FocalZoomConeScheduler.crosshairConeCosForProjM11(14.28148f, 16.0 / 9.0);
        double cos21x9 = FocalZoomConeScheduler.crosshairConeCosForProjM11(14.28148f, 21.0 / 9.0);
        assertEquals(0.9920, cos16x9, 0.0005,
                "16:9 10x Spyglass horizontal cone at 1.02x margin should match 7.25 deg (cos ~0.9920)");
        assertTrue(cos21x9 < cos16x9 && cos21x9 < 0.990,
                "21:9 Spyglass cone must auto-widen relative to 16:9, got " + cos21x9);

        FocalZoomConeScheduler scheduler = new FocalZoomConeScheduler();
        double stage1Cos16x9 = FocalZoomConeScheduler.targetConeCosForProjM11(14.28148f, 16.0 / 9.0);
        scheduler.updateZoomView(
                0.0, 64.0, 0.0,
                0.0f, 0.0f, -1.0f,
                null,
                1440, 14.28148f, 10.0f, 192.0,
                true, true, stage1Cos16x9, cos16x9);

        // Tile centered at 6.5 deg off-axis (cos = 0.99357): was EXCLUDED by old 0.9945, must hit Stage-2 & fine1m!
        double z = -1000.0;
        double offsetX = Math.tan(Math.toRadians(6.5)) * 1000.0; // ~113.9 m
        assertEquals(FocalZoomConeScheduler.STAGE2_TARGET_LOD,
                scheduler.desiredZoomLodForTile(offsetX - 8.0, z - 8.0, offsetX + 8.0, z + 8.0, 48, 80, 4),
                "6.5 deg edge tile inside 7.25 deg Spyglass lens must refine to Stage-2 LOD 1");
        assertFalse(scheduler.isTileInsideFine1mSpyglassCone(
                        offsetX - 8.0, z - 8.0, offsetX + 8.0, z + 8.0, 48, 80),
                "fine1m cone is bounded to <= 640 m");

        double nearZ = -500.0;
        double nearOffsetX = Math.tan(Math.toRadians(6.5)) * 500.0;
        assertTrue(scheduler.isTileInsideFine1mSpyglassCone(
                        nearOffsetX - 4.0, nearZ - 4.0, nearOffsetX + 4.0, nearZ + 4.0, 48, 80),
                "6.5 deg tile at 500 m must qualify for fine1m inside 7.25 deg full-lens cone");

        // When Stage-2 pan gate is closed (stage2Allowed = false), desiredZoomLod clamps to Stage-1 (LOD 2).
        scheduler.updateZoomView(
                0.0, 64.0, 0.0,
                0.0f, 0.0f, -1.0f,
                null,
                1440, 14.28148f, 10.0f, 192.0,
                true, false, stage1Cos16x9, cos16x9);
        assertEquals(FocalZoomConeScheduler.STAGE1_TARGET_LOD,
                scheduler.desiredZoomLodForTile(offsetX - 8.0, z - 8.0, offsetX + 8.0, z + 8.0, 48, 80, 4),
                "Closed Stage-2 pan gate must hold refinement at Stage-1 LOD 2");
    }

    @Test
    void collectRefineCandidatesExemptsZoomDrivenAndR2DuringLiveLod0Restriction() {
        FocalZoomConeScheduler zoom = new FocalZoomConeScheduler();
        double stage1Cos = FocalZoomConeScheduler.targetConeCosForProjM11(14.28148f, 16.0 / 9.0);
        double stage2Cos = FocalZoomConeScheduler.crosshairConeCosForProjM11(14.28148f, 16.0 / 9.0);
        zoom.updateZoomView(0.0, 64.0, 0.0, 0.0f, 0.0f, -1.0f, null,
                1440, 14.28148f, 10.0f, 128.0, true, true, stage1Cos, stage2Cos);

        // Far ahead LOD 4 root at z = -1536..-1280 (strictly beyond r3=1024 m -> radialDesired=4, -Z axis): zoomDriven!
        QuadtreeTileNode zoomRoot = new QuadtreeTileNode(0, -6, 4, 0, -6);
        zoomRoot.minWorldY = 0;
        zoomRoot.maxWorldY = 128;
        zoomRoot.state = QuadtreeTileNode.TileState.RESIDENT_SUPER;
        zoomRoot.residentNodeKeys = new long[]{1L};

        // Near side LOD 4 root at x = 256..512, z = 0..256 (within r2=512 m, outside -Z zoom cone): <= r2!
        QuadtreeTileNode nearR2Root = new QuadtreeTileNode(1, 0, 4, 1, 0);
        nearR2Root.minWorldY = 0;
        nearR2Root.maxWorldY = 128;
        nearR2Root.state = QuadtreeTileNode.TileState.RESIDENT_SUPER;
        nearR2Root.residentNodeKeys = new long[]{2L};

        // Far off-axis LOD 4 root at x = 1024..1280, z = 0..256 (outside r2 and outside zoom cone): stays deferred!
        QuadtreeTileNode farOffAxisRoot = new QuadtreeTileNode(4, 0, 4, 4, 0);
        farOffAxisRoot.minWorldY = 0;
        farOffAxisRoot.maxWorldY = 128;
        farOffAxisRoot.state = QuadtreeTileNode.TileState.RESIDENT_SUPER;
        farOffAxisRoot.residentNodeKeys = new long[]{3L};

        QuadtreeCutSetSolver.HorizonDiskState diskState = new QuadtreeCutSetSolver.HorizonDiskState() {
            @Override public boolean hasPyramidPage(int lodLevel, int pageX, int pageZ) { return true; }
            @Override public boolean hasLod1RegionData(int regionX, int regionZ) { return true; }
            @Override public boolean hasDirtyRegionInPage(int pageX, int pageZ) { return false; }
            @Override public boolean isPageRollupPending(int pageX, int pageZ) { return false; }
            @Override public boolean isQuadrantRolledUpOnDisk(int rx, int rz) { return true; }
            @Override public boolean isRegionDirty(int rx, int rz) { return false; }
        };

        List<QuadtreeTileNode.TileCandidate> candidates = new ArrayList<>();
        double r1 = 256.0;
        double r2 = 512.0;
        double r3 = 1024.0;
        QuadtreeCutSetSolver.collectRefineCandidates(
                zoomRoot, 0.0, 0.0, r1, r2, r3, 4, diskState,
                true, zoom::desiredZoomLodForTile, (lvl, tx, tz) -> false, null, candidates);
        QuadtreeCutSetSolver.collectRefineCandidates(
                nearR2Root, 0.0, 0.0, r1, r2, r3, 4, diskState,
                true, zoom::desiredZoomLodForTile, (lvl, tx, tz) -> false, null, candidates);
        QuadtreeCutSetSolver.collectRefineCandidates(
                farOffAxisRoot, 0.0, 0.0, r1, r2, r3, 4, diskState,
                true, zoom::desiredZoomLodForTile, (lvl, tx, tz) -> false, null, candidates);

        assertTrue(candidates.stream().anyMatch(c -> c.tile() == zoomRoot && c.zoomDriven()),
                "zoomDriven tile must be exempted from restrictToLiveLod0Only");
        assertFalse(candidates.stream().anyMatch(c -> c.tile() == nearR2Root),
                "Coarse-first initial skeleton restriction keeps non-LOD0 radial tiles deferred on first skeleton frame");
        assertFalse(candidates.stream().anyMatch(c -> c.tile() == farOffAxisRoot),
                "Far off-axis non-zoom tile > r2 must remain deferred under restrictToLiveLod0Only");
    }

    @Test
    void arenaAllowsSpyglassRehydrationIn62To72ZoneWithOutOfFrustumBorrowAndPinnedProtection() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        VmaBufferFactory.ArenaCapacityConfig cfg = new VmaBufferFactory.ArenaCapacityConfig(
                10_000, 1_000, 256, 256, 256);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cfg)) {
            // Seed out-of-frustum LOD 2 section (340 general), pinned Spyglass cone LOD 2 (200), stripped target (140).
            VmaRegionArena.ResidentSection lod0Base = arena.uploadSection(
                    makeGeneralPayload(0, 4, 0, 0, 300, true, 1L));
            VmaRegionArena.ResidentSection pinnedConeLod2 = arena.uploadSection(
                    makeGeneralPayload(10, 4, 0, 2, 160, true, 1L));
            VmaRegionArena.ResidentSection outOfFrustumLod2 = arena.uploadSection(
                    makeGeneralPayload(100, 4, 0, 2, 240, false, 1L));
            VmaRegionArena.ResidentSection toStrip = arena.uploadSection(
                    makeGeneralPayload(20, 4, 0, 1, 80, false, 1L));
            long outKey = PackedNodeKey.packLod0(100, 4, 0);
            long pinnedKey = PackedNodeKey.packLod0(10, 4, 0);
            long stripKey = PackedNodeKey.packLod0(20, 4, 0);
            // Strip toStrip manually (300 + 160 + 240 + 80 = 780 / 1000 = 78%), leaving 700 / 1000 = 70% in 62..72%!
            int stripped = arena.stripLodGeneralQuadsInPlace(80, true,
                    lod0Base.key(), new long[]{outKey, pinnedKey}, 2, null, null);
            assertEquals(1, stripped);
            arena.drainDeferredFrees(6L);
            assertTrue(arena.generalPoolUtilizationPct() >= 65 && arena.generalPoolUtilizationPct() < 72,
                    "Expected general pool in 62..72%, got " + arena.generalPoolUtilizationPct() + "%");

            int[] slotsNormal = new int[16];
            int[] slotsSpyglass = new int[16];
            assertFalse(arena.isStream1RehydrateEligible(), "Normal 70% must stay blocked above 62%");
            assertTrue(arena.isStream1RehydrateEligible(true), "Spyglass mode must allow 62..72% rehydration");
            assertEquals(0, arena.collectRehydratableStrippedSlots(slotsNormal));
            assertTrue(arena.collectRehydratableStrippedSlots(slotsSpyglass, true) >= 1,
                    "Spyglass rehydrate collector must return stripped slot at 70%");

            // Now rehydrate toStrip (needs 200 quads) while pinnedConeLod2 (160) is pinned; outOfFrustumLod2 (240) yields!
            SectionUploadPayload rehydratePayload = makeGeneralPayload(20, 4, 0, 1, 200, true, 14L);
            long[] pinned = new long[]{pinnedKey};
            VmaRegionArena.SwapResult res = arena.commitNodeSwap(
                    14L,
                    new long[]{stripKey},
                    new SectionUploadPayload[]{rehydratePayload},
                    VmaRegionArena.SwapBudget.UNLIMITED,
                    pinned,
                    1,
                    true);
            assertEquals(VmaRegionArena.SwapStatus.COMMITTED, res.status());
            assertEquals(200, arena.findSection(toStrip.key()).orElseThrow().generalQuadCount(),
                    "Spyglass borrow rehydration must keep full Stream-1 quads instead of Stream-0 fallback");
            assertEquals(160, arena.findSection(pinnedConeLod2.key()).orElseThrow().generalQuadCount(),
                    "Pinned Spyglass cone slot must remain untouched");
            assertEquals(0, arena.findSection(outOfFrustumLod2.key()).orElseThrow().generalQuadCount(),
                    "Out-of-frustum LOD 2 slot must yield Stream-1 to fund Spyglass cone rehydration");
        }
    }
}
