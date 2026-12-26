package dev.voxelc.lod.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.harness.InMemoryHorizonArenaOracle;
import dev.voxelc.lod.harness.ResidencyControllerDriver;
import dev.voxelc.lod.harness.ResidencyFuzzOracle;
import dev.voxelc.lod.harness.ResidencyFuzzVerdict;
import dev.voxelc.lod.harness.ResidencyTimelineGenerator;
import dev.voxelc.lod.harness.TimelineFrame;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Dedicated L0 regression tests for L4 continuity closure, zero-flash {@code L1 -> L4} in-place
 * reparenting, un-rolled fallback {@code L1} survival, radial fallback ordering, FM-2 per-upload
 * outcome rollback, {@code N+3} COW double-occupancy, and planted-fault {@link ResidencyFuzzOracle}
 * negative-control verification.
 */
final class LodContinuityAndFm2RegressionTest {

    private static final int SURFACE_SEC_Y = 4;

    private static final class ConfigurablePyramidDataSource implements PyramidDataSource {
        boolean superReady;
        final Set<Long> nativeL1Keys = new HashSet<>();
        final Set<Long> allowedL1Columns = new HashSet<>();
        boolean allowAllL1InBounds;
        long revision = 1L;
        private final VclodV5Codec.PageNodeEntry template;

        ConfigurablePyramidDataSource() {
            int w0 = QuadData.packWord0Raw(0, 0, 0, 16, 16, QuadDirection.UP.dir(), 0xF0, true);
            int w1 = QuadData.packWord1Raw(15, false, false, 9, 0, 2);
            this.template =
                    new VclodV5Codec.PageNodeEntry(
                            PackedNodeKey.pack(2, 0, 0, 1),
                            (byte) 2,
                            (byte) 0x0F,
                            (byte) 0xF0,
                            (short) 0x7FFF,
                            (short) 64,
                            (short) 80,
                            new int[] {w0, w1},
                            new int[0],
                            new int[] {0xFF66AA33},
                            new byte[0],
                            false,
                            8,
                            8);
        }

        void addL1Section(int sx, int sy, int sz) {
            long ck = PackedNodeKey.stripTier(PackedNodeKey.packLod0(sx, sy, sz));
            nativeL1Keys.add(ck);
            allowedL1Columns.add(TimelineFrame.packColumnKey(sx, sz));
        }

        @Override
        public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
            assertEquals(
                    0,
                    PackedNodeKey.tier(canonicalNodeKey),
                    "dataSource must receive tier-stripped keys");
            if (!hasNonEmptyTerrainInBounds(canonicalNodeKey)) {
                return false;
            }
            if (tier == ResidencyTier.SUPER) {
                return superReady;
            }
            if (tier == ResidencyTier.L1_2M) {
                return allowAllL1InBounds || nativeL1Keys.contains(canonicalNodeKey);
            }
            return false;
        }

        @Override
        public int deltaXzU8(long canonicalNodeKey) {
            return 8;
        }

        @Override
        public int deltaYU8(long canonicalNodeKey) {
            return 8;
        }

        @Override
        public int estimatedVoxelQuads(long canonicalNodeKey, ResidencyTier tier) {
            return 48;
        }

