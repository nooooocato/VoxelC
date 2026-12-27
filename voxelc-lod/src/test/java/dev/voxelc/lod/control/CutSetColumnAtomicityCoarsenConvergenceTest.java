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
 * Regression tests for Bug 1 ({@code submergedSeafloor} {@code ringMis=351}): column-atomic
 * coarsening convergence across interleaved {@link CutSetSolverPacingState.CruiseSolverPhase}
 * frames, dirty-super COW refreshes arriving on {@code L0_MASK_RECONCILE_ONLY} ticks, and
 * pressure-driven coarsening alongside {@code hiddenEmptyRefined} siblings.
 */
final class CutSetColumnAtomicityCoarsenConvergenceTest {

    private static final float RING_HYST_MARGIN = 48.0f;

    @Test
    void truncatedTeleportCoarsenPreservesPendingWorkAcrossInterleavedPhasesAndConverges() {
        InMemoryHorizonArenaOracle arena =
                new InMemoryHorizonArenaOracle(
                        new InMemoryHorizonArenaOracle.PoolCapacities(
                                16_000_000L, 400_000L, 262_144, 65_536, 262_144),
                        3,
                        true);
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        controller.pacingState().setSoftNonUrgentBudgetNanos(0L);
        controller.rootScanner().setFallbackTimeBudgetNanos(0L);

        PyramidTestSource ds = new PyramidTestSource(-4, 11);
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();

        // 1. Converge at z=+400 (rd=8, horizon=64, 720p) so >128 ACTIVE L2 slots exist under
        //    DORMANT_HIDDEN L3 parents (including sx=-8, sy=4, sz=60).
        LodDesiredField.CameraFieldInput northCam = cam(8.0, 118.0, 400.0);
        long frame = 1L;
        for (int i = 0; i < 300; i++, frame++) {
            NestedMonotoneResidencyController.StepResult r =
                    controller.stepFrame(frame, northCam, l0Mask, ds);
            if (!r.hasPendingWork() && i >= 20) {
                break;
            }
        }
        int activeL2Before = countActiveAtLod(controller.cache(), 2);
        assertTrue(
                activeL2Before > 128,
                "Expected >128 ACTIVE L2 slots before teleport, got " + activeL2Before);

        // Let sprintFlightHoldFrames decay to 0 while stationary at northCam.
        for (int i = 0; i < 40; i++, frame++) {
            controller.stepFrame(frame, northCam, l0Mask, ds);
        }

        // 2. Teleport to submergedSeafloor (-95, 54, -135) where hundreds of DORMANT_HIDDEN L3/L2
        //    slices must coarsen back from L2 -> L3. Simulate an interleaved REFINE_AND_RETENTION
        //    and L0_MASK_RECONCILE_ONLY frame before coarsening drains: BOTH MUST keep
        //    hasPendingWork=true so SectionResidencyCoordinator never latches canSkipSteadyStep!
        LodDesiredField.CameraFieldInput seafloorCam = cam(-95.0, 54.0, -135.0);
        controller.setHostHorizSpeedMps(0.0);
        controller.setCruiseSolverPhase(
                CutSetSolverPacingState.CruiseSolverPhase.REFINE_AND_RETENTION);
        NestedMonotoneResidencyController.StepResult skippedPhaseStep =
                controller.stepFrame(frame++, seafloorCam, l0Mask, ds);
        assertTrue(
                skippedPhaseStep.hasPendingWork(),
                "REFINE_AND_RETENTION frame skipping a needed coarsen sweep after teleport MUST"
                        + " keep hasPendingWork=true so SectionResidencyCoordinator never latches"
                        + " canSkipSteadyStep");

        controller.setCruiseSolverPhase(
                CutSetSolverPacingState.CruiseSolverPhase.L0_MASK_RECONCILE_ONLY);
        NestedMonotoneResidencyController.StepResult l0OnlyStep =
                controller.stepFrame(frame++, seafloorCam, l0Mask, ds);
        assertTrue(
                l0OnlyStep.hasPendingWork(),
                "L0_MASK_RECONCILE_ONLY frame skipping a pending coarsen sweep MUST keep"
                        + " hasPendingWork=true");

        // Now alternate COARSEN_AND_HANDOFF / REFINE_AND_RETENTION / L0_MASK_RECONCILE_ONLY until
        // converged (quietCount >= 3).
        CutSetSolverPacingState.CruiseSolverPhase[] cycle = {
            CutSetSolverPacingState.CruiseSolverPhase.COARSEN_AND_HANDOFF,
            CutSetSolverPacingState.CruiseSolverPhase.REFINE_AND_RETENTION,
            CutSetSolverPacingState.CruiseSolverPhase.L0_MASK_RECONCILE_ONLY
        };
        int quietCount = 0;
        int iters = 0;
        boolean lastPending = false;
        double lastPAdmit = 0.0;
        for (int i = 0; i < 900; i++, frame++) {
            iters = i + 1;
            controller.setCruiseSolverPhase(cycle[i % cycle.length]);
            NestedMonotoneResidencyController.StepResult r =
                    controller.stepFrame(frame, seafloorCam, l0Mask, ds);
            lastPending = r.hasPendingWork();
            lastPAdmit = r.directive().pAdmit();
            if (!r.emittedDelta().isEmpty()) {
                assertEquals(
                        0,
                        countMixedMacroCols(controller.cache()),
                        "Interleaved coarsening frame "
                                + i
                                + " must never produce mixed-LOD columns");
            }
            if (r.emittedDelta().isEmpty() && !r.hasPendingWork()) {
                if (++quietCount >= 3) {
                    break;
                }
            } else {
                quietCount = 0;
            }
        }
        assertTrue(
                quietCount >= 3,
                "Interleaved solver must converge within 900 frames (iters="
                        + iters
                        + " quiet="
                        + quietCount
                        + " lastPending="
                        + lastPending
                        + ")");
        assertEquals(
                0,
                countRingMismatchSlots(controller.cache(), seafloorCam),
                "Converged submergedSeafloor cache (iters="
                        + iters
                        + " quiet="
                        + quietCount
                        + " lastPending="
                        + lastPending
                        + " pAdmit="
                        + String.format("%.3f", lastPAdmit)
                        + ") must have 0 ring-mismatch slots; samples="
                        + describeRingMismatchSlots(controller.cache(), seafloorCam));
        assertEquals(0, countMixedMacroCols(controller.cache()));
        assertTrue(controller.cache().auditInvariants(l0Mask, ds).isClean());
    }

