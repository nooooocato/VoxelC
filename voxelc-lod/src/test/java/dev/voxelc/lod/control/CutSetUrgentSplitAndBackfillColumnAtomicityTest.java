package dev.voxelc.lod.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.harness.InMemoryHorizonArenaOracle;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Phase 3 M3.1 red-lock contract tests for {@link CutSetMaskSolver} column atomicity across urgent
 * straddler splits, vacated-L0 sub-cell backfill ({@code fillMissingSubCells}), and multi-{@code
 * ny} refinement when a child super-node overlaps live {@code L0} ({@code cov == PARTIAL}).
 */
final class CutSetUrgentSplitAndBackfillColumnAtomicityTest {

    private static final class MultiYColumnDataSource implements PyramidDataSource {
        private final int minSy;
        private final int maxSy;
        private final VclodV5Codec.PageNodeEntry template;

        MultiYColumnDataSource(int minSy, int maxSy) {
            this.minSy = minSy;
            this.maxSy = maxSy;
            int w0 = QuadData.packWord0Raw(0, 0, 0, 16, 16, QuadDirection.UP.dir(), 0xF0, true);
            int w1 = QuadData.packWord1Raw(15, false, false, 9, 0, 2);
            this.template =
                    new VclodV5Codec.PageNodeEntry(
                            PackedNodeKey.pack(2, 0, 0, 0),
                            (byte) 2,
                            (byte) 0x0F,
                            (byte) 0xF0,
                            (short) 0x7FFF,
                            (short) 0,
                            (short) 16,
                            new int[] {w0, w1},
                            new int[0],
                            new int[] {0xFF66AA33},
                            new byte[0],
                            false,
                            0,
                            0);
        }

        @Override
        public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
            if (tier == ResidencyTier.L1_1M) {
                return false;
            }
            return hasNonEmptyTerrainInBounds(canonicalNodeKey);
        }

        @Override
        public int deltaXzU8(long canonicalNodeKey) {
            return 0;
        }

        @Override
        public int deltaYU8(long canonicalNodeKey) {
            return 0;
        }

        @Override
        public int estimatedVoxelQuads(long canonicalNodeKey, ResidencyTier tier) {
            return 8;
        }