        @Override
        public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
            return 4;
        }

        @Override
        public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
            return new VclodV5Codec.PageNodeEntry(
                    canonicalParentKey,
                    (byte) Math.max(2, PackedNodeKey.nodeShift(canonicalParentKey)),
                    template.nodeFullOpaque8(),
                    template.uniformLight(),
                    template.visibilityMask(),
                    template.minWorldY(),
                    template.maxWorldY(),
                    template.packedVoxelQuads(),
                    template.macroCards16(),
                    template.localBiomePalette(),
                    template.volumetricSidecar(),
                    false,
                    8,
                    8);
        }

        @Override
        public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
            int sy0 = PackedNodeKey.originSectionY(canonicalNodeKey);
            int sy1 = sy0 + PackedNodeKey.extentSections(canonicalNodeKey);
            if (SURFACE_SEC_Y < sy0 || SURFACE_SEC_Y >= sy1) {
                return false;
            }
            int x0 = PackedNodeKey.originSectionX(canonicalNodeKey);
            int z0 = PackedNodeKey.originSectionZ(canonicalNodeKey);
            int ext = PackedNodeKey.extentSections(canonicalNodeKey);
            // Confine synthetic world to single L4 block [0..15] x [0..15] unless L1 keys exist
            // elsewhere.
            if (x0 >= 0 && x0 + ext <= 16 && z0 >= 0 && z0 + ext <= 16) {
                if (superReady || allowAllL1InBounds) {
                    return true;
                }
                for (long col : allowedL1Columns) {
                    int cx = TimelineFrame.unpackColumnX(col);
                    int cz = TimelineFrame.unpackColumnZ(col);
                    if (cx >= x0 && cx < x0 + ext && cz >= z0 && cz < z0 + ext) {
                        return true;
                    }
                }
                return false;
            }
            for (long col : allowedL1Columns) {
                int cx = TimelineFrame.unpackColumnX(col);
                int cz = TimelineFrame.unpackColumnZ(col);
                if (cx >= x0 && cx < x0 + ext && cz >= z0 && cz < z0 + ext) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public long dataRevision() {
            return revision;
        }
    }

    private static LodDesiredField.CameraFieldInput cameraAt(
            double camX, double camZ, int vanillaRdChunks, int horizonChunks, int maxActiveLod) {
        return new LodDesiredField.CameraFieldInput(
                camX,
                76.0,
                camZ,
                1.0,
                0.0,
                0.0,
                70.0f,
                70.0f,
                720,
                2.5f,
                vanillaRdChunks,
                horizonChunks,
                false,
                1.0f,
                12.0f,
                maxActiveLod,
                SURFACE_SEC_Y,
                SURFACE_SEC_Y,
                true);
    }

    @Test
    void zeroFlashL1ToL4InPlaceReparentingPreservesFallbackSlotsWithZeroQuarantineAndZeroHoles() {
        InMemoryHorizonArenaOracle arena = new InMemoryHorizonArenaOracle();
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
        ConfigurablePyramidDataSource ds = new ConfigurablePyramidDataSource();
        ds.superReady = false;

        // Populate 2 fallback L1_2M sections inside the single L2 block [0..3]x[0..3] (inside L4
        // [0..15]x[0..15]).
        ds.addL1Section(0, SURFACE_SEC_Y, 0);
        ds.addL1Section(1, SURFACE_SEC_Y, 0);
        long l1KeyA =
                PackedNodeKey.withTier(
                        PackedNodeKey.packLod0(0, SURFACE_SEC_Y, 0), ResidencyTier.L1_2M);
        long l1KeyB =
                PackedNodeKey.withTier(
                        PackedNodeKey.packLod0(1, SURFACE_SEC_Y, 0), ResidencyTier.L1_2M);

        // Camera near [0, 0] with maxActiveLod=4 so L4 -> L3 -> L2 -> L1 hierarchy applies.
        LodDesiredField.CameraFieldInput cam = cameraAt(24.0, 24.0, 4, 24, 4);
        controller.stepFrame(1L, cam, l0Mask, ds);

        assertTrue(controller.cache().isResident(l1KeyA), "Fallback L1 A must be admitted");
        assertTrue(controller.cache().isResident(l1KeyB), "Fallback L1 B must be admitted");
        assertEquals(
                PyramidResidencyCache.NO_PARENT, controller.cache().entry(l1KeyA).parentTieredKey);
        assertEquals(
                PyramidResidencyCache.NO_PARENT, controller.cache().entry(l1KeyB).parentTieredKey);
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l1KeyA).state);

        // Now L4 -> L3 -> L2 super-nodes and sibling L1_2M cells finish rolling up!
        ds.superReady = true;
        ds.allowAllL1InBounds = true;
        ds.revision++;

        NestedMonotoneResidencyController.StepResult handoff =
                controller.stepFrame(2L, cam, l0Mask, ds);

        // 1. Strictly ZERO retirement, ZERO quarantine, ZERO re-upload of already-resident fallback
        // L1_2M slots!
        for (long rk : handoff.emittedDelta().retireKeys()) {
            assertNotEquals(l1KeyA, rk, "Resident fallback L1 A must NOT be retired on L4 arrival");
            assertNotEquals(l1KeyB, rk, "Resident fallback L1 B must NOT be retired on L4 arrival");
        }
        assertFalse(
                controller.cache().isInQuarantine(l1KeyA),
                "Fallback L1 A must have 0 quarantine frames");
        assertFalse(
                controller.cache().isInQuarantine(l1KeyB),
                "Fallback L1 B must have 0 quarantine frames");
        assertEquals(
                0,
                arena.snapshotPressure(2L).quarantinePendingSlots(),
                "Arena must hold 0 quarantined slots after in-place reparent");
        for (UploadTicket ut : handoff.emittedDelta().uploads()) {
            assertNotEquals(l1KeyA, ut.tieredNodeKey(), "Fallback L1 A must NOT be re-uploaded");
            assertNotEquals(l1KeyB, ut.tieredNodeKey(), "Fallback L1 B must NOT be re-uploaded");
        }

        // 2. L4, L3, L2 uploaded as DORMANT_HIDDEN; fallback L1 A & B reparented under L2 in-place
        // while ACTIVE!
        long l4Key =
                PackedNodeKey.withTier(
                        PackedNodeKey.fromSection(4, 0, SURFACE_SEC_Y, 0), ResidencyTier.SUPER);
        long l3Key =
                PackedNodeKey.withTier(
                        PackedNodeKey.fromSection(3, 0, SURFACE_SEC_Y, 0), ResidencyTier.SUPER);
        long l2Key =
                PackedNodeKey.withTier(
                        PackedNodeKey.fromSection(2, 0, SURFACE_SEC_Y, 0), ResidencyTier.SUPER);
        assertNotNull(controller.cache().entry(l4Key), "L4 root must be resident");
        assertNotNull(controller.cache().entry(l3Key), "L3 intermediate must be resident");
        assertNotNull(controller.cache().entry(l2Key), "L2 parent must be resident");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                controller.cache().entry(l4Key).state);
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                controller.cache().entry(l3Key).state);
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                controller.cache().entry(l2Key).state);

        assertEquals(
                l2Key,
                controller.cache().entry(l1KeyA).parentTieredKey,
                "Fallback L1 A must be reparented in-place under L2");
        assertEquals(
                l2Key,
                controller.cache().entry(l1KeyB).parentTieredKey,
                "Fallback L1 B must be reparented in-place under L2");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l1KeyA).state);
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l1KeyB).state);

        // 3. Missing sibling L1 under L2 was uploaded; 0 holes, 0 overlaps, 0 orphans in both cache
        // and arena!
        long missingSiblingL1 =
                PackedNodeKey.withTier(
                        PackedNodeKey.packLod0(2, SURFACE_SEC_Y, 0), ResidencyTier.L1_2M);
        assertTrue(
                controller.cache().isResident(missingSiblingL1),
                "Missing sibling L1 must be uploaded under L2");
        assertEquals(l2Key, controller.cache().entry(missingSiblingL1).parentTieredKey);
        assertTrue(
                arena.hasActiveCoverageForColumn(0, 0),
                "Arena must keep fallback column (0,0) active");
        assertTrue(
                arena.hasActiveCoverageForColumn(1, 0),
                "Arena must keep fallback column (1,0) active");
        assertTrue(
                arena.hasActiveCoverageForColumn(2, 0),
                "Arena must cover uploaded sibling column (2,0)");
        assertEquals(0, arena.countActiveSpatialOverlaps(), "Arena must have strictly 0 overlaps");

        PyramidResidencyCache.InvariantAudit audit = controller.cache().auditInvariants(l0Mask, ds);
        assertEquals(0, audit.holeCount(), "Cache must have 0 holes after zero-flash reparenting");
        assertEquals(
                0, audit.overlapCount(), "Cache must have 0 overlaps after zero-flash reparenting");
        assertEquals(
                0,
                audit.orphanedChildCount(),
                "Cache must have 0 orphans after zero-flash reparenting");
    }

    @Test
    void fallbackLod1RootsAdmitRadiallyOutwardByDistanceNotRowScanline() {
        InMemoryHorizonArenaOracle arena = new InMemoryHorizonArenaOracle();
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
        ConfigurablePyramidDataSource ds = new ConfigurablePyramidDataSource();
        ds.superReady = false;

        // Place camera at (136, 136) (section 8, 8) and populate 24x24 = 576 columns around it
        // (> single-frame maxNewAdmissionsPerFrame cap) so radial sorting and far-corner deferral
        // are exercised!
        for (int sx = -4; sx < 20; sx++) {
            for (int sz = -4; sz < 20; sz++) {
                ds.addL1Section(sx, SURFACE_SEC_Y, sz);
            }
        }

        LodDesiredField.CameraFieldInput cam = cameraAt(136.0, 136.0, 4, 24, 4);
        NestedMonotoneResidencyController.StepResult step =
                controller.stepFrame(1L, cam, l0Mask, ds);
        List<UploadTicket> admitted = step.emittedDelta().uploads();
        assertFalse(admitted.isEmpty(), "Expected radial fallback admission");

        long nearCenterKey =
                PackedNodeKey.withTier(
                        PackedNodeKey.packLod0(8, SURFACE_SEC_Y, 8), ResidencyTier.L1_2M);
        long farCornerKey =
                PackedNodeKey.withTier(
                        PackedNodeKey.packLod0(-4, SURFACE_SEC_Y, -4), ResidencyTier.L1_2M);
        assertEquals(
                nearCenterKey,
                admitted.getFirst().tieredNodeKey(),
                "Closest radial column (8,8) must admit BEFORE row-scanline corner (-4,-4)");
        double prevDistSq = -1.0;
        for (UploadTicket ut : admitted) {
            int sx = PackedNodeKey.originSectionX(ut.tieredNodeKey());
            int sz = PackedNodeKey.originSectionZ(ut.tieredNodeKey());
            double dx =
                    Math.max(
                            0.0, Math.max(sx * 16.0 - cam.camX(), cam.camX() - (sx * 16.0 + 16.0)));
            double dz =
                    Math.max(
                            0.0, Math.max(sz * 16.0 - cam.camZ(), cam.camZ() - (sz * 16.0 + 16.0)));
            double dSq = dx * dx + dz * dz;
            assertTrue(
                    dSq + 1e-6 >= prevDistSq,
                    "Fallback L1 uploads must be strictly monotone non-decreasing in radial distance");
            prevDistSq = dSq;
        }
        assertFalse(
                controller.cache().isResident(farCornerKey),
                "Far row-scanline corner (-4,-4) must wait behind closer radial columns");
    }

    @Test
    void unrolledFallbackLod1SurvivesPastR1Plus24mAndEvictsOnSuperHorizonOr75PctVram() {
        // Case A: Survives past r1 + 24m while un-rolled & VRAM < 75%, then evicts at VRAM >= 75%.
        InMemoryHorizonArenaOracle.PoolCapacities caps =
                new InMemoryHorizonArenaOracle.PoolCapacities(10_000L, 2_000L, 100, 100, 100);
        InMemoryHorizonArenaOracle arena = new InMemoryHorizonArenaOracle(caps, 3, true);
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
        ConfigurablePyramidDataSource ds = new ConfigurablePyramidDataSource();
        ds.superReady = false;
        ds.addL1Section(0, SURFACE_SEC_Y, 0);
        long l1Key =
                PackedNodeKey.withTier(
                        PackedNodeKey.packLod0(0, SURFACE_SEC_Y, 0), ResidencyTier.L1_2M);

        // Admit at near range (RD=4 -> r1 ~ 256m, horizon=64c=1024m).
        controller.stepFrame(1L, cameraAt(8.0, 8.0, 4, 64, 4), l0Mask, ds);
        assertTrue(controller.cache().isResident(l1Key));

        // Move camera to -650m (well past r1 + 24m, still well inside evictHorizon = 1024 + 48m),
        // VRAM < 75%.
        NestedMonotoneResidencyController.StepResult surviveStep =
                controller.stepFrame(2L, cameraAt(-650.0, 8.0, 4, 64, 4), l0Mask, ds);
        assertTrue(
                controller.cache().isResident(l1Key),
                "Un-rolled fallback L1 must survive past r1 + 24m while !superReady, inside horizon, and VRAM < 75%");
        assertEquals(0, surviveStep.emittedDelta().retireCount());

        // Push real resident VRAM pressure pEvict >= 75% (76/100 slots): un-rolled fallback past r1
        // + 24m MUST now evict!
        List<UploadTicket> fillerL0 = new ArrayList<>(75);
        for (int i = 0; i < 75; i++) {
            long k =
                    PackedNodeKey.withTier(
                            PackedNodeKey.packLod0(-100 - i, SURFACE_SEC_Y, 0),
                            ResidencyTier.L0_LIVE);
            fillerL0.add(new UploadTicket(k, 0, 0, false, false, false, 40, 0, 3L));
        }
        arena.applyDelta(new CutSetDelta(3L, controller.worldEpoch(), fillerL0, null, null, null));
        assertTrue(arena.snapshotPressure(3L).pEvict() >= 0.75, "Precondition: pEvict >= 0.75");
        NestedMonotoneResidencyController.StepResult vramEvictStep =
                controller.stepFrame(3L, cameraAt(-650.0, 8.0, 4, 64, 4), l0Mask, ds);
        assertFalse(
                controller.cache().isResident(l1Key),
                "Un-rolled fallback L1 past r1 + 24m must evict when VRAM pressure >= 75%");
        assertTrue(vramEvictStep.emittedDelta().retireCount() > 0);

        // Case B: Survives past r1 + 24m, then evicts past evictHorizon even at low VRAM.
        arena.setForcedCapacityBurst(false, 0, 0);
        controller.resetForEpoch(2L);
        controller.stepFrame(10L, cameraAt(8.0, 8.0, 4, 64, 4), l0Mask, ds);
        assertTrue(controller.cache().isResident(l1Key));
        controller.stepFrame(11L, cameraAt(-650.0, 8.0, 4, 64, 4), l0Mask, ds);
        assertTrue(controller.cache().isResident(l1Key));
        controller.stepFrame(12L, cameraAt(-1300.0, 8.0, 4, 64, 4), l0Mask, ds);
        assertFalse(
                controller.cache().isResident(l1Key),
                "Un-rolled fallback L1 must evict once distance exceeds evictHorizon");

        // Case C: Survives past r1 + 24m, then retires cleanly once owning SUPER root becomes
        // ready!
        controller.resetForEpoch(3L);
        controller.stepFrame(20L, cameraAt(8.0, 8.0, 4, 64, 4), l0Mask, ds);
        assertTrue(controller.cache().isResident(l1Key));
        controller.stepFrame(21L, cameraAt(-650.0, 8.0, 4, 64, 4), l0Mask, ds);
        assertTrue(controller.cache().isResident(l1Key));
        ds.superReady = true;
        ds.revision++;
        controller.stepFrame(22L, cameraAt(-650.0, 8.0, 4, 64, 4), l0Mask, ds);
        long l4Key =
                PackedNodeKey.withTier(
                        PackedNodeKey.fromSection(4, 0, SURFACE_SEC_Y, 0), ResidencyTier.SUPER);
        assertTrue(
                controller.cache().isResident(l4Key),
                "Owning L4 super-node must replace distant fallback L1");
        assertFalse(
                controller.cache().isResident(l1Key),
                "Distant fallback L1 past r1+24m must retire once SUPER is ready");
        assertEquals(0, arena.countActiveSpatialOverlaps());
        assertEquals(0, controller.cache().auditInvariants(l0Mask, ds).holeCount());
    }

    @Test
    void fm2MissingLruAndFailedCapacityRollBackKeepingParentVisibleAndEmptyOutcomesLeaveNoGhosts() {
        InMemoryHorizonArenaOracle arena = new InMemoryHorizonArenaOracle();
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
        ConfigurablePyramidDataSource ds = new ConfigurablePyramidDataSource();
        ds.superReady = true;
        ds.allowAllL1InBounds = true;

        // Frame 1: Bootstrap L3 super-node at [0..7]x[0..7] from medium range (600m away -> ACTIVE
        // L3).
        LodDesiredField.CameraFieldInput farCam = cameraAt(-600.0, 64.0, 4, 64, 3);
        controller.stepFrame(1L, farCam, l0Mask, ds);
        long l3Key =
                PackedNodeKey.withTier(
                        PackedNodeKey.fromSection(3, 0, SURFACE_SEC_Y, 0), ResidencyTier.SUPER);
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l3Key).state);
        assertTrue(arena.hasActiveCoverageForColumn(0, 0));

        // Subcase A: Move closer to trigger L3 -> L2 refinement, inject OUTCOME_MISSING_LRU on one
        // L2 child!
        long l2Child0 =
                PackedNodeKey.withTier(
                        PackedNodeKey.fromSection(2, 0, SURFACE_SEC_Y, 0), ResidencyTier.SUPER);
        long l2Child1 =
                PackedNodeKey.withTier(
                        PackedNodeKey.fromSection(2, 4, SURFACE_SEC_Y, 0), ResidencyTier.SUPER);
        arena.injectOneShotUploadOutcome(
                l2Child0, HorizonArenaPort.ApplyResult.OUTCOME_MISSING_LRU);

        LodDesiredField.CameraFieldInput midCam = cameraAt(-260.0, 64.0, 4, 64, 3);
        NestedMonotoneResidencyController.StepResult missStep =
                controller.stepFrame(2L, midCam, l0Mask, ds);

        assertTrue(
                missStep.capacityRollbackExecuted(), "MISSING_LRU must trigger per-group rollback");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l3Key).state,
                "Parent L3 must stay ACTIVE when child returns OUTCOME_MISSING_LRU");
        assertTrue(
                arena.hasActiveCoverageForColumn(0, 0),
                "Arena must keep parent L3 visible (0 holes)");
        assertFalse(
                controller.cache().isResident(l2Child0), "Missed child L2[0] must NOT be resident");
        assertFalse(
                controller.cache().isResident(l2Child1),
                "Sibling child L2[1] must be rolled back (no partial leak)");
        assertEquals(0, arena.countActiveSpatialOverlaps());
        assertEquals(0, controller.cache().auditInvariants(l0Mask, ds).holeCount());
        assertFalse(
                missStep.directive().admissionPaused(),
                "OUTCOME_MISSING_LRU must NOT falsely trigger VRAM pressure pause");
        assertEquals(
                0L,
                controller.pressureController().pauseLatchCount(),
                "OUTCOME_MISSING_LRU must NOT latch DualWatermarkPressureController pause");

        // Subcase B: Inject OUTCOME_FAILED_CAPACITY on the same L2 child -> parent stays ACTIVE +
        // pause latches!
        arena.drainQuarantine(10L);
        arena.injectOneShotUploadOutcome(
                l2Child0, HorizonArenaPort.ApplyResult.OUTCOME_FAILED_CAPACITY);
        NestedMonotoneResidencyController.StepResult capStep =
                controller.stepFrame(10L, midCam, l0Mask, ds);

        assertTrue(
                capStep.capacityRollbackExecuted(),
                "FAILED_CAPACITY must roll back refinement group");
        assertEquals(
                1L,
                controller.pressureController().pauseLatchCount(),
                "OUTCOME_FAILED_CAPACITY must latch DualWatermarkPressureController pause");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l3Key).state,
                "Parent L3 must stay ACTIVE on OUTCOME_FAILED_CAPACITY");
        assertTrue(
                arena.hasActiveCoverageForColumn(0, 0),
                "Arena must keep parent L3 visible (0 holes)");
        assertFalse(controller.cache().isResident(l2Child0));
        assertFalse(controller.cache().isResident(l2Child1));
        assertEquals(0, arena.countActiveSpatialOverlaps());

        // Drain N+3 quarantine and advance cooldown/unlatch frames -> clean L3 -> L2 refinement
        // succeeds!
        arena.drainQuarantine(15L);
        controller.stepFrame(14L, midCam, l0Mask, ds);
        controller.stepFrame(15L, midCam, l0Mask, ds);
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                controller.cache().entry(l3Key).state);
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l2Child0).state);

        // Subcase C: Refine L2 -> L1_2M where two leaf children return OUTCOME_EMPTY_GEOMETRY &
        // OUTCOME_EMPTY_SHED.
        long emptyGeoLeaf =
                PackedNodeKey.withTier(
                        PackedNodeKey.packLod0(0, SURFACE_SEC_Y, 0), ResidencyTier.L1_2M);
        long emptyShedLeaf =
                PackedNodeKey.withTier(
                        PackedNodeKey.packLod0(1, SURFACE_SEC_Y, 0), ResidencyTier.L1_2M);
        long validLeaf =
                PackedNodeKey.withTier(
                        PackedNodeKey.packLod0(2, SURFACE_SEC_Y, 0), ResidencyTier.L1_2M);
        arena.injectOneShotUploadOutcome(
                emptyGeoLeaf, HorizonArenaPort.ApplyResult.OUTCOME_EMPTY_GEOMETRY);
        arena.injectOneShotUploadOutcome(
                emptyShedLeaf, HorizonArenaPort.ApplyResult.OUTCOME_EMPTY_SHED);

        LodDesiredField.CameraFieldInput nearCam = cameraAt(-90.0, 32.0, 4, 64, 3);
        NestedMonotoneResidencyController.StepResult emptyStep =
                controller.stepFrame(16L, nearCam, l0Mask, ds);

        assertFalse(
                emptyStep.capacityRollbackExecuted(),
                "Leaf EMPTY_GEOMETRY / EMPTY_SHED must commit cleanly without rolling back valid siblings");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                controller.cache().entry(l2Child0).state,
                "Parent L2 transitions to DORMANT_HIDDEN once valid leaf siblings upload");
        assertFalse(
                controller.cache().isResident(emptyGeoLeaf),
                "OUTCOME_EMPTY_GEOMETRY leaf must NOT leave a ghost ACTIVE entry in cache");
        assertFalse(
                controller.cache().isResident(emptyShedLeaf),
                "OUTCOME_EMPTY_SHED leaf must NOT leave a ghost ACTIVE entry in cache");
        assertTrue(
                controller.cache().isResident(validLeaf),
                "Valid sibling leaf must commit as ACTIVE");
        assertEquals(0, arena.countActiveSpatialOverlaps());
    }

    @Test
    void inMemoryHorizonArenaOracleEnforcesNPlus3CowDoubleOccupancy() {
        InMemoryHorizonArenaOracle.PoolCapacities tight =
                new InMemoryHorizonArenaOracle.PoolCapacities(200L, 100L, 2, 2, 2);
        InMemoryHorizonArenaOracle arena = new InMemoryHorizonArenaOracle(tight, 3, true);
        arena.resetForEpoch(1L);

        long key =
                PackedNodeKey.withTier(
                        PackedNodeKey.packLod0(0, SURFACE_SEC_Y, 0), ResidencyTier.L1_2M);
        UploadTicket initial = new UploadTicket(key, 1, 0, false, false, false, 100, 10, 0L);
        HorizonArenaPort.ApplyResult r0 =
                arena.applyDelta(new CutSetDelta(0L, 1L, List.of(initial), null, null, null));
        assertEquals(1, r0.uploadedCount());
        assertEquals(HorizonArenaPort.ApplyResult.OUTCOME_UPLOADED, r0.outcomeAt(0));

        // Frame 1: COW replace allocates fresh slot + quads while old slot enters N+3 quarantine
        // (double occupancy!).
        UploadTicket cow1 = new UploadTicket(key, 1, 0, false, false, true, 100, 10, 1L);
        HorizonArenaPort.ApplyResult r1 =
                arena.applyDelta(new CutSetDelta(1L, 1L, List.of(cow1), null, null, null));
        assertEquals(1, r1.uploadedCount());
        assertEquals(HorizonArenaPort.ApplyResult.OUTCOME_UPLOADED, r1.outcomeAt(0));
        ArenaPressureSnapshot p1 = arena.snapshotPressure(1L);
        assertEquals(
                2,
                p1.sectionSlotsResident(),
                "COW replace must occupy BOTH new slot and quarantined old slot");
        assertEquals(
                200L,
                p1.voxelQuadResident(),
                "COW replace must account for BOTH old and new voxel quads");
        assertEquals(1, p1.quarantinePendingSlots());

        // Frame 2: Second COW replace before frame 1+3 MUST fail capacity because cap=2 slots / 200
        // quads is full!
        UploadTicket cow2 = new UploadTicket(key, 1, 0, false, false, true, 100, 10, 2L);
        HorizonArenaPort.ApplyResult r2 =
                arena.applyDelta(new CutSetDelta(2L, 1L, List.of(cow2), null, null, null));
        assertEquals(0, r2.uploadedCount());
        assertEquals(1, r2.failedCapacityCount());
        assertEquals(HorizonArenaPort.ApplyResult.OUTCOME_FAILED_CAPACITY, r2.outcomeAt(0));

        // Frame 3 (1+2): Still quarantined!
        assertEquals(0, arena.drainQuarantine(3L));
        // Frame 4 (1+3): Old COW slot drains -> capacity freed -> COW replace succeeds again!
        assertEquals(1, arena.drainQuarantine(4L));
        ArenaPressureSnapshot p4 = arena.snapshotPressure(4L);
        assertEquals(1, p4.sectionSlotsResident());
        assertEquals(100L, p4.voxelQuadResident());

        HorizonArenaPort.ApplyResult r4 =
                arena.applyDelta(new CutSetDelta(4L, 1L, List.of(cow2), null, null, null));
        assertEquals(1, r4.uploadedCount());
        assertEquals(HorizonArenaPort.ApplyResult.OUTCOME_UPLOADED, r4.outcomeAt(0));
    }

    @Test
    void plantedFaultBrokenControllersFailIndependentResidencyFuzzOracle() {
        List<TimelineFrame> timeline = ResidencyTimelineGenerator.generate(0xFA01_7001L, 200, 6);

        // Planted Fault 1: FM-2 split-brain bug — hides parent without checking that child upload
        // succeeded -> HOLES!
        ResidencyControllerDriver splitBrainDriver =
                new ResidencyControllerDriver() {
                    private long epoch;
                    private final Map<Long, Boolean> resident = new HashMap<>();

                    @Override
                    public void onDimensionReset(long newWorldEpoch, HorizonArenaPort arena) {
                        this.epoch = newWorldEpoch;
                        this.resident.clear();
                    }

                    @Override
                    public StepOutcome stepFrame(TimelineFrame frame, HorizonArenaPort arena) {
                        List<UploadTicket> uploads = new ArrayList<>();
                        List<Long> hides = new ArrayList<>();
                        for (long colKey : frame.requiredHorizonColumns()) {
                            int cx = TimelineFrame.unpackColumnX(colKey);
                            int cz = TimelineFrame.unpackColumnZ(colKey);
                            long parentL2 =
                                    PackedNodeKey.withTier(
                                            PackedNodeKey.fromSection(2, cx, SURFACE_SEC_Y, cz),
                                            ResidencyTier.SUPER);
                            if (!resident.containsKey(parentL2)) {
                                uploads.add(
                                        new UploadTicket(
                                                parentL2,
                                                2,
                                                2,
                                                false,
                                                false,
                                                false,
                                                48,
                                                4,
                                                frame.frameIndex()));
                                resident.put(parentL2, Boolean.TRUE);
                            } else if (frame.frameIndex() >= 20
                                    && Boolean.TRUE.equals(resident.get(parentL2))) {
                                // Planted FM-2 bug: hide parent assuming child uploaded, without
                                // ever uploading child!
                                hides.add(parentL2);
                                resident.put(parentL2, Boolean.FALSE);
                            }
                        }
                        long[] hideArr = new long[hides.size()];
                        for (int i = 0; i < hides.size(); i++) {
                            hideArr[i] = hides.get(i);
                        }
                        if (!uploads.isEmpty() || hideArr.length > 0) {
                            arena.applyDelta(
                                    new CutSetDelta(
                                            frame.frameIndex(),
                                            epoch,
                                            uploads,
                                            hideArr,
                                            null,
                                            null));
                        }
                        return new StepOutcome(false, new long[0]);
                    }
                };

        ResidencyFuzzVerdict holeVerdict =
                ResidencyFuzzOracle.run(
                        0xFA01_7001L, timeline, new InMemoryHorizonArenaOracle(), splitBrainDriver);
        assertFalse(
                holeVerdict.passed(),
                "Planted FM-2 split-brain controller MUST fail ResidencyFuzzOracle");
        assertTrue(
                holeVerdict.holeCount() > 0,
                "Oracle must detect holes created by hiding parent without child");
        assertTrue(holeVerdict.failedInvariants().contains("holeCount>0"));

        // Planted Fault 2: Overlap bug — uploads L1_2M child while leaving SUPER L2 parent ACTIVE!
        ResidencyControllerDriver overlapDriver =
                new ResidencyControllerDriver() {
                    private long epoch;
                    private final Set<Long> uploaded = new HashSet<>();

                    @Override
                    public void onDimensionReset(long newWorldEpoch, HorizonArenaPort arena) {
                        this.epoch = newWorldEpoch;
                        this.uploaded.clear();
                    }

                    @Override
                    public StepOutcome stepFrame(TimelineFrame frame, HorizonArenaPort arena) {
                        List<UploadTicket> uploads = new ArrayList<>();
                        for (long colKey : frame.requiredHorizonColumns()) {
                            int cx = TimelineFrame.unpackColumnX(colKey);
                            int cz = TimelineFrame.unpackColumnZ(colKey);
                            long l2 =
                                    PackedNodeKey.withTier(
                                            PackedNodeKey.fromSection(2, cx, SURFACE_SEC_Y, cz),
                                            ResidencyTier.SUPER);
                            long l1 =
                                    PackedNodeKey.withTier(
                                            PackedNodeKey.packLod0(cx, SURFACE_SEC_Y, cz),
                                            ResidencyTier.L1_2M);
                            if (uploaded.add(l2)) {
                                uploads.add(
                                        new UploadTicket(
                                                l2,
                                                2,
                                                2,
                                                false,
                                                false,
                                                false,
                                                48,
                                                4,
                                                frame.frameIndex()));
                            }
                            if (uploaded.add(l1)) {
                                uploads.add(
                                        new UploadTicket(
                                                l1,
                                                1,
                                                0,
                                                false,
                                                false,
                                                false,
                                                48,
                                                4,
                                                frame.frameIndex()));
                            }
                        }
                        if (!uploads.isEmpty()) {
                            arena.applyDelta(
                                    new CutSetDelta(
                                            frame.frameIndex(), epoch, uploads, null, null, null));
                        }
                        return new StepOutcome(false, new long[0]);
                    }
                };

        ResidencyFuzzVerdict overlapVerdict =
                ResidencyFuzzOracle.run(
                        0xFA01_7001L, timeline, new InMemoryHorizonArenaOracle(), overlapDriver);
        assertFalse(
                overlapVerdict.passed(),
                "Planted overlap controller MUST fail ResidencyFuzzOracle");
        assertTrue(
                overlapVerdict.overlapCount() > 0,
                "Oracle must detect concurrent L2+L1 spatial overlap");
        assertTrue(overlapVerdict.failedInvariants().contains("overlapCount>0"));
    }

    @Test
    void activeSuper3ArrivingL0WithPendingLod2SplitsViaDerivedIntermediateAndNeverOverlaps() {
        InMemoryHorizonArenaOracle arena = new InMemoryHorizonArenaOracle();
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
        boolean[] lod2Ready = {false};
        boolean[] lod1Ready = {false};
        boolean[] allowParentEntry = {true};
        ConfigurablePyramidDataSource baseDs = new ConfigurablePyramidDataSource();
        baseDs.superReady = true;
        baseDs.allowAllL1InBounds = true;

        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        int shift = PackedNodeKey.nodeShift(canonicalNodeKey);
                        if (shift == 2 && tier == ResidencyTier.SUPER) {
                            return lod2Ready[0] && baseDs.hasNodeData(canonicalNodeKey, tier);
                        }
                        if (shift == 0) {
                            return lod1Ready[0] && baseDs.hasNodeData(canonicalNodeKey, tier);
                        }
                        return baseDs.hasNodeData(canonicalNodeKey, tier);
                    }

                    @Override
                    public boolean isDataLoadPending(long canonicalNodeKey, ResidencyTier tier) {
                        int shift = PackedNodeKey.nodeShift(canonicalNodeKey);
                        return (shift == 2 && tier == ResidencyTier.SUPER && !lod2Ready[0])
                                || (shift == 0 && !lod1Ready[0]);
                    }

                    @Override
                    public int deltaXzU8(long k) {
                        return baseDs.deltaXzU8(k);
                    }

                    @Override
                    public int deltaYU8(long k) {
                        return baseDs.deltaYU8(k);
                    }

                    @Override
                    public int estimatedVoxelQuads(long k, ResidencyTier t) {
                        return baseDs.estimatedVoxelQuads(k, t);
                    }

                    @Override
                    public int estimatedGeneralQuads(long k, ResidencyTier t) {
                        return baseDs.estimatedGeneralQuads(k, t);
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long k) {
                        if (!allowParentEntry[0]) {
                            return null;
                        }
                        int shift = Math.max(2, PackedNodeKey.nodeShift(k));
                        int originSy = PackedNodeKey.originSectionY(k);
                        int cellY = Math.clamp(((SURFACE_SEC_Y - originSy) << 4) >> shift, 0, 15);
                        int w0 =
                                QuadData.packWord0Raw(
                                        0, cellY, 0, 16, 16, QuadDirection.UP.dir(), 0xF0, true);
                        int w1 = QuadData.packWord1Raw(15, false, false, 9, 0, 2);
                        return new VclodV5Codec.PageNodeEntry(
                                k,
                                (byte) shift,
                                (byte) 0x0F,
                                (byte) 0xF0,
                                (short) 0x7FFF,
                                (short) 64,
                                (short) 80,
                                new int[] {w0, w1},
                                new int[0],
                                new int[] {0xFF66AA33},
                                new byte[0],
                                false,
                                8,
                                8);
                    }

                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long k) {
                        return baseDs.hasNonEmptyTerrainInBounds(k);
                    }

                    @Override
                    public long dataRevision() {
                        return baseDs.dataRevision();
                    }
                };

        // Frame 1: Admit SUPER(shift=3, origin=(0,0,0)) as ACTIVE from far range (no L0 yet).
        LodDesiredField.CameraFieldInput farCam = cameraAt(-520.0, 64.0, 4, 64, 3);
        controller.stepFrame(1L, farCam, l0Mask, ds);
        long super3Key =
                PackedNodeKey.withTier(
                        PackedNodeKey.fromSection(3, 0, SURFACE_SEC_Y, 0), ResidencyTier.SUPER);
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(super3Key).state);
        assertTrue(arena.isActive(super3Key));

        // Frame 2 (Layer 1): L0_LIVE arrives at (0,4,0) while LOD 2 & LOD 1 are still pending and
        // parent is RAM-cached.
        long l0Key =
                PackedNodeKey.withTier(
                        PackedNodeKey.packLod0(0, SURFACE_SEC_Y, 0), ResidencyTier.L0_LIVE);
        arena.applyDelta(
                new CutSetDelta(
                        2L,
                        controller.worldEpoch(),
                        List.of(new UploadTicket(l0Key, 0, 0, false, false, false, 32, 0, 2L)),
                        null,
                        null,
                        null));
        l0Mask.setSectionState(0, SURFACE_SEC_Y, 0, true, false);

        LodDesiredField.CameraFieldInput nearCam = cameraAt(64.0, 64.0, 4, 64, 3);
        controller.stepFrame(2L, nearCam, l0Mask, ds);
        assertEquals(
                0,
                arena.countActiveSpatialOverlaps(),
                "Layer 1 derived split must have strictly 0 overlaps");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                controller.cache().entry(super3Key).state);
        assertFalse(
                arena.isActive(super3Key),
                "SUPER(shift=3) must be hidden when L0_LIVE arrives inside it");
        long derivedL2Key =
                PackedNodeKey.withTier(
                        PackedNodeKey.fromSection(2, 0, SURFACE_SEC_Y, 0), ResidencyTier.SUPER);
        assertTrue(
                controller.cache().isResident(derivedL2Key),
                "Derived intermediate shift=2 must be resident");
        assertTrue(controller.cache().isDerivedChild(derivedL2Key));
        assertFalse(
                arena.isActive(derivedL2Key),
                "Derived intermediate shift=2 must be DORMANT_HIDDEN");
        PyramidResidencyCache.InvariantAudit auditF2 =
                controller.cache().auditInvariants(l0Mask, ds);
        assertEquals(0, auditF2.overlapCount());
        assertEquals(0, auditF2.holeCount());

        // Frame 3 (Bug #1C): LOD 2 & LOD 1 finish loading -> upgradeDerivedNodesToNative must keep
        // DORMANT_HIDDEN
        // intermediate shift=2 hidden in the arena AND update its lodLevel to 2!
        lod2Ready[0] = true;
        lod1Ready[0] = true;
        baseDs.revision++;
        controller.stepFrame(3L, nearCam, l0Mask, ds);
        assertEquals(
                0,
                arena.countActiveSpatialOverlaps(),
                "Upgrading DORMANT_HIDDEN derived shift=2 to native must NOT unhide it in arena");
        assertFalse(
                arena.isActive(derivedL2Key),
                "Upgraded native shift=2 parent must stay hidden in arena");
        assertFalse(controller.cache().isDerivedChild(derivedL2Key));
        assertEquals(
                2,
                controller.cache().entry(derivedL2Key).lodLevel,
                "Upgraded shift=2 must carry native lodLevel=2");

        // Frame 4 (Bug #1C): passThroughCowReplacements on DORMANT_HIDDEN super3Key must keep it
        // hidden in arena!
        UploadTicket cowHidden = new UploadTicket(super3Key, 3, 3, false, false, true, 64, 4, 4L);
        controller.stepFrame(4L, nearCam, l0Mask, ds, List.of(cowHidden));
        assertFalse(
                arena.isActive(super3Key),
                "COW replacement on DORMANT_HIDDEN node must keep arena slot hidden");
        assertEquals(0, arena.countActiveSpatialOverlaps());

        // Subcase B (Layer 2): When cachedParentEntry == null and LOD 2 is pending, straddler hides
        // without overlap
        // and recovers cleanly once LOD 2 loads (or unhides in 0 B if L0 unloads first).
        controller.resetForEpoch(2L);
        l0Mask.clear();
        lod2Ready[0] = false;
        lod1Ready[0] = false;
        allowParentEntry[0] = false;
        controller.stepFrame(10L, farCam, l0Mask, ds);
        assertTrue(arena.isActive(super3Key));

        arena.applyDelta(
                new CutSetDelta(
                        11L,
                        controller.worldEpoch(),
                        List.of(new UploadTicket(l0Key, 0, 0, false, false, false, 32, 0, 11L)),
                        null,
                        null,
                        null));
        l0Mask.setSectionState(0, SURFACE_SEC_Y, 0, true, false);
        NestedMonotoneResidencyController.StepResult hideStep =
                controller.stepFrame(11L, nearCam, l0Mask, ds);
        assertEquals(
                0,
                arena.countActiveSpatialOverlaps(),
                "Layer 2 fallback must hide straddling SUPER(shift=3) so 0 overlap occurs even with null cachedParentEntry");
        assertFalse(arena.isActive(super3Key));
        assertTrue(
                controller.cache().isResident(super3Key),
                "Layer 2 must keep straddler resident (no root nuke)");
        assertTrue(hideStep.hasPendingWork());

        // Once L0 unloads, SUPER(shift=3) unhides back to ACTIVE in 0 B!
        arena.applyDelta(
                new CutSetDelta(
                        12L, controller.worldEpoch(), List.of(), null, null, new long[] {l0Key}));
        l0Mask.removeColumn(0, 0);
        controller.stepFrame(12L, farCam, l0Mask, ds);
        assertTrue(
                arena.isActive(super3Key),
                "Hidden straddler must unhide in 0 B once L0 vacates it");
        assertEquals(0, arena.countActiveSpatialOverlaps());
        assertEquals(0, controller.cache().auditInvariants(l0Mask, ds).holeCount());
    }

    @Test
    void rollbackAfterMissingLruOnL0SkippedRefinementNeverUnhidesParentOverL0() {
        InMemoryHorizonArenaOracle arena = new InMemoryHorizonArenaOracle();
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
        ConfigurablePyramidDataSource ds = new ConfigurablePyramidDataSource();
        ds.superReady = true;
        ds.allowAllL1InBounds = true;

        // Frame 1: Admit L2 super-node at [0..3]x[0..3] ACTIVE from far range (maxActiveLod=2).
        LodDesiredField.CameraFieldInput farCam = cameraAt(-260.0, 32.0, 4, 64, 2);
        controller.stepFrame(1L, farCam, l0Mask, ds);
        long l2Key =
                PackedNodeKey.withTier(
                        PackedNodeKey.fromSection(2, 0, SURFACE_SEC_Y, 0), ResidencyTier.SUPER);
        assertTrue(arena.isActive(l2Key));

        // Frame 2: L0_LIVE arrives at (0,4,0) while sibling L1_2M (1,4,0) injects
        // OUTCOME_MISSING_LRU!
        long l0Key =
                PackedNodeKey.withTier(
                        PackedNodeKey.packLod0(0, SURFACE_SEC_Y, 0), ResidencyTier.L0_LIVE);
        arena.applyDelta(
                new CutSetDelta(
                        2L,
                        controller.worldEpoch(),
                        List.of(new UploadTicket(l0Key, 0, 0, false, false, false, 32, 0, 2L)),
                        null,
                        null,
                        null));
        l0Mask.setSectionState(0, SURFACE_SEC_Y, 0, true, false);
        long siblingL1 =
                PackedNodeKey.withTier(
                        PackedNodeKey.packLod0(1, SURFACE_SEC_Y, 0), ResidencyTier.L1_2M);
        arena.injectOneShotUploadOutcome(
                siblingL1, HorizonArenaPort.ApplyResult.OUTCOME_MISSING_LRU);

        LodDesiredField.CameraFieldInput nearCam = cameraAt(-60.0, 32.0, 4, 64, 2);
        controller.stepFrame(2L, nearCam, l0Mask, ds);
        assertEquals(
                0,
                arena.countActiveSpatialOverlaps(),
                "MISSING_LRU rollback on a split covering live L0 must NEVER unhide L2 parent over L0_LIVE");
        assertFalse(
                arena.isActive(l2Key),
                "L2 parent covering L0_LIVE must not be active after rollback");
    }

    @Test
    void movingFramePacingSkipsUnchangedL0ReconcileAndWakesInstantlyWithZeroOverlap() {
        InMemoryHorizonArenaOracle arena = new InMemoryHorizonArenaOracle();
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
        ConfigurablePyramidDataSource ds = new ConfigurablePyramidDataSource();
        ds.superReady = true;
        ds.allowAllL1InBounds = true;
        ds.revision = 1L;

        // Converge initial horizon around x=-520, z=64 (maxActiveLod=3, L0 live at chunk (-32, 4,
        // 4)).
        long initL0Key =
                PackedNodeKey.withTier(
                        PackedNodeKey.packLod0(-32, SURFACE_SEC_Y, 4), ResidencyTier.L0_LIVE);
        arena.applyDelta(
                new CutSetDelta(
                        1L,
                        controller.worldEpoch(),
                        List.of(new UploadTicket(initL0Key, 0, 0, false, false, false, 32, 0, 1L)),
                        null,
                        null,
                        null));
        l0Mask.setSectionState(-32, SURFACE_SEC_Y, 4, true, false);
        for (long f = 1L; f <= 8L; f++) {
            controller.stepFrame(f, cameraAt(-520.0, 64.0, 4, 64, 3), l0Mask, ds);
        }
        assertEquals(0, arena.countActiveSpatialOverlaps());
        long skipsBefore = controller.pacingState().skippedL0Reconciles();
        long coarsenSkipsBefore = controller.pacingState().skippedCoarsenSweeps();
        long refineSkipsBefore = controller.pacingState().skippedRefineSweeps();

        // Smooth sub-2m movement across 6 moving frames (0.20 m/frame) with unchanged l0Mask &
        // cache:
        // reconcileL0Precedence must skip in O(1), and full-cache coarsen/refine sweeps must pace
        // cleanly!
        for (int i = 1; i <= 6; i++) {
            LodDesiredField.CameraFieldInput movingCam =
                    cameraAt(-520.0 + i * 0.20, 64.0, 4, 64, 3);
            controller.stepFrame(10L + i, movingCam, l0Mask, ds);
            assertEquals(0, arena.countActiveSpatialOverlaps());
        }
        assertTrue(
                controller.pacingState().skippedL0Reconciles() > skipsBefore,
                "Unchanged l0Mask & cache must skip reconcileL0Precedence in O(1) on moving frames");
        assertTrue(
                controller.pacingState().skippedCoarsenSweeps() > coarsenSkipsBefore,
                "Sub-4m moving frames must pace full-cache collectCoarsenCandidates sweeps");
        assertTrue(
                controller.pacingState().skippedRefineSweeps() > refineSkipsBefore,
                "Sub-2m moving frames must pace full-cache admitPacedRefinements sweeps");

        // Instant 0-lag wakeup on the EXACT frame a new L0 section uploads into an active SUPER
        // node!
        long super3Key =
                PackedNodeKey.withTier(
                        PackedNodeKey.fromSection(3, 0, SURFACE_SEC_Y, 0), ResidencyTier.SUPER);
        assertTrue(
                arena.isActive(super3Key),
                "Target SUPER(shift=3) must be resident & active before L0 arrives");
        long newL0Key =
                PackedNodeKey.withTier(
                        PackedNodeKey.packLod0(0, SURFACE_SEC_Y, 0), ResidencyTier.L0_LIVE);
        arena.applyDelta(
                new CutSetDelta(
                        20L,
                        controller.worldEpoch(),
                        List.of(new UploadTicket(newL0Key, 0, 0, false, false, false, 32, 0, 20L)),
                        null,
                        null,
                        null));
        l0Mask.setSectionState(0, SURFACE_SEC_Y, 0, true, false);
        long fullScansBeforeL0Add = controller.rootScanner().fullScans();

        controller.stepFrame(20L, cameraAt(-518.6, 64.0, 4, 64, 3), l0Mask, ds);
        assertEquals(
                0,
                arena.countActiveSpatialOverlaps(),
                "O(1) L0 reconcile skip must wake on the EXACT frame l0Mask mutates (0 overlap lag)");
        assertFalse(
                arena.isActive(super3Key),
                "SUPER node straddling newly uploaded L0 section must hide/split immediately");
        assertEquals(
                fullScansBeforeL0Add,
                controller.rootScanner().fullScans(),
                "Adding a new live L0 section must NOT reset RootHorizonGridScanner to a full-grid scan");
    }
}
