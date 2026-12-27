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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * L0 regression tests for Track L-4 final Render-Thread pacing &amp; fast-flight coarsening:
 *
 * <ul>
 *   <li>Union-AABB {@code reconcileL0Precedence} skips 90%+ outside-RD nodes in O(1) while still
 *       reconciling newly-evicted boundary L0 columns with 0 holes and 0 overlaps.
 *   <li>Rolling {@code refineCursor} + cheap distance check before {@code hasNodeData(L1_1M)} +
 *       {@code dataRev}-keyed negative {@code L1_1M} cache eliminates redundant RAM lookups.
 *   <li>Fast-flight rolling {@code coarsenCursor} runs every frame during {@code 90 m/s} jumps,
 *       raises sprint coarsen capacity, and preserves atomic vertical {@code ny} column lockstep.
 * </ul>
 */
final class CutSetSolverRtPacingTest {

    private static final class CountingDataSource implements PyramidDataSource {
        final int minSy;
        final int maxSy;
        boolean allowFine1mData;
        long revision = 1L;
        final AtomicInteger fine1mLookups = new AtomicInteger();
        private final VclodV5Codec.PageNodeEntry template;

        CountingDataSource(int minSy, int maxSy) {
            this.minSy = minSy;
            this.maxSy = maxSy;
            int w0 = QuadData.packWord0Raw(0, 0, 0, 16, 16, QuadDirection.UP.dir(), 0xF0, true);
            int w1 = QuadData.packWord1Raw(15, false, false, 9, 0, 2);
            this.template =
                    new VclodV5Codec.PageNodeEntry(
                            PackedNodeKey.pack(2, 0, 0, 1),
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
            if (!hasNonEmptyTerrainInBounds(canonicalNodeKey)) {
                return false;
            }
            if (tier == ResidencyTier.L1_1M) {
                fine1mLookups.incrementAndGet();
                return allowFine1mData;
            }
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
            return revision;
        }
    }

    private static LodDesiredField.CameraFieldInput cam(
            double x, double z, int rd, int horizon, int maxLod, boolean allowFine1m) {
        return new LodDesiredField.CameraFieldInput(
                x,
                96.0,
                z,
                0.0,
                0.0,
                1.0,
                70.0f,
                70.0f,
                1440,
                1.5f,
                rd,
                horizon,
                false,
                1.0f,
                12.0f,
                maxLod,
                0,
                7,
                allowFine1m);
    }

    @Test
    void reconcileL0UnionAabbSkipsFarNodesAndUnhidesEvictedBoundaryColumnImmediately() {
        InMemoryHorizonArenaOracle arena =
                new InMemoryHorizonArenaOracle(
                        new InMemoryHorizonArenaOracle.PoolCapacities(
                                800_000L, 120_000L, 8_192, 4_096, 8_192),
                        3,
                        true);
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        controller.pacingState().setSoftNonUrgentBudgetNanos(0L);
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
        CountingDataSource ds = new CountingDataSource(4, 4);

        // Seed live L0 at (0,4,0) and (1,4,0) so bounds are [0..1] x [0..0].
        l0Mask.setSectionState(0, 4, 0, true, false);
        l0Mask.setSectionState(1, 4, 0, true, false);
        assertTrue(l0Mask.hasLiveL0Bounds());
        assertEquals(0, l0Mask.minL0Cx());
        assertEquals(1, l0Mask.maxL0Cx());
        assertEquals(0, l0Mask.minL0Cz());
        assertEquals(0, l0Mask.maxL0Cz());

        // Populate a 24c horizon around (8, 8) with maxActiveLod=2 (many far L2 nodes outside
        // [0..1]).
        LodDesiredField.CameraFieldInput c = cam(8.0, 8.0, 4, 24, 2, false);
        for (long f = 1L; f <= 12L; f++) {
            controller.stepFrame(f, c, l0Mask, ds);
        }
        assertTrue(controller.cache().residentNodeCount() > 50);

        // Mutate inside L0 bounds -> triggers reconcileL0Precedence and skips all far outside-AABB
        // nodes!
        long skippedBefore = controller.pacingState().l0AabbSkippedNodes();
        l0Mask.setSectionState(0, 4, 1, true, false);
        controller.stepFrame(20L, c, l0Mask, ds);
        assertTrue(
                controller.pacingState().l0AabbSkippedNodes() > skippedBefore,
                "reconcileL0Precedence must skip outside-AABB resident nodes in O(1)");
        assertEquals(0, arena.countActiveSpatialOverlaps());

        // Evict boundary column (1, 0), shrinking current L0 AABB to [0..0]: union with previous
        // [0..1]
        // must still reconcile & recover coverage for (1, 4, 0) on the exact same frame with 0
        // holes!
        l0Mask.removeColumn(1, 0);
        assertEquals(0, l0Mask.maxL0Cx());
        controller.stepFrame(21L, c, l0Mask, ds);
        assertEquals(0, arena.countActiveSpatialOverlaps());
        PyramidResidencyCache.InvariantAudit audit = controller.cache().auditInvariants(l0Mask, ds);
        assertTrue(audit.isClean(), "Boundary L0 eviction must preserve exact partition: " + audit);
    }

    @Test
    void rollingRefineCursorSkipsFarHasNodeDataAndCachesMissingFine1mPerDataRevision() {
        PyramidResidencyCache cache = new PyramidResidencyCache();
        CutSetSolverPacingState pacing = new CutSetSolverPacingState();
        pacing.setSoftNonUrgentBudgetNanos(0L);
        CountingDataSource ds = new CountingDataSource(4, 4);
        ds.allowFine1mData = false;
        ds.revision = 7L;

        // Populate 2,000 resident ACTIVE L1_2M nodes (> MAX_REFINE_SCAN_PER_FRAME = 768):
        // 40 near nodes inside r1Fine1m (~128 m) + 1,960 far nodes well beyond r1Fine1m.
        int count = 0;
        for (int cx = 0; cx < 40; cx++) {
            long canon = PackedNodeKey.packLod0(cx, 4, 0);
            UploadTicket t =
                    new UploadTicket(
                            PackedNodeKey.withTier(canon, ResidencyTier.L1_2M),
                            1,
                            0,
                            false,
                            false,
                            false,
                            8,
                            0,
                            1L);
            cache.registerResident(
                    t,
                    PyramidResidencyCache.NO_PARENT,
                    PyramidResidencyCache.NodeResidencyState.ACTIVE,
                    false,
                    false);
            count++;
        }
        for (int cx = 80; cx < 150 && count < 2_000; cx++) {
            for (int cz = 0; cz < 28 && count < 2_000; cz++) {
                long canon = PackedNodeKey.packLod0(cx, 4, cz);
                UploadTicket t =
                        new UploadTicket(
                                PackedNodeKey.withTier(canon, ResidencyTier.L1_2M),
                                1,
                                0,
                                false,
                                false,
                                false,
                                8,
                                0,
                                1L);
                cache.registerResident(
                        t,
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);
                count++;
            }
        }
        assertEquals(2_000, cache.residentNodeCount());

        LodDesiredField.CameraFieldInput camera = cam(8.0, 8.0, 4, 160, 1, true);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(camera);
        PrimitiveLongHashSet empty = new PrimitiveLongHashSet(4);

        // Slice 1: scans exactly 768 nodes, leaves 1,232 remaining in cycle.
        List<CutSetMaskSolver.RefineCandidate> slice1 =
                CutSetTreeQueries.collectRefineCandidates(
                        cache, camera, radii, ds, ds.revision, pacing, empty, empty);
        assertTrue(slice1.isEmpty());
        assertEquals(CutSetSolverPacingState.MAX_REFINE_SCAN_PER_FRAME, pacing.refineCursor());
        assertEquals(
                2_000 - CutSetSolverPacingState.MAX_REFINE_SCAN_PER_FRAME,
                pacing.refineRemainingInCycle());
        int lookupsAfterSlice1 = ds.fine1mLookups.get();
        assertTrue(
                lookupsAfterSlice1 > 0 && lookupsAfterSlice1 <= 40,
                "Far L1_2M nodes must be rejected by distance BEFORE hasNodeData(L1_1M); got "
                        + lookupsAfterSlice1);

        // Slices 2..3: finish remaining 1,232 nodes (768 + 464; cycle complete, cursor wraps to 0).
        CutSetTreeQueries.collectRefineCandidates(
                cache, camera, radii, ds, ds.revision, pacing, empty, empty);
        assertEquals(
                2_000 - 2 * CutSetSolverPacingState.MAX_REFINE_SCAN_PER_FRAME,
                pacing.refineRemainingInCycle());
        CutSetTreeQueries.collectRefineCandidates(
                cache, camera, radii, ds, ds.revision, pacing, empty, empty);
        assertEquals(0, pacing.refineRemainingInCycle());
        assertEquals(0, pacing.refineCursor());
        int lookupsAfterFullCycle = ds.fine1mLookups.get();
        assertEquals(
                lookupsAfterSlice1,
                lookupsAfterFullCycle,
                "Tail far L1_2M nodes must trigger 0 hasNodeData(L1_1M) lookups");

        // Second full cycle at SAME dataRevision=7L: negative cache skips 100% of near L1_1M
        // lookups!
        CutSetTreeQueries.collectRefineCandidates(
                cache, camera, radii, ds, ds.revision, pacing, empty, empty);
        CutSetTreeQueries.collectRefineCandidates(
                cache, camera, radii, ds, ds.revision, pacing, empty, empty);
        CutSetTreeQueries.collectRefineCandidates(
                cache, camera, radii, ds, ds.revision, pacing, empty, empty);
        assertEquals(
                lookupsAfterFullCycle,
                ds.fine1mLookups.get(),
                "Repeated sweeps at unchanged dataRevision must pay 0 redundant hasNodeData(L1_1M) calls");
        assertTrue(pacing.skippedMissingFine1mLookups() >= lookupsAfterFullCycle);

        // Bump dataRevision=8L & enable L1_1M data -> negative cache invalidates immediately and
        // finds upgrades!
        ds.revision = 8L;
        ds.allowFine1mData = true;
        List<CutSetMaskSolver.RefineCandidate> afterRevBump =
                CutSetTreeQueries.collectRefineCandidates(
                        cache, camera, radii, ds, ds.revision, pacing, empty, empty);
        assertFalse(
                afterRevBump.isEmpty(),
                "Bumping dataRevision must invalidate negative L1_1M cache");
    }

