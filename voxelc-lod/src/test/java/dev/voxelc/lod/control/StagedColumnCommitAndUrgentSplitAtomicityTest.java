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

    private static VclodV5Codec.PageNodeEntry syntheticParentEntry(long canonicalParentKey) {
        int shift = PackedNodeKey.nodeShift(canonicalParentKey);
        int sy0 = PackedNodeKey.originSectionY(canonicalParentKey);
        int ext = PackedNodeKey.extentSections(canonicalParentKey);
        int w0 = QuadData.packWord0Raw(0, 0, 0, 16, 16, QuadDirection.UP.dir(), 0xF0, true);
        int w1 = QuadData.packWord1Raw(15, false, false, 9, 0, 2);
        return new VclodV5Codec.PageNodeEntry(
                canonicalParentKey,
                (byte) shift,
                (byte) 0x0F,
                (byte) 0xF0,
                (short) 0x7FFF,
                (short) (sy0 * 16),
                (short) ((sy0 + ext) * 16),
                new int[] {w0, w1},
                new int[0],
                new int[] {0xFF66AA33},
                new byte[0],
                false,
                8,
                8);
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
                        null,
                        null,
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
                        null,
                        null,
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
                        null,
                        null,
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
                        null,
                        null,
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
                        null,
                        null,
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

    @Test
    void bootstrapCommitNowAbortsWhenReconciledDerivedSlotConflictsWithReparentedNativeFallback() {
        // [R12-B1] Subcase a:
        // Frame 1: L2(0,0,3) bootstrap split stages sy=0 as DERIVED(lod=2) while sy=1 is covered
        // by L0 (existing fallback L1_2M at sy=1 stays DORMANT_HIDDEN in cache because staged
        // batch returns before applySplitRetires).
        // Frame 2/3: L0 vacates sy=1 (now ACTIVE NATIVE lod=1 in cache) and native L1 loads for
        // sy=0. Frame 3 COMMIT_NOW has sy=0 in colPlanned (proposed NATIVE 1, VRAM DERIVED 2) and
        // sy=1 in colReparents (ACTIVE NATIVE 1). Must abort instead of committing mixed LODs!
        long l2Canon = PackedNodeKey.fromSection(2, 0, 0, 12);
        long l2Tiered = PackedNodeKey.withTier(l2Canon, ResidencyTier.SUPER);
        long l1Sy0 = PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 0, 12), ResidencyTier.L1_2M);
        long l1Sy1 = PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 1, 12), ResidencyTier.L1_2M);
        PyramidResidencyCache cache = new PyramidResidencyCache();
        cache.registerResident(
                nativeTicket(l1Sy1, 1, 0),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                true);

        boolean[] sy0NativeLoaded = {false};
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        int shift = PackedNodeKey.nodeShift(canonicalNodeKey);
                        if (shift == 2) {
                            return canonicalNodeKey == l2Canon;
                        }
                        if (shift == 0) {
                            int sx = PackedNodeKey.originSectionX(canonicalNodeKey);
                            int sy = PackedNodeKey.originSectionY(canonicalNodeKey);
                            int sz = PackedNodeKey.originSectionZ(canonicalNodeKey);
                            return sx == 0 && sz == 12 && (sy == 0 || sy == 1);
                        }
                        return false;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        if (tier == ResidencyTier.SUPER) {
                            return canonicalNodeKey == l2Canon;
                        }
                        if (tier == ResidencyTier.L1_2M) {
                            int sy = PackedNodeKey.originSectionY(canonicalNodeKey);
                            int sx = PackedNodeKey.originSectionX(canonicalNodeKey);
                            int sz = PackedNodeKey.originSectionZ(canonicalNodeKey);
                            return sx == 0
                                    && sz == 12
                                    && (sy == 1 || (sy == 0 && sy0NativeLoaded[0]));
                        }
                        return false;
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
                        return canonicalParentKey == l2Canon
                                ? syntheticParentEntry(canonicalParentKey)
                                : null;
                    }
                };

        LodDesiredField.CameraFieldInput cam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 96.0, 176.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 4, 24, false,
                        1.0f, 12.0f, 2, 0, 3, false);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(cam);
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        mask.setSectionState(0, 1, 12, true, false);
        StagedAtomicColumnUploader stagedUploader = new StagedAtomicColumnUploader();
        RootHorizonGridScanner.RootCandidate cand =
                new RootHorizonGridScanner.RootCandidate(
                        l2Canon, l2Tiered, 32.0, CutSetMaskSolver.L0Coverage.PARTIAL, true);

        // Frame 1: warmFrameRoom=1 stages Batch 1 (l2Tiered), then record both l2Tiered and
        // derived l1Sy0 staged in VRAM.
        boolean[] stagedBatch1 = {false};
        List<UploadTicket> uploads1 = new ArrayList<>();
        int used1 =
                CutSetFallbackHandoffPlanner.admitColumnAtomicBootstrapSplit(
                        List.of(cand),
                        2,
                        ResidencyTier.SUPER,
                        2,
                        1L,
                        cam,
                        radii,
                        mask,
                        ds,
                        cache,
                        64,
                        1,
                        stagedUploader,
                        new boolean[] {false},
                        stagedBatch1,
                        uploads1,
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new ArrayList<>(),
                        new PrimitiveLongHashSet(8),
                        new int[4]);
        assertTrue(stagedBatch1[0] && used1 == 1, "Frame 1 must stage Batch 1");
        stagedUploader.recordStagedUploaded(l2Tiered, false, 2);
        stagedUploader.recordStagedUploaded(l1Sy0, true, 2);

        // Frame 2: L0 vacates sy=1 (flips ACTIVE NATIVE lod=1 in cache) and native L1 loads for
        // sy=0.
        mask.removeColumn(0, 12);
        cache.markActive(l1Sy1);
        sy0NativeLoaded[0] = true;

        List<CutSetMaskSolver.PlannedUpload> stagedCommits2 = new ArrayList<>();
        List<CutSetMaskSolver.PlannedReparent> reparents2 = new ArrayList<>();
        PrimitiveLongHashSet retire2 = new PrimitiveLongHashSet(8);
        int used2 =
                CutSetFallbackHandoffPlanner.admitColumnAtomicBootstrapSplit(
                        List.of(cand),
                        2,
                        ResidencyTier.SUPER,
                        2,
                        2L,
                        cam,
                        radii,
                        mask,
                        ds,
                        cache,
                        64,
                        16,
                        stagedUploader,
                        new boolean[] {false},
                        new boolean[] {false},
                        new ArrayList<>(),
                        new ArrayList<>(),
                        stagedCommits2,
                        reparents2,
                        new ArrayList<>(),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new ArrayList<>(),
                        retire2,
                        new int[4]);
        assertEquals(
                0,
                used2,
                "COMMIT_NOW must abort when reconciled VRAM DERIVED(lod=2) sy=0 conflicts with"
                        + " reparented ACTIVE NATIVE(lod=1) sy=1");
        assertTrue(
                stagedCommits2.isEmpty() && reparents2.isEmpty(),
                "Aborted bootstrap COMMIT_NOW must emit zero commits/reparents");
    }

    @Test
    void bootstrapRejectsSameFrameUnhidingFallbackReparentAgainstDerivedSiblingUpload() {
        // [R12-B1] Subcase b (single-frame, zero staging): sy=1 is DORMANT_HIDDEN (hiddenByL0)
        // fallback L1_2M (NATIVE lod=1) added to unhideSet by Phase 2; sy=0 lacks native L1 so
        // bootstrap plans sy=0 as ACTIVE DERIVED(lod=2) + sy=1 in colReparents. Must reject!
        long l2Canon = PackedNodeKey.fromSection(2, 0, 0, 12);
        long l2Tiered = PackedNodeKey.withTier(l2Canon, ResidencyTier.SUPER);
        long l1Sy1 = PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 1, 12), ResidencyTier.L1_2M);
        PyramidResidencyCache cache = new PyramidResidencyCache();
        cache.registerResident(
                nativeTicket(l1Sy1, 1, 0),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                true);

        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        int shift = PackedNodeKey.nodeShift(canonicalNodeKey);
                        if (shift == 2) {
                            return canonicalNodeKey == l2Canon;
                        }
                        if (shift == 0) {
                            int sx = PackedNodeKey.originSectionX(canonicalNodeKey);
                            int sy = PackedNodeKey.originSectionY(canonicalNodeKey);
                            int sz = PackedNodeKey.originSectionZ(canonicalNodeKey);
                            return sx == 0 && sz == 12 && (sy == 0 || sy == 1);
                        }
                        return false;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        return tier == ResidencyTier.SUPER && canonicalNodeKey == l2Canon;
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
                        return canonicalParentKey == l2Canon
                                ? syntheticParentEntry(canonicalParentKey)
                                : null;
                    }
                };

        LodDesiredField.CameraFieldInput cam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 96.0, 176.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 4, 24, false,
                        1.0f, 12.0f, 2, 0, 3, false);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(cam);
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        PrimitiveLongHashSet unhideSet = new PrimitiveLongHashSet(8);
        unhideSet.add(l1Sy1);
        RootHorizonGridScanner.RootCandidate cand =
                new RootHorizonGridScanner.RootCandidate(
                        l2Canon, l2Tiered, 32.0, CutSetMaskSolver.L0Coverage.NONE, true);

        List<UploadTicket> uploads = new ArrayList<>();
        List<CutSetMaskSolver.PlannedReparent> reparents = new ArrayList<>();
        int used =
                CutSetFallbackHandoffPlanner.admitColumnAtomicBootstrapSplit(
                        List.of(cand),
                        2,
                        ResidencyTier.SUPER,
                        2,
                        1L,
                        cam,
                        radii,
                        mask,
                        ds,
                        cache,
                        64,
                        Integer.MAX_VALUE,
                        null,
                        new boolean[] {false},
                        null,
                        uploads,
                        new ArrayList<>(),
                        new ArrayList<>(),
                        reparents,
                        new ArrayList<>(),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        unhideSet,
                        new ArrayList<>(),
                        new PrimitiveLongHashSet(8),
                        new int[4]);
        assertEquals(
                0,
                used,
                "Single-frame bootstrap must reject emitting ACTIVE DERIVED(lod=2) sy=0 alongside"
                        + " unhiding NATIVE(lod=1) fallback reparent sy=1");
        assertTrue(uploads.isEmpty() && reparents.isEmpty());
    }

    @Test
    void fillMissingSubCellsForL3ParentRejectsNativeL1AboveSiblingL3DerivedL1() {
        // [R12-B2] Case A (childShift == 2): L3(ny=0) has split L2(0,0,3) with ACTIVE DERIVED
        // L1_2M (lod=2) at (0, 0, 12). L3(ny=1) runs fillMissingSubCells for L2(0,2,3) -> forced
        // split into NATIVE L1_2M (lod=1) at (0, 8, 12). Must reject so (0, 12) never mixes
        // lod=1 and lod=2!
        long l3Ny0 =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(3, 0, 0, 8), ResidencyTier.SUPER);
        long l3Ny1 =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(3, 0, 8, 8), ResidencyTier.SUPER);
        long l2Ny0 =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 0, 12), ResidencyTier.SUPER);
        long l2Ny2Canon = PackedNodeKey.fromSection(2, 0, 8, 12);
        long l1Sy0 = PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 0, 12), ResidencyTier.L1_2M);
        long l1Sy8 = PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 8, 12), ResidencyTier.L1_2M);

        PyramidResidencyCache cache = new PyramidResidencyCache();
        cache.registerResident(
                nativeTicket(l3Ny0, 3, 3),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cache.registerResident(
                nativeTicket(l2Ny0, 2, 2),
                l3Ny0,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cache.registerResident(
                new UploadTicket(l1Sy0, 2, 0, false, true, false, 8, 0, 1L),
                l2Ny0,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        cache.registerResident(
                nativeTicket(l3Ny1, 3, 3),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cache.entry(l3Ny1).hadL0SkippedChild = true;

        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        int shift = PackedNodeKey.nodeShift(canonicalNodeKey);
                        if (shift == 2) {
                            return canonicalNodeKey == l2Ny2Canon;
                        }
                        if (shift == 0) {
                            return PackedNodeKey.originSectionX(canonicalNodeKey) == 0
                                    && PackedNodeKey.originSectionZ(canonicalNodeKey) == 12
                                    && PackedNodeKey.originSectionY(canonicalNodeKey) == 8;
                        }
                        return false;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        if (tier == ResidencyTier.SUPER) {
                            return canonicalNodeKey == l2Ny2Canon;
                        }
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
                        8.0, 96.0, 176.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 4, 32, false,
                        1.0f, 12.0f, 3, 0, 15, false);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(cam);
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();

        List<UploadTicket> uploads = new ArrayList<>();
        CutSetUrgentSplitPlanner.fillMissingSubCells(
                cache.entry(l3Ny1),
                true,
                2L,
                cam,
                radii,
                cache,
                mask,
                ds,
                64,
                uploads,
                new ArrayList<>(),
                new ArrayList<>(),
                new ArrayList<>(),
                new PrimitiveLongHashSet(8),
                new PrimitiveLongHashSet(8),
                new PrimitiveLongHashSet(8),
                new ArrayList<>(),
                new PrimitiveLongHashSet(8),
                new int[4],
                new boolean[] {false});

        assertTrue(
                uploads.stream().noneMatch(u -> u.tieredNodeKey() == l1Sy8),
                "L3 fillMissingSubCells (childShift==2) must reject emitting NATIVE L1(lod=1) at"
                        + " sy=8 above sibling L3's ACTIVE DERIVED L1(lod=2) at sy=0");
    }

    @Test
    void fillMissingSubCellsForL3ParentRejectsDerivedL2AboveSiblingL3NativeL2() {
        // [R12-B2] Case B (childShift == 2): L3(ny=0) has ACTIVE NATIVE L2(0,0,3) [lod=2].
        // L3(ny=1) backfills L2(0,2,3) without native L2 data -> synthesizes ACTIVE DERIVED L2
        // [lod=3]. Must reject so columns (0..3, 12..15) never mix lod=2 and lod=3!
        long l3Ny0 =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(3, 0, 0, 8), ResidencyTier.SUPER);
        long l3Ny1Canon = PackedNodeKey.fromSection(3, 0, 8, 8);
        long l3Ny1 = PackedNodeKey.withTier(l3Ny1Canon, ResidencyTier.SUPER);
        long l2Ny0 =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 0, 12), ResidencyTier.SUPER);
        long l2Ny2Canon = PackedNodeKey.fromSection(2, 0, 8, 12);
        long l2Ny2 = PackedNodeKey.withTier(l2Ny2Canon, ResidencyTier.SUPER);

        PyramidResidencyCache cache = new PyramidResidencyCache();
        cache.registerResident(
                nativeTicket(l3Ny0, 3, 3),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cache.registerResident(
                nativeTicket(l2Ny0, 2, 2),
                l3Ny0,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        cache.registerResident(
                nativeTicket(l3Ny1, 3, 3),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cache.entry(l3Ny1).hadL0SkippedChild = true;

        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return canonicalNodeKey == l2Ny2Canon;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        return false;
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
                        return canonicalParentKey == l3Ny1Canon
                                ? syntheticParentEntry(canonicalParentKey)
                                : null;
                    }
                };

        LodDesiredField.CameraFieldInput cam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 96.0, 8.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 2, 32, false, 1.0f,
                        12.0f, 3, 0, 15, false);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(cam);
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();

        List<UploadTicket> uploads = new ArrayList<>();
        CutSetUrgentSplitPlanner.fillMissingSubCells(
                cache.entry(l3Ny1),
                false,
                2L,
                cam,
                radii,
                cache,
                mask,
                ds,
                64,
                uploads,
                new ArrayList<>(),
                new ArrayList<>(),
                new ArrayList<>(),
                new PrimitiveLongHashSet(8),
                new PrimitiveLongHashSet(8),
                new PrimitiveLongHashSet(8),
                new ArrayList<>(),
                new PrimitiveLongHashSet(8),
                new int[4],
                new boolean[] {false});

        assertTrue(
                uploads.stream().noneMatch(u -> u.tieredNodeKey() == l2Ny2),
                "L3 fillMissingSubCells (childShift==2) must reject emitting ACTIVE DERIVED"
                        + " L2(lod=3) above sibling L3's ACTIVE NATIVE L2(lod=2)");
    }

    @Test
    void refineScanBudgetDeferralPreservesPendingWorkAndRetriesNextFrame() {
        // When collectRefineCandidates defers because scanBudgetNs < 0 (e.g. host GC/scheduling
        // pause during warm solve), admitPacedRefinements must preserve pendingWork=true and
        // lastRefineHadPending=true so the deferred refinement retries on the next frame instead
        // of silently dropping until camera movement.
        long l2Canon = PackedNodeKey.fromSection(2, 0, 0, 12);
        long l2Tiered = PackedNodeKey.withTier(l2Canon, ResidencyTier.SUPER);
        PyramidResidencyCache cache = new PyramidResidencyCache();
        cache.registerResident(
                nativeTicket(l2Tiered, 2, 2),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        int shift = PackedNodeKey.nodeShift(canonicalNodeKey);
                        if (shift == 2) {
                            return canonicalNodeKey == l2Canon;
                        }
                        return shift == 0
                                && PackedNodeKey.originSectionX(canonicalNodeKey) == 0
                                && PackedNodeKey.originSectionY(canonicalNodeKey) == 0
                                && PackedNodeKey.originSectionZ(canonicalNodeKey) == 12;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        return (tier == ResidencyTier.SUPER && canonicalNodeKey == l2Canon)
                                || (tier == ResidencyTier.L1_2M
                                        && hasNonEmptyTerrainInBounds(canonicalNodeKey));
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
                        8.0, 96.0, 176.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 4, 24, false,
                        1.0f, 12.0f, 2, 0, 3, true);
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        CutSetSolverPacingState pacing = new CutSetSolverPacingState();
        // Force scanBudgetNs < 0 strictly INSIDE collectRefineCandidates (after
        // shouldDeferRefineForCruisePhaseOrBudget returns false) by expiring the warm deadline
        // inside dataSource.hasAnyFine1mData(), called at CutSetTreeQueries.java:961 right before
        // remainingPhaseBudgetNanos().
        int[] fine1mCheckCalls = {0};
        boolean[] expireInsideCollect = {true};
        PyramidDataSource expiringDs =
                new PyramidDataSource() {
                    @Override
                    public boolean hasAnyFine1mData() {
                        fine1mCheckCalls[0]++;
                        if (expireInsideCollect[0]) {
                            long end = System.nanoTime() + 12_000_000L;
                            while (System.nanoTime() < end) {
                                Thread.onSpinWait();
                            }
                        }
                        return false;
                    }

                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return ds.hasNonEmptyTerrainInBounds(canonicalNodeKey);
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        return ds.hasNodeData(canonicalNodeKey, tier);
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
        // 10 ms warm budget reliably passes shouldDeferRefineForCruisePhaseOrBudget even under
        // cold JIT, then expires during the 12 ms spin inside collectRefineCandidates ->
        // hasAnyFine1mData().
        pacing.setSoftNonUrgentBudgetNanos(10_000_000L);
        pacing.setWarmStrictDeadlineEnabled(true);
        DualWatermarkPressureController.ControlDirective normalDir =
                new DualWatermarkPressureController.ControlDirective(
                        1L, false, false, false, 64, 0, true, false, 0.2, 0.2, 1.0);
        CutSetMaskSolver.SolvePlan deferred =
                CutSetMaskSolver.solve(
                        1L,
                        1L,
                        cache,
                        cam,
                        mask,
                        expiringDs,
                        normalDir,
                        64,
                        3,
                        List.of(),
                        false,
                        null,
                        pacing);
        assertEquals(
                1,
                fine1mCheckCalls[0],
                "Frame 1 must enter collectRefineCandidates past"
                        + " shouldDeferRefineForCruisePhaseOrBudget");
        assertTrue(
                deferred.hasPendingWork(),
                "Budget-deferred refine scan inside collectRefineCandidates must report"
                        + " hasPendingWork()=true");

        // Next frame with restored budget (same camera, same cacheVersion, same readableVer): must
        // NOT skip refine sweep!
        expireInsideCollect[0] = false;
        pacing.setSoftNonUrgentBudgetNanos(50_000_000L);
        CutSetMaskSolver.SolvePlan retried =
                CutSetMaskSolver.solve(
                        2L,
                        1L,
                        cache,
                        cam,
                        mask,
                        expiringDs,
                        normalDir,
                        64,
                        3,
                        List.of(),
                        false,
                        null,
                        pacing);
        assertFalse(
                retried.delta().uploads().isEmpty(),
                "Deferred refine scan must retry and emit L2->L1 refinement on the next frame"
                        + " without requiring camera movement");
    }

    @Test
    void directCoarseHandoffNeverExemptsUnretiredFallbackL1InOtherQuadrantOrUnreadySiblingNy() {
        // [R13-B1] Subcase A (Cross-quadrant partial flush): Quadrant (0..3,0..3) puts L1(0,0,0)
        // in handoffRetires, while Quadrant (4..7,0..3) still has unretired ACTIVE NO_PARENT
        // fallback L1_2M(4,0,0) [lod=1] beneath planned ACTIVE L2(1,1,0) [lod=2].
        // ColumnLodAtomicityGuard must report CONFLICT (true), never blank-exempt NO_PARENT L1!
        long q0L1 = PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 0, 0), ResidencyTier.L1_2M);
        long q1L1 = PackedNodeKey.withTier(PackedNodeKey.packLod0(4, 0, 0), ResidencyTier.L1_2M);
        long q0L2 =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 0, 0), ResidencyTier.SUPER);
        long q1L2Upper =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 4, 4, 0), ResidencyTier.SUPER);
        PyramidResidencyCache cacheA = new PyramidResidencyCache();
        cacheA.registerResident(
                nativeTicket(q0L1, 1, 0),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        cacheA.registerResident(
                nativeTicket(q1L1, 1, 0),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        List<CutSetMaskSolver.PlannedUpload> plannedA =
                List.of(
                        new CutSetMaskSolver.PlannedUpload(
                                nativeTicket(q0L2, 2, 2),
                                PyramidResidencyCache.NO_PARENT,
                                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                false,
                                false,
                                false),
                        new CutSetMaskSolver.PlannedUpload(
                                nativeTicket(q1L2Upper, 2, 2),
                                PyramidResidencyCache.NO_PARENT,
                                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                false,
                                false,
                                false));
        ColumnLodAtomicityGuard.LocalExclusions exclA =
                new ColumnLodAtomicityGuard.LocalExclusions(
                        null,
                        null,
                        null,
                        null,
                        List.of(new CutSetMaskSolver.PlannedHandoffRetire(q0L1, q0L2)));
        assertTrue(
                ColumnLodAtomicityGuard.hasExternalColumnLodConflict(
                        plannedA,
                        List.of(),
                        null,
                        null,
                        exclA,
                        cacheA,
                        new PrimitiveLongHashSet(4),
                        new PrimitiveLongHashSet(4),
                        new PrimitiveLongHashSet(4)),
                "Handoff retiring q0L1 must NEVER exempt unretired ACTIVE fallback q1L1 in"
                        + " another quadrant from conflict detection");

        // [R13-B1] Subcase B (Single-ny fillMissingSubCells with unready sibling ny=-1): L4(ny=0)
        // tries direct coarse handoff for L3(8,0,8) retiring sy=4 fallback L1(12,4,12), while
        // sibling L4(ny=-1) is NOT resident/ready and standalone fallback L1(12,-4,12) [lod=1]
        // remains ACTIVE in cache. fillMissingSubCells must refuse committing L3(ny=0) above
        // unretired L1(12,-4,12)!
        long l4Ny0 =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(4, 0, 0, 0), ResidencyTier.SUPER);
        long l3Ny0Canon = PackedNodeKey.fromSection(3, 8, 0, 8);
        long l3Ny0 = PackedNodeKey.withTier(l3Ny0Canon, ResidencyTier.SUPER);
        long fbUpper =
                PackedNodeKey.withTier(PackedNodeKey.packLod0(12, 4, 12), ResidencyTier.L1_2M);
        long fbLower =
                PackedNodeKey.withTier(PackedNodeKey.packLod0(12, -4, 12), ResidencyTier.L1_2M);
        PyramidResidencyCache cacheB = new PyramidResidencyCache();
        cacheB.registerResident(
                nativeTicket(l4Ny0, 4, 4),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cacheB.entry(l4Ny0).hadL0SkippedChild = true;
        cacheB.registerResident(
                nativeTicket(fbUpper, 1, 0),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        cacheB.registerResident(
                nativeTicket(fbLower, 1, 0),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        PyramidDataSource dsB =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return canonicalNodeKey == l3Ny0Canon;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        return tier == ResidencyTier.SUPER && canonicalNodeKey == l3Ny0Canon;
                    }

                    @Override
                    public boolean superNodeCoversFallbackColumn(
                            long canonicalSuperKey, long canonicalCellKey) {
                        return canonicalSuperKey == l3Ny0Canon;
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
        // Camera at L3 distance (> r2Blocks) so canDirectCoarseHandoff is true for L3(8,0,8).
        LodDesiredField.CameraFieldInput l3Cam =
                new LodDesiredField.CameraFieldInput(
                        640.0, 96.0, 128.0, -1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 3.0f, 4, 80, false,
                        1.0f, 12.0f, 4, -8, 15, false);
        LodDesiredField.BaselineRingRadii l3Radii = LodDesiredField.solveBaselineRingRadii(l3Cam);
        List<UploadTicket> uploadsB = new ArrayList<>();
        CutSetUrgentSplitPlanner.fillMissingSubCells(
                cacheB.entry(l4Ny0),
                false,
                2L,
                l3Cam,
                l3Radii,
                cacheB,
                new ColumnEmptyMaskTable(),
                dsB,
                64,
                uploadsB,
                new ArrayList<>(),
                new ArrayList<>(),
                new ArrayList<>(),
                new PrimitiveLongHashSet(8),
                new PrimitiveLongHashSet(8),
                new PrimitiveLongHashSet(8),
                new ArrayList<>(),
                new PrimitiveLongHashSet(8),
                new int[4],
                new boolean[] {false});
        assertTrue(
                uploadsB.stream().noneMatch(u -> u.tieredNodeKey() == l3Ny0),
                "L4(ny=0) fillMissingSubCells must refuse direct coarse handoff of L3(8,0,8) when"
                        + " sibling ny=-1 cannot also hand off its ACTIVE fallback L1(12,-4,12)");

        // Positive Subcase C: When sibling L4(ny=-1) IS DORMANT_HIDDEN and L3(8,-8,8) is ready,
        // fillMissingSubCells must atomically stage BOTH L3(8,0,8) and L3(8,-8,8) and queue BOTH
        // fbUpper and fbLower in plannedHandoffRetires in a single frame.
        long l4NyNeg1 =
                PackedNodeKey.withTier(
                        PackedNodeKey.fromSection(4, 0, -16, 0), ResidencyTier.SUPER);
        long l3NyNeg1Canon = PackedNodeKey.fromSection(3, 8, -8, 8);
        long l3NyNeg1 = PackedNodeKey.withTier(l3NyNeg1Canon, ResidencyTier.SUPER);
        cacheB.registerResident(
                nativeTicket(l4NyNeg1, 4, 4),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        PyramidDataSource dsBothReady =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return canonicalNodeKey == l3Ny0Canon || canonicalNodeKey == l3NyNeg1Canon;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        return tier == ResidencyTier.SUPER
                                && hasNonEmptyTerrainInBounds(canonicalNodeKey);
                    }

                    @Override
                    public boolean superNodeCoversFallbackColumn(
                            long canonicalSuperKey, long canonicalCellKey) {
                        return canonicalSuperKey == l3Ny0Canon
                                || canonicalSuperKey == l3NyNeg1Canon;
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
        List<UploadTicket> uploadsC = new ArrayList<>();
        List<CutSetMaskSolver.PlannedHandoffRetire> handoffsC = new ArrayList<>();
        CutSetUrgentSplitPlanner.fillMissingSubCells(
                cacheB.entry(l4Ny0),
                false,
                3L,
                l3Cam,
                l3Radii,
                cacheB,
                new ColumnEmptyMaskTable(),
                dsBothReady,
                64,
                uploadsC,
                new ArrayList<>(),
                new ArrayList<>(),
                handoffsC,
                new PrimitiveLongHashSet(8),
                new PrimitiveLongHashSet(8),
                new PrimitiveLongHashSet(8),
                new ArrayList<>(),
                new PrimitiveLongHashSet(8),
                new int[4],
                new boolean[] {false});
        assertTrue(
                uploadsC.stream().anyMatch(u -> u.tieredNodeKey() == l3Ny0)
                        && uploadsC.stream().anyMatch(u -> u.tieredNodeKey() == l3NyNeg1),
                "Dual-ny ready fillMissingSubCells must atomically upload both L3(ny=0) and"
                        + " L3(ny=-1)");
        assertTrue(
                handoffsC.stream().anyMatch(h -> h.fallbackTieredKey() == fbUpper)
                        && handoffsC.stream().anyMatch(h -> h.fallbackTieredKey() == fbLower),
                "Dual-ny ready fillMissingSubCells must atomically retire both fbUpper and"
                        + " fbLower");
    }

    @Test
    void activeRootAdmissionNeverCommitsCoarseL2AboveSiblingDormantL2ActiveL1() {
        // [R14-B1] Subcase 1: L2(0,0,3) [sy=0..3] is DORMANT_HIDDEN with ACTIVE L1_2M(0,0,12)
        // [lod=1]. L2(0,1,3) [sy=4..7] is a new pureSkeleton candidate.
        // admitNewInHorizonRootsAtomic
        // must NEVER commit ACTIVE L2(0,1,3) [lod=2] above ACTIVE L1_2M(0,0,12) [lod=1]!
        long l2Ny0 =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 0, 12), ResidencyTier.SUPER);
        long l2Ny1Canon = PackedNodeKey.fromSection(2, 0, 4, 12);
        long l2Ny1 = PackedNodeKey.withTier(l2Ny1Canon, ResidencyTier.SUPER);
        long l1Sy0 = PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 0, 12), ResidencyTier.L1_2M);
        PyramidResidencyCache cache = new PyramidResidencyCache();
        cache.registerResident(
                nativeTicket(l2Ny0, 2, 2),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cache.registerResident(
                nativeTicket(l1Sy0, 1, 0),
                l2Ny0,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return canonicalNodeKey == l2Ny1Canon;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        return tier == ResidencyTier.SUPER && canonicalNodeKey == l2Ny1Canon;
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
        RootHorizonGridScanner.RootCandidate cand =
                new RootHorizonGridScanner.RootCandidate(
                        l2Ny1Canon, l2Ny1, 180.0, CutSetMaskSolver.L0Coverage.NONE, false);
        List<CutSetMaskSolver.PlannedUpload> planned = new ArrayList<>();
        CutSetColumnAtomicityPlanner.admitNewInHorizonRootsAtomic(
                List.of(cand),
                2,
                ResidencyTier.SUPER,
                2,
                2L,
                cam,
                radii,
                new ColumnEmptyMaskTable(),
                ds,
                cache,
                null,
                0L,
                64,
                64,
                new boolean[] {false},
                new ArrayList<>(),
                planned,
                new ArrayList<>(),
                new ArrayList<>(),
                new ArrayList<>(),
                new PrimitiveLongHashSet(8),
                new PrimitiveLongHashSet(8),
                new PrimitiveLongHashSet(8),
                new ArrayList<>(),
                new PrimitiveLongHashSet(8),
                new int[4]);
        assertTrue(
                planned.stream()
                        .noneMatch(pu ->
                                pu.ticket().tieredNodeKey() == l2Ny1
                                        && pu.initialState()
                                                == PyramidResidencyCache.NodeResidencyState.ACTIVE),
                "commitWholeColumnActiveRoot must NEVER emit ACTIVE L2(0,1,3) [lod=2] above"
                        + " resident ACTIVE L1_2M(0,0,12) [lod=1]");
    }

    @Test
    void activeRootAdmissionNeverRetiresUncoveredSiblingNyFallbackL1() {
        // [R14-B1] Subcase 2a: L4(0,0,0) [sy=0..15] is a pureSkeleton root candidate while
        // L4(0,-1,0) [sy=-16..-1] is unrolled/absent and holds a live standalone ACTIVE fallback
        // L1_2M(0,-4,0). Admitting L4(0,0,0) must NEVER retire uncovered L1_2M(0,-4,0) or emit
        // ACTIVE L4(0,0,0) [lod=4] above it!
        long l4Ny0Canon = PackedNodeKey.fromSection(4, 0, 0, 0);
        long l4Ny0 = PackedNodeKey.withTier(l4Ny0Canon, ResidencyTier.SUPER);
        long fbLower =
                PackedNodeKey.withTier(PackedNodeKey.packLod0(0, -4, 0), ResidencyTier.L1_2M);
        PyramidResidencyCache cache = new PyramidResidencyCache();
        cache.registerResident(
                nativeTicket(fbLower, 1, 0),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return canonicalNodeKey == l4Ny0Canon;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        return tier == ResidencyTier.SUPER && canonicalNodeKey == l4Ny0Canon;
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
                        800.0, 96.0, 8.0, -1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 3.0f, 4, 96, false,
                        1.0f, 12.0f, 4, -8, 15, false);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(cam);
        RootHorizonGridScanner.RootCandidate cand =
                new RootHorizonGridScanner.RootCandidate(
                        l4Ny0Canon, l4Ny0, 700.0, CutSetMaskSolver.L0Coverage.NONE, false);
        List<CutSetMaskSolver.PlannedUpload> planned = new ArrayList<>();
        List<CutSetMaskSolver.PlannedHandoffRetire> handoffRetires = new ArrayList<>();
        PrimitiveLongHashSet retireSet = new PrimitiveLongHashSet(8);
        CutSetColumnAtomicityPlanner.admitNewInHorizonRootsAtomic(
                List.of(cand),
                4,
                ResidencyTier.SUPER,
                4,
                2L,
                cam,
                radii,
                new ColumnEmptyMaskTable(),
                ds,
                cache,
                null,
                0L,
                64,
                64,
                new boolean[] {false},
                new ArrayList<>(),
                planned,
                new ArrayList<>(),
                new ArrayList<>(),
                handoffRetires,
                new PrimitiveLongHashSet(8),
                new PrimitiveLongHashSet(8),
                new PrimitiveLongHashSet(8),
                new ArrayList<>(),
                retireSet,
                new int[4]);
        assertFalse(
                retireSet.contains(fbLower),
                "Admitting L4(0,0,0) must NEVER retire uncovered sibling ny=-1 fallback L1(0,-4,0)");
        assertTrue(
                handoffRetires.stream().noneMatch(h -> h.fallbackTieredKey() == fbLower),
                "Admitting L4(0,0,0) must NEVER handoff-retire uncovered sibling ny=-1 fallback");
        assertTrue(
                planned.stream()
                        .noneMatch(pu ->
                                pu.ticket().tieredNodeKey() == l4Ny0
                                        && pu.initialState()
                                                == PyramidResidencyCache.NodeResidencyState.ACTIVE),
                "Admitting L4(0,0,0) must NOT emit ACTIVE L4(lod=4) above unretired fallback"
                        + " L1(0,-4,0)");
    }

    @Test
    void coarsenNeverRetiresUncoveredSiblingNyFallbackL1OrMixesLodWithMissingNySibling() {
        // [R14-B1] Subcase 2b: Valid unmixed column where L2(0,0,0) [sy=0..3] is DORMANT_HIDDEN
        // with ACTIVE child L1_2M(0,0,0), while sibling L2(0,-1,0) [sy=-4..-1] is NOT resident and
        // holds a standalone ACTIVE fallback L1_2M(0,-4,0). At far L2 coarsen distance, coarsening
        // L2(0,0,0) must NOT retire uncovered L1_2M(0,-4,0) or unhide L2(0,0,0) while sibling ny=-1
        // still holds an unretired fallback L1 (whereas removing fbLower lets L2(0,0,0) coarsen).
        long l2Ny0Canon = PackedNodeKey.fromSection(2, 0, 0, 0);
        long l2Ny0 = PackedNodeKey.withTier(l2Ny0Canon, ResidencyTier.SUPER);
        long l1UpperCanon = PackedNodeKey.packLod0(0, 0, 0);
        long l1Upper = PackedNodeKey.withTier(l1UpperCanon, ResidencyTier.L1_2M);
        long fbLowerCanon = PackedNodeKey.packLod0(0, -4, 0);
        long fbLower = PackedNodeKey.withTier(fbLowerCanon, ResidencyTier.L1_2M);
        PyramidResidencyCache cache = new PyramidResidencyCache();
        cache.registerResident(
                nativeTicket(l2Ny0, 2, 2),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cache.registerResident(
                nativeTicket(l1Upper, 1, 0),
                l2Ny0,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        cache.registerResident(
                nativeTicket(fbLower, 1, 0),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        LodDesiredField.CameraFieldInput farCam =
                new LodDesiredField.CameraFieldInput(
                        480.0, 96.0, 8.0, -1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 3.0f, 2, 64, false,
                        1.0f, 12.0f, 2, -8, 7, false);
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return canonicalNodeKey == l2Ny0Canon
                                || canonicalNodeKey == l1UpperCanon
                                || canonicalNodeKey == fbLowerCanon;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        return (tier == ResidencyTier.SUPER && canonicalNodeKey == l2Ny0Canon)
                                || (tier == ResidencyTier.L1_2M
                                        && (canonicalNodeKey == l1UpperCanon
                                                || canonicalNodeKey == fbLowerCanon));
                    }

                    @Override
                    public boolean isSuperNodePageDirty(long canonicalSuperKey) {
                        return true;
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
        DualWatermarkPressureController.ControlDirective normalDir =
                new DualWatermarkPressureController.ControlDirective(
                        2L, false, false, false, 64, 0, true, false, 0.2, 0.2, 1.0);
        CutSetMaskSolver.SolvePlan plan =
                CutSetMaskSolver.solve(
                        2L,
                        1L,
                        cache,
                        farCam,
                        new ColumnEmptyMaskTable(),
                        ds,
                        normalDir,
                        64,
                        3,
                        List.of(),
                        false,
                        null,
                        null);
        for (long rk : plan.plannedRetires()) {
            assertFalse(
                    rk == fbLower,
                    "coarsenParent(L2(0,0,0)) must NEVER retire uncovered sibling ny=-1 fallback"
                            + " L1_2M(0,-4,0)");
        }
        for (long uk : plan.plannedUnhides()) {
            assertFalse(
                    uk == l2Ny0,
                    "L2(0,0,0) must NOT coarsen to ACTIVE while missing sibling ny=-1 still holds"
                            + " unretired fallback L1_2M(0,-4,0)");
        }

        // Control: without uncovered sibling fallback fbLower, the exact same farCam genuinely
        // triggers Phase-3 coarsen of L2(0,0,0) (proving the guard above is non-vacuous).
        PyramidResidencyCache controlCache = new PyramidResidencyCache();
        controlCache.registerResident(
                nativeTicket(l2Ny0, 2, 2),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        controlCache.registerResident(
                nativeTicket(l1Upper, 1, 0),
                l2Ny0,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        CutSetMaskSolver.SolvePlan controlPlan =
                CutSetMaskSolver.solve(
                        2L,
                        1L,
                        controlCache,
                        farCam,
                        new ColumnEmptyMaskTable(),
                        ds,
                        normalDir,
                        64,
                        3,
                        List.of(),
                        false,
                        null,
                        null);
        boolean unhidL2 = false;
        for (long uk : controlPlan.plannedUnhides()) {
            if (uk == l2Ny0) {
                unhidL2 = true;
            }
        }
        assertTrue(
                unhidL2,
                "Control: without sibling fallback L1_2M(0,-4,0), L2(0,0,0) must coarsen to"
                        + " ACTIVE");
    }

    @Test
    void phase2SuperUnhideNeverMixesLodAboveRefinedOrFallbackSiblingNy() {
        // [R15-B1] Subcase 1: L2(0,0,0) [sy=0..3] is DORMANT_HIDDEN (hiddenByL0=true,
        // childCount=0, hiddenEmptyRefined=false) while sibling L2(0,-1,0) [sy=-4..-1] is
        // DORMANT_HIDDEN with ACTIVE child L1_2M(0,-4,0) (lod=1). When L0 vacates L2(0,0,0) inside
        // R1, Phase-2 reconcileSingleEntry must NOT unhide L2(0,0,0) to ACTIVE (lod=2) above
        // ACTIVE L1_2M(0,-4,0) (lod=1).
        long l2Ny0Canon = PackedNodeKey.fromSection(2, 0, 0, 0);
        long l2Ny0 = PackedNodeKey.withTier(l2Ny0Canon, ResidencyTier.SUPER);
        long l2NyNeg1Canon = PackedNodeKey.fromSection(2, 0, -4, 0);
        long l2NyNeg1 = PackedNodeKey.withTier(l2NyNeg1Canon, ResidencyTier.SUPER);
        long l1UpperCanon = PackedNodeKey.packLod0(0, 0, 0);
        long l1LowerCanon = PackedNodeKey.packLod0(0, -4, 0);
        long l1Lower = PackedNodeKey.withTier(l1LowerCanon, ResidencyTier.L1_2M);

        PyramidResidencyCache cache = new PyramidResidencyCache();
        cache.registerResident(
                nativeTicket(l2Ny0, 2, 2),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                true);
        cache.registerResident(
                nativeTicket(l2NyNeg1, 2, 2),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cache.registerResident(
                nativeTicket(l1Lower, 1, 0),
                l2NyNeg1,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);

        LodDesiredField.CameraFieldInput nearCam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 64.0, 8.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 2, 64, false, 1.0f,
                        12.0f, 2, -8, 7, false);
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return canonicalNodeKey == l2Ny0Canon
                                || canonicalNodeKey == l2NyNeg1Canon
                                || canonicalNodeKey == l1UpperCanon
                                || canonicalNodeKey == l1LowerCanon;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        return (tier == ResidencyTier.SUPER
                                        && (canonicalNodeKey == l2Ny0Canon
                                                || canonicalNodeKey == l2NyNeg1Canon))
                                || (tier == ResidencyTier.L1_2M
                                        && (canonicalNodeKey == l1UpperCanon
                                                || canonicalNodeKey == l1LowerCanon));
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
        DualWatermarkPressureController.ControlDirective normalDir =
                new DualWatermarkPressureController.ControlDirective(
                        2L, false, false, false, 64, 0, true, false, 0.2, 0.2, 1.0);
        CutSetMaskSolver.SolvePlan plan =
                CutSetMaskSolver.solve(
                        2L,
                        1L,
                        cache,
                        nearCam,
                        new ColumnEmptyMaskTable(),
                        ds,
                        normalDir,
                        64,
                        3,
                        List.of(),
                        false,
                        null,
                        null);
        for (long uk : plan.plannedUnhides()) {
            assertFalse(
                    uk == l2Ny0,
                    "Phase-2 reconcileSingleEntry must NEVER unhide L2(0,0,0) (lod=2) above"
                            + " ACTIVE sibling L1_2M(0,-4,0) (lod=1)");
        }
        long l1UpperTiered = PackedNodeKey.withTier(l1UpperCanon, ResidencyTier.L1_2M);
        assertTrue(
                plan.plannedUploads().stream()
                        .anyMatch(pu ->
                                pu.ticket().tieredNodeKey() == l1UpperTiered
                                        && pu.initialState()
                                                == PyramidResidencyCache.NodeResidencyState.ACTIVE),
                "Blocked L2(0,0,0) unhide should route to parentsWithVacatedL0 so Phase-5"
                        + " backfills matching L1_2M(0,0,0)");
    }

    @Test
    void phase2Shift0FallbackUnhideBlockedBeneathActiveSuperSiblingAndRecoversAfterSplit() {
        // [R15-B1] Subcase 2: ACTIVE L4(0,0,0) (lod=4) coexists in column (0,0) with a
        // DORMANT_HIDDEN (hiddenByL0=true) standalone fallback L1_2M(0,-4,0). When L0 vacates
        // (0,-4,0), reconcileShift0L0Precedence must NOT unhide L1_2M(0,-4,0) beneath ACTIVE
        // L4(0,0,0); once L4(0,0,0) hides on the next frame, incremental L0 reconcile must wake up
        // and unhide L1_2M(0,-4,0) cleanly.
        long l4Ny0Canon = PackedNodeKey.fromSection(4, 0, 0, 0);
        long l4Ny0 = PackedNodeKey.withTier(l4Ny0Canon, ResidencyTier.SUPER);
        long fbLowerCanon = PackedNodeKey.packLod0(0, -4, 0);
        long fbLower = PackedNodeKey.withTier(fbLowerCanon, ResidencyTier.L1_2M);

        PyramidResidencyCache cache = new PyramidResidencyCache();
        cache.registerResident(
                nativeTicket(l4Ny0, 4, 4),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        cache.registerResident(
                nativeTicket(fbLower, 1, 0),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                true);

        LodDesiredField.CameraFieldInput nearCam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 64.0, 8.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 4, 64, false, 1.0f,
                        12.0f, 4, -16, 15, false);
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return canonicalNodeKey == l4Ny0Canon || canonicalNodeKey == fbLowerCanon;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        return (tier == ResidencyTier.SUPER && canonicalNodeKey == l4Ny0Canon)
                                || (tier == ResidencyTier.L1_2M
                                        && canonicalNodeKey == fbLowerCanon);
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
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        CutSetSolverPacingState pacing = new CutSetSolverPacingState();
        DualWatermarkPressureController.ControlDirective normalDir =
                new DualWatermarkPressureController.ControlDirective(
                        2L, false, false, false, 64, 0, true, false, 0.2, 0.2, 1.0);

        CutSetMaskSolver.SolvePlan plan1 =
                CutSetMaskSolver.solve(
                        2L, 1L, cache, nearCam, mask, ds, normalDir, 64, 3, List.of(), false, null,
                        pacing);
        for (long uk : plan1.plannedUnhides()) {
            assertFalse(
                    uk == fbLower,
                    "Phase-2 reconcileShift0L0Precedence must NEVER unhide fallback"
                            + " L1_2M(0,-4,0) beneath ACTIVE L4(0,0,0)");
        }

        // Frame 2: L4(0,0,0) hides in refined state (as applyPlannedHideToCache marks on split),
        // with zero mask changes; incremental L0 reconcile must re-visit deferred fbLower and
        // unhide it cleanly.
        cache.markHidden(l4Ny0, false);
        cache.setHiddenEmptyRefined(l4Ny0, true);
        CutSetMaskSolver.SolvePlan plan2 =
                CutSetMaskSolver.solve(
                        3L, 1L, cache, nearCam, mask, ds, normalDir, 64, 3, List.of(), false, null,
                        pacing);
        boolean unhidFb = false;
        for (long uk : plan2.plannedUnhides()) {
            if (uk == fbLower) {
                unhidFb = true;
            }
        }
        assertTrue(
                unhidFb,
                "Recovery: once conflicting ACTIVE L4(0,0,0) hides, incremental L0 reconcile must"
                        + " unhide deferred fallback L1_2M(0,-4,0)");
    }

    @Test
    void fallbackAdmissionRespectsSameFrameUnhideSetForSuperNode() {
        // [R15-B2] Trace 1: L4(0,0,0) is DORMANT_HIDDEN (hiddenByL0=true, childCount=0) inside R1
        // while L4(0,-1,0) is absent/unrolled. When L0 vacates column (0,0) on Frame T, Phase-2
        // adds L4(0,0,0) (lod=4) to unhideSet; same-frame Phase-6 priority/deferred fallback L1_2M
        // admission must see unhideSet and MUST NOT emit overlapping/mixed-LOD fallback L1_2M in
        // column (0,0).
        long l4Ny0Canon = PackedNodeKey.fromSection(4, 0, 0, 0);
        long l4Ny0 = PackedNodeKey.withTier(l4Ny0Canon, ResidencyTier.SUPER);
        long l1UpperCanon = PackedNodeKey.packLod0(0, 0, 0);
        long l1LowerCanon = PackedNodeKey.packLod0(0, -4, 0);

        PyramidResidencyCache cache = new PyramidResidencyCache();
        cache.registerResident(
                nativeTicket(l4Ny0, 4, 4),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                true);

        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        mask.setSectionState(0, 0, 0, true, false);
        mask.setSectionState(0, -4, 0, true, false);
        mask.removeColumn(0, 0); // vacated L0 -> triggers both Phase-2 unhide & priority handoff

        LodDesiredField.CameraFieldInput nearCam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 64.0, 8.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 4, 64, false, 1.0f,
                        12.0f, 4, -16, 15, false);
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return canonicalNodeKey == l4Ny0Canon
                                || canonicalNodeKey == l1UpperCanon
                                || canonicalNodeKey == l1LowerCanon;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        return (tier == ResidencyTier.SUPER && canonicalNodeKey == l4Ny0Canon)
                                || (tier == ResidencyTier.L1_2M
                                        && (canonicalNodeKey == l1UpperCanon
                                                || canonicalNodeKey == l1LowerCanon));
                    }

                    @Override
                    public boolean hasAnyLod1InRegion(int rx, int rz) {
                        return rx == 0 && rz == 0;
                    }

                    @Override
                    public boolean hasAnyLod1InColumn(int sx, int sz) {
                        return sx == 0 && sz == 0;
                    }

                    @Override
                    public boolean hasAnyLod1InColumnYRange(int sx, int sz, int y0, int y1) {
                        return sx == 0 && sz == 0 && ((0 >= y0 && 0 < y1) || (-4 >= y0 && -4 < y1));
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
        RootHorizonGridScanner scanner = new RootHorizonGridScanner();
        CutSetSolverPacingState pacing = new CutSetSolverPacingState();
        DualWatermarkPressureController.ControlDirective normalDir =
                new DualWatermarkPressureController.ControlDirective(
                        2L, false, false, false, 64, 0, true, false, 0.2, 0.2, 1.0);
        CutSetMaskSolver.SolvePlan plan =
                CutSetMaskSolver.solve(
                        2L, 1L, cache, nearCam, mask, ds, normalDir, 64, 3, List.of(), false,
                        scanner, pacing);
        boolean unhidL4 = false;
        for (long uk : plan.plannedUnhides()) {
            if (uk == l4Ny0) {
                unhidL4 = true;
            }
        }
        assertTrue(unhidL4, "Precondition: Phase-2 must unhide L4(0,0,0) when L0 vacates (0,0)");
        boolean emittedFallbackL1InCol =
                plan.plannedUploads().stream()
                        .anyMatch(pu ->
                                pu.initialState() == PyramidResidencyCache.NodeResidencyState.ACTIVE
                                        && pu.ticket().nodeShift() == 0
                                        && pu.ticket().lodLevel() == 1
                                        && PackedNodeKey.originSectionX(
                                                        PackedNodeKey.stripTier(
                                                                pu.ticket().tieredNodeKey()))
                                                == 0
                                        && PackedNodeKey.originSectionZ(
                                                        PackedNodeKey.stripTier(
                                                                pu.ticket().tieredNodeKey()))
                                                == 0);
        assertFalse(
                emittedFallbackL1InCol,
                "Fallback L1_2M admission must NOT emit ACTIVE L1_2M in column (0,0) on the same"
                        + " frame L4(0,0,0) is in unhideSet");
    }

    @Test
    void fallbackAdmissionRespectsSameFrameDerivedL1PlannedUploads() {
        // [R15-B2] Trace 2: L2(0,0,0) (ACTIVE, lod=2) refines in Phase-6 into ACTIVE DERIVED
        // L1_2M(0,0,0) (lod=2, L2(0,0,0) placed in hideSet) while L2(0,-1,0) is absent/unrolled
        // with native L1_2M(0,-4,0) available. Same-frame deferred fallback admission must see the
        // DERIVED lod=2 PlannedUpload in column (0,0) and MUST NOT emit NATIVE L1_2M(0,-4,0)
        // (lod=1) in the same frame!
        long l2Ny0Canon = PackedNodeKey.fromSection(2, 0, 0, 0);
        long l2Ny0 = PackedNodeKey.withTier(l2Ny0Canon, ResidencyTier.SUPER);
        long l1UpperCanon = PackedNodeKey.packLod0(0, 0, 0);
        long l1LowerCanon = PackedNodeKey.packLod0(0, -4, 0);
        long l1UpperTiered = PackedNodeKey.withTier(l1UpperCanon, ResidencyTier.L1_2M);
        long l1LowerTiered = PackedNodeKey.withTier(l1LowerCanon, ResidencyTier.L1_2M);
        VclodV5Codec.PageNodeEntry l2ParentEntry = syntheticParentEntry(l2Ny0Canon);

        PyramidResidencyCache cache = new PyramidResidencyCache();
        cache.registerResident(
                nativeTicket(l2Ny0, 2, 2),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);

        LodDesiredField.CameraFieldInput nearCam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 64.0, 8.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 2, 64, false, 1.0f,
                        12.0f, 2, -8, 7, false);
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return canonicalNodeKey == l2Ny0Canon
                                || canonicalNodeKey == l1UpperCanon
                                || canonicalNodeKey == l1LowerCanon;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        return (tier == ResidencyTier.SUPER && canonicalNodeKey == l2Ny0Canon)
                                || (tier == ResidencyTier.L1_2M
                                        && canonicalNodeKey == l1LowerCanon);
                    }

                    @Override
                    public boolean hasAnyLod1InRegion(int rx, int rz) {
                        return rx == 0 && rz == 0;
                    }

                    @Override
                    public boolean hasAnyLod1InColumn(int sx, int sz) {
                        return sx == 0 && sz == 0;
                    }

                    @Override
                    public boolean hasAnyLod1InColumnYRange(int sx, int sz, int y0, int y1) {
                        return sx == 0 && sz == 0 && (-4 >= y0 && -4 < y1);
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
                        return canonicalParentKey == l2Ny0Canon ? l2ParentEntry : null;
                    }
                };
        DualWatermarkPressureController.ControlDirective normalDir =
                new DualWatermarkPressureController.ControlDirective(
                        2L, false, false, false, 64, 0, true, false, 0.2, 0.2, 1.0);
        CutSetMaskSolver.SolvePlan plan =
                CutSetMaskSolver.solve(
                        2L,
                        1L,
                        cache,
                        nearCam,
                        new ColumnEmptyMaskTable(),
                        ds,
                        normalDir,
                        64,
                        3,
                        List.of(),
                        false,
                        null,
                        null);
        boolean emittedDerivedUpper =
                plan.plannedUploads().stream()
                        .anyMatch(pu ->
                                pu.ticket().tieredNodeKey() == l1UpperTiered
                                        && pu.ticket().derivedChild()
                                        && pu.ticket().lodLevel() == 2);
        assertTrue(
                emittedDerivedUpper,
                "Precondition: Phase-6 must refine L2(0,0,0) into ACTIVE DERIVED L1_2M(0,0,0)"
                        + " (lod=2)");
        boolean emittedNativeLower =
                plan.plannedUploads().stream()
                        .anyMatch(pu ->
                                pu.ticket().tieredNodeKey() == l1LowerTiered
                                        && pu.ticket().lodLevel() == 1);
        assertFalse(
                emittedNativeLower,
                "Deferred fallback admission must NOT emit NATIVE L1_2M(0,-4,0) (lod=1) on the"
                        + " same frame DERIVED L1_2M(0,0,0) (lod=2) is in plannedUploads");
    }

    @Test
    void activeHandoffReplacementEmptyOutcomeRollsBackEntireColumnAtomically() {
        // [R15-B3]: Dual-ny direct coarse handoff emits ACTIVE L4(0,0,0) (replacing fbUpper) and
        // ACTIVE L4(0,-1,0) (replacing fbLower). If arena returns OUTCOME_UPLOADED for L4(0,0,0)
        // and OUTCOME_EMPTY_SHED for L4(0,-1,0), commitPlanByUploadOutcomes MUST roll back the
        // entire column atomically (retiring L4(0,0,0) and keeping BOTH fbUpper & fbLower ACTIVE)
        // instead of committing ACTIVE L4(0,0,0) above unretired ACTIVE fbLower!
        long l4Ny0Canon = PackedNodeKey.fromSection(4, 0, 0, 0);
        long l4NyNeg1Canon = PackedNodeKey.fromSection(4, 0, -16, 0);
        long l4Ny0 = PackedNodeKey.withTier(l4Ny0Canon, ResidencyTier.SUPER);
        long l4NyNeg1 = PackedNodeKey.withTier(l4NyNeg1Canon, ResidencyTier.SUPER);
        long fbUpperCanon = PackedNodeKey.packLod0(0, 0, 0);
        long fbLowerCanon = PackedNodeKey.packLod0(0, -4, 0);
        long fbUpper = PackedNodeKey.withTier(fbUpperCanon, ResidencyTier.L1_2M);
        long fbLower = PackedNodeKey.withTier(fbLowerCanon, ResidencyTier.L1_2M);

        int[] seenDualUploadDelta = {0};
        HorizonArenaPort port =
                new HorizonArenaPort() {
                    @Override
                    public ApplyResult applyDelta(CutSetDelta delta) {
                        List<UploadTicket> ups = delta.uploads();
                        if (ups.isEmpty()) {
                            return new ApplyResult(
                                    0,
                                    delta.hideKeys().length,
                                    delta.unhideKeys().length,
                                    delta.retireKeys().length,
                                    0);
                        }
                        byte[] outcomes = new byte[ups.size()];
                        int uploaded = 0;
                        boolean sawNy0 = false;
                        boolean sawNyNeg1 = false;
                        for (int i = 0; i < ups.size(); i++) {
                            long k = ups.get(i).tieredNodeKey();
                            if (k == l4Ny0) {
                                sawNy0 = true;
                                outcomes[i] = ApplyResult.OUTCOME_UPLOADED;
                                uploaded++;
                            } else if (k == l4NyNeg1) {
                                sawNyNeg1 = true;
                                outcomes[i] = ApplyResult.OUTCOME_EMPTY_SHED;
                            } else {
                                outcomes[i] = ApplyResult.OUTCOME_UPLOADED;
                                uploaded++;
                            }
                        }
                        if (sawNy0 && sawNyNeg1) {
                            seenDualUploadDelta[0]++;
                        }
                        return new ApplyResult(
                                uploaded,
                                delta.hideKeys().length,
                                delta.unhideKeys().length,
                                delta.retireKeys().length,
                                0,
                                outcomes);
                    }

                    @Override
                    public ArenaPressureSnapshot snapshotPressure(long frameIndex) {
                        return new ArenaPressureSnapshot(
                                frameIndex,
                                0L,
                                1_000_000L,
                                0L,
                                1_000_000L,
                                2,
                                4096,
                                0,
                                4096,
                                0,
                                4096,
                                0L,
                                0L,
                                0,
                                0,
                                0.0);
                    }

                    @Override
                    public int drainQuarantine(long completedFrameIndex) {
                        return 0;
                    }

                    @Override
                    public void resetForEpoch(long newWorldEpoch) {}
                };

        NestedMonotoneResidencyController ctrl = new NestedMonotoneResidencyController(port);
        ctrl.cache()
                .registerResident(
                        nativeTicket(fbUpper, 1, 0),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);
        ctrl.cache()
                .registerResident(
                        nativeTicket(fbLower, 1, 0),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);

        LodDesiredField.CameraFieldInput farCam =
                new LodDesiredField.CameraFieldInput(
                        1200.0, 96.0, 8.0, -1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 3.0f, 4, 128, false,
                        1.0f, 12.0f, 4, -16, 15, false);
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return canonicalNodeKey == l4Ny0Canon || canonicalNodeKey == l4NyNeg1Canon;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        return tier == ResidencyTier.SUPER
                                && (canonicalNodeKey == l4Ny0Canon
                                        || canonicalNodeKey == l4NyNeg1Canon);
                    }

                    @Override
                    public boolean superNodeCoversFallbackColumn(
                            long canonicalSuperKey, long canonicalCellKey) {
                        return canonicalSuperKey == l4Ny0Canon
                                || canonicalSuperKey == l4NyNeg1Canon;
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

        ctrl.stepFrame(2L, farCam, ColumnEmptyMaskView.EMPTY, ds);
        assertEquals(
                1,
                seenDualUploadDelta[0],
                "Precondition: dual-ny handoff must attempt uploading both L4(0,0,0) and"
                        + " L4(0,-1,0)");
        assertFalse(
                ctrl.cache().isResident(l4Ny0),
                "Partial EMPTY_SHED on L4(0,-1,0) must atomically roll back sibling L4(0,0,0)");
        assertTrue(
                ctrl.cache().isResident(fbUpper)
                        && ctrl.cache().entry(fbUpper).state
                                == PyramidResidencyCache.NodeResidencyState.ACTIVE,
                "Rolled-back dual-ny handoff must preserve ACTIVE fbUpper (zero terrain hole)");
        assertTrue(
                ctrl.cache().isResident(fbLower)
                        && ctrl.cache().entry(fbLower).state
                                == PyramidResidencyCache.NodeResidencyState.ACTIVE,
                "Rolled-back dual-ny handoff must preserve ACTIVE fbLower (zero mixed LOD)");
    }
}
