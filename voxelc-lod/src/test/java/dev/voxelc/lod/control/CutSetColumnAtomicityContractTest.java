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
 * Phase 2 M2.1 red-lock contract tests for {@link CutSetMaskSolver} column-atomic LOD transitions
 * under warm-sprint Phase 6 upload capping ({@code WARM_SPRINT_PHASE6_UPLOAD_CAP = 48}).
 *
 * <p>Guarantees that no active {@code (sx, sz)} column is ever sliced across frames into mixed
 * macro LOD levels ({@code minLod != maxLod}), while preserving bounded-frame convergence and
 * upload-budget pacing.
 */
final class CutSetColumnAtomicityContractTest {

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

    /**
     * Exact {@code LodIntegrityAuditor} definition: scans every {@code ACTIVE} macro node ({@code
     * lod >= 1}), expands its horizontal {@code (1 << nodeShift)} footprint, and counts {@code (sx,
     * sz)} columns where {@code minLod != maxLod}.
     */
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
                140.0,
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

    private static LodDesiredField.CameraFieldInput cam(
            double x, double z, int rd, int horizon, int maxLod, int minSecY, int maxSecY) {
        return cam(x, z, rd, horizon, maxLod, minSecY, maxSecY, 1440, 1.5f);
    }

    @Test
    void warmSprintPhase6UploadCapNeverSplitsMultiYColumnIntoMixedLods() {
        InMemoryHorizonArenaOracle arena =
                new InMemoryHorizonArenaOracle(
                        new InMemoryHorizonArenaOracle.PoolCapacities(
                                4_000_000L, 400_000L, 32_768, 16_384, 32_768),
                        3,
                        true);
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);

        // 20 non-empty Y sections per column (sy = -4..15 -> 5 vertical L2 slices ny = -1..3;
        // 48 % 5 == 3 and 24 % 5 == 4). Warm up initial horizon around z=8, then sprint at 75 m/s
        // under warm Phase 6 upload cap (WARM_SPRINT_PHASE6_UPLOAD_CAP = 48) across L2 <-> L1
        // transitions so any cross-frame column slice immediately surfaces as mixedLodColumns > 0.
        MultiYColumnDataSource ds = new MultiYColumnDataSource(-4, 15);
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
        double z = 8.0;
        LodDesiredField.CameraFieldInput initCam = cam(8.0, z, 4, 14, 2, -4, 19);
        for (long f = 1L; f <= 8L; f++) {
            controller.stepFrame(f, initCam, l0Mask, ds);
        }

        controller.setFrameNonUrgentBudgetNanos(
                CutSetSolverPacingState.MAX_SHARED_WARM_SOLVE_BUDGET_NANOS);
        controller.setHostHorizSpeedMps(75.0);