    @Test
    void fastFlightRollingCoarsenSweepsEveryFrameAndKeepsVerticalNySiblingsAtomic() {
        PyramidResidencyCache cache = new PyramidResidencyCache();
        CutSetSolverPacingState pacing = new CutSetSolverPacingState();
        pacing.setSoftNonUrgentBudgetNanos(0L);
        CountingDataSource ds = new CountingDataSource(0, 7);

        // Register stacked vertical ny=0 and ny=1 dormant L2 parents at (-80, 0) (far behind
        // camera!)
        // separated by > 4,500 filler nodes so a single rolling slice only visits ny=0 directly.
        long l2Ny0Canon = PackedNodeKey.pack(2, -80, 0, 0);
        long l2Ny0Tiered = PackedNodeKey.withTier(l2Ny0Canon, ResidencyTier.SUPER);
        long l1Child0 =
                PackedNodeKey.withTier(PackedNodeKey.packLod0(-320, 0, 0), ResidencyTier.L1_2M);
        cache.registerResident(
                new UploadTicket(l2Ny0Tiered, 2, 2, false, false, false, 8, 0, 1L),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cache.registerResident(
                new UploadTicket(l1Child0, 1, 0, false, false, false, 8, 0, 1L),
                l2Ny0Tiered,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);

        for (int i = 0; i < 4_500; i++) {
            long filler =
                    PackedNodeKey.withTier(
                            PackedNodeKey.packLod0(100 + (i % 64), 0, i / 64), ResidencyTier.L1_1M);
            cache.registerResident(
                    new UploadTicket(filler, 1, 0, true, false, false, 8, 0, 1L),
                    PyramidResidencyCache.NO_PARENT,
                    PyramidResidencyCache.NodeResidencyState.ACTIVE,
                    false,
                    false);
        }

        long l2Ny1Canon = PackedNodeKey.pack(2, -80, 0, 1);
        long l2Ny1Tiered = PackedNodeKey.withTier(l2Ny1Canon, ResidencyTier.SUPER);
        long l1Child1 =
                PackedNodeKey.withTier(PackedNodeKey.packLod0(-320, 4, 0), ResidencyTier.L1_2M);
        cache.registerResident(
                new UploadTicket(l2Ny1Tiered, 2, 2, false, false, false, 8, 0, 1L),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cache.registerResident(
                new UploadTicket(l1Child1, 1, 0, false, false, false, 8, 0, 1L),
                l2Ny1Tiered,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);

        // Simulate 90 m/s Leg D sprint step (9 m jump) -> fastFlight & sprintFlight activate!
        LodDesiredField.CameraFieldInput c0 = cam(0.0, 0.0, 12, 128, 4, false);
        LodDesiredField.CameraFieldInput c1 = cam(0.0, 9.0, 12, 128, 4, false);
        pacing.updateFrameMotion(1L, c0);
        pacing.updateFrameMotion(2L, c1);
        assertTrue(pacing.isFastFlightActive());
        assertTrue(pacing.isSprintFlightActive());
        assertTrue(pacing.maxCoarsenOps(0) >= 256, "Sprint flight must raise coarsen batch cap");

        DualWatermarkPressureController.ControlDirective normalDir =
                new DualWatermarkPressureController.ControlDirective(
                        2L, false, false, false, 64, 0, true, true, 0.3, 0.3, 1.0);
        assertTrue(
                pacing.shouldRunFullCoarsenSweep(
                        c1, LodDesiredField.solveBaselineRingRadii(c1), normalDir),
                "Fast flight must run rolling coarsen every frame without 8-frame skip");

        // Rolling slice 1 only scans 4,096 of 4,504 entries (reaches l2Ny0 at index 0, NOT l2Ny1 at
        // index 4502),
        // yet sibling-ny lockstep completion MUST include BOTH ny=0 and ny=1 atomically in the same
        // batch!
        List<CutSetMaskSolver.CoarsenCandidate> cands =
                CutSetTreeQueries.collectCoarsenCandidates(
                        cache,
                        c1,
                        LodDesiredField.solveBaselineRingRadii(c1),
                        ColumnEmptyMaskView.EMPTY,
                        ds,
                        normalDir,
                        pacing,
                        new PrimitiveLongList(),
                        new LodDesiredField.MutableDesiredNodeResult(),
                        new PrimitiveLongHashSet(4),
                        new PrimitiveLongHashSet(4));
        assertEquals(
                2, cands.size(), "Rolling coarsen slice must atomically pair ny=0 & ny=1 siblings");
        assertTrue(cands.stream().anyMatch(cand -> cand.parent().tieredKey == l2Ny0Tiered));
        assertTrue(cands.stream().anyMatch(cand -> cand.parent().tieredKey == l2Ny1Tiered));
        assertTrue(
                pacing.coarsenCursor() > 0 && pacing.coarsenRemainingInCycle() > 0,
                "Rolling coarsen cursor must advance incrementally across >4096-node cache");
    }

    @Test
    void incrementalDirtyColumnReconcileAvoidsFullScanAndPrioritizesHandoffFallbackColumns() {
        InMemoryHorizonArenaOracle arena =
                new InMemoryHorizonArenaOracle(
                        new InMemoryHorizonArenaOracle.PoolCapacities(
                                800_000L, 120_000L, 8_192, 4_096, 8_192),
                        3,
                        true);
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        CountingDataSource ds = new CountingDataSource(4, 4);
        ds.revision = 1L;
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
        LodDesiredField.CameraFieldInput c = cam(8.0, 8.0, 4, 24, 2, false);

        for (long f = 1L; f <= 10L; f++) {
            controller.stepFrame(f, c, l0Mask, ds);
        }
        assertTrue(controller.cache().residentNodeCount() > 16);
        long fullBefore = controller.pacingState().fullL0Reconciles();
        long incBefore = controller.pacingState().incrementalL0Reconciles();

        // Single-column L0 add and remove must execute O(dirty) incremental reconcile (0 extra full
        // scans) with 0 holes!
        l0Mask.setSectionState(1, 4, 0, true, false);
        controller.stepFrame(11L, c, l0Mask, ds);
        assertEquals(
                fullBefore,
                controller.pacingState().fullL0Reconciles(),
                "Single-column L0 mutation must use O(dirty) incremental reconcile instead of full scan");
        assertTrue(controller.pacingState().incrementalL0Reconciles() > incBefore);
        assertTrue(controller.cache().auditInvariants(l0Mask, ds).isClean());

        l0Mask.removeColumn(1, 0);
        controller.stepFrame(12L, c, l0Mask, ds);
        assertEquals(
                fullBefore,
                controller.pacingState().fullL0Reconciles(),
                "Single-column L0 removal must use O(dirty) incremental reconcile instead of full scan");
        assertTrue(controller.cache().auditInvariants(l0Mask, ds).isClean());

        // Priority handoff fallback test: even under a 1 ns time budget, a column just removed from
        // l0Mask
        // must be sorted first and admitted on the exact same frame ahead of older fallback
        // columns!
        RootHorizonGridScanner scanner = new RootHorizonGridScanner();
        scanner.setFallbackTimeBudgetNanos(1L);
        PyramidResidencyCache fbCache = new PyramidResidencyCache();
        ColumnEmptyMaskTable fbMask = new ColumnEmptyMaskTable();
        fbMask.setSectionState(5, 4, 0, true, false);
        long rootCanon = PackedNodeKey.pack(4, 0, 0, 0);
        LodDesiredField.CameraFieldInput fbCam = cam(8.0, 8.0, 4, 32, 4, false);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(fbCam);
        PyramidDataSource lod1Only =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNodeData(long k, ResidencyTier tier) {
                        return tier == ResidencyTier.L1_2M
                                && PackedNodeKey.nodeShift(k) == 0
                                && PackedNodeKey.originSectionY(k) == 4;
                    }

                    @Override
                    public int deltaXzU8(long k) {
                        return 0;
                    }

                    @Override
                    public int deltaYU8(long k) {
                        return 0;
                    }

                    @Override
                    public int estimatedVoxelQuads(long k, ResidencyTier t) {
                        return 8;
                    }

                    @Override
                    public int estimatedGeneralQuads(long k, ResidencyTier t) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long k) {
                        return null;
                    }

                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long k) {
                        return PackedNodeKey.nodeShift(k) == 0;
                    }

                    @Override
                    public long dataRevision() {
                        return 2L;
                    }
                };
        // Prime scanner with initial mask state, then remove (5, 0) for atomic handoff.
        List<UploadTicket> warmupUploads = new ArrayList<>();
        scanner.admitBoundedFallbackLod1RootsPaced(
                List.of(rootCanon),
                4,
                1L,
                fbCam,
                radii,
                fbMask,
                lod1Only,
                false,
                fbCache,
                2,
                warmupUploads,
                new ArrayList<>(),
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new boolean[] {false});

        fbMask.removeColumn(5, 0);
        List<UploadTicket> handoffUploads = new ArrayList<>();
        scanner.admitBoundedFallbackLod1RootsPaced(
                List.of(rootCanon),
                4,
                2L,
                fbCam,
                radii,
                fbMask,
                lod1Only,
                false,
                fbCache,
                4,
                handoffUploads,
                new ArrayList<>(),
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new boolean[] {false});
        long expectedHandoff =
                PackedNodeKey.withTier(PackedNodeKey.packLod0(5, 4, 0), ResidencyTier.L1_2M);
        assertFalse(
                handoffUploads.isEmpty(),
                "Priority handoff column must upload on exact same frame");
        assertEquals(
                expectedHandoff,
                handoffUploads.getFirst().tieredNodeKey(),
                "Freshly l0Mask-removed handoff column must sort ahead of older closer fallback columns");
    }

