package dev.voxelc.lod.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Contract regression tests for (A3) {@link
 * CutSetColumnAtomicityPlanner#admitNewInHorizonRootsAtomic}:
 *
 * <ul>
 *   <li>Mixed {@code NONE} + {@code PARTIAL} vertical {@code ny} sibling slices in one horizontal
 *       {@code (rootShift, nx, nz)} root column must NEVER commit {@code ACTIVE rootLod} alongside
 *       {@code ACTIVE} finer children on the same frame ({@code mixedLodCols == 0}), across both
 *       {@code rootShift = 2} and {@code rootShift = 3};
 *   <li>Non-pure-skeleton root columns must stage in column-local scratch with all-or-nothing
 *       rollback on any slice failure and strictly NEVER overrun {@code physicalBudget}.
 * </ul>
 */
final class CutSetRootAdmissionAtomicityTest {

    private static final class DenseTestSource implements PyramidDataSource {
        private final int minSy;
        private final int maxSy;
        private final VclodV5Codec.PageNodeEntry template;

        DenseTestSource(int minSy, int maxSy) {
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
            return tier != ResidencyTier.L1_1M && hasNonEmptyTerrainInBounds(canonicalNodeKey);
        }

        @Override
        public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
            int sy0 = PackedNodeKey.originSectionY(canonicalNodeKey);
            int sy1 = sy0 + PackedNodeKey.extentSections(canonicalNodeKey);
            return sy1 > minSy && sy0 <= maxSy;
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
        public long dataRevision() {
            return 1L;
        }
    }

    private static LodDesiredField.CameraFieldInput cam(int maxLod, int minSecY, int maxSecY) {
        return new LodDesiredField.CameraFieldInput(
                8.0, 100.0, 8.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 1.5f, 8, 32, false, 1.0f, 12.0f,
                maxLod, minSecY, maxSecY, false);
    }

    private static int countMixedActivePlannedCols(
            List<CutSetMaskSolver.PlannedUpload> plannedUploads) {
        Map<Long, Integer> minLod = new HashMap<>();
        Map<Long, Integer> maxLod = new HashMap<>();
        for (CutSetMaskSolver.PlannedUpload pu : plannedUploads) {
            if (pu.initialState() != PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                continue;
            }
            long ck = PackedNodeKey.stripTier(pu.ticket().tieredNodeKey());
            int lod = pu.ticket().lodLevel();
            int span = 1 << Math.clamp(PackedNodeKey.nodeShift(ck), 0, 4);
            int sx0 = PackedNodeKey.originSectionX(ck);
            int sz0 = PackedNodeKey.originSectionZ(ck);
            for (int dz = 0; dz < span; dz++) {
                for (int dx = 0; dx < span; dx++) {
                    long col = PackedNodeKey.columnKey(0, sx0 + dx, sz0 + dz);
                    minLod.merge(col, lod, Math::min);
                    maxLod.merge(col, lod, Math::max);
                }
            }
        }
        int mixed = 0;
        for (Map.Entry<Long, Integer> e : minLod.entrySet()) {
            if (!e.getValue().equals(maxLod.get(e.getKey()))) {
                mixed++;
            }
        }
        return mixed;
    }

    @Test
    void mixedNoneAndPartialRootColumnCommitsColumnUniformLodWithoutMixingAcrossShifts() {
        // 1. rootShift = 2 (L2): ny=1 (sy=4..7) has PARTIAL L0 at (0,4,8); ny=0 (sy=0..3) has NONE.
        DenseTestSource dsL2 = new DenseTestSource(0, 7);
        ColumnEmptyMaskTable maskL2 = new ColumnEmptyMaskTable();
        maskL2.setSectionState(0, 4, 8, true, false);
        PyramidResidencyCache cacheL2 = new PyramidResidencyCache();
        LodDesiredField.CameraFieldInput camL2 = cam(2, 0, 7);
        LodDesiredField.BaselineRingRadii radiiL2 = LodDesiredField.solveBaselineRingRadii(camL2);

        long keyNy0 = PackedNodeKey.pack(2, 0, 2, 0);
        long keyNy1 = PackedNodeKey.pack(2, 0, 2, 1);
        List<RootHorizonGridScanner.RootCandidate> candsL2 =
                List.of(
                        new RootHorizonGridScanner.RootCandidate(
                                keyNy1,
                                PackedNodeKey.withTier(keyNy1, ResidencyTier.SUPER),
                                128.0,
                                CutSetMaskSolver.L0Coverage.PARTIAL,
                                false),
                        new RootHorizonGridScanner.RootCandidate(
                                keyNy0,
                                PackedNodeKey.withTier(keyNy0, ResidencyTier.SUPER),
                                128.0,
                                CutSetMaskSolver.L0Coverage.NONE,
                                false));

        List<UploadTicket> uploads = new ArrayList<>();
        List<CutSetMaskSolver.PlannedUpload> planned = new ArrayList<>();
        List<CutSetMaskSolver.PlannedReparent> reparents = new ArrayList<>();
        List<CutSetMaskSolver.PlannedHandoffRetire> handoffRetires = new ArrayList<>();
        PrimitiveLongHashSet uploadedKeys = new PrimitiveLongHashSet(64);
        PrimitiveLongHashSet hideSet = new PrimitiveLongHashSet(16);
        PrimitiveLongHashSet unhideSet = new PrimitiveLongHashSet(16);
        List<CutSetMaskSolver.PlannedHide> plannedHides = new ArrayList<>();
        PrimitiveLongHashSet retireSet = new PrimitiveLongHashSet(16);
        boolean[] rootPending = {false};
        int[] stats = {0, 0};

        CutSetColumnAtomicityPlanner.admitNewInHorizonRootsAtomic(
                candsL2,
                2,
                ResidencyTier.SUPER,
                2,
                1L,
                camL2,
                radiiL2,
                maskL2,
                dsL2,
                cacheL2,
                0L,
                64,
                256,
                rootPending,
                uploads,
                planned,
                reparents,
                handoffRetires,
                uploadedKeys,
                hideSet,
                unhideSet,
                plannedHides,
                retireSet,
                stats);

        assertFalse(uploads.isEmpty(), "Expected mixed PARTIAL+NONE L2 root column to admit");
        assertEquals(
                0,
                countMixedActivePlannedCols(planned),
                "Mixed PARTIAL + NONE vertical ny slices of an L2 root column must NEVER mix"
                        + " ACTIVE L2 and ACTIVE L1 on the same (sx,sz) column");

        // 2. rootShift = 3 (L3): ny=0 (sy=0..7) has PARTIAL L0 in one L2 quadrant (0,4,8);
        //    ny=-1 (sy=-8..-1) has NONE -> every (sx,sz) column across all 4 quadrants must stay
        //    uniform (L1 in the straddling L2 quadrant, L2 in the 3 non-straddling quadrants).
        DenseTestSource dsL3 = new DenseTestSource(-4, 7);
        ColumnEmptyMaskTable maskL3 = new ColumnEmptyMaskTable();
        maskL3.setSectionState(0, 4, 8, true, false);
        PyramidResidencyCache cacheL3 = new PyramidResidencyCache();
        LodDesiredField.CameraFieldInput camL3 = cam(3, -4, 7);
        LodDesiredField.BaselineRingRadii radiiL3 = LodDesiredField.solveBaselineRingRadii(camL3);

        long l3Neg = PackedNodeKey.pack(3, 0, 1, -1);
        long l3Zero = PackedNodeKey.pack(3, 0, 1, 0);
        List<RootHorizonGridScanner.RootCandidate> candsL3 =
                List.of(
                        new RootHorizonGridScanner.RootCandidate(
                                l3Zero,
                                PackedNodeKey.withTier(l3Zero, ResidencyTier.SUPER),
                                128.0,
                                CutSetMaskSolver.L0Coverage.PARTIAL,
                                false),
                        new RootHorizonGridScanner.RootCandidate(
                                l3Neg,
                                PackedNodeKey.withTier(l3Neg, ResidencyTier.SUPER),
                                128.0,
                                CutSetMaskSolver.L0Coverage.NONE,
                                false));

        List<UploadTicket> uploadsL3 = new ArrayList<>();
        List<CutSetMaskSolver.PlannedUpload> plannedL3 = new ArrayList<>();
        CutSetColumnAtomicityPlanner.admitNewInHorizonRootsAtomic(
                candsL3,
                3,
                ResidencyTier.SUPER,
                3,
                1L,
                camL3,
                radiiL3,
                maskL3,
                dsL3,
                cacheL3,
                0L,
                64,
                512,
                new boolean[] {false},
                uploadsL3,
                plannedL3,
                new ArrayList<>(),
                new ArrayList<>(),
                new PrimitiveLongHashSet(64),
                new PrimitiveLongHashSet(16),
                new PrimitiveLongHashSet(16),
                new ArrayList<>(),
                new PrimitiveLongHashSet(16),
                new int[] {0, 0});

        assertFalse(uploadsL3.isEmpty(), "Expected mixed PARTIAL+NONE L3 root column to admit");
        assertEquals(
                0,
                countMixedActivePlannedCols(plannedL3),
                "Mixed PARTIAL + NONE vertical ny slices of an L3 root column must NEVER mix"
                        + " ACTIVE L3/L2/L1 on the same (sx,sz) column");
    }

    @Test
    void nonPureSkeletonRootColumnNeverOverrunsPhysicalBudgetAndRollsBackAtomically() {
        // Dense L2 column with 2 vertical slices:
        //   ny=1 (sy=4..7): PARTIAL L0 at (0,4,8) -> needs 1 (L2) + 63 (L1) = 64 uploads
        //   ny=0 (sy=0..3): NONE                  -> needs 1 (L2) + 64 (L1) = 65 uploads (or 1)
        // Part 1: physicalBudget = 64 (exact size of slice ny=1 alone!) with ny=1 first and ny=0
        // second. The old code latched allowFirstNone=true before the loop, let ny=1 drain
        // remPhysical from 64 to 0, and then enqueued ny=0 anyway -> 65 uploads > 64!
        DenseTestSource ds = new DenseTestSource(0, 7);
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        mask.setSectionState(0, 4, 8, true, false);
        PyramidResidencyCache cache = new PyramidResidencyCache();
        LodDesiredField.CameraFieldInput camera = cam(2, 0, 7);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(camera);

        long keyNy0 = PackedNodeKey.pack(2, 0, 2, 0);
        long keyNy1 = PackedNodeKey.pack(2, 0, 2, 1);
        RootHorizonGridScanner.RootCandidate partialCand =
                new RootHorizonGridScanner.RootCandidate(
                        keyNy1,
                        PackedNodeKey.withTier(keyNy1, ResidencyTier.SUPER),
                        128.0,
                        CutSetMaskSolver.L0Coverage.PARTIAL,
                        false);
        RootHorizonGridScanner.RootCandidate noneCand =
                new RootHorizonGridScanner.RootCandidate(
                        keyNy0,
                        PackedNodeKey.withTier(keyNy0, ResidencyTier.SUPER),
                        128.0,
                        CutSetMaskSolver.L0Coverage.NONE,
                        false);

        int tightPhysicalBudget = 64;
        List<UploadTicket> uploads1 = new ArrayList<>();
        List<CutSetMaskSolver.PlannedUpload> planned1 = new ArrayList<>();
        PrimitiveLongHashSet uploadedKeys1 = new PrimitiveLongHashSet(32);
        PrimitiveLongHashSet hideSet1 = new PrimitiveLongHashSet(16);
        List<CutSetMaskSolver.PlannedHide> plannedHides1 = new ArrayList<>();
        boolean[] pending1 = {false};

        CutSetColumnAtomicityPlanner.admitNewInHorizonRootsAtomic(
                List.of(partialCand, noneCand),
                2,
                ResidencyTier.SUPER,
                2,
                1L,
                camera,
                radii,
                mask,
                ds,
                cache,
                0L,
                8,
                tightPhysicalBudget,
                pending1,
                uploads1,
                planned1,
                new ArrayList<>(),
                new ArrayList<>(),
                uploadedKeys1,
                hideSet1,
                new PrimitiveLongHashSet(16),
                plannedHides1,
                new PrimitiveLongHashSet(16),
                new int[] {0, 0});

        assertTrue(
                uploads1.size() <= tightPhysicalBudget,
                "admitNewInHorizonRootsAtomic MUST NEVER exceed physicalBudget ("
                        + tightPhysicalBudget
                        + "), got "
                        + uploads1.size());
        assertEquals(
                0,
                uploads1.size(),
                "When second slice cannot fit within physicalBudget, entire column must roll back"
                        + " atomically with 0 partial uploads");
        assertEquals(0, planned1.size(), "Rolled-back column must leave plannedUploads untouched");
        assertEquals(0, uploadedKeys1.size(), "Rolled-back column must leave uploadedKeySet clean");
        assertEquals(0, hideSet1.size(), "Rolled-back column must leave hideSet clean");
        assertEquals(0, plannedHides1.size(), "Rolled-back column must leave plannedHides clean");
        assertTrue(pending1[0], "Rolled-back column must set rootPending=true");

        // Part 2: NONE slice placed FIRST, PARTIAL slice SECOND, with physicalBudget = 10
        // (cannot fit PARTIAL slice -> old code left NONE slice half-committed in shared lists!).
        List<UploadTicket> uploads2 = new ArrayList<>();
        List<CutSetMaskSolver.PlannedUpload> planned2 = new ArrayList<>();
        PrimitiveLongHashSet uploadedKeys2 = new PrimitiveLongHashSet(32);
        boolean[] pending2 = {false};

        CutSetColumnAtomicityPlanner.admitNewInHorizonRootsAtomic(
                List.of(noneCand, partialCand),
                2,
                ResidencyTier.SUPER,
                2,
                1L,
                camera,
                radii,
                mask,
                ds,
                cache,
                0L,
                8,
                10,
                pending2,
                uploads2,
                planned2,
                new ArrayList<>(),
                new ArrayList<>(),
                uploadedKeys2,
                new PrimitiveLongHashSet(16),
                new PrimitiveLongHashSet(16),
                new ArrayList<>(),
                new PrimitiveLongHashSet(16),
                new int[] {0, 0});

        assertEquals(
                0,
                uploads2.size(),
                "When PARTIAL sibling fails after NONE sibling, shared uploads must roll back to"
                        + " 0");
        assertEquals(0, planned2.size(), "Shared plannedUploads must roll back to 0");
        assertEquals(0, uploadedKeys2.size(), "Shared uploadedKeySet must roll back to 0");
        assertTrue(pending2[0], "Deferred column must set rootPending=true");
    }
}