        @Override
        public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
            return 0;
        }

        @Override
        public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
            return template;
        }

        @Override
        public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
            int sy0 = PackedNodeKey.originSectionY(canonicalNodeKey);
            int sy1 = sy0 + PackedNodeKey.extentSections(canonicalNodeKey);
            return sy1 > minSy && sy0 <= maxSy;
        }

        @Override
        public long dataRevision() {
            return 1L;
        }
    }

    private record MixedColumnAudit(int mixedColumnCount, String firstSample) {}

    private static MixedColumnAudit auditMixedMacroColumns(PyramidResidencyCache cache) {
        Map<Long, Integer> minLodByCol = new HashMap<>(512);
        Map<Long, Integer> maxLodByCol = new HashMap<>(512);
        List<PyramidResidencyCache.NodeEntry> entries = cache.allEntries();
        for (int i = 0, n = entries.size(); i < n; i++) {
            PyramidResidencyCache.NodeEntry e = entries.get(i);
            if (e.state != PyramidResidencyCache.NodeResidencyState.ACTIVE || e.lodLevel < 1) {
                continue;
            }
            int sx0 = PackedNodeKey.originSectionX(e.canonicalKey);
            int sz0 = PackedNodeKey.originSectionZ(e.canonicalKey);
            int span = 1 << Math.clamp(e.nodeShift, 0, 4);
            for (int dz = 0; dz < span; dz++) {
                for (int dx = 0; dx < span; dx++) {
                    long colKey = PackedNodeKey.columnKey(0, sx0 + dx, sz0 + dz);
                    minLodByCol.merge(colKey, e.lodLevel, Math::min);
                    maxLodByCol.merge(colKey, e.lodLevel, Math::max);
                }
            }
        }
        int mixed = 0;
        String firstSample = "";
        for (Map.Entry<Long, Integer> entry : minLodByCol.entrySet()) {
            int minL = entry.getValue();
            int maxL = maxLodByCol.getOrDefault(entry.getKey(), minL);
            if (minL != maxL) {
                mixed++;
                if (firstSample.isEmpty()) {
                    long ck = entry.getKey();
                    firstSample =
                            "col=("
                                    + PackedNodeKey.originSectionX(ck)
                                    + ","
                                    + PackedNodeKey.originSectionZ(ck)
                                    + ") minLod="
                                    + minL
                                    + " maxLod="
                                    + maxL;
                }
            }
        }
        return new MixedColumnAudit(mixed, firstSample);
    }

    private static boolean hasActiveMacroOverlappingSection(
            PyramidResidencyCache cache, int sx, int sy, int sz) {
        List<PyramidResidencyCache.NodeEntry> entries = cache.allEntries();
        for (int i = 0, n = entries.size(); i < n; i++) {
            PyramidResidencyCache.NodeEntry e = entries.get(i);
            if (e.state != PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                continue;
            }
            int x0 = PackedNodeKey.originSectionX(e.canonicalKey);
            int y0 = PackedNodeKey.originSectionY(e.canonicalKey);
            int z0 = PackedNodeKey.originSectionZ(e.canonicalKey);
            int ext = PackedNodeKey.extentSections(e.canonicalKey);
            if (sx >= x0
                    && sx < x0 + ext
                    && sy >= y0
                    && sy < y0 + ext
                    && sz >= z0
                    && sz < z0 + ext) {
                return true;
            }
        }
        return false;
    }

    private static InMemoryHorizonArenaOracle newArena() {
        return new InMemoryHorizonArenaOracle(
                new InMemoryHorizonArenaOracle.PoolCapacities(
                        4_000_000L, 400_000L, 32_768, 16_384, 32_768),
                3,
                true);
    }

    private static LodDesiredField.CameraFieldInput cam(
            double x,
            double z,
            int rd,
            int horizon,
            int maxLod,
            int minSecY,
            int maxSecY,
            int viewportHeight,
            float errorPx) {
        return new LodDesiredField.CameraFieldInput(
                x,
                96.0,
                z,
                0.0,
                0.0,
                1.0,
                70.0f,
                70.0f,
                viewportHeight,
                errorPx,
                rd,
                horizon,
                false,
                1.0f,
                12.0f,
                maxLod,
                minSecY,
                maxSecY,
                false);
    }

    @Test
    void urgentStraddlerSplitSplitsVerticalNySiblingsAtomicallyWithoutMixedLod() {
        InMemoryHorizonArenaOracle arena = newArena();
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        controller.pacingState().setSoftNonUrgentBudgetNanos(0L);

        // Two vertical L2 slices: ny=0 (sy=0..3, deep underground) and ny=1 (sy=4..7, surface).
        // With viewportHeight=720, errorPx=3.0f, r1 is ~171 m, so L2 column (nx=0, nz=3)
        // (sx=0..3, sz=12..15, nearest dist ~184 m) settles as ACTIVE L2 on both ny=0 and ny=1.
        MultiYColumnDataSource ds = new MultiYColumnDataSource(0, 7);
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
        LodDesiredField.CameraFieldInput camera = cam(8.0, 8.0, 4, 20, 2, 0, 7, 720, 3.0f);

        long frame = 1L;
        for (int i = 0; i < 20; i++) {
            controller.stepFrame(frame++, camera, l0Mask, ds);
        }

        long l2Ny0 = PackedNodeKey.withTier(PackedNodeKey.pack(2, 0, 3, 0), ResidencyTier.SUPER);
        long l2Ny1 = PackedNodeKey.withTier(PackedNodeKey.pack(2, 0, 3, 1), ResidencyTier.SUPER);
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l2Ny0).state,
                "Precondition: deep ny=0 L2 slice must start ACTIVE");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l2Ny1).state,
                "Precondition: surface ny=1 L2 slice must start ACTIVE");

        // Trigger urgentSplitNodes ONLY on surface ny=1 (cov == PARTIAL), while deep ny=0 keeps
        // cov == NONE.
        l0Mask.setSectionState(0, 4, 12, true, false);

        for (int step = 0; step < 6; step++) {
            controller.stepFrame(frame++, camera, l0Mask, ds);
            MixedColumnAudit audit = auditMixedMacroColumns(controller.cache());
            assertEquals(
                    0,
                    audit.mixedColumnCount(),
                    "Urgent straddler split on surface ny=1 must split vertical ny=0 sibling"
                            + " atomically without mixing ACTIVE L2 and ACTIVE L1_2M (step "
                            + step
                            + "): "
                            + audit.firstSample());
            assertFalse(
                    hasActiveMacroOverlappingSection(controller.cache(), 0, 4, 12),
                    "Urgent straddler split must eliminate active macro overlap on live L0");
            assertEquals(0, arena.countActiveSpatialOverlaps());
        }
    }

    @Test
    void fillMissingSubCellsDoesNotMixActiveCoarseAndSplitFineAcrossVerticalSy() {
        InMemoryHorizonArenaOracle arena = newArena();
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        controller.pacingState().setSoftNonUrgentBudgetNanos(0L);

        // Single L3 vertical slice ny=0 (sy=0..7) spans two vertical L2 sub-cells:
        //   lower sy=0..3 (ny_l2=0) and upper sy=4..7 (ny_l2=1).
        // L3 column (nx=0, nz=2) covers sx=0..7, sz=16..23 (nearest dist = 248 m).
        // With viewportHeight=720, errorPx=3.0f, r1 ~ 171 m and r2 ~ 342 m, so this L3 column
        // sits strictly in the L2 ring (refines L3 -> L2, NOT L2 -> L1).
        MultiYColumnDataSource ds = new MultiYColumnDataSource(0, 7);
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
        LodDesiredField.CameraFieldInput camera = cam(8.0, 8.0, 4, 32, 3, 0, 7, 720, 3.0f);

        // Fill sub-quadrant (sx=0..3, sy=0..7, sz=16..19) completely with live L0 so L3 (3,0,2,0)
        // settles DORMANT_HIDDEN with hadL0SkippedChild=true and ACTIVE L2 siblings in the other 3
        // quadrants.
        for (int sx = 0; sx < 4; sx++) {
            for (int sz = 16; sz < 20; sz++) {
                for (int sy = 0; sy < 8; sy++) {
                    l0Mask.setSectionState(sx, sy, sz, true, false);
                }
            }
        }

        long frame = 1L;
        for (int i = 0; i < 30; i++) {
            controller.stepFrame(frame++, camera, l0Mask, ds);
        }

        long l3Key = PackedNodeKey.withTier(PackedNodeKey.pack(3, 0, 2, 0), ResidencyTier.SUPER);
        PyramidResidencyCache.NodeEntry l3Entry = controller.cache().entry(l3Key);
        assertTrue(
                l3Entry != null
                        && l3Entry.state == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN
                        && l3Entry.hadL0SkippedChild,
                "Precondition: L3 parent must be DORMANT_HIDDEN with hadL0SkippedChild=true");

        // Vacate L0 from the entire quadrant EXCEPT one upper section (0, 4, 16):
        //   upper L2 sub-cell (2, 0, 4, 1) -> cov == PARTIAL (splits to L1_2M)
        //   lower L2 sub-cell (2, 0, 4, 0) -> cov == NONE and missing (triggers
        //   parentsWithVacatedL0 -> fillMissingSubCells!)
        for (int sx = 0; sx < 4; sx++) {
            for (int sz = 16; sz < 20; sz++) {
                l0Mask.removeColumn(sx, sz);
            }
        }
        l0Mask.setSectionState(0, 4, 16, true, false);

        for (int step = 0; step < 6; step++) {
            controller.stepFrame(frame++, camera, l0Mask, ds);
            MixedColumnAudit audit = auditMixedMacroColumns(controller.cache());
            assertEquals(
                    0,
                    audit.mixedColumnCount(),
                    "fillMissingSubCells must never commit ACTIVE L2 (sy=0..3) alongside ACTIVE"
                            + " L1_2M (sy=4..7) in the same horizontal sub-column (step "
                            + step
                            + "): "
                            + audit.firstSample());
            assertFalse(
                    hasActiveMacroOverlappingSection(controller.cache(), 0, 4, 16),
                    "Backfilled sub-column must never overlap remaining live L0 section");
            assertEquals(0, arena.countActiveSpatialOverlaps());
        }
    }

    @Test
    void refineColumnGroupWithPartialL0ChildDoesNotDeadlockRingMis() {
        InMemoryHorizonArenaOracle arena = newArena();
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        controller.pacingState().setSoftNonUrgentBudgetNanos(0L);

        // Two vertical L3 slices: ny=-1 (sy=-8..-1, cov == NONE) and ny=0 (sy=0..7, where child
        // L2 (2, 0, 2, 1) has cov == PARTIAL due to live L0 at (0, 4, 8)).
        // Start with camera far away so column (nx=0, nz=1) settles cleanly as ACTIVE L3 on both
        // ny=-1 and ny=0, then move camera so column (0, 1) sits strictly inside r2 (desiredLod <=
        // 2) while L0 arrives on (0, 4, 8).
        MultiYColumnDataSource ds = new MultiYColumnDataSource(-8, 7);
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
        LodDesiredField.CameraFieldInput farCam = cam(8.0, -360.0, 4, 48, 3, -8, 7, 720, 3.0f);

        long frame = 1L;
        for (int i = 0; i < 30; i++) {
            controller.stepFrame(frame++, farCam, l0Mask, ds);
        }

        long l3Neg = PackedNodeKey.withTier(PackedNodeKey.pack(3, 0, 1, -1), ResidencyTier.SUPER);
        long l3Zero = PackedNodeKey.withTier(PackedNodeKey.pack(3, 0, 1, 0), ResidencyTier.SUPER);
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l3Neg).state,
                "Precondition: L3 ny=-1 must start ACTIVE");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l3Zero).state,
                "Precondition: L3 ny=0 must start ACTIVE");

        // Move camera near column (0, 1) (z=8 -> dist to sz=8..15 is 120 m << r2 ~ 342 m) and add
        // live L0 at (0, 4, 8) so child L2 (2, 0, 2, 1) has cov == PARTIAL while sibling slices
        // have cov == NONE.
        LodDesiredField.CameraFieldInput nearCam = cam(8.0, 8.0, 4, 48, 3, -8, 7, 720, 3.0f);
        l0Mask.setSectionState(0, 4, 8, true, false);

        for (int step = 0; step < 4; step++) {
            controller.stepFrame(frame++, nearCam, l0Mask, ds);
            MixedColumnAudit audit = auditMixedMacroColumns(controller.cache());
            assertEquals(
                    0,
                    audit.mixedColumnCount(),
                    "Refining multi-ny L3 column with PARTIAL L0 child must never mix ACTIVE macro"
                            + " LODs on frame "
                            + step
                            + ": "
                            + audit.firstSample());
            assertFalse(
                    hasActiveMacroOverlappingSection(controller.cache(), 0, 4, 8),
                    "Active macro nodes must never overlap live L0 at (0,4,8) on frame " + step);
            assertEquals(0, arena.countActiveSpatialOverlaps());
        }

        PyramidResidencyCache.NodeEntry negAfter = controller.cache().entry(l3Neg);
        PyramidResidencyCache.NodeEntry zeroAfter = controller.cache().entry(l3Zero);
        assertFalse(
                negAfter != null
                        && negAfter.state == PyramidResidencyCache.NodeResidencyState.ACTIVE,
                "L3 ny=-1 inside r2 must converge off ACTIVE L3 within <= 4 frames (no ringMis"
                        + " deadlock)");
        assertFalse(
                zeroAfter != null
                        && zeroAfter.state == PyramidResidencyCache.NodeResidencyState.ACTIVE,
                "L3 ny=0 inside r2 must converge off ACTIVE L3 within <= 4 frames (no ringMis"
                        + " deadlock)");
    }

    @Test
    void pureNoneMultiNyColumnRefinesAndCoarsensAtomically() {
        InMemoryHorizonArenaOracle arena = newArena();
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        controller.pacingState().setSoftNonUrgentBudgetNanos(0L);

        // Start far enough that column (0, 1) (z=128..256, dist ~400 m > r2 ~ 342 m) settles as
        // ACTIVE L3 on both ny=-1 and ny=0.
        MultiYColumnDataSource ds = new MultiYColumnDataSource(-8, 7);
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
        LodDesiredField.CameraFieldInput farCam = cam(8.0, -280.0, 4, 40, 3, -8, 7, 720, 3.0f);

        long frame = 1L;
        for (int i = 0; i < 30; i++) {
            controller.stepFrame(frame++, farCam, l0Mask, ds);
            assertEquals(0, auditMixedMacroColumns(controller.cache()).mixedColumnCount());
        }

        long l3Neg = PackedNodeKey.withTier(PackedNodeKey.pack(3, 0, 1, -1), ResidencyTier.SUPER);
        long l3Zero = PackedNodeKey.withTier(PackedNodeKey.pack(3, 0, 1, 0), ResidencyTier.SUPER);
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l3Neg).state);
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l3Zero).state);

        // Move camera onto column (0, 1) (z=128 -> nearest dist = 0 m << r2) so it is prioritized
        // first and refines atomically off ACTIVE L3 across both ny=-1 and ny=0.
        LodDesiredField.CameraFieldInput nearCam = cam(8.0, 128.0, 4, 40, 3, -8, 7, 720, 3.0f);
        for (int i = 0; i < 20; i++) {
            controller.stepFrame(frame++, nearCam, l0Mask, ds);
            MixedColumnAudit audit = auditMixedMacroColumns(controller.cache());
            assertEquals(
                    0,
                    audit.mixedColumnCount(),
                    "Pure-NONE refine must keep mixedLodCols == 0: " + audit.firstSample());
            assertEquals(0, arena.countActiveSpatialOverlaps());
        }
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                controller.cache().entry(l3Neg).state,
                "Pure-NONE L3 ny=-1 must refine to DORMANT_HIDDEN");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                controller.cache().entry(l3Zero).state,
                "Pure-NONE L3 ny=0 must refine to DORMANT_HIDDEN");

        // Retreat camera back past r2 + coarsen hysteresis -> both ny=-1 and ny=0 coarsen back to
        // ACTIVE L3 atomically.
        for (int i = 0; i < 20; i++) {
            controller.stepFrame(frame++, farCam, l0Mask, ds);
            MixedColumnAudit audit = auditMixedMacroColumns(controller.cache());
            assertEquals(
                    0,
                    audit.mixedColumnCount(),
                    "Pure-NONE coarsen must keep mixedLodCols == 0: " + audit.firstSample());
            assertEquals(0, arena.countActiveSpatialOverlaps());
        }
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l3Neg).state,
                "Pure-NONE L3 ny=-1 must coarsen back to ACTIVE L3");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l3Zero).state,
                "Pure-NONE L3 ny=0 must coarsen back to ACTIVE L3");
        assertTrue(controller.cache().auditInvariants(l0Mask, ds).isClean());
    }
}