    @Test
    void cruiseTightensCoarsenSliceAndStage1NonUrgentEnvelopeBoundsSubBudgets() {
        InMemoryHorizonArenaOracle arena =
                new InMemoryHorizonArenaOracle(
                        new InMemoryHorizonArenaOracle.PoolCapacities(
                                200_000L, 40_000L, 4_096, 2_048, 4_096),
                        3,
                        true);
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        CutSetSolverPacingState pacing = controller.pacingState();

        // Cruise mode: coarsen=1024, refine=768.
        assertEquals(1_024, pacing.maxCoarsenScanPerFrame());
        assertEquals(768, pacing.maxRefineScanPerFrame());
        assertEquals(1_024, pacing.beginCoarsenSlice(3_000, false));
        assertEquals(768, pacing.beginRefineSlice(3_000, false));

        // Tight Stage-1 non-urgent budget (80 us) caps all scan/commit sub-budgets symmetrically.
        controller.setFrameNonUrgentBudgetNanos(80_000L);
        assertEquals(80_000L, pacing.coarsenScanBudgetNanos());
        assertEquals(80_000L, pacing.coarsenCommitBudgetNanos());
        assertEquals(80_000L, pacing.refineScanBudgetNanos());
        assertEquals(80_000L, pacing.refineCommitBudgetNanos());

        // Resetting with <= 0 restores default fixed caps.
        controller.setFrameNonUrgentBudgetNanos(0L);
        assertEquals(
                CutSetSolverPacingState.COARSEN_SCAN_BUDGET_NANOS, pacing.coarsenScanBudgetNanos());
        assertEquals(
                CutSetSolverPacingState.REFINE_COMMIT_BUDGET_NANOS,
                pacing.refineCommitBudgetNanos());

        // Sprint flight (>= 35 m/s -> >= 5.25 m step) unlocks 4096 coarsen + 3072 refine slices.
        pacing.updateFrameMotion(1L, cam(0.0, 0.0, 12, 128, 4, false));
        pacing.updateFrameMotion(2L, cam(0.0, 9.0, 12, 128, 4, false));
        assertEquals(4_096, pacing.maxCoarsenScanPerFrame());
        assertEquals(3_072, pacing.maxRefineScanPerFrame());

        // Empty fallback list skips immediately without poisoning subsequent non-empty scan at same
        // chunk.
        RootHorizonGridScanner scanner = controller.rootScanner();
        long skipsBefore = scanner.skippedFallbackScans();
        int rem =
                scanner.admitBoundedFallbackLod1RootsPaced(
                        List.of(),
                        4,
                        2L,
                        cam(8.0, 8.0, 4, 32, 4, false),
                        LodDesiredField.solveBaselineRingRadii(cam(8.0, 8.0, 4, 32, 4, false)),
                        ColumnEmptyMaskView.EMPTY,
                        new CountingDataSource(4, 4),
                        false,
                        controller.cache(),
                        8,
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new PrimitiveLongHashSet(4),
                        new PrimitiveLongHashSet(4),
                        new PrimitiveLongHashSet(4),
                        new boolean[] {false});
        assertEquals(8, rem);
        assertEquals(skipsBefore + 1L, scanner.skippedFallbackScans());
    }

    @Test
    void columnRangeKnownEmptyBits16MatchesPerSectionQueriesAndDormantDataRevScansOnce() {
        ColumnEmptyMaskTable table = new ColumnEmptyMaskTable();
        // Exercise negative sections (-4..19) spanning a 64-bit word boundary (-64..63).
        table.setSectionState(7, -4, -3, true, false);
        table.setSectionState(7, -1, -3, true, true);
        table.setSectionState(7, 0, -3, true, false);
        table.setSectionState(7, 3, -3, true, true);
        table.setSectionState(7, 11, -3, true, false);

        for (int y0 : new int[] {-8, -4, -2, 0, 4, 16}) {
            for (int count : new int[] {1, 4, 8, 16}) {
                int packed = table.columnRangeKnownEmptyBits16(7, -3, y0, count);
                int kBits = packed & 0xFFFF;
                int eBits = (packed >>> 16) & 0xFFFF;
                for (int i = 0; i < count; i++) {
                    int sy = y0 + i;
                    assertEquals(
                            table.isL0Known(7, sy, -3),
                            ((kBits >>> i) & 1) != 0,
                            "known mismatch at y0=" + y0 + " i=" + i);
                    assertEquals(
                            table.isL0Empty(7, sy, -3),
                            ((eBits >>> i) & 1) != 0,
                            "empty mismatch at y0=" + y0 + " i=" + i);
                }
            }
        }
        assertEquals(0, table.columnRangeKnownEmptyBits16(99, 99, -4, 16));

        // Verify dormant dataRev rolling slice scans a fixed dataRev exactly once instead of
        // rescanning every frame.
        CutSetSolverPacingState pacing = new CutSetSolverPacingState();
        assertEquals(100, pacing.beginDormantDataRevSlice(42L, true, 100));
        pacing.advanceDormantDataRevCursor(0, 40, 100);
        assertTrue(pacing.hasDormantDataRevRemaining());
        assertEquals(60, pacing.beginDormantDataRevSlice(42L, true, 100));
        pacing.advanceDormantDataRevCursor(40, 60, 100);
        assertFalse(pacing.hasDormantDataRevRemaining());
        assertEquals(
                0,
                pacing.beginDormantDataRevSlice(42L, true, 100),
                "Same dataRev must not restart full dormant-super scan while hasPendingWork keeps dataRevisionChanged=true");
        assertEquals(
                100,
                pacing.beginDormantDataRevSlice(43L, true, 100),
                "New dataRev must start a fresh rolling dormant-super scan");

        // Shared warm solve deadline is inactive by default (bootstrap/tests) and engages on warm
        // frames.
        long now = System.nanoTime();
        assertEquals(0L, pacing.computeSolveDeadlineNanos(now));
        pacing.setSoftNonUrgentBudgetNanos(150_000L);
        pacing.setWarmStrictDeadlineEnabled(true);
        long deadline = pacing.computeSolveDeadlineNanos(now);
        assertTrue(
                deadline > now && (deadline - now) <= 150_000L,
                "Warm solve deadline must honor softNonUrgentBudgetNanos directly without 2x doubling");
        assertEquals(-1L, pacing.remainingPhaseBudgetNanos(now - 1L, 100_000L));

        // Controller-level warm budget strictly clamps production deadlines to
        // MAX_SHARED_WARM_SOLVE_BUDGET_NANOS.
        InMemoryHorizonArenaOracle capArena =
                new InMemoryHorizonArenaOracle(
                        new InMemoryHorizonArenaOracle.PoolCapacities(
                                200_000L, 40_000L, 1_024, 1_024, 1_024),
                        3,
                        true);
        NestedMonotoneResidencyController capCtrl = new NestedMonotoneResidencyController(capArena);
        capCtrl.setFrameNonUrgentBudgetNanos(500_000L);
        long clampedDeadline = capCtrl.pacingState().computeSolveDeadlineNanos(now);
        assertEquals(
                CutSetSolverPacingState.MAX_SHARED_WARM_SOLVE_BUDGET_NANOS,
                clampedDeadline - now,
                "setFrameNonUrgentBudgetNanos must clamp warm solve deadline to MAX_SHARED_WARM_SOLVE_BUDGET_NANOS");
        capCtrl.setFrameSolveBudgetNanos(900_000L, true);
        long teleportDeadline = capCtrl.pacingState().computeSolveDeadlineNanos(now);
        assertEquals(
                900_000L,
                teleportDeadline - now,
                "setFrameSolveBudgetNanos(900us, true) must allow bounded teleport grace deadline up to 1 ms");
    }

    @Test
    void fastFlightMandatoryRingRefineRunsBeforeFallbackAndSkipsConfirmedEmptySkyRoots() {
        InMemoryHorizonArenaOracle arena =
                new InMemoryHorizonArenaOracle(
                        new InMemoryHorizonArenaOracle.PoolCapacities(
                                800_000L, 120_000L, 8_192, 4_096, 8_192),
                        3,
                        true);
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);

        int[] skyFallbackYRangeChecks = {0};
        CountingDataSource base = new CountingDataSource(0, 3);
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNodeData(long k, ResidencyTier tier) {
                        return base.hasNodeData(k, tier);
                    }

                    @Override
                    public int deltaXzU8(long k) {
                        return 0;
                    }

                    @Override
                    public int deltaYU8(long k) {
                        return 0;
                    }

                    @Override
                    public int estimatedVoxelQuads(long k, ResidencyTier t) {
                        return 8;
                    }