        for (long frame = 9L; frame <= 44L; frame++) {
            z += 12.0;
            LodDesiredField.CameraFieldInput camera = cam(8.0, z, 4, 14, 2, -4, 19);
            controller.stepFrame(frame, camera, l0Mask, ds);

            MixedColumnAudit audit = auditMixedMacroColumns(controller.cache());
            assertEquals(
                    0,
                    audit.mixedColumnCount(),
                    "Frame "
                            + frame
                            + " sliced an active (sx,sz) column into mixed LODs under warm Phase 6"
                            + " upload cap: "
                            + audit.firstSample());
            assertEquals(
                    0,
                    arena.countActiveSpatialOverlaps(),
                    "Frame " + frame + " must maintain zero active spatial overlaps");
        }
    }

    @Test
    void fullPyramidWarmSprintNeverSplitsColumnAcrossAdjacentMacroLods() {
        InMemoryHorizonArenaOracle arena =
                new InMemoryHorizonArenaOracle(
                        new InMemoryHorizonArenaOracle.PoolCapacities(
                                4_000_000L, 400_000L, 32_768, 16_384, 32_768),
                        3,
                        true);
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        controller.setFrameNonUrgentBudgetNanos(
                CutSetSolverPacingState.MAX_SHARED_WARM_SOLVE_BUDGET_NANOS);
        controller.setHostHorizSpeedMps(75.0);

        // Full Overworld Y (-4..19) spans multiple vertical slices across L4 (ny=-1,0,1), L3, L2,
        // and L1.
        MultiYColumnDataSource ds = new MultiYColumnDataSource(-4, 19);
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();

        double z = 8.0;
        for (long frame = 1L; frame <= 40L; frame++) {
            z += 12.0;
            LodDesiredField.CameraFieldInput camera = cam(8.0, z, 4, 64, 4, -4, 19);
            controller.stepFrame(frame, camera, l0Mask, ds);

            MixedColumnAudit audit = auditMixedMacroColumns(controller.cache());
            assertEquals(
                    0,
                    audit.mixedColumnCount(),
                    "Full-pyramid frame "
                            + frame
                            + " produced mixed-LOD column under warm Phase 6 upload cap: "
                            + audit.firstSample());
            assertEquals(
                    0,
                    arena.countActiveSpatialOverlaps(),
                    "Full-pyramid frame " + frame + " must maintain zero active spatial overlaps");
        }
    }

    @Test
    void boundedWarmPacingConvergesToExpectedLodRingWithoutStalling() {
        InMemoryHorizonArenaOracle arena =
                new InMemoryHorizonArenaOracle(
                        new InMemoryHorizonArenaOracle.PoolCapacities(
                                2_000_000L, 200_000L, 16_384, 8_192, 16_384),
                        3,
                        true);
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        // Deterministic upload-paced convergence without wall-clock JIT jitter on cold JVMs.
        controller.pacingState().setSoftNonUrgentBudgetNanos(0L);

        // Positive control: single non-empty Y section (sy = 0) with r1 (~10.7c) strictly inside
        // horizon (20c) verifies solver forward progress and bounded-frame convergence to inner
        // LOD 1 + outer LOD 2 rings without stalling.
        MultiYColumnDataSource ds = new MultiYColumnDataSource(0, 0);
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
        LodDesiredField.CameraFieldInput camera = cam(8.0, 8.0, 4, 20, 2, 0, 3, 720, 3.0f);

        boolean converged = false;
        int totalUploads = 0;
        for (long frame = 1L; frame <= 120L; frame++) {
            NestedMonotoneResidencyController.StepResult res =
                    controller.stepFrame(frame, camera, l0Mask, ds);
            totalUploads += res.emittedDelta().uploads().size();
            MixedColumnAudit audit = auditMixedMacroColumns(controller.cache());
            assertEquals(
                    0,
                    audit.mixedColumnCount(),
                    "Positive control frame "
                            + frame
                            + " had mixed LOD column: "
                            + audit.firstSample());
            if (!res.hasPendingWork() && frame >= 4L) {
                converged = true;
                break;
            }
        }

        assertTrue(converged, "Solver must converge within 120 bounded warm frames");
        assertTrue(totalUploads > 0, "Solver must emit uploads while converging horizon");

        int activeL1Count = 0;
        int activeL2Count = 0;
        for (PyramidResidencyCache.NodeEntry e : controller.cache().allEntries()) {
            if (e.state != PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                continue;
            }
            if (e.lodLevel == 1) {
                activeL1Count++;
            } else if (e.lodLevel == 2) {
                activeL2Count++;
            }
        }
        assertTrue(
                activeL1Count > 0,
                "Inner ring must converge to ACTIVE LOD 1 sections; got " + activeL1Count);
        assertTrue(
                activeL2Count > 0,
                "Outer ring must retain ACTIVE LOD 2 super-nodes; got " + activeL2Count);

        PyramidResidencyCache.InvariantAudit inv = controller.cache().auditInvariants(l0Mask, ds);
        assertTrue(inv.isClean(), "Converged residency cache must satisfy all invariants: " + inv);
        assertEquals(0, arena.countActiveSpatialOverlaps());
        assertFalse(controller.cache().allEntries().isEmpty());
    }
}