    @Test
    void dataRevisionChangeOnL0ReconcileOnlyPhaseStillRefreshesAndCoarsensDirtySuperColumn() {
        InMemoryHorizonArenaOracle arena =
                new InMemoryHorizonArenaOracle(
                        new InMemoryHorizonArenaOracle.PoolCapacities(
                                2_000_000L, 200_000L, 16_384, 8_192, 16_384),
                        3,
                        true);
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        controller.pacingState().setSoftNonUrgentBudgetNanos(0L);
        controller.rootScanner().setFallbackTimeBudgetNanos(0L);
        PyramidTestSource ds = new PyramidTestSource(0, 7);
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();

        // 1. Converge near (8, 118, 8) so L2 (0, 0, 12) and (0, 4, 12) refine to L1.
        LodDesiredField.CameraFieldInput originCam = cam(8.0, 118.0, 8.0, 0, 7);
        long frame = 1L;
        for (int i = 0; i < 60; i++, frame++) {
            controller.stepFrame(frame, originCam, l0Mask, ds);
        }

        long l2Bottom =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 0, 12), ResidencyTier.SUPER);
        long l2Top =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 4, 12), ResidencyTier.SUPER);
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                controller.cache().entry(l2Bottom).state);
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                controller.cache().entry(l2Top).state);

        // 2. Stationary at originCam (no prior coverage deferral): background rollup updates an
        //    already-resident super-node's quad count (dataRevision++) right before an
        //    L0_MASK_RECONCILE_ONLY tick! That tick MUST NOT swallow dataRevisionChanged with
        //    hasPendingWork=false, or Phase-4 COW refresh will never fire!
        ds.dirtyKey = PackedNodeKey.fromSection(2, 0, 4, 12);
        ds.overrideVoxelQuads.put(ds.dirtyKey, 96);
        ds.revision++;
        controller.setCruiseSolverPhase(
                CutSetSolverPacingState.CruiseSolverPhase.L0_MASK_RECONCILE_ONLY);
        NestedMonotoneResidencyController.StepResult l0Only =
                controller.stepFrame(frame++, originCam, l0Mask, ds);
        assertTrue(
                l0Only.hasPendingWork(),
                "L0_MASK_RECONCILE_ONLY frame observing a fresh dataRevision MUST set"
                        + " hasPendingWork=true so super-node COW refresh is not swallowed");

        // 3. Subsequent FULL tick must execute Phase-4 COW refresh updating
        // l2Top.estimatedVoxelQuads
        //    to 96, and teleporting away must coarsen BOTH slices cleanly!
        controller.setCruiseSolverPhase(CutSetSolverPacingState.CruiseSolverPhase.FULL);
        controller.stepFrame(frame++, originCam, l0Mask, ds);
        assertEquals(
                96,
                controller.cache().entry(l2Top).estimatedVoxelQuads,
                "Phase-4 COW refresh must run on the next FULL tick and update cached quads");

        LodDesiredField.CameraFieldInput awayCam = cam(-95.0, 54.0, -180.0, 0, 7);
        for (int i = 0; i < 10; i++, frame++) {
            controller.stepFrame(frame, awayCam, l0Mask, ds);
        }
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l2Bottom).state,
                "Bottom L2 slice must coarsen to ACTIVE after L0_MASK_RECONCILE_ONLY handoff");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l2Top).state,
                "Top L2 slice must refresh COW and coarsen to ACTIVE after L0_MASK_RECONCILE_ONLY"
                        + " handoff");
        assertEquals(0, countMixedMacroCols(controller.cache()));
    }

    private static LodDesiredField.CameraFieldInput cam(double x, double y, double z) {
        return cam(x, y, z, -4, 19);
    }

    private static LodDesiredField.CameraFieldInput cam(
            double x, double y, double z, int minSecY, int maxSecY) {
        return new LodDesiredField.CameraFieldInput(
                x, y, z, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 1.5f, 8, 64, false, 1.0f, 12.0f, 4,
                minSecY, maxSecY, false);
    }

    private static int countActiveAtLod(PyramidResidencyCache cache, int lod) {
        int c = 0;
        for (PyramidResidencyCache.NodeEntry e : cache.allEntries()) {
            if (e.state == PyramidResidencyCache.NodeResidencyState.ACTIVE && e.lodLevel == lod) {
                c++;
            }
        }
        return c;
    }

    private static int countMixedMacroCols(PyramidResidencyCache cache) {
        Map<Long, Integer> minL = new HashMap<>(512);
        Map<Long, Integer> maxL = new HashMap<>(512);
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
                    long ck = PackedNodeKey.columnKey(0, sx0 + dx, sz0 + dz);
                    minL.merge(ck, e.lodLevel, Math::min);
                    maxL.merge(ck, e.lodLevel, Math::max);
                }
            }
        }
        int mixed = 0;
        for (Map.Entry<Long, Integer> en : minL.entrySet()) {
            if (!en.getValue().equals(maxL.get(en.getKey()))) {
                mixed++;
            }
        }
        return mixed;
    }

    private static int countRingMismatchSlots(
            PyramidResidencyCache cache, LodDesiredField.CameraFieldInput camera) {
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(camera);
        double[] rr = {
            radii.r0Blocks(),
            radii.r1Blocks(),
            radii.r2Blocks(),
            radii.r3Blocks(),
            radii.rMaxBlocks()
        };
        int mis = 0;
        for (PyramidResidencyCache.NodeEntry e : cache.allEntries()) {
            if (e.state != PyramidResidencyCache.NodeResidencyState.ACTIVE || e.lodLevel < 1) {
                continue;
            }
            double dist = Math.sqrt(CutSetMaskSolver.nearestHorizDistSq(e.canonicalKey, camera));
            if (e.lodLevel >= 2 && dist < rr[e.lodLevel - 1] - RING_HYST_MARGIN) {
                mis++;
            } else if (e.lodLevel < camera.maxActiveLod()
                    && dist > rr[e.lodLevel] * 1.25 + RING_HYST_MARGIN) {
                mis++;
            }
        }
        return mis;
    }

    private static String describeRingMismatchSlots(
            PyramidResidencyCache cache, LodDesiredField.CameraFieldInput camera) {
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(camera);
        double[] rr = {
            radii.r0Blocks(),
            radii.r1Blocks(),
            radii.r2Blocks(),
            radii.r3Blocks(),
            radii.rMaxBlocks()
        };
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (PyramidResidencyCache.NodeEntry e : cache.allEntries()) {
            if (e.state != PyramidResidencyCache.NodeResidencyState.ACTIVE || e.lodLevel < 1) {
                continue;
            }
            double dist = Math.sqrt(CutSetMaskSolver.nearestHorizDistSq(e.canonicalKey, camera));
            boolean tooClose = e.lodLevel >= 2 && dist < rr[e.lodLevel - 1] - RING_HYST_MARGIN;
            boolean tooFar =
                    e.lodLevel < camera.maxActiveLod()
                            && dist > rr[e.lodLevel] * 1.25 + RING_HYST_MARGIN;
            if ((tooClose || tooFar) && shown++ < 8) {
                PyramidResidencyCache.NodeEntry p =
                        e.parentTieredKey != PyramidResidencyCache.NO_PARENT
                                ? cache.entry(e.parentTieredKey)
                                : null;
                sb.append(
                        String.format(
                                "[lod=%d shift=%d (%d,%d,%d) dist=%.0f %s parent=%s] ",
                                e.lodLevel,
                                e.nodeShift,
                                PackedNodeKey.originSectionX(e.canonicalKey),
                                PackedNodeKey.originSectionY(e.canonicalKey),
                                PackedNodeKey.originSectionZ(e.canonicalKey),
                                dist,
                                tooClose ? "TOO_CLOSE" : "TOO_FAR",
                                p == null
                                        ? "NONE"
                                        : ("lod"
                                                + p.lodLevel
                                                + ":"
                                                + p.state
                                                + ":ch="
                                                + p.childCount
                                                + ":ny="
                                                + PackedNodeKey.ny(p.canonicalKey))));
            }
        }
        return sb.toString();
    }

    private static final class PyramidTestSource implements PyramidDataSource {
        private final int minSy;
        private final int maxSy;
        private final VclodV5Codec.PageNodeEntry template;
        long revision = 1L;
        long dirtyKey = Long.MIN_VALUE;
        boolean unrolledChild;
        final Map<Long, Integer> overrideVoxelQuads = new HashMap<>();

        PyramidTestSource(int minSy, int maxSy) {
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
        public boolean superNodeCoversFallbackColumn(
                long canonicalSuperKey, long canonicalCellKey) {
            return !(unrolledChild && canonicalSuperKey == dirtyKey);
        }

        @Override
        public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
            return tier != ResidencyTier.L1_1M && hasNonEmptyTerrainInBounds(canonicalNodeKey);
        }

        @Override
        public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
            int sy0 = PackedNodeKey.originSectionY(canonicalNodeKey);
            int sy1 = sy0 + PackedNodeKey.extentSections(canonicalNodeKey);
            return sy1 > minSy && sy0 <= maxSy;
        }

        @Override
        public boolean isSuperNodePageDirty(long canonicalNodeKey) {
            return canonicalNodeKey == dirtyKey;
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
            return overrideVoxelQuads.getOrDefault(canonicalNodeKey, 64);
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
        public long dataRevision() {
            return revision;
        }

        @Override
        public long readableDataVersion() {
            return revision;
        }
    }
}