                    @Override
                    public int estimatedGeneralQuads(long k, ResidencyTier t) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long k) {
                        return base.cachedParentEntry(k);
                    }

                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long k) {
                        return base.hasNonEmptyTerrainInBounds(k);
                    }

                    @Override
                    public boolean isSuperRootConfirmedEmptyAtSlice(long k) {
                        return PackedNodeKey.nodeShift(k) == 4 && PackedNodeKey.ny(k) != 0;
                    }

                    @Override
                    public boolean hasAnyLod1InColumnYRange(
                            int sx, int sz, int minSyInc, int maxSyExc) {
                        if (minSyInc >= 16) {
                            skyFallbackYRangeChecks[0]++;
                            return false;
                        }
                        return minSyInc <= 3 && maxSyExc > 0;
                    }

                    @Override
                    public long dataRevision() {
                        return base.revision;
                    }
                };

        // Warm up resident L4/L3/L2 horizon at (8, 8), then sprint forward at 90 m/s under tight 60
        // us warm budget.
        LodDesiredField.CameraFieldInput startCam = cam(8.0, 8.0, 4, 64, 4, false);
        for (long f = 1L; f <= 8L; f++) {
            controller.stepFrame(f, startCam, ColumnEmptyMaskView.EMPTY, ds);
        }
        assertTrue(controller.cache().residentNodeCount() > 16);

        controller.setFrameNonUrgentBudgetNanos(60_000L);
        boolean refinedForwardToLod1 = false;
        for (int step = 1; step <= 12; step++) {
            LodDesiredField.CameraFieldInput sprintCam =
                    cam(8.0, 8.0 + step * 16.0, 4, 64, 4, false);
            NestedMonotoneResidencyController.StepResult res =
                    controller.stepFrame(8L + step, sprintCam, ColumnEmptyMaskView.EMPTY, ds);
            for (UploadTicket ut : res.emittedDelta().uploads()) {
                if (ut.lodLevel() == 1
                        && PackedNodeKey.originSectionZ(ut.tieredNodeKey()) >= step) {
                    refinedForwardToLod1 = true;
                }
            }
        }
        assertTrue(
                controller.pacingState().isFastFlightActive(),
                "Fast flight detector must engage during 90 m/s sprint");
        assertTrue(
                refinedForwardToLod1,
                "Mandatory forward-cone LOD refinement to L1 must commit during fast flight even under tight 60 us warm budget");
        assertEquals(
                0,
                skyFallbackYRangeChecks[0],
                "Confirmed-empty sky slices (ny=+1) must never enter fallback L1 column scanning");
    }

    @Test
    void warmPhase6PacingBoundsCruiseUploadsAndL0RemovalStillBackfillsAfterPureAdditions() {
        InMemoryHorizonArenaOracle arena =
                new InMemoryHorizonArenaOracle(
                        new InMemoryHorizonArenaOracle.PoolCapacities(
                                1_200_000L, 120_000L, 16_384, 8_192, 16_384),
                        3,
                        true);
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        CountingDataSource ds = new CountingDataSource(4, 4);
        ds.allowFine1mData = true;
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();

        // Bootstrap stationary horizon with RD=4, horizon=16, maxLod=2 until L2 -> L1_2M converges
        // completely.
        controller.pacingState().setSoftNonUrgentBudgetNanos(0L);
        LodDesiredField.CameraFieldInput startCam = cam(8.0, 8.0, 4, 16, 2, false);
        long frame = 1L;
        for (; frame <= 20L; frame++) {
            if (!controller.stepFrame(frame, startCam, l0Mask, ds).hasPendingWork()
                    && frame >= 4L) {
                frame++;
                break;
            }
        }

        // Now enable warm strict deadline + allowFine1m with generous wall-clock budget (50 ms) so
        // cold un-JITted JVM forks deterministically verify per-frame upload count caps without
        // wall-clock flakes!
        controller.pacingState().setSoftNonUrgentBudgetNanos(50_000_000L);
        controller.pacingState().setWarmStrictDeadlineEnabled(true);
        LodDesiredField.CameraFieldInput fineCam = cam(8.0, 9.0, 4, 16, 2, true);
        int maxFine1mInSingleFrame = 0;
        int maxTotalInSingleFrame = 0;
        int totalFine1m = 0;
        for (int i = 0; i < 16; i++, frame++) {
            NestedMonotoneResidencyController.StepResult step =
                    controller.stepFrame(frame, fineCam, l0Mask, ds);
            int fineInFrame = 0;
            for (UploadTicket ut : step.emittedDelta().uploads()) {
                if (ut.fine1m()) {
                    fineInFrame++;
                }
            }
            maxFine1mInSingleFrame = Math.max(maxFine1mInSingleFrame, fineInFrame);
            maxTotalInSingleFrame =
                    Math.max(maxTotalInSingleFrame, step.emittedDelta().uploads().size());
            totalFine1m += fineInFrame;
        }
        assertTrue(totalFine1m > 0, "Warm paced fine1m upgrades must still make forward progress");
        assertTrue(
                maxFine1mInSingleFrame <= CutSetSolverPacingState.WARM_CRUISE_FINE1M_UPLOAD_CAP,
                "Warm cruise fine1m uploads per frame must be <= "
                        + CutSetSolverPacingState.WARM_CRUISE_FINE1M_UPLOAD_CAP
                        + ", got "
                        + maxFine1mInSingleFrame);
        assertTrue(
                maxTotalInSingleFrame <= CutSetSolverPacingState.WARM_CRUISE_PHASE6_UPLOAD_CAP,
                "Warm cruise total Phase-6 uploads per frame must be <= "
                        + CutSetSolverPacingState.WARM_CRUISE_PHASE6_UPLOAD_CAP
                        + ", got "
                        + maxTotalInSingleFrame);

        // Verify pure L0 addition hides L1 without breaking subsequent L0 removal unhide/backfill!
        l0Mask.setSectionState(5, 4, 0, true, false);
        controller.stepFrame(frame++, fineCam, l0Mask, ds);
        long l1Key2m = PackedNodeKey.withTier(PackedNodeKey.packLod0(5, 4, 0), ResidencyTier.L1_2M);
        long l1Key1m = PackedNodeKey.withTier(PackedNodeKey.packLod0(5, 4, 0), ResidencyTier.L1_1M);
        assertFalse(
                arena.isActive(l1Key2m) || arena.isActive(l1Key1m),
                "L0 addition must suppress overlapping L1 immediately");

        l0Mask.setSectionState(5, 4, 0, false, false);
        controller.stepFrame(frame, fineCam, l0Mask, ds);
        assertTrue(
                arena.isActive(l1Key2m) || arena.isActive(l1Key1m),
                "L0 removal after pure additions must still immediately unhide/backfill L1 with zero hole");
    }

    @Test
    void flightDetectorEngagesFastFlightAt45msAndSprintFlightAt90ms() {
        CutSetSolverPacingState calm = new CutSetSolverPacingState();
        // Gentle walking/drift (0.1 m/frame) stays in cruise without engaging fastFlight or
        // sprintFlight.
        double z = 0.0;
        for (long f = 1L; f <= 120L; f++) {
            z += 0.1;
            calm.updateFrameMotion(f, cam(0.0, z, 12, 128, 4, false));
            assertFalse(
                    calm.isFastFlightActive(),
                    "Slow walk must not engage fastFlight on frame " + f);
            assertFalse(
                    calm.isSprintFlightActive(),
                    "Slow walk must not engage sprintFlight on frame " + f);
        }

        // 45 m/s cold flight (2.25 m step per 20 TPS tick) MUST engage fastFlight immediately!
        CutSetSolverPacingState fast45 = new CutSetSolverPacingState();
        fast45.updateFrameMotion(1L, cam(0.0, 0.0, 12, 128, 4, false));
        fast45.updateFrameMotion(2L, cam(0.0, 2.25, 12, 128, 4, false));
        assertTrue(
                fast45.isFastFlightActive(), "45 m/s flight (2.25 m/tick) must engage fastFlight");
        assertFalse(
                fast45.isSprintFlightActive(),
                "Single 2.25 m step must not over-trigger sprintFlight");

        // 90 m/s sprint flight (9.0 m step) engages both fastFlight and sprintFlight.
        CutSetSolverPacingState sprint90 = new CutSetSolverPacingState();
        sprint90.updateFrameMotion(1L, cam(0.0, 0.0, 12, 128, 4, false));
        sprint90.updateFrameMotion(2L, cam(0.0, 9.0, 12, 128, 4, false));
        assertTrue(sprint90.isFastFlightActive());
        assertTrue(sprint90.isSprintFlightActive());
    }

    @Test
    void primitiveLongHashSetScalarPromotionBloomAndRemovePreserveExactSemantics() {
        PrimitiveLongHashSet set = new PrimitiveLongHashSet(8);
        assertTrue(set.isEmpty());
        // Scalar mode (size <= 4) including Long.MIN_VALUE sentinel.
        assertTrue(set.add(10L));
        assertTrue(set.add(Long.MIN_VALUE));
        assertTrue(set.add(30L));
        assertFalse(set.add(10L));
        assertTrue(set.contains(10L) && set.contains(Long.MIN_VALUE) && set.contains(30L));
        assertFalse(set.contains(40L));
        assertTrue(set.remove(10L));
        assertFalse(set.contains(10L));
        assertEquals(2, set.size());

        // Promote past 4 elements into hash table + Bloom filter.
        for (long k = 100L; k < 200L; k++) {
            assertTrue(set.add(k));
        }
        assertTrue(set.contains(Long.MIN_VALUE));
        assertTrue(set.contains(30L));
        for (long k = 100L; k < 200L; k++) {
            assertTrue(set.contains(k));
        }
        for (long k = 300L; k < 400L; k++) {
            assertFalse(set.contains(k));
        }
        // Remove invalidates Bloom cleanly with zero false negatives on remaining keys.
        for (long k = 100L; k < 150L; k++) {
            assertTrue(set.remove(k));
            assertFalse(set.contains(k));
        }
        for (long k = 150L; k < 200L; k++) {
            assertTrue(set.contains(k));
        }
        assertTrue(set.remove(Long.MIN_VALUE));
        assertFalse(set.contains(Long.MIN_VALUE));
        assertEquals(51, set.size());
        set.clearAndTrim(16);
        assertTrue(set.isEmpty());
        assertFalse(set.contains(175L));
        assertTrue(set.add(999L));
        assertTrue(set.contains(999L));
    }

    @Test
    void calmCruiseTwoPhaseSplitSeparatesCoarsenFromRefineAndCapsInterleavedUploads() {
        InMemoryHorizonArenaOracle arena =
                new InMemoryHorizonArenaOracle(
                        new InMemoryHorizonArenaOracle.PoolCapacities(
                                1_200_000L, 120_000L, 16_384, 8_192, 16_384),
                        3,
                        true);
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        CutSetSolverPacingState pacing = controller.pacingState();
        CountingDataSource ds = new CountingDataSource(4, 4);
        ds.allowFine1mData = true;
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
        l0Mask.setSectionState(5, 4, 0, true, false);

        // Use a compact clipmap scale (errorPx=8.0 -> r1Blocks ~ 160m inside horizon=32c=512m) so
        // both
        // inner refined L2->L1_2M and outer L2 rings exist cleanly within the test horizon.
        java.util.function.BiFunction<Double, Boolean, LodDesiredField.CameraFieldInput> cruiseCam =
                (z, allowFine1m) ->
                        new LodDesiredField.CameraFieldInput(
                                8.0,
                                96.0,
                                z,
                                0.0,
                                0.0,
                                1.0,
                                70.0f,
                                70.0f,
                                1080,
                                8.0f,
                                4,
                                32,
                                false,
                                1.0f,
                                12.0f,
                                2,
                                0,
                                7,
                                allowFine1m);

        // Bootstrap warm horizon at (8, 8) in FULL mode (allowFine1m=false so fine1m upgrades are
        // pending later).
        pacing.setSoftNonUrgentBudgetNanos(0L);
        LodDesiredField.CameraFieldInput startCam = cruiseCam.apply(8.0, false);
        long frame = 1L;
        for (; frame <= 32L; frame++) {
            if (!controller.stepFrame(frame, startCam, l0Mask, ds).hasPendingWork()
                    && frame >= 4L) {
                frame++;
                break;
            }
        }
        assertTrue(controller.cache().residentNodeCount() > 32);

        // Engage warm strict deadline (generous 50 ms wall cap for deterministic cold-JIT
        // execution).
        pacing.setSoftNonUrgentBudgetNanos(50_000_000L);
        pacing.setWarmStrictDeadlineEnabled(true);

        // Simulate 3.0 m 10 Hz cruise step (which activates fastFlightHoldFrames > 0) + urgent L0
        // removal:
        // Phase A (COARSEN_AND_HANDOFF) MUST skip non-urgent refine, keep urgent L0 backfill
        // uncapped,
        // and cap Phase-6 budgets to 6 / fine1m=2 / derivedUpgrades=4 / coarsenOps=64!
        controller.setCruiseSolverPhase(
                CutSetSolverPacingState.CruiseSolverPhase.COARSEN_AND_HANDOFF);
        l0Mask.removeColumn(5, 0);
        long deferredBefore = pacing.cruisePhaseDeferredRefines();
        LodDesiredField.CameraFieldInput cruiseStep1 = cruiseCam.apply(11.0, true);
        NestedMonotoneResidencyController.StepResult step1Res =
                controller.stepFrame(frame++, cruiseStep1, l0Mask, ds);
        assertTrue(
                pacing.isFastFlightActive(),
                "3.0 m step activates frame-motion fastFlight detector");
        assertFalse(
                pacing.isFastFlightBudgetOverrideActive(),
                "Calm interleaved cruise phase must suppress fastFlight deadline override");
        assertEquals(6, CutSetSolverPacingState.WARM_INTERLEAVE_CRUISE_PHASE6_UPLOAD_CAP);
        assertEquals(
                CutSetSolverPacingState.WARM_INTERLEAVE_CRUISE_PHASE6_UPLOAD_CAP,
                pacing.capWarmPhase6Budget(64, 1L, false));
        assertEquals(
                CutSetSolverPacingState.WARM_INTERLEAVE_CRUISE_FINE1M_UPLOAD_CAP,
                pacing.warmFine1mUploadCap(1L, false));
        assertEquals(
                CutSetSolverPacingState.WARM_INTERLEAVE_CRUISE_DERIVED_UPGRADE_CAP,
                pacing.maxDerivedUpgradesPerFrame(
                        CutSetCowReplacementPlanner.MAX_UPGRADES_PER_FRAME));
        assertEquals(64, pacing.maxCoarsenOps(0));
        assertTrue(
                pacing.cruisePhaseDeferredRefines() > deferredBefore,
                "COARSEN_AND_HANDOFF must defer non-urgent refine to REFINE_AND_RETENTION");
        assertTrue(
                step1Res.emittedDelta().uploads().stream().noneMatch(UploadTicket::fine1m),
                "COARSEN_AND_HANDOFF must emit 0 non-urgent fine1m upgrades");
        long l1Backfill2m =
                PackedNodeKey.withTier(PackedNodeKey.packLod0(5, 4, 0), ResidencyTier.L1_2M);
        assertTrue(
                arena.isActive(l1Backfill2m),
                "Urgent L0 removal must immediately backfill L1_2M on COARSEN_AND_HANDOFF");
        assertTrue(controller.cache().auditInvariants(l0Mask, ds).isClean());

        // Move +160 m along Z in Phase A so trailing refined L2 parents cross past r1+24m while
        // staying in horizon.
        LodDesiredField.CameraFieldInput cruiseMoved = cruiseCam.apply(171.0, true);
        NestedMonotoneResidencyController.StepResult phaseARes =
                controller.stepFrame(frame++, cruiseMoved, l0Mask, ds);
        assertTrue(
                phaseARes.coarsenCount() > 0,
                "COARSEN_AND_HANDOFF must execute trailing 0-B coarsening");
        assertTrue(
                phaseARes.emittedDelta().uploads().size()
                        <= CutSetSolverPacingState.WARM_INTERLEAVE_CRUISE_PHASE6_UPLOAD_CAP,
                "COARSEN_AND_HANDOFF non-urgent Phase-6 root uploads must respect cap=6, got "
                        + phaseARes.emittedDelta().uploads().size());
        assertTrue(
                phaseARes.emittedDelta().uploads().stream().noneMatch(UploadTicket::fine1m),
                "COARSEN_AND_HANDOFF must emit 0 non-urgent fine1m upgrades");

        // Phase B (REFINE_AND_RETENTION): skips non-urgent coarsen even when
        // fastFlightActive==true,
        // still honors urgent VRAM pressure/zoom coarsen, and executes refine with fine1m <= 2!
        controller.setCruiseSolverPhase(
                CutSetSolverPacingState.CruiseSolverPhase.REFINE_AND_RETENTION);
        DualWatermarkPressureController.ControlDirective calmDir =
                new DualWatermarkPressureController.ControlDirective(
                        frame, false, false, false, 64, 0, true, true, 0.30, 0.30, 1.0);
        DualWatermarkPressureController.ControlDirective pressureDir =
                new DualWatermarkPressureController.ControlDirective(
                        frame, false, true, false, 0, 16, false, false, 0.80, 0.80, 1.0);
        assertFalse(
                pacing.shouldRunFullCoarsenSweep(
                        cruiseCam.apply(240.0, true),
                        LodDesiredField.solveBaselineRingRadii(cruiseMoved),
                        calmDir),
                "REFINE_AND_RETENTION must skip non-urgent coarsen sweep");
        assertTrue(
                pacing.shouldRunFullCoarsenSweep(
                        cruiseMoved,
                        LodDesiredField.solveBaselineRingRadii(cruiseMoved),
                        pressureDir),
                "REFINE_AND_RETENTION must still allow urgent pressure coarsen");

        int totalFine1mPhaseB = 0;
        int maxFine1mPhaseB = 0;
        for (int i = 0; i < 24; i++) {
            NestedMonotoneResidencyController.StepResult phaseBRes =
                    controller.stepFrame(frame++, cruiseMoved, l0Mask, ds);
            assertEquals(
                    0,
                    phaseBRes.coarsenCount(),
                    "REFINE_AND_RETENTION must not run non-urgent coarsen sweeps");
            int fineInFrame = 0;
            for (UploadTicket ut : phaseBRes.emittedDelta().uploads()) {
                if (ut.fine1m()) {
                    fineInFrame++;
                }
            }
            totalFine1mPhaseB += fineInFrame;
            maxFine1mPhaseB = Math.max(maxFine1mPhaseB, fineInFrame);
            assertTrue(controller.cache().auditInvariants(l0Mask, ds).isClean());
        }
        assertTrue(
                totalFine1mPhaseB > 0,
                "REFINE_AND_RETENTION must make forward refinement progress");
        assertTrue(
                maxFine1mPhaseB <= CutSetSolverPacingState.WARM_INTERLEAVE_CRUISE_FINE1M_UPLOAD_CAP,
                "REFINE_AND_RETENTION fine1m uploads must be <= 2, got " + maxFine1mPhaseB);

        // Converge stationary camera under alternating Phase A <-> Phase B -> must settle to
        // hasPendingWork()==false!
        boolean reachedQuiescentPhaseA = false;
        boolean reachedQuiescentPhaseB = false;
        NestedMonotoneResidencyController.StepResult lastStep = null;
        for (int i = 0; i < 600 && !(reachedQuiescentPhaseA && reachedQuiescentPhaseB); i++) {
            CutSetSolverPacingState.CruiseSolverPhase phase =
                    (i & 1) == 0
                            ? CutSetSolverPacingState.CruiseSolverPhase.COARSEN_AND_HANDOFF
                            : CutSetSolverPacingState.CruiseSolverPhase.REFINE_AND_RETENTION;
            controller.setCruiseSolverPhase(phase);
            lastStep = controller.stepFrame(frame++, cruiseMoved, l0Mask, ds);
            if (!lastStep.hasPendingWork() && lastStep.emittedDelta().isEmpty()) {
                if (phase == CutSetSolverPacingState.CruiseSolverPhase.COARSEN_AND_HANDOFF) {
                    reachedQuiescentPhaseA = true;
                } else {
                    reachedQuiescentPhaseB = true;
                }
            }
        }
        assertTrue(
                reachedQuiescentPhaseA && reachedQuiescentPhaseB,
                "Alternating COARSEN_AND_HANDOFF / REFINE_AND_RETENTION must converge cleanly to quiescent state: "
                        + "phaseA="
                        + reachedQuiescentPhaseA
                        + ", phaseB="
                        + reachedQuiescentPhaseB
                        + ", lastPending="
                        + (lastStep != null && lastStep.hasPendingWork())
                        + ", lastUploads="
                        + (lastStep != null ? lastStep.emittedDelta().uploads().size() : -1));

        // FULL mode restores full 24 cruise / 48 sprint Phase-6 caps, 4/8 fine1m caps, 64 derived
        // cap, and 128/256 coarsen caps.
        controller.setCruiseSolverPhase(CutSetSolverPacingState.CruiseSolverPhase.FULL);
        assertEquals(
                CutSetSolverPacingState.WARM_CRUISE_PHASE6_UPLOAD_CAP,
                pacing.capWarmPhase6Budget(64, 1L, false));
        assertEquals(
                CutSetSolverPacingState.WARM_CRUISE_FINE1M_UPLOAD_CAP,
                pacing.warmFine1mUploadCap(1L, false));
        assertEquals(
                CutSetCowReplacementPlanner.MAX_UPGRADES_PER_FRAME,
                pacing.maxDerivedUpgradesPerFrame(
                        CutSetCowReplacementPlanner.MAX_UPGRADES_PER_FRAME));
        pacing.updateFrameMotion(frame++, cruiseCam.apply(180.0, true)); // 9.0 m sprint step
        assertTrue(pacing.isFastFlightBudgetOverrideActive());
        assertEquals(
                CutSetSolverPacingState.WARM_SPRINT_PHASE6_UPLOAD_CAP,
                pacing.capWarmPhase6Budget(64, 1L, false));
        assertEquals(
                CutSetSolverPacingState.WARM_SPRINT_FINE1M_UPLOAD_CAP,
                pacing.warmFine1mUploadCap(1L, false));
        assertEquals(256, pacing.maxCoarsenOps(0));
    }

    @Test
    void splitMixHashSetAndStraightZColumnGroupersEliminateProbeClusteringAndDerivedUpgradeBurst() {
        // 1. PrimitiveLongHashSet with SplitMix64 + <= 0.50 load factor on straight-Z / RD-edge
        // packed keys:
        PrimitiveLongHashSet rdEdgeSet = new PrimitiveLongHashSet(16);
        for (int sx = 250; sx < 314; sx++) {
            for (int sy = 0; sy < 4; sy++) {
                assertTrue(
                        rdEdgeSet.add(
                                PackedNodeKey.withTier(
                                        PackedNodeKey.packLod0(sx, sy, 300), ResidencyTier.L1_2M)));
            }
        }
        assertEquals(256, rdEdgeSet.size());
        assertTrue(
                rdEdgeSet.maxProbeDistance() <= 8,
                "SplitMix64 RD-edge set must avoid linear-probe clustering; maxProbe="
                        + rdEdgeSet.maxProbeDistance());
        for (int sx = 250; sx < 314; sx++) {
            for (int sy = 0; sy < 4; sy++) {
                assertTrue(
                        rdEdgeSet.contains(
                                PackedNodeKey.withTier(
                                        PackedNodeKey.packLod0(sx, sy, 300), ResidencyTier.L1_2M)));
            }
            assertFalse(
                    rdEdgeSet.contains(
                            PackedNodeKey.withTier(
                                    PackedNodeKey.packLod0(sx, 4, 300), ResidencyTier.L1_2M)));
        }

        // 2. Straight-Z column grouping (constant sx, 256 consecutive sz x 4 vertical sy = 1024
        // candidates):
        //    zero HashMap.treeifyBin collisions, exact 256 groups with 4 members each, sorted by
        // distance.
        PyramidResidencyCache cache = new PyramidResidencyCache();
        List<CutSetMaskSolver.RefineCandidate> refineCands = new ArrayList<>(1_024);
        List<CutSetMaskSolver.CoarsenCandidate> coarsenCands = new ArrayList<>(256);
        for (int sz = 0; sz < 256; sz++) {
            for (int sy = 0; sy < 4; sy++) {
                long canon = PackedNodeKey.packLod0(260, sy, sz);
                long tiered = PackedNodeKey.withTier(canon, ResidencyTier.L1_2M);
                cache.registerResident(
                        new UploadTicket(tiered, 1, 0, false, false, false, 8, 0, 1L),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);
                PyramidResidencyCache.NodeEntry entry = cache.entry(tiered);
                LodDesiredField.DesiredNodeResult desired =
                        new LodDesiredField.DesiredNodeResult(
                                1, true, false, 0.0, 2.0, 50.0 + (255 - sz), 1.0);
                refineCands.add(new CutSetMaskSolver.RefineCandidate(entry, desired, true));
            }
            long l2Canon = PackedNodeKey.pack(2, 65, sz, 0);
            long l2Tiered = PackedNodeKey.withTier(l2Canon, ResidencyTier.SUPER);
            cache.registerResident(
                    new UploadTicket(l2Tiered, 2, 2, false, false, false, 8, 0, 1L),
                    PyramidResidencyCache.NO_PARENT,
                    PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                    false,
                    false);
            coarsenCands.add(
                    new CutSetMaskSolver.CoarsenCandidate(
                            cache.entry(l2Tiered), 200.0 + sz, 4, false, true));
        }
        List<CutSetMaskSolver.RefineColumnGroup> refGroups =
                CutSetTreeQueries.groupRefineCandidatesByColumn(refineCands);
        assertEquals(
                256,
                refGroups.size(),
                "Straight-Z refine grouping must produce 256 unique columns");
        double prevDist = -1.0;
        for (CutSetMaskSolver.RefineColumnGroup g : refGroups) {
            assertEquals(4, g.members().size());
            assertTrue(
                    g.minDistMeters() >= prevDist, "Refine groups must sort ascending by distance");
            prevDist = g.minDistMeters();
        }
        List<CutSetMaskSolver.CoarsenColumnGroup> coarseGroups =
                CutSetTreeQueries.groupCoarsenCandidatesByColumn(coarsenCands);
        assertEquals(
                256,
                coarseGroups.size(),
                "Straight-Z coarsen grouping must produce 256 unique columns");
        assertTrue(
                coarseGroups.getFirst().maxDistMeters() > coarseGroups.getLast().maxDistMeters());

        // 3. Derived-to-native upgrade cap: compact derivedEntries() caps REFINE_AND_RETENTION to
        // <= 4/tick!
        PyramidResidencyCache derivedCache = new PyramidResidencyCache();
        for (int i = 0; i < 12; i++) {
            long tiered =
                    PackedNodeKey.withTier(PackedNodeKey.packLod0(i, 4, 0), ResidencyTier.L1_2M);
            derivedCache.registerResident(
                    new UploadTicket(tiered, 1, 0, false, true, false, 8, 0, 1L),
                    PyramidResidencyCache.NO_PARENT,
                    PyramidResidencyCache.NodeResidencyState.ACTIVE,
                    false,
                    false);
        }
        assertEquals(12, derivedCache.derivedEntries().size());
        CountingDataSource ds = new CountingDataSource(4, 4);
        List<UploadTicket> calmUploads = new ArrayList<>();
        List<CutSetMaskSolver.PlannedUpload> calmPlanned = new ArrayList<>();
        boolean[] calmPending = {false};
        CutSetCowReplacementPlanner.upgradeDerivedNodesToNative(
                10L,
                derivedCache,
                ds,
                CutSetSolverPacingState.WARM_INTERLEAVE_CRUISE_DERIVED_UPGRADE_CAP,
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new ArrayList<>(),
                calmUploads,
                calmPlanned,
                calmPending);
        assertEquals(
                CutSetSolverPacingState.WARM_INTERLEAVE_CRUISE_DERIVED_UPGRADE_CAP,
                calmUploads.size(),
                "Calm interleaved cruise must cap derived->native upgrades at 4/tick");
        assertTrue(calmPending[0], "Capped derived->native upgrades must mark pendingWork=true");
    }

    @Test
    void zoomExitUnderTightWarmBudgetNeverDeadlocksAndDrainsActiveZoomSlotsToZero() {
        InMemoryHorizonArenaOracle arena =
                new InMemoryHorizonArenaOracle(
                        new InMemoryHorizonArenaOracle.PoolCapacities(
                                2_000_000L, 200_000L, 16_384, 8_192, 16_384),
                        3,
                        true);
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        CountingDataSource ds = new CountingDataSource(4, 4);
        ds.revision = 1L;
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();

        // 1. Converge baseline ring around (0, 0) at RD=4, horizon=64c.
        LodDesiredField.CameraFieldInput baseCam = cam(8.0, 8.0, 4, 64, 4, false);
        long frame = 1L;
        for (int i = 0; i < 60; i++, frame++) {
            controller.stepFrame(frame, baseCam, l0Mask, ds);
        }

        // 2. Activate Spyglass zoom (8x east) to admit zoomBoosted far slots.
        LodDesiredField.CameraFieldInput zoomCam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 80.0, 8.0, 1.0, 0.0, 0.0, 70.0f, 10.0f, 1080, 1.5f, 4, 64, true, 8.0f,
                        12.0f, 4, 4, 4, false);
        for (int i = 0; i < 40; i++, frame++) {
            controller.stepFrame(frame, zoomCam, l0Mask, ds);
            assertTrue(controller.cache().auditInvariants(l0Mask, ds).isClean());
        }
        int peakZoomSlots = controller.cache().activeZoomExtraSlots();
        assertTrue(peakZoomSlots > 0, "Spyglass zoom must admit activeZoomExtraSlots > 0");
        assertEquals(
                peakZoomSlots,
                controller.cache().zoomBoostedEntries().size(),
                "Compact zoomBoostedEntries() must stay strictly in sync with activeZoomExtraSlots");

        // 3. Exit zoom under an extreme 1 ns warm solve deadline (forcing commitBudgetNs < 0 every
        // frame!)
        //    AND cover one zoom-boosted slot with L0 so its parent cannot coarsen:
        //    must NEVER deadlock at 0 coarsens, must drain activeZoomExtraSlots to 0, and must
        // settle to !hasPendingWork.
        long blockedZoomKey = controller.cache().zoomBoostedEntries().getFirst().canonicalKey;
        l0Mask.setSectionState(
                PackedNodeKey.originSectionX(blockedZoomKey),
                PackedNodeKey.originSectionY(blockedZoomKey),
                PackedNodeKey.originSectionZ(blockedZoomKey),
                true,
                false);
        controller.setFrameNonUrgentBudgetNanos(1L);

        int totalCoarsensAfterExit = 0;
        for (int i = 0; i < 200; i++, frame++) {
            NestedMonotoneResidencyController.StepResult step =
                    controller.stepFrame(frame, baseCam, l0Mask, ds);
            totalCoarsensAfterExit += step.coarsenCount();
            assertTrue(controller.cache().auditInvariants(l0Mask, ds).isClean());
            if (controller.cache().activeZoomExtraSlots() == 0) {
                break;
            }
        }
        assertTrue(
                totalCoarsensAfterExit > 0,
                "Zoom exit under exhausted 1 ns warm commit budget must still commit >=1 coarsen group/frame (no 0-progress deadlock)");
        assertEquals(
                0,
                controller.cache().activeZoomExtraSlots(),
                "All zoomBoosted slots (including L0-blocked ones) must drain to 0 after zoom exit");
        assertEquals(0, controller.cache().zoomBoostedEntries().size());

        // 4. Under realistic warm solve budget (with OS/GC scheduling headroom under parallel test
        // runs),
        //    stationary camera must settle cleanly to hasPendingWork()==false.
        controller.setFrameNonUrgentBudgetNanos(2_000_000L);
        boolean settledQuiescent = false;
        for (int i = 0; i < 120; i++, frame++) {
            NestedMonotoneResidencyController.StepResult step =
                    controller.stepFrame(frame, baseCam, l0Mask, ds);
            assertTrue(controller.cache().auditInvariants(l0Mask, ds).isClean());
            if (!step.hasPendingWork() && step.emittedDelta().isEmpty()) {
                settledQuiescent = true;
                break;
            }
        }
        assertTrue(
                settledQuiescent,
                "Stationary camera after zoom exit must converge cleanly to hasPendingWork()==false");
    }

    @Test
    void asymmetricTwoPassRollingCyclesTerminateWithoutPingPong() {
        CutSetSolverPacingState pacing = new CutSetSolverPacingState();
        // Dormant supers (500 <= 1024) finish on slice 1 while denseEntries (3000) need 3 slices:
        // Pass 1 must return 0 on slices 2..3 instead of restarting and ping-ponging against Pass
        // 2.
        assertEquals(500, pacing.beginDormantSuperCoarsenSlice(500, false));
        pacing.advanceDormantSuperCoarsenCursor(0, 500, 500);
        assertEquals(1_024, pacing.beginCoarsenSlice(3_000, false));
        pacing.advanceCoarsenCursor(0, 1_024, 3_000);
        assertTrue(pacing.hasCoarsenRemainingInCycle());

        assertEquals(
                0,
                pacing.beginDormantSuperCoarsenSlice(500, false),
                "Completed Pass 1 must stay 0 while Pass 2 finishes the current coarsen cycle");
        assertEquals(1_024, pacing.beginCoarsenSlice(3_000, false));
        pacing.advanceCoarsenCursor(1_024, 1_024, 3_000);

        assertEquals(0, pacing.beginDormantSuperCoarsenSlice(500, false));
        assertEquals(952, pacing.beginCoarsenSlice(3_000, false));
        pacing.advanceCoarsenCursor(2_048, 952, 3_000);
        assertFalse(
                pacing.hasCoarsenRemainingInCycle(),
                "Coarsen cycle must terminate cleanly when both passes hit 0");

        // Symmetric check for activeSupers (400 <= 1024) vs fine1m denseEntries (2000 > 768).
        assertEquals(400, pacing.beginSuperRefineSlice(400, false));
        pacing.advanceSuperRefineCursor(0, 400, 400);
        assertEquals(768, pacing.beginRefineSlice(2_000, false));
        pacing.advanceRefineCursor(0, 768, 2_000);
        assertTrue(pacing.hasRefineRemainingInCycle());

        assertEquals(
                0,
                pacing.beginSuperRefineSlice(400, false),
                "Completed super-refine Pass A must stay 0 while fine1m Pass B finishes the cycle");
        assertEquals(768, pacing.beginRefineSlice(2_000, false));
        pacing.advanceRefineCursor(768, 768, 2_000);

        assertEquals(0, pacing.beginSuperRefineSlice(400, false));
        assertEquals(464, pacing.beginRefineSlice(2_000, false));
        pacing.advanceRefineCursor(1_536, 464, 2_000);
        assertFalse(
                pacing.hasRefineRemainingInCycle(),
                "Refine cycle must terminate cleanly when both passes hit 0");

        // Regression: when Pass 1 finishes in 1 slice while Pass 2 still has entries remaining,
        // a truncated commit (lastCoarsenTruncated / lastRefineHadPending) MUST re-enable Pass 1
        // on the next frame instead of silently abandoning uncommitted dormant-super
        // coarsens/refines!
        LodDesiredField.CameraFieldInput c = cam(0.0, 0.0, 8, 128, 4, false);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(c);
        DualWatermarkPressureController.ControlDirective normalDir =
                new DualWatermarkPressureController.ControlDirective(
                        1L, false, false, false, 64, 0, true, true, 0.3, 0.3, 1.0);
        assertEquals(500, pacing.beginDormantSuperCoarsenSlice(500, false));
        pacing.advanceDormantSuperCoarsenCursor(0, 500, 500);
        assertEquals(1_024, pacing.beginCoarsenSlice(3_000, false));
        pacing.advanceCoarsenCursor(0, 1_024, 3_000);
        pacing.recordCoarsenSweep(c, radii, true); // commit phase truncated!
        assertTrue(pacing.shouldRunFullCoarsenSweep(c, radii, normalDir, false));
        assertEquals(
                500,
                pacing.beginDormantSuperCoarsenSlice(500, false),
                "Truncated coarsen commit must re-enable Pass 1 dormantSupers on the next frame");

        assertEquals(400, pacing.beginSuperRefineSlice(400, false));
        pacing.advanceSuperRefineCursor(0, 400, 400);
        assertEquals(768, pacing.beginRefineSlice(2_000, false));
        pacing.advanceRefineCursor(0, 768, 2_000);
        pacing.recordRefineSweep(c, radii, 1L, 1L, true); // commit phase had pending!
        assertTrue(pacing.shouldRunPacedRefineSweep(c, radii, 1L, 1L, false, false));
        assertEquals(
                400,
                pacing.beginSuperRefineSlice(400, false),
                "Pending refine commit must re-enable Pass A activeSupers on the next frame");

        // Regression: pEvict in [0.70, 0.75) with targetRetireSlots == 0 must edge-trigger ONE
        // rolling
        // coarsen cycle and converge cleanly to false (never reset coarsenRemainingInCycle every
        // frame!).
        CutSetSolverPacingState pressurePacing = new CutSetSolverPacingState();
        DualWatermarkPressureController.ControlDirective warmHighDir =
                new DualWatermarkPressureController.ControlDirective(
                        10L, false, false, false, 64, 0, true, true, 0.72, 0.72, 1.0);
        assertTrue(pressurePacing.shouldRunFullCoarsenSweep(c, radii, warmHighDir, false));
        assertEquals(1_024, pressurePacing.beginCoarsenSlice(2_500, false));
        pressurePacing.advanceCoarsenCursor(0, 1_024, 2_500);
        pressurePacing.recordCoarsenSweep(c, radii, false);
        assertEquals(1_476, pressurePacing.coarsenRemainingInCycle());

        assertTrue(pressurePacing.shouldRunFullCoarsenSweep(c, radii, warmHighDir, false));
        assertEquals(
                1_476,
                pressurePacing.coarsenRemainingInCycle(),
                "Sustained pEvict=0.72 without targetRetireSlots must NOT reset in-progress rolling coarsen cycle");
        assertEquals(1_024, pressurePacing.beginCoarsenSlice(2_500, false));
        pressurePacing.advanceCoarsenCursor(1_024, 1_024, 2_500);
        pressurePacing.recordCoarsenSweep(c, radii, false);

        assertTrue(pressurePacing.shouldRunFullCoarsenSweep(c, radii, warmHighDir, false));
        assertEquals(452, pressurePacing.beginCoarsenSlice(2_500, false));
        pressurePacing.advanceCoarsenCursor(2_048, 452, 2_500);
        pressurePacing.recordCoarsenSweep(c, radii, false);
        assertFalse(pressurePacing.hasCoarsenRemainingInCycle());
        assertFalse(
                pressurePacing.shouldRunFullCoarsenSweep(c, radii, warmHighDir, false),
                "After completing the rolling coarsen cycle at stationary pEvict=0.72, sweep must go quiescent");
    }

    @Test
    void hostWallClockSpeedPrevents60FpsCruiseVelocitySpiralAndCalmInterleavedSprintLeak() {
        CutSetSolverPacingState pacing = new CutSetSolverPacingState();
        // Simulate 60 FPS warm 30 m/s cruise (0.5 m/frame = 4.0 m per 8 frames!):
        // with wall-clock hostHorizSpeedMps=30.0, neither fastFlight nor sprintFlight may engage!
        pacing.setHostHorizSpeedMps(30.0);
        double z = 0.0;
        for (long f = 1L; f <= 32L; f++) {
            z += 0.5;
            pacing.updateFrameMotion(f, cam(0.0, z, 16, 256, 4, false));
            assertFalse(
                    pacing.isFastFlightActive(),
                    "60 FPS 30 m/s warm cruise must never false-trigger fastFlight on frame " + f);
            assertFalse(
                    pacing.isSprintFlightActive(),
                    "60 FPS 30 m/s warm cruise must never false-trigger sprintFlight on frame "
                            + f);
        }
        // Discrete 10 Hz 3.0 m pose steps at wall-clock 30 m/s must also never false-trigger
        // fastFlight!
        z += 3.0;
        pacing.updateFrameMotion(33L, cam(0.0, z, 16, 256, 4, false));
        assertFalse(
                pacing.isFastFlightActive(),
                "10 Hz 3.0 m discrete step at hostHorizSpeedMps=30.0 must never false-trigger fastFlight");
        assertEquals(
                CutSetSolverPacingState.MAX_COARSEN_SCAN_PER_FRAME,
                pacing.maxCoarsenScanPerFrame());
        assertEquals(
                CutSetSolverPacingState.MAX_REFINE_SCAN_PER_FRAME, pacing.maxRefineScanPerFrame());

        // Real 90 m/s sprint activates sprint scan caps in FULL mode, but calm interleaved phases
        // MUST NOT leak 4x scan inflation!
        pacing.setHostHorizSpeedMps(90.0);
        pacing.updateFrameMotion(33L, cam(0.0, z + 1.5, 16, 256, 4, false));
        assertTrue(pacing.isSprintFlightActive());
        assertEquals(
                CutSetSolverPacingState.SPRINT_COARSEN_SCAN_PER_FRAME,
                pacing.maxCoarsenScanPerFrame());
        assertEquals(
                CutSetSolverPacingState.SPRINT_REFINE_SCAN_PER_FRAME,
                pacing.maxRefineScanPerFrame());

        pacing.setCruiseSolverPhase(CutSetSolverPacingState.CruiseSolverPhase.COARSEN_AND_HANDOFF);
        assertEquals(
                CutSetSolverPacingState.MAX_COARSEN_SCAN_PER_FRAME,
                pacing.maxCoarsenScanPerFrame(),
                "Calm interleaved phase must never leak 4x sprint coarsen scan expansion");
        assertEquals(
                CutSetSolverPacingState.MAX_REFINE_SCAN_PER_FRAME,
                pacing.maxRefineScanPerFrame(),
                "Calm interleaved phase must never leak 4x sprint refine scan expansion");
        assertEquals(
                CutSetSolverPacingState.MAX_ACTIVE_SUPER_SCAN_PER_FRAME,
                pacing.beginSuperRefineSlice(5_000, false),
                "Calm interleaved phase must never leak 4x sprint active-super scan expansion");
    }

    @Test
    void l0MaskReconcileOnlyPhaseSkipsNonUrgentPhase346WorkWhileKeepingAtomicMaskReconcile() {
        CutSetSolverPacingState pacing = new CutSetSolverPacingState();
        pacing.setCruiseSolverPhase(
                CutSetSolverPacingState.CruiseSolverPhase.L0_MASK_RECONCILE_ONLY);
        LodDesiredField.CameraFieldInput c = cam(0.0, 0.0, 16, 256, 4, false);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(c);
        DualWatermarkPressureController.ControlDirective calmDir =
                new DualWatermarkPressureController.ControlDirective(
                        1L, false, false, false, 64, 0, true, true, 0.40, 0.40, 1.0);
        DualWatermarkPressureController.ControlDirective pressureDir =
                new DualWatermarkPressureController.ControlDirective(
                        2L, true, true, false, 0, 32, false, false, 0.86, 0.86, 0.0);

        assertEquals(
                0,
                pacing.capWarmPhase6Budget(64, 0L, false),
                "L0_MASK_RECONCILE_ONLY must zero Phase-6 budget even when deadline==0");
        assertEquals(
                0,
                pacing.capWarmPhase6Budget(64, 1_000_000L, true),
                "L0_MASK_RECONCILE_ONLY must zero Phase-6 budget on calm SNAPSHOT_ONLY ticks");
        assertEquals(
                0,
                pacing.maxDerivedUpgradesPerFrame(16),
                "L0_MASK_RECONCILE_ONLY must defer DERIVED->NATIVE upgrades to the next SOLVER_ONLY tick");
        assertFalse(
                pacing.shouldRefreshUpdatedSuperNodes(5L, true),
                "L0_MASK_RECONCILE_ONLY must defer super-node COW refreshes to the next SOLVER_ONLY tick");
        assertFalse(
                pacing.shouldRunFullCoarsenSweep(c, radii, calmDir, false),
                "L0_MASK_RECONCILE_ONLY must skip non-urgent full coarsen sweeps");
        assertTrue(
                pacing.shouldRunFullCoarsenSweep(c, radii, pressureDir, false),
                "L0_MASK_RECONCILE_ONLY must still honor urgent pressure-driven coarsening");
        assertTrue(
                pacing.shouldDeferRefineForCruisePhaseOrBudget(false, false, 0, 0L, 0L),
                "L0_MASK_RECONCILE_ONLY must defer non-urgent refinement");
    }

    @Test
    void calmInterleavedPhase6BudgetDeductsPriorUrgentUploadsToAvoidApplyDeltaBursts() {
        CutSetSolverPacingState pacing = new CutSetSolverPacingState();
        long futureDeadline = System.nanoTime() + 5_000_000L;

        pacing.setCruiseSolverPhase(CutSetSolverPacingState.CruiseSolverPhase.REFINE_AND_RETENTION);
        assertEquals(
                CutSetSolverPacingState.WARM_INTERLEAVE_CRUISE_PHASE6_UPLOAD_CAP,
                pacing.capWarmPhase6Budget(64, futureDeadline, false, 0));
        assertEquals(
                2,
                pacing.capWarmPhase6Budget(
                        64,
                        futureDeadline,
                        false,
                        CutSetSolverPacingState.WARM_INTERLEAVE_CRUISE_PHASE6_UPLOAD_CAP - 2));
        assertEquals(
                0,
                pacing.capWarmPhase6Budget(
                        64,
                        futureDeadline,
                        false,
                        CutSetSolverPacingState.WARM_INTERLEAVE_CRUISE_PHASE6_UPLOAD_CAP + 4),
                "Calm interleaved tick with >= cap urgent handoff uploads must defer Phase-6 work");
        assertTrue(
                pacing.shouldDeferRefineForCruisePhaseOrBudget(
                        false,
                        false,
                        CutSetSolverPacingState.WARM_INTERLEAVE_CRUISE_PHASE6_UPLOAD_CAP,
                        System.nanoTime(),
                        futureDeadline),
                "Calm interleaved tick already at upload cap must defer refinement to next tick");
        assertFalse(
                pacing.shouldDeferRefineForCruisePhaseOrBudget(
                        false, false, 0, System.nanoTime(), futureDeadline),
                "Calm interleaved tick with 0 prior uploads must run refinement normally");

        // Zoom and FULL phase remain unaffected by calm upload deduction.
        assertEquals(
                CutSetSolverPacingState.WARM_SPRINT_PHASE6_UPLOAD_CAP,
                pacing.capWarmPhase6Budget(64, futureDeadline, true, 16));
        pacing.setCruiseSolverPhase(CutSetSolverPacingState.CruiseSolverPhase.FULL);
        assertEquals(
                CutSetSolverPacingState.WARM_CRUISE_PHASE6_UPLOAD_CAP,
                pacing.capWarmPhase6Budget(64, futureDeadline, false, 16));
    }

    @Test
    void pure2mWorldsSkipFine1mCoarsenAndRefineScansInO1WithoutRamLoadInvalidation() {
        PyramidResidencyCache cache = new PyramidResidencyCache();
        for (int cx = 14; cx < 20; cx++) {
            long tiered =
                    PackedNodeKey.withTier(PackedNodeKey.pack(0, cx, 4, 0), ResidencyTier.L1_2M);
            cache.registerResident(
                    new UploadTicket(tiered, 1, 0, false, false, false, 8, 0, 1L),
                    PyramidResidencyCache.NO_PARENT,
                    PyramidResidencyCache.NodeResidencyState.ACTIVE,
                    false,
                    false);
        }
        assertEquals(0, cache.activeL1_1mCount());
        int[] hasFine1mLookups = {0};
        long[] ramGen = {1L};
        boolean[] anyFine1m = {false};
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        if (tier == ResidencyTier.L1_1M) {
                            hasFine1mLookups[0]++;
                            return false;
                        }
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
                        return 8;
                    }

                    @Override
                    public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalNodeKey) {
                        return null;
                    }

                    @Override
                    public boolean hasAnyFine1mData() {
                        return anyFine1m[0];
                    }

                    @Override
                    public long dataRevision() {
                        return 1L;
                    }

                    @Override
                    public long ramLoadGeneration() {
                        return ramGen[0];
                    }
                };
        LodDesiredField.CameraFieldInput c = cam(0.0, 0.0, 12, 128, 4, true);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(c);
        CutSetSolverPacingState pacing = new CutSetSolverPacingState();
        DualWatermarkPressureController.ControlDirective calmDir =
                new DualWatermarkPressureController.ControlDirective(
                        1L, false, false, false, 64, 0, true, true, 0.40, 0.40, 1.0);
        PrimitiveLongHashSet emptySet = new PrimitiveLongHashSet(4);

        // 1) Coarsen Pass 2 skips denseEntries in O(1) when activeL1_1mCount == 0.
        CutSetTreeQueries.collectCoarsenCandidates(
                cache,
                c,
                radii,
                ColumnEmptyMaskView.EMPTY,
                ds,
                calmDir,
                pacing,
                0L,
                new PrimitiveLongList(),
                new LodDesiredField.MutableDesiredNodeResult(),
                emptySet,
                emptySet,
                new boolean[1]);
        assertEquals(
                0,
                pacing.coarsenRemainingInCycle(),
                "Zero active L1_1M nodes must short-circuit fine1m coarsen scan in O(1)");

        // 2) Refine Phase B skips allEntries in O(1) when hasAnyFine1mData() == false.
        CutSetTreeQueries.collectRefineCandidates(
                cache, c, radii, ds, ds.readableDataVersion(), pacing, 0L, emptySet, emptySet);
        assertEquals(
                0,
                hasFine1mLookups[0],
                "hasAnyFine1mData()==false must skip all L1_1M probes in O(1)");

        // 3) Even when hasAnyFine1mData()==true, unrelated ramLoadGeneration bumps MUST NOT
        // invalidate missingFine1mRev!
        anyFine1m[0] = true;
        CutSetTreeQueries.collectRefineCandidates(
                cache, c, radii, ds, ds.readableDataVersion(), pacing, 0L, emptySet, emptySet);
        int afterFirst = hasFine1mLookups[0];
        assertTrue(afterFirst > 0);
        ramGen[0] = 42L; // unrelated distant page async load
        CutSetTreeQueries.collectRefineCandidates(
                cache, c, radii, ds, ds.readableDataVersion(), pacing, 0L, emptySet, emptySet);
        assertEquals(
                afterFirst,
                hasFine1mLookups[0],
                "Unrelated ramLoadGeneration bump must NOT invalidate already-loaded-in-RAM missingFine1mRev");

        // 4) Passing maxFine1mUploads==0 skips fine1m probes in O(1), and positive warm caps bound
        // collected fine1m candidates instead of scanning and allocating across the full slice.
        int beforeZeroCap = hasFine1mLookups[0];
        List<CutSetMaskSolver.RefineCandidate> zeroCap =
                CutSetTreeQueries.collectRefineCandidates(
                        cache,
                        c,
                        radii,
                        ds,
                        ds.readableDataVersion(),
                        pacing,
                        0L,
                        0,
                        emptySet,
                        emptySet);
        assertTrue(zeroCap.isEmpty());
        assertEquals(
                beforeZeroCap,
                hasFine1mLookups[0],
                "maxFine1mUploads==0 must skip fine1m probes in O(1)");
    }
}
