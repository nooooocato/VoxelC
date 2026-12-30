package dev.voxelc.lod.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Domain regression tests for column-atomic {@link StagedAtomicColumnUploader} commit
 * reconciliation and {@link CutSetUrgentSplitPlanner} same-frame cross-{@code ny} conflict checks.
 */
final class StagedColumnCommitAndUrgentSplitAtomicityTest {

    private static UploadTicket nativeTicket(long tieredKey, int lod, int shift) {
        return new UploadTicket(tieredKey, lod, shift, false, false, false, 16, 0, 1L);
    }

    @Test
    void midStagingPerSectionL0ChurnConflictingStagedLodsAbortsOnCommitNowInsteadOfMixingColumn() {
        // [R11-B1] exact 3-frame counterexample:
        // Frame 1 stages sy=0 as DERIVED(lod=2).
        // Frame 2 omits sy=0 (L0 meshed sy=0) and stages sy=1 as NATIVE(lod=1).
        // Frame 3 removes L0 on sy=0 so groupPlanned=[sy0(NATIVE 1), sy1(NATIVE 1)].
        // COMMIT_NOW must detect that sy0 (VRAM DERIVED lod=2) conflicts with sy1 (VRAM NATIVE
        // lod=1) in column (0, 12) and abort+retire both instead of committing mixed LODs!
        StagedAtomicColumnUploader uploader = new StagedAtomicColumnUploader();
        long l2Parent =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 0, 12), ResidencyTier.SUPER);
        long sy0 = PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 0, 12), ResidencyTier.L1_2M);
        long sy1 = PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 1, 12), ResidencyTier.L1_2M);
        long colKey = StagedAtomicColumnUploader.horizontalGroupColumnKey(l2Parent);

        CutSetMaskSolver.PlannedUpload derivedSy0 =
                new CutSetMaskSolver.PlannedUpload(
                        new UploadTicket(sy0, 2, 0, false, true, false, 8, 0, 1L),
                        l2Parent,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);
        CutSetMaskSolver.PlannedUpload derivedSy1 =
                new CutSetMaskSolver.PlannedUpload(
                        new UploadTicket(sy1, 2, 0, false, true, false, 8, 0, 1L),
                        l2Parent,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);
        PyramidResidencyCache cache = new PyramidResidencyCache();

        // Frame 1: stage sy0 as DERIVED(lod=2).
        assertEquals(
                StagedAtomicColumnUploader.StageDecision.STAGED_BATCH_EMITTED,
                uploader.planOrStageColumn(
                        false,
                        colKey,
                        1L,
                        1,
                        List.of(derivedSy0, derivedSy1),
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        cache));
        uploader.recordStagedUploaded(sy0, true, 2);

        // Frame 2: L0 meshes sy0 (omitted from groupPlanned) and L1 finishes loading so sy1 is
        // proposed and staged as NATIVE(lod=1).
        CutSetMaskSolver.PlannedUpload nativeSy1 =
                new CutSetMaskSolver.PlannedUpload(
                        nativeTicket(sy1, 1, 0),
                        l2Parent,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);
        assertEquals(
                StagedAtomicColumnUploader.StageDecision.STAGED_BATCH_EMITTED,
                uploader.planOrStageColumn(
                        false,
                        colKey,
                        2L,
                        1,
                        List.of(nativeSy1),
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        cache));
        uploader.recordStagedUploaded(sy1, false, 1);

        // Frame 3: L0 clears sy0; both sy0 and sy1 are already staged (VRAM: sy0=DERIVED 2,
        // sy1=NATIVE 1). Must abort instead of committing mixed LODs in column (0, 12).
        CutSetMaskSolver.PlannedUpload nativeSy0 =
                new CutSetMaskSolver.PlannedUpload(
                        nativeTicket(sy0, 1, 0),
                        l2Parent,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);
        List<CutSetMaskSolver.PlannedUpload> outStagedCommit = new ArrayList<>();
        PrimitiveLongHashSet unhideSet = new PrimitiveLongHashSet(8);
        PrimitiveLongHashSet retireSet = new PrimitiveLongHashSet(8);
        StagedAtomicColumnUploader.StageDecision dec3 =
                uploader.planOrStageColumn(
                        false,
                        colKey,
                        3L,
                        16,
                        List.of(nativeSy0, nativeSy1),
                        new ArrayList<>(),
                        new ArrayList<>(),
                        outStagedCommit,
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        unhideSet,
                        retireSet,
                        cache);
        assertEquals(
                StagedAtomicColumnUploader.StageDecision.SKIP_BUSY,
                dec3,
                "Conflicting VRAM LODs across previously staged keys in the same column must abort"
                        + " instead of committing mixedLodCols > 0");
        assertTrue(outStagedCommit.isEmpty(), "Aborted stage must emit zero staged commits");
        assertTrue(unhideSet.isEmpty(), "Aborted stage must unhide zero slots");
        assertTrue(
                retireSet.contains(sy0) && retireSet.contains(sy1),
                "Aborted stage must retire both orphaned hidden VRAM slots");
    }

    @Test
    void commitNowReconcilesNativeStagedSlotAgainstDerivedPlanRegression() {
        // Covers the NATIVE->DERIVED branch of COMMIT_NOW reconciliation: VRAM holds NATIVE(lod=1)
        // uploaded in Batch 1, then clean RAM trim causes Frame 2's 0-upload plan to propose
        // DERIVED(lod=2). COMMIT_NOW must reconcile back to NATIVE(lod=1) matching actual VRAM.
        StagedAtomicColumnUploader uploader = new StagedAtomicColumnUploader();
        long l2Parent =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 0, 12), ResidencyTier.SUPER);
        long k1 = PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 0, 12), ResidencyTier.L1_2M);
        long k2 = PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 1, 12), ResidencyTier.L1_2M);
        long colKey = StagedAtomicColumnUploader.horizontalGroupColumnKey(l2Parent);
        CutSetMaskSolver.PlannedUpload n1 =
                new CutSetMaskSolver.PlannedUpload(
                        nativeTicket(k1, 1, 0),
                        l2Parent,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);
        CutSetMaskSolver.PlannedUpload n2 =
                new CutSetMaskSolver.PlannedUpload(
                        nativeTicket(k2, 1, 0),
                        l2Parent,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);
        assertEquals(
                StagedAtomicColumnUploader.StageDecision.STAGED_BATCH_EMITTED,
                uploader.planOrStageColumn(
                        false,
                        colKey,
                        1L,
                        1,
                        List.of(n1, n2),
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        null));
        uploader.recordStagedUploaded(k1, false, 1);
        uploader.recordStagedUploaded(k2, false, 1);

        CutSetMaskSolver.PlannedUpload d1 =
                new CutSetMaskSolver.PlannedUpload(
                        new UploadTicket(k1, 2, 0, false, true, false, 8, 0, 2L),
                        l2Parent,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);
        CutSetMaskSolver.PlannedUpload d2 =
                new CutSetMaskSolver.PlannedUpload(
                        new UploadTicket(k2, 2, 0, false, true, false, 8, 0, 2L),
                        l2Parent,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);
        List<CutSetMaskSolver.PlannedUpload> outStagedCommit = new ArrayList<>();
        assertEquals(
                StagedAtomicColumnUploader.StageDecision.COMMIT_NOW,
                uploader.planOrStageColumn(
                        false,
                        colKey,
                        2L,
                        16,
                        List.of(d1, d2),
                        new ArrayList<>(),
                        new ArrayList<>(),
                        outStagedCommit,
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        null));
        assertEquals(2, outStagedCommit.size());
        for (CutSetMaskSolver.PlannedUpload pu : outStagedCommit) {
            assertFalse(pu.ticket().derivedChild(), "Staged VRAM slot holds native geometry");
            assertEquals(
                    1,
                    pu.ticket().lodLevel(),
                    "COMMIT_NOW must reconcile DERIVED(lod=2) regression back to staged NATIVE"
                            + " lod=1");
        }
    }

    @Test
    void fillMissingSubCellsRejectsConflictWithEarlierSameFramePlannedUploadsFromSiblingNyParent() {
        // [R11-B2]: Earlier in the same solve() frame, sibling L2(ny=0) emitted ACTIVE DERIVED
        // L1_2M (lod=2) at (0, 0, 12) into plannedUploads. Now sibling L2(ny=1) runs
        // fillMissingSubCells for (0, 4, 12) with NATIVE L1 (lod=1) available. Because
        // plannedUploads already has an uncommitted same-frame ACTIVE lod=2 upload in column
        // (0, 12), fillMissingSubCells must reject emitting lod=1 for (0, 4, 12).
        long l2Ny0 =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 0, 12), ResidencyTier.SUPER);
        long l2Ny1 =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 4, 12), ResidencyTier.SUPER);
        long l1Sy0 = PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 0, 12), ResidencyTier.L1_2M);
        long l1Sy4 = PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 4, 12), ResidencyTier.L1_2M);

        PyramidResidencyCache cache = new PyramidResidencyCache();
        cache.registerResident(
                nativeTicket(l2Ny0, 2, 2),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cache.registerResident(
                nativeTicket(l2Ny1, 2, 2),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cache.entry(l2Ny1).hadL0SkippedChild = true;

        // Pre-seed plannedUploads with sibling L2(ny=0)'s same-frame ACTIVE DERIVED(lod=2) upload.
        List<UploadTicket> uploads = new ArrayList<>();
        List<CutSetMaskSolver.PlannedUpload> plannedUploads = new ArrayList<>();
        UploadTicket prevDerived = new UploadTicket(l1Sy0, 2, 0, false, true, false, 8, 0, 2L);
        uploads.add(prevDerived);
        plannedUploads.add(
                new CutSetMaskSolver.PlannedUpload(
                        prevDerived,
                        l2Ny0,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        true));
        PrimitiveLongHashSet uploadedKeySet = new PrimitiveLongHashSet(8);
        uploadedKeySet.add(l1Sy0);

        PyramidDataSource nativeSy4Ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return PackedNodeKey.originSectionX(canonicalNodeKey) == 0
                                && PackedNodeKey.originSectionZ(canonicalNodeKey) == 12
                                && PackedNodeKey.originSectionY(canonicalNodeKey) == 4;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        return tier == ResidencyTier.L1_2M
                                && hasNonEmptyTerrainInBounds(canonicalNodeKey);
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
                        return 16;
                    }

                    @Override
                    public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
                        return null;
                    }
                };

        LodDesiredField.CameraFieldInput cam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 96.0, 8.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 2, 24, false, 1.0f,
                        12.0f, 2, 0, 7, false);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(cam);
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();

        CutSetUrgentSplitPlanner.fillMissingSubCells(
                cache.entry(l2Ny1),
                true,
                2L,
                cam,
                radii,
                cache,
                mask,
                nativeSy4Ds,
                32,
                uploads,
                plannedUploads,
                new ArrayList<>(),
                new ArrayList<>(),
                uploadedKeySet,
                new PrimitiveLongHashSet(8),
                new PrimitiveLongHashSet(8),
                new ArrayList<>(),
                new PrimitiveLongHashSet(8),
                new int[4],
                new boolean[] {false});

        assertTrue(
                uploads.stream().noneMatch(u -> u.tieredNodeKey() == l1Sy4),
                "fillMissingSubCells must reject NATIVE L1 (lod=1) at sy=4 when sibling L2(ny=0)"
                        + " already emitted ACTIVE DERIVED L1 (lod=2) into plannedUploads on the"
                        + " same frame");
    }
}
