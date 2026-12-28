package dev.voxelc.lod.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
 * Phase 3 M3.1 red-lock contract tests for {@link CutSetMaskSolver} and {@link
 * CutSetColumnAtomicityPlanner} warm-cruise per-frame upload pacing under column atomicity.
 *
 * <p>Guarantees that warm interleaved cruise frames ({@code REFINE_AND_RETENTION} / {@code
 * COARSEN_AND_HANDOFF} with {@code solveDeadlineNanos > 0L}) NEVER emit unbounded multi-{@code ny}
 * upload bursts ({@code > 48} uploads in a single frame) during tall {@code L2 -> L1} column
 * refinement or straddling root admission, while STILL maintaining {@code mixedLodCols == 0} on
 * every intermediate frame and converging cleanly over subsequent frames.
 */
final class CutSetWarmCruiseAtomicPacingBudgetContractTest {

    private static final int MAX_WARM_CRUISE_UPLOADS_PER_FRAME = 48;

    private static final class TallTerrainDataSource implements PyramidDataSource {
        private final int minSy;
        private final int maxSy;
        private final VclodV5Codec.PageNodeEntry template;

        TallTerrainDataSource(int minSy, int maxSy) {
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

    private static InMemoryHorizonArenaOracle newArena() {
        return new InMemoryHorizonArenaOracle(
                new InMemoryHorizonArenaOracle.PoolCapacities(
                        8_000_000L, 800_000L, 32_768, 16_384, 32_768),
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

    private static LodDesiredField.CameraFieldInput cam(
            double x, double z, int rd, int horizon, int maxLod, int minSecY, int maxSecY) {
        return cam(x, z, rd, horizon, maxLod, minSecY, maxSecY, 1440, 1.5f);
    }

    @Test
    void warmInterleavedCruiseRefineNeverEmitsUnboundedMultiNyUploadBurst() {
        InMemoryHorizonArenaOracle arena = newArena();
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        controller.pacingState().setSoftNonUrgentBudgetNanos(0L);

        // 3 vertical L2 slices (ny=-1, 0, 1 covering sy=-4..7 -> 192 non-empty L1_2M sections per
        // single 4x4 L2 column).
        TallTerrainDataSource ds = new TallTerrainDataSource(-4, 7);
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();

        // Warm up with camera at z=-80 and horizon=28 (z in [-528..+368], r1 ~ 171 m) so target
        // column (nx=0, nz=3) (sz=12..15, z=192..256, dist=272 m > r1) settles as ACTIVE L2 on all
        // 3 ny slices and the entire refineCam horizon is already resident (zero root backlog).
        LodDesiredField.CameraFieldInput initCam = cam(8.0, -80.0, 2, 28, 2, -4, 7, 720, 3.0f);
        long frame = 1L;
        for (int i = 0; i < 32; i++) {
            controller.stepFrame(frame++, initCam, l0Mask, ds);
        }

        long l2Neg = PackedNodeKey.withTier(PackedNodeKey.pack(2, 0, 3, -1), ResidencyTier.SUPER);
        long l2Zero = PackedNodeKey.withTier(PackedNodeKey.pack(2, 0, 3, 0), ResidencyTier.SUPER);
        long l2Pos = PackedNodeKey.withTier(PackedNodeKey.pack(2, 0, 3, 1), ResidencyTier.SUPER);
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l2Neg).state,
                "Precondition: L2 ny=-1 must start ACTIVE");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l2Zero).state,
                "Precondition: L2 ny=0 must start ACTIVE");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l2Pos).state,
                "Precondition: L2 ny=1 must start ACTIVE");

        // Switch to calm warm interleaved cruise (REFINE_AND_RETENTION + warm strict deadline).
        controller.setHostHorizSpeedMps(15.0);
        controller.setCruiseSolverPhase(
                CutSetSolverPacingState.CruiseSolverPhase.REFINE_AND_RETENTION);
        controller.setFrameNonUrgentBudgetNanos(
                CutSetSolverPacingState.MAX_SHARED_WARM_SOLVE_BUDGET_NANOS);

        // Move camera to z=120 with horizon=14 (z in [-104..+344], 100% inside warmed horizon) so
        // column (0, 3) (dist=72 m << r1) immediately triggers multi-ny L2 -> L1 refinement.
        LodDesiredField.CameraFieldInput refineCam = cam(8.0, 120.0, 2, 14, 2, -4, 7, 720, 3.0f);

        int maxUploadsInSingleFrame = 0;
        int totalUploads = 0;
        boolean targetConvergedToL1 = false;
        for (int step = 0; step < 96; step++) {
            NestedMonotoneResidencyController.StepResult res =
                    controller.stepFrame(frame++, refineCam, l0Mask, ds);
            int uploadsThisFrame = res.emittedDelta().uploads().size();
            maxUploadsInSingleFrame = Math.max(maxUploadsInSingleFrame, uploadsThisFrame);
            totalUploads += uploadsThisFrame;

            assertTrue(
                    uploadsThisFrame <= MAX_WARM_CRUISE_UPLOADS_PER_FRAME,
                    "Warm REFINE_AND_RETENTION cruise frame "
                            + step
                            + " emitted unbounded multi-ny upload burst: "
                            + uploadsThisFrame
                            + " > "
                            + MAX_WARM_CRUISE_UPLOADS_PER_FRAME);

            MixedColumnAudit audit = auditMixedMacroColumns(controller.cache());
            assertEquals(
                    0,
                    audit.mixedColumnCount(),
                    "Warm cruise staged/paced refinement must preserve mixedLodCols == 0 on every"
                            + " intermediate frame (step "
                            + step
                            + "): "
                            + audit.firstSample());
            assertEquals(0, arena.countActiveSpatialOverlaps());

            if (controller.cache().entry(l2Neg).state
                            == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN
                    && controller.cache().entry(l2Zero).state
                            == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN
                    && controller.cache().entry(l2Pos).state
                            == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN) {
                targetConvergedToL1 = true;
                break;
            }
        }

        assertTrue(totalUploads > 0, "Warm cruise refinement must make forward upload progress");
        assertTrue(
                targetConvergedToL1,
                "Tall 3-slice L2 column must converge cleanly to L1_2M under warm cruise pacing"
                        + " (maxUploadsInSingleFrame="
                        + maxUploadsInSingleFrame
                        + ")");
    }

    @Test
    void warmCruiseRootAdmissionRespectsPerFrameUploadCapAndColumnAtomicity() {
        InMemoryHorizonArenaOracle arena = newArena();
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        TallTerrainDataSource ds = new TallTerrainDataSource(-4, 7);

        // Seed 16 straddling L2 root columns covering the entire 8-chunk horizon (nx in [-2..1],
        // nz in [-2..1]) where each 4x4 column has 1 live L0 section in ny=1 (sy=4), forcing
        // admitColumnAtomicBootstrapSplit across all 3 vertical slices (ny=-1, 0, 1 -> 194 uploads
        // per column if unpaced!).
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
        for (int nx = -2; nx <= 1; nx++) {
            for (int nz = -2; nz <= 1; nz++) {
                l0Mask.setSectionState(nx << 2, 4, nz << 2, true, false);
            }
        }

        controller.setHostHorizSpeedMps(15.0);
        controller.setCruiseSolverPhase(
                CutSetSolverPacingState.CruiseSolverPhase.COARSEN_AND_HANDOFF);
        controller.setFrameNonUrgentBudgetNanos(
                CutSetSolverPacingState.MAX_SHARED_WARM_SOLVE_BUDGET_NANOS);

        LodDesiredField.CameraFieldInput camera = cam(8.0, 8.0, 2, 8, 2, -4, 7);

        int totalUploads = 0;
        for (long frame = 1L; frame <= 24L; frame++) {
            NestedMonotoneResidencyController.StepResult res =
                    controller.stepFrame(frame, camera, l0Mask, ds);
            int uploadsThisFrame = res.emittedDelta().uploads().size();
            totalUploads += uploadsThisFrame;

            assertTrue(
                    uploadsThisFrame <= MAX_WARM_CRUISE_UPLOADS_PER_FRAME,
                    "Warm cruise root admission frame "
                            + frame
                            + " exceeded per-frame upload cap: "
                            + uploadsThisFrame
                            + " > "
                            + MAX_WARM_CRUISE_UPLOADS_PER_FRAME);

            MixedColumnAudit audit = auditMixedMacroColumns(controller.cache());
            assertEquals(
                    0,
                    audit.mixedColumnCount(),
                    "Warm cruise root admission must preserve mixedLodCols == 0 on every"
                            + " intermediate frame (frame "
                            + frame
                            + "): "
                            + audit.firstSample());
            assertEquals(0, arena.countActiveSpatialOverlaps());
        }

        assertTrue(
                totalUploads > 0,
                "Warm cruise root admission must make forward progress across 24 frames");
    }

    @Test
    void bootstrapFullPhaseAllowsSingleColumnAtomicAdmissionWithoutStalling() {
        InMemoryHorizonArenaOracle arena = newArena();
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        // Initial bootstrap: solveDeadlineNanos == 0L and CruiseSolverPhase.FULL.
        controller.setCruiseSolverPhase(CutSetSolverPacingState.CruiseSolverPhase.FULL);
        controller.setFrameNonUrgentBudgetNanos(0L);
        controller.pacingState().setSoftNonUrgentBudgetNanos(0L);

        // Tall 3-slice L2 column (ny=-1, 0, 1 -> 192 L1_2M sections) with camera right on top.
        TallTerrainDataSource ds = new TallTerrainDataSource(-4, 7);
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
        LodDesiredField.CameraFieldInput farCam = cam(8.0, -240.0, 2, 32, 2, -4, 7);

        long frame = 1L;
        for (int i = 0; i < 16; i++) {
            controller.stepFrame(frame++, farCam, l0Mask, ds);
        }

        long l2Neg = PackedNodeKey.withTier(PackedNodeKey.pack(2, 0, 3, -1), ResidencyTier.SUPER);
        long l2Zero = PackedNodeKey.withTier(PackedNodeKey.pack(2, 0, 3, 0), ResidencyTier.SUPER);
        long l2Pos = PackedNodeKey.withTier(PackedNodeKey.pack(2, 0, 3, 1), ResidencyTier.SUPER);
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l2Neg).state);
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l2Zero).state);
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l2Pos).state);

        // Move close under FULL bootstrap mode -> at least one tall 3-slice L2 column refines
        // atomically in a single step without stalling.
        LodDesiredField.CameraFieldInput nearCam = cam(8.0, 120.0, 2, 32, 2, -4, 7);
        NestedMonotoneResidencyController.StepResult stepRes =
                controller.stepFrame(frame++, nearCam, l0Mask, ds);

        assertTrue(
                stepRes.emittedDelta().uploads().size() >= 192,
                "Bootstrap FULL phase must allow single-column atomic refine (192 sections) in 1"
                        + " step without stalling; got "
                        + stepRes.emittedDelta().uploads().size());
        assertEquals(
                0,
                auditMixedMacroColumns(controller.cache()).mixedColumnCount(),
                "Bootstrap FULL atomic refine must maintain mixedLodCols == 0");
        assertEquals(0, arena.countActiveSpatialOverlaps());
        assertTrue(controller.cache().auditInvariants(l0Mask, ds).isClean());
    }
}
