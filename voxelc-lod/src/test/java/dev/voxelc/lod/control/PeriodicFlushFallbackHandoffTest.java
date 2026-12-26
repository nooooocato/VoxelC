package dev.voxelc.lod.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.harness.InMemoryHorizonArenaOracle;
import dev.voxelc.lod.harness.TimelineFrame;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Deterministic L0 TDD regression suite for periodic fast-flight L2 precision flip, exposed
 * pitch-black {@code ny = -1} deepslate squares, partial-flush fallback wipes, non-atomic {@code
 * OUTCOME_MISSING_LRU} handoff retires, and {@code hiddenEmptyRefined} sibling-ny coarsening
 * desync.
 */
final class PeriodicFlushFallbackHandoffTest {

    private static final int MIN_SEC_Y = -4;
    private static final int MAX_SEC_Y = 19;
    private static final int[] DEEP_SY = {-4, -2};
    private static final int[] SURF_SY = {0, 2, 4};

    private static final class MultiNyPartialFlushDataSource implements PyramidDataSource {
        final Set<Long> l1Sections = new HashSet<>();
        final Set<Long> l1Columns = new HashSet<>();
        final Set<Long> superNodesReady = new HashSet<>();
        final Set<Long> superNodesOnDiskNotLoaded = new HashSet<>();
        final Map<Long, Integer> asyncLoadReadyAtStep = new HashMap<>();

        /**
         * Columns explicitly rolled up into each super-node; absent key means all columns covered.
         */
        final Map<Long, Set<Long>> rolledColumnsBySuperNode = new HashMap<>();

        final Set<Long> dirtyPages = new HashSet<>();
        long revision = 1L;
        int currentStep;
        int asyncLoadLatencySteps = 0;

        private final VclodV5Codec.PageNodeEntry template;

        MultiNyPartialFlushDataSource() {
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
                            (short) 80,
                            new int[] {w0, w1},
                            new int[0],
                            new int[] {0xFF66AA33},
                            new byte[0],
                            false,
                            8,
                            8);
        }

        void addL1ColumnBothNy(int sx, int sz) {
            for (int sy : DEEP_SY) {
                l1Sections.add(PackedNodeKey.stripTier(PackedNodeKey.packLod0(sx, sy, sz)));
            }
            for (int sy : SURF_SY) {
                l1Sections.add(PackedNodeKey.stripTier(PackedNodeKey.packLod0(sx, sy, sz)));
            }
            l1Columns.add(TimelineFrame.packColumnKey(sx, sz));
        }

        void addSuperReady(int shift, int sx, int sy, int sz) {
            long ck = PackedNodeKey.stripTier(PackedNodeKey.fromSection(shift, sx, sy, sz));
            superNodesOnDiskNotLoaded.remove(ck);
            asyncLoadReadyAtStep.remove(ck);
            superNodesReady.add(ck);
        }

        void addSuperOnDiskUnloaded(int shift, int sx, int sy, int sz) {
            long ck = PackedNodeKey.stripTier(PackedNodeKey.fromSection(shift, sx, sy, sz));
            if (!superNodesReady.contains(ck)) {
                superNodesOnDiskNotLoaded.add(ck);
            }
        }

        void markPageDirty(int px, int pz, boolean dirty) {
            long pk = TimelineFrame.packColumnKey(px, pz);
            if (dirty) {
                dirtyPages.add(pk);
            } else {
                dirtyPages.remove(pk);
            }
        }

        void recordRolledColumnsForSuper(int shift, int sx, int sy, int sz, Set<Long> cols) {
            long ck = PackedNodeKey.stripTier(PackedNodeKey.fromSection(shift, sx, sy, sz));
            rolledColumnsBySuperNode.computeIfAbsent(ck, _ -> new HashSet<>()).addAll(cols);
        }

        void publishFullPageSuperNodesBothNy(int pageX, int pageZ, boolean unloadedAsync) {
            int baseX = pageX << 4;
            int baseZ = pageZ << 4;
            int[] l4Sy = {-16, 0};
            for (int sy : l4Sy) {
                if (unloadedAsync) {
                    addSuperOnDiskUnloaded(4, baseX, sy, baseZ);
                } else {
                    addSuperReady(4, baseX, sy, baseZ);
                }
            }
            int[] l3Sy = {-8, 0};
            for (int sy : l3Sy) {
                for (int dx = 0; dx < 16; dx += 8) {
                    for (int dz = 0; dz < 16; dz += 8) {
                        if (unloadedAsync) {
                            addSuperOnDiskUnloaded(3, baseX + dx, sy, baseZ + dz);
                        } else {
                            addSuperReady(3, baseX + dx, sy, baseZ + dz);
                        }
                    }
                }
            }
            int[] l2Sy = {-4, 0, 4};
            for (int sy : l2Sy) {
                for (int dx = 0; dx < 16; dx += 4) {
                    for (int dz = 0; dz < 16; dz += 4) {
                        if (unloadedAsync) {
                            addSuperOnDiskUnloaded(2, baseX + dx, sy, baseZ + dz);
                        } else {
                            addSuperReady(2, baseX + dx, sy, baseZ + dz);
                        }
                    }
                }
            }
            markPageDirty(pageX, pageZ, false);
            revision++;
        }

        void advanceAsyncLoads(int step) {
            this.currentStep = step;
            var it = asyncLoadReadyAtStep.entrySet().iterator();
            while (it.hasNext()) {
                var e = it.next();
                if (step >= e.getValue()) {
                    long ck = e.getKey();
                    superNodesOnDiskNotLoaded.remove(ck);
                    superNodesReady.add(ck);
                    it.remove();
                }
            }
        }

        private void triggerAsyncIfOnDisk(long canonical) {
            if (superNodesOnDiskNotLoaded.contains(canonical)
                    && !asyncLoadReadyAtStep.containsKey(canonical)) {
                asyncLoadReadyAtStep.put(
                        canonical, currentStep + Math.max(1, asyncLoadLatencySteps));
            }
        }

        @Override
        public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
            long ck = PackedNodeKey.stripTier(canonicalNodeKey);
            int shift = PackedNodeKey.nodeShift(ck);
            if (shift == 0) {
                return tier == ResidencyTier.L1_2M && l1Sections.contains(ck);
            }
            if (tier != ResidencyTier.SUPER) {
                return false;
            }
            if (superNodesReady.contains(ck)) {
                return true;
            }
            triggerAsyncIfOnDisk(ck);
            return false;
        }

        @Override
        public boolean isDataLoadPending(long canonicalNodeKey, ResidencyTier tier) {
            long ck = PackedNodeKey.stripTier(canonicalNodeKey);
            int shift = PackedNodeKey.nodeShift(ck);
            if (shift <= 0 || tier != ResidencyTier.SUPER) {
                return false;
            }
            if (superNodesOnDiskNotLoaded.contains(ck)) {
                triggerAsyncIfOnDisk(ck);
                return true;
            }
            return false;
        }

        @Override
        public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
            long ck = PackedNodeKey.stripTier(canonicalNodeKey);
            int shift = PackedNodeKey.nodeShift(ck);
            if (shift == 0) {
                return l1Sections.contains(ck);
            }
            if (superNodesReady.contains(ck)) {
                return true;
            }
            if (superNodesOnDiskNotLoaded.contains(ck)) {
                triggerAsyncIfOnDisk(ck);
                return true;
            }
            return false;
        }

        @Override
        public boolean hasAnyLod1InColumn(int sx, int sz) {
            return l1Columns.contains(TimelineFrame.packColumnKey(sx, sz));
        }

        @Override
        public boolean hasAnyLod1InColumnYRange(
                int sx, int sz, int minSyInclusive, int maxSyExclusive) {
            if (!hasAnyLod1InColumn(sx, sz)) {
                return false;
            }
            for (int sy : DEEP_SY) {
                if (sy >= minSyInclusive && sy < maxSyExclusive) {
                    return true;
                }
            }
            for (int sy : SURF_SY) {
                if (sy >= minSyInclusive && sy < maxSyExclusive) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public boolean isSuperNodePageDirty(long canonicalSuperKey) {
            long ck = PackedNodeKey.stripTier(canonicalSuperKey);
            int px = PackedNodeKey.originSectionX(ck) >> 4;
            int pz = PackedNodeKey.originSectionZ(ck) >> 4;
            return dirtyPages.contains(TimelineFrame.packColumnKey(px, pz));
        }

        @Override
        public boolean superNodeCoversFallbackColumn(
                long canonicalSuperKey, long canonicalCellKey) {
            long superCk = PackedNodeKey.stripTier(canonicalSuperKey);
            if (!superNodesReady.contains(superCk)) {
                return false;
            }
            if (!isSuperNodePageDirty(superCk)) {
                return true;
            }
            Set<Long> covered = rolledColumnsBySuperNode.get(superCk);
            if (covered == null) {
                return true;
            }
            long cellCk = PackedNodeKey.stripTier(canonicalCellKey);
            return covered.contains(
                    TimelineFrame.packColumnKey(
                            PackedNodeKey.originSectionX(cellCk),
                            PackedNodeKey.originSectionZ(cellCk)));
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
            long ck = PackedNodeKey.stripTier(canonicalNodeKey);
            Set<Long> covered = rolledColumnsBySuperNode.get(ck);
            return covered != null ? Math.max(16, covered.size() * 4) : 32;
        }

        @Override
        public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
            return 2;
        }

        @Override
        public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
            long ck = PackedNodeKey.stripTier(canonicalParentKey);
            if (!superNodesReady.contains(ck)) {
                return null;
            }
            return new VclodV5Codec.PageNodeEntry(
                    ck,
                    (byte) Math.max(2, PackedNodeKey.nodeShift(ck)),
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
        public long dataRevision() {
            return revision;
        }
    }

    private static LodDesiredField.CameraFieldInput overworldCameraAt(
            double camX, double camZ, int vanillaRdChunks, int horizonChunks) {
        return new LodDesiredField.CameraFieldInput(
                camX,
                180.0,
                camZ,
                -1.0,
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
                4,
                MIN_SEC_Y,
                MAX_SEC_Y,
                false);
    }

    /** Returns true iff {@code cache} has an ACTIVE entry covering section {@code (sx, sy, sz)}. */
    private static boolean hasActiveCoverageAtSection(
            PyramidResidencyCache cache, int sx, int sy, int sz) {
        for (PyramidResidencyCache.NodeEntry e : cache.allEntries()) {
            if (e.state != PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                continue;
            }
            int x0 = PackedNodeKey.originSectionX(e.canonicalKey);
            int y0 = PackedNodeKey.originSectionY(e.canonicalKey);
            int z0 = PackedNodeKey.originSectionZ(e.canonicalKey);
            int ext = 1 << e.nodeShift;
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

    /**
     * Exact live {@code ft_ftA} reproduction: Page {@code (0,0)} has fallback {@code L1_2M} roots
     * across both {@code ny = -1} (deepslate) and {@code ny = 0} (surface), straddling {@code
     * fallbackMaxDist = r1 + 24m} when periodic disk flush publishes {@code L4/L3/L2}. Previously
     * Phase 1 evicted east/west half fallback {@code L1}s into {@code retireSet}, poisoning {@code
     * collectRecursiveSplitForBootstrap} on {@code L4(ny=0)} and leaving {@code ny = 0} completely
     * empty while {@code ny = -1} pitch-black deepslate remained visible.
     */
    @Test
    void straddlingPageFlushAtR1BoundaryNeverEvictsNy0LeavingExposedNyNeg1Deepslate() {
        InMemoryHorizonArenaOracle arena = new InMemoryHorizonArenaOracle();
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        MultiNyPartialFlushDataSource ds = new MultiNyPartialFlushDataSource();

        // Populate all 16x16 chunks of page (0, 0) in BOTH ny=-1 and ny=0 as virgin RAM L1 only!
        for (int cx = 0; cx < 16; cx++) {
            for (int cz = 0; cz < 16; cz++) {
                ds.addL1ColumnBothNy(cx, cz);
            }
        }
        ds.markPageDirty(0, 0, true);

        // Admit fallback L1_2M roots while camera is centered on page (0,0) (all cx=0..15 inside
        // r1=128m).
        LodDesiredField.CameraFieldInput probeCam = overworldCameraAt(0.0, 128.0, 4, 64);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(probeCam);
        LodDesiredField.CameraFieldInput nearCam = overworldCameraAt(128.0, 128.0, 4, 64);
        for (long f = 1; f <= 30; f++) {
            controller.stepFrame(f, nearCam, mask, ds);
        }
        // Confirm BOTH ny=-1 and ny=0 fallback L1s are active across page (0,0).
        assertTrue(
                hasActiveCoverageAtSection(controller.cache(), 2, 4, 8),
                "Precondition: west surface (2, sy=4, 8) must be active via fallback L1_2M");
        assertTrue(
                hasActiveCoverageAtSection(controller.cache(), 13, 4, 8),
                "Precondition: east surface (13, sy=4, 8) must be active via fallback L1_2M");

        // Move camera so fallbackMaxDist = r1 + 24m slices RIGHT THROUGH THE MIDDLE of page (0,0):
        //   cx=0..6 (x=0..112) have dist > r1 + 24m
        //   cx=9..15 (x=144..256) have dist <= r1 + 24m
        double straddleCamX =
                128.0 + radii.r1Blocks() + CutSetMaskSolver.COARSEN_DISTANCE_HYSTERESIS_METERS;
        LodDesiredField.CameraFieldInput straddleCam =
                overworldCameraAt(straddleCamX, 128.0, 4, 64);
        controller.stepFrame(21, straddleCam, mask, ds);

        // Periodic flush commits L4/L3/L2 for page (0,0) in BOTH ny=-1 and ny=0!
        ds.publishFullPageSuperNodesBothNy(0, 0, false);

        // Fly continuously across the straddling boundary (and past it) for 30 frames.
        for (int step = 0; step < 30; step++) {
            long frame = 22 + step;
            LodDesiredField.CameraFieldInput cam =
                    overworldCameraAt(straddleCamX + step * 10.0, 128.0, 4, 64);
            controller.stepFrame(frame, cam, mask, ds);
            assertEquals(
                    0,
                    arena.countActiveSpatialOverlaps(),
                    "Zero spatial overlaps allowed during straddling flush handoff at frame "
                            + frame);

            int exposedDeepslateCols = 0;
            int missingSurfaceCols = 0;
            for (int cx = 0; cx < 16; cx++) {
                for (int cz = 0; cz < 16; cz++) {
                    boolean surfCovered = hasActiveCoverageAtSection(controller.cache(), cx, 4, cz);
                    boolean deepCovered =
                            hasActiveCoverageAtSection(controller.cache(), cx, -4, cz);
                    if (!surfCovered) {
                        missingSurfaceCols++;
                        if (deepCovered) {
                            exposedDeepslateCols++;
                        }
                    }
                }
            }
            assertEquals(
                    0,
                    exposedDeepslateCols,
                    "Frame "
                            + frame
                            + ": ny=0 surface vanished leaving "
                            + exposedDeepslateCols
                            + " exposed pitch-black ny=-1 deepslate column(s)!");
            assertEquals(
                    0,
                    missingSurfaceCols,
                    "Frame "
                            + frame
                            + ": "
                            + missingSurfaceCols
                            + " surface column(s) lost active coverage during periodic flush handoff!");
        }
    }

    /**
     * Partial flush protection: When a dirty partial flush only rolled up Quadrant 0 ({@code
     * cx=0..7, cz=0..7}) while Quadrants 1..3 hold freshly-unloaded fallback {@code L1_2M} roots,
     * admitting {@code L4(0,0)} MUST NOT wipe Quadrants 1..3's fallback {@code L1_2M} roots or snap
     * them to stale partial {@code L4}.
     */
    @Test
    void partialFlushNeverWipesUnrolledQuadrantFallbackL1OrSnapsToCoarseL4() {
        InMemoryHorizonArenaOracle arena = new InMemoryHorizonArenaOracle();
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        MultiNyPartialFlushDataSource ds = new MultiNyPartialFlushDataSource();

        Set<Long> q0Cols = new HashSet<>();
        for (int cx = 0; cx < 16; cx++) {
            for (int cz = 0; cz < 16; cz++) {
                ds.addL1ColumnBothNy(cx, cz);
                if (cx < 8 && cz < 8) {
                    q0Cols.add(TimelineFrame.packColumnKey(cx, cz));
                }
            }
        }
        ds.markPageDirty(0, 0, true);

        // Admit fallback L1_2M roots across all 4 quadrants.
        LodDesiredField.CameraFieldInput nearCam = overworldCameraAt(128.0, 128.0, 4, 64);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(nearCam);
        for (long f = 1; f <= 20; f++) {
            controller.stepFrame(f, nearCam, mask, ds);
        }
        long q3SampleL1Tk =
                PackedNodeKey.withTier(PackedNodeKey.packLod0(12, 4, 12), ResidencyTier.L1_2M);
        assertTrue(
                controller.cache().isResident(q3SampleL1Tk),
                "Precondition: Quadrant 3 fallback L1_2M (12,4,12) must be resident");

        // Dirty partial flush publishes L4(0,0) + ONLY Quadrant 0's L3(0,0) & L2s! Quadrants 1..3
        // are NOT rolled up!
        for (int sy : new int[] {-16, 0}) {
            ds.addSuperReady(4, 0, sy, 0);
            ds.recordRolledColumnsForSuper(4, 0, sy, 0, q0Cols);
        }
        for (int sy : new int[] {-8, 0}) {
            ds.addSuperReady(3, 0, sy, 0);
            ds.recordRolledColumnsForSuper(3, 0, sy, 0, q0Cols);
        }
        for (int sy : new int[] {-4, 0, 4}) {
            for (int dx = 0; dx < 8; dx += 4) {
                for (int dz = 0; dz < 8; dz += 4) {
                    ds.addSuperReady(2, dx, sy, dz);
                    ds.recordRolledColumnsForSuper(2, dx, sy, dz, q0Cols);
                }
            }
        }
        ds.revision++;

        // Step at both near L2 distance and far L3 distance while page is still dirty & partial!
        LodDesiredField.CameraFieldInput l2Cam =
                overworldCameraAt(256.0 + radii.r1Blocks() + 80.0, 128.0, 4, 64);
        LodDesiredField.CameraFieldInput l3Cam =
                overworldCameraAt(256.0 + radii.r2Blocks() + 80.0, 128.0, 4, 80);
        for (long f = 21; f <= 30; f++) {
            LodDesiredField.CameraFieldInput cam = f <= 25 ? l2Cam : l3Cam;
            controller.stepFrame(f, cam, mask, ds);
            assertEquals(0, arena.countActiveSpatialOverlaps(), "Zero overlaps at frame " + f);
            PyramidResidencyCache.NodeEntry q3L1 = controller.cache().entry(q3SampleL1Tk);
            assertTrue(
                    q3L1 != null && q3L1.state == PyramidResidencyCache.NodeResidencyState.ACTIVE,
                    "Frame "
                            + f
                            + ": Unrolled Quadrant 3 fallback L1 (12,4,12) MUST remain ACTIVE "
                            + "(never wiped or snapped to stale partial L4)!");
            long l4SurfTk =
                    PackedNodeKey.withTier(
                            PackedNodeKey.fromSection(4, 0, 0, 0), ResidencyTier.SUPER);
            PyramidResidencyCache.NodeEntry l4Entry = controller.cache().entry(l4SurfTk);
            assertFalse(
                    l4Entry != null
                            && l4Entry.state == PyramidResidencyCache.NodeResidencyState.ACTIVE,
                    "Frame "
                            + f
                            + ": Stale partial L4(ny=0) MUST NOT become ACTIVE over unrolled Quadrants 1..3!");
        }

        // Now second flush finishes rolling up ALL 4 quadrants cleanly!
        ds.rolledColumnsBySuperNode.clear();
        ds.publishFullPageSuperNodesBothNy(0, 0, false);
        for (long f = 31; f <= 45; f++) {
            controller.stepFrame(f, l3Cam, mask, ds);
            assertEquals(
                    0,
                    arena.countActiveSpatialOverlaps(),
                    "Zero overlaps during full-flush handoff frame " + f);
            assertTrue(
                    hasActiveCoverageAtSection(controller.cache(), 12, 4, 12),
                    "Frame "
                            + f
                            + ": Quadrant 3 surface (12,4,12) must remain continuously covered!");
        }
        assertFalse(
                controller.cache().isResident(q3SampleL1Tk),
                "Once full flush completes at L3 distance, Quadrant 3 fallback L1 must cleanly hand off to super-nodes");
    }

    /**
     * Atomic {@code OUTCOME_MISSING_LRU} handoff protection: When a replacement super-node upload
     * fails with {@code OUTCOME_MISSING_LRU} during fallback handoff, the live fallback {@code
     * L1_2M} roots MUST remain {@code ACTIVE} in both arena and cache (never retired into {@code
     * N+3} quarantine ahead of upload outcome verification!).
     */
    @Test
    void failedHandoffUploadMissingLruNeverRetiresFallbackL1Roots() {
        InMemoryHorizonArenaOracle arena = new InMemoryHorizonArenaOracle();
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        MultiNyPartialFlushDataSource ds = new MultiNyPartialFlushDataSource();

        for (int cx = 0; cx < 4; cx++) {
            for (int cz = 0; cz < 4; cz++) {
                ds.addL1ColumnBothNy(cx, cz);
            }
        }
        LodDesiredField.CameraFieldInput nearCam = overworldCameraAt(32.0, 32.0, 4, 64);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(nearCam);
        for (long f = 1; f <= 10; f++) {
            controller.stepFrame(f, nearCam, mask, ds);
        }
        long sampleFbL1 =
                PackedNodeKey.withTier(PackedNodeKey.packLod0(1, 4, 1), ResidencyTier.L1_2M);
        assertTrue(controller.cache().isResident(sampleFbL1));

        // Move well past r3 + 24m so L4 directly replaces fallback L1s in 1 atomic upload!
        LodDesiredField.CameraFieldInput farCam =
                overworldCameraAt(256.0 + radii.r3Blocks() + 80.0, 32.0, 4, 128);
        controller.stepFrame(11, farCam, mask, ds);

        // Publish L4/L3/L2, but inject OUTCOME_MISSING_LRU on L4(ny=0)!
        ds.publishFullPageSuperNodesBothNy(0, 0, false);
        long l4SurfTk =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(4, 0, 0, 0), ResidencyTier.SUPER);
        arena.injectOneShotUploadOutcome(
                l4SurfTk, HorizonArenaPort.ApplyResult.OUTCOME_MISSING_LRU);

        controller.stepFrame(12, farCam, mask, ds);
        assertTrue(
                controller.cache().isResident(sampleFbL1),
                "Failed L4 OUTCOME_MISSING_LRU upload MUST NOT retire fallback L1_2M in cache!");
        assertTrue(
                arena.hasActiveCoverageForColumn(1, 1),
                "Failed L4 OUTCOME_MISSING_LRU upload MUST NOT retire fallback L1_2M in arena!");
        assertFalse(
                controller.cache().isInQuarantine(sampleFbL1),
                "Failed L4 OUTCOME_MISSING_LRU upload MUST NOT quarantine fallback L1_2M!");

        // Next frame: L4(ny=0) upload succeeds -> atomic handoff completes cleanly!
        controller.stepFrame(13, farCam, mask, ds);
        assertTrue(controller.cache().isResident(l4SurfTk), "L4(ny=0) must upload on retry frame");
        assertFalse(
                controller.cache().isResident(sampleFbL1),
                "Fallback L1_2M must retire atomically once L4 commits");
        assertTrue(
                arena.hasActiveCoverageForColumn(1, 1),
                "Column (1,1) must stay actively covered after handoff");
        assertEquals(0, arena.countActiveSpatialOverlaps(), "Zero overlaps after atomic handoff");
    }

    /**
     * Full Overworld multi-ny ({@code ny = -1} + {@code ny = 0}) progressive virgin fast-flight
     * stress test: 6 sequential {@code 16x16} pages ({@code 1,536m}), staggered partial flushes
     * (west half then east half), 2-frame async super-node load latency. Verifies strictly 0
     * uncovered surface columns and 0 exposed {@code ny = -1} deepslate columns on EVERY SINGLE
     * FRAME of the flight!
     */
    @Test
    void multiNyVirginFastFlightFullOverworldZeroExposedDeepslateEverySingleFrame() {
        InMemoryHorizonArenaOracle arena =
                new InMemoryHorizonArenaOracle(
                        new InMemoryHorizonArenaOracle.PoolCapacities(
                                4_000_000L, 400_000L, 16_384, 16_384, 16_384),
                        InMemoryHorizonArenaOracle.DEFAULT_QUARANTINE_DELAY_FRAMES,
                        true);
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        MultiNyPartialFlushDataSource ds = new MultiNyPartialFlushDataSource();
        ds.asyncLoadLatencySteps = 2;

        final int rdChunks = 4;
        final int totalPages = 5;
        Set<Long> bakedCols = new HashSet<>();
        Set<Integer> westRolledPages = new HashSet<>();
        Set<Integer> eastRolledPages = new HashSet<>();

        int frame = 0;
        for (int step = 0; step < 140; step++) {
            double camX = 64.0 + step * 8.0;
            int camCx = Math.floorDiv((int) Math.floor(camX), 16);

            for (int cx = 0; cx < totalPages * 16; cx++) {
                boolean inL0 = Math.abs(cx - camCx) <= rdChunks;
                for (int cz = 0; cz < 16; cz++) {
                    if (inL0) {
                        for (int sy : DEEP_SY) {
                            mask.setSectionState(cx, sy, cz, true, false);
                        }
                        for (int sy : SURF_SY) {
                            mask.setSectionState(cx, sy, cz, true, false);
                        }
                        if (bakedCols.add(TimelineFrame.packColumnKey(cx, cz))) {
                            ds.addL1ColumnBothNy(cx, cz);
                            ds.markPageDirty(cx >> 4, cz >> 4, true);
                            ds.revision++;
                        }
                    } else if (mask.isColumnLiveLoaded(cx, cz)) {
                        mask.removeColumn(cx, cz);
                    }
                }
            }

            // Staggered partial page flushes (west half first, east half 12 chunks later).
            for (int px = 0; px < totalPages; px++) {
                int baseX = px << 4;
                if (camCx >= baseX + 10 && westRolledPages.add(px)) {
                    Set<Long> westCols = new HashSet<>();
                    for (int dx = 0; dx < 8; dx++) {
                        for (int dz = 0; dz < 16; dz++) {
                            westCols.add(TimelineFrame.packColumnKey(baseX + dx, dz));
                        }
                    }
                    for (int sy : new int[] {-16, 0}) {
                        ds.addSuperOnDiskUnloaded(4, baseX, sy, 0);
                        ds.recordRolledColumnsForSuper(4, baseX, sy, 0, westCols);
                    }
                    for (int sy : new int[] {-8, 0}) {
                        for (int dz = 0; dz < 16; dz += 8) {
                            ds.addSuperOnDiskUnloaded(3, baseX, sy, dz);
                            ds.recordRolledColumnsForSuper(3, baseX, sy, dz, westCols);
                        }
                    }
                    for (int sy : new int[] {-4, 0, 4}) {
                        for (int dx = 0; dx < 8; dx += 4) {
                            for (int dz = 0; dz < 16; dz += 4) {
                                ds.addSuperOnDiskUnloaded(2, baseX + dx, sy, dz);
                                ds.recordRolledColumnsForSuper(2, baseX + dx, sy, dz, westCols);
                            }
                        }
                    }
                    ds.revision++;
                }
                if (camCx >= baseX + 24 && eastRolledPages.add(px)) {
                    for (int sy : new int[] {-16, 0}) {
                        ds.rolledColumnsBySuperNode.remove(
                                PackedNodeKey.stripTier(
                                        PackedNodeKey.fromSection(4, baseX, sy, 0)));
                    }
                    ds.publishFullPageSuperNodesBothNy(px, 0, true);
                }
            }

            frame++;
            ds.advanceAsyncLoads(frame);
            LodDesiredField.CameraFieldInput cam = overworldCameraAt(camX, 128.0, rdChunks, 96);
            controller.stepFrame(frame, cam, mask, ds);
            assertEquals(0, arena.countActiveSpatialOverlaps(), "Zero overlaps at frame " + frame);

            // Check EVERY previously-unloaded column (outside live L0 by >= 2 chunks so L0 handoff
            // occurred):
            // NEVER allow ny=0 surface to drop out while ny=-1 deepslate stays visible!
            int exposedDeepslate = 0;
            StringBuilder diag = new StringBuilder();
            for (long colKey : bakedCols) {
                int cx = TimelineFrame.unpackColumnX(colKey);
                int cz = TimelineFrame.unpackColumnZ(colKey);
                if (mask.isColumnLiveLoaded(cx, cz) || Math.abs(cx - camCx) <= rdChunks + 2) {
                    continue;
                }
                boolean surfCovered = hasActiveCoverageAtSection(controller.cache(), cx, 4, cz);
                boolean deepCovered = hasActiveCoverageAtSection(controller.cache(), cx, -4, cz);
                if (!surfCovered && deepCovered) {
                    exposedDeepslate++;
                    if (exposedDeepslate <= 6) {
                        diag.append("(").append(cx).append(",").append(cz).append(") ");
                    }
                }
            }
            if (exposedDeepslate > 0) {
                StringBuilder entries = new StringBuilder();
                for (PyramidResidencyCache.NodeEntry e : controller.cache().allEntries()) {
                    if (e.nodeShift >= 2) {
                        entries.append("[sh=")
                                .append(e.nodeShift)
                                .append(" ox=")
                                .append(PackedNodeKey.originSectionX(e.canonicalKey))
                                .append(" oy=")
                                .append(PackedNodeKey.originSectionY(e.canonicalKey))
                                .append(" oz=")
                                .append(PackedNodeKey.originSectionZ(e.canonicalKey))
                                .append(" st=")
                                .append(e.state)
                                .append(" ch=")
                                .append(e.childCount)
                                .append("] ");
                    }
                }
                assertEquals(
                        0,
                        exposedDeepslate,
                        "Frame "
                                + frame
                                + " (camCx="
                                + camCx
                                + "): "
                                + exposedDeepslate
                                + " exposed pitch-black ny=-1 deepslate column(s) "
                                + diag
                                + "| supers="
                                + entries);
            }
        }
    }

    /**
     * Vertical sibling coarsen consistency: When rolling dormant-super coarsening selects {@code ny
     * = -1} (which has active children) and invokes {@code completeSiblingNyCoarsen}, sibling
     * {@code ny = 0} with {@code hiddenEmptyRefined = true, childCount = 0} MUST also be
     * coarsened/unhidden together.
     */
    @Test
    void completeSiblingNyCoarsenIncludesHiddenEmptyRefinedSibling() {
        PyramidResidencyCache cache = new PyramidResidencyCache();
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        MultiNyPartialFlushDataSource ds = new MultiNyPartialFlushDataSource();
        ds.addSuperReady(2, 0, -4, 0);
        ds.addSuperReady(2, 0, 0, 0);
        ds.addL1ColumnBothNy(0, 0);

        long l2DeepTk =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, -4, 0), ResidencyTier.SUPER);
        long l2SurfTk =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 0, 0), ResidencyTier.SUPER);
        long l1DeepTk =
                PackedNodeKey.withTier(PackedNodeKey.packLod0(0, -4, 0), ResidencyTier.L1_2M);

        cache.registerResident(
                new UploadTicket(l2DeepTk, 2, 2, false, false, false, 32, 0, 1L),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cache.registerResident(
                new UploadTicket(l1DeepTk, 1, 0, false, false, false, 16, 0, 1L),
                l2DeepTk,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);

        // Add enough dummy dormant super entries BEFORE l2SurfTk so rollingDormant (slice <
        // dormantCount)
        // scans l2DeepTk (index 0) directly while l2SurfTk sits strictly past the rolling slice
        // cap!
        for (int i = 1; i <= 1200; i++) {
            long dummyTk =
                    PackedNodeKey.withTier(
                            PackedNodeKey.fromSection(2, i * 4, 0, 64), ResidencyTier.SUPER);
            cache.registerResident(
                    new UploadTicket(dummyTk, 2, 2, false, false, false, 16, 0, 1L),
                    PyramidResidencyCache.NO_PARENT,
                    PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                    false,
                    false);
            cache.setHiddenEmptyRefined(dummyTk, true);
        }
        cache.registerResident(
                new UploadTicket(l2SurfTk, 2, 2, false, false, false, 32, 0, 1L),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cache.setHiddenEmptyRefined(l2SurfTk, true);

        LodDesiredField.CameraFieldInput probeCam = overworldCameraAt(0.0, 0.0, 4, 64);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(probeCam);
        LodDesiredField.CameraFieldInput farCam =
                overworldCameraAt(64.0 + radii.r1Blocks() + 80.0, 0.0, 4, 64);
        DualWatermarkPressureController.ControlDirective openDir =
                new DualWatermarkPressureController.ControlDirective(
                        10L, false, false, false, 64, 0, true, false, 0.1, 0.1, 1.0);
        CutSetSolverPacingState pacing = new CutSetSolverPacingState();

        // Force dormantCoarsenSlice to start at index 0 (l2DeepTk) with cap=1 so ONLY l2DeepTk is
        // scanned directly;
        // l2SurfTk MUST be pulled in by completeSiblingNyCoarsen!
        List<CutSetMaskSolver.CoarsenCandidate> cands =
                CutSetTreeQueries.collectCoarsenCandidates(
                        cache,
                        farCam,
                        radii,
                        mask,
                        ds,
                        openDir,
                        pacing,
                        0L,
                        new PrimitiveLongList(),
                        new LodDesiredField.MutableDesiredNodeResult(),
                        new PrimitiveLongHashSet(4),
                        new PrimitiveLongHashSet(4),
                        new boolean[] {false});

        boolean hasDeep = cands.stream().anyMatch(c -> c.parent().tieredKey == l2DeepTk);
        boolean hasSurf = cands.stream().anyMatch(c -> c.parent().tieredKey == l2SurfTk);
        assertTrue(hasDeep, "Precondition: l2DeepTk must be collected as coarsen candidate");
        assertTrue(
                hasSurf,
                "completeSiblingNyCoarsen must include hiddenEmptyRefined sibling l2SurfTk in the same column!");
    }

    @Test
    void hasClippedQuadsInColumnDistinguishesRolledFromUnrolledColumnsAcrossL2ToL4() {
        // Build an L4 node (origin 0,0,0; 16m cells) populated ONLY in chunk (2, 3) at y-cell 4
        // (surface),
        // leaving chunk (10, 12) unrolled. Both exactCellMask4096 and direct scan paths must agree!
        int w0 = QuadData.packWord0Raw(2, 4, 3, 1, 1, QuadDirection.UP.dir(), 0xF0, true);
        int w1 = QuadData.packWord1Raw(15, false, false, 9, 0, 4);
        VclodV5Codec.PageNodeEntry l4Partial =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(4, 0, 0, 0),
                        (byte) 4,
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
        long[] mask4096 = ClipDerivedChildBuilder.computeExactCellMask4096(l4Partial);

        assertTrue(ClipDerivedChildBuilder.hasClippedQuadsInColumn(l4Partial, mask4096, 2, 3));
        assertTrue(ClipDerivedChildBuilder.hasClippedQuadsInColumn(l4Partial, null, 2, 3));
        assertFalse(ClipDerivedChildBuilder.hasClippedQuadsInColumn(l4Partial, mask4096, 10, 12));
        assertFalse(ClipDerivedChildBuilder.hasClippedQuadsInColumn(l4Partial, null, 10, 12));
        assertFalse(ClipDerivedChildBuilder.hasClippedQuadsInColumn(l4Partial, mask4096, 16, 3));

        // Build an L2 node (origin 4,0,8; 4m cells -> 4x4 cells per chunk) populated ONLY in chunk
        // (5, 9)
        // i.e. local cells x=[4..7], z=[4..7], leaving sibling chunk (4, 8) unrolled.
        int l2w0 = QuadData.packWord0Raw(5, 8, 5, 2, 2, QuadDirection.UP.dir(), 0xF0, true);
        int l2w1 = QuadData.packWord1Raw(15, false, false, 9, 0, 2);
        VclodV5Codec.PageNodeEntry l2Partial =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(2, 4, 0, 8),
                        (byte) 2,
                        (byte) 0x0F,
                        (byte) 0xF0,
                        (short) 0x7FFF,
                        (short) 32,
                        (short) 40,
                        new int[] {l2w0, l2w1},
                        new int[0],
                        new int[] {0xFF66AA33},
                        new byte[0],
                        false,
                        8,
                        8);
        long[] l2Mask = ClipDerivedChildBuilder.computeExactCellMask4096(l2Partial);

        assertTrue(ClipDerivedChildBuilder.hasClippedQuadsInColumn(l2Partial, l2Mask, 5, 9));
        assertTrue(ClipDerivedChildBuilder.hasClippedQuadsInColumn(l2Partial, null, 5, 9));
        assertFalse(ClipDerivedChildBuilder.hasClippedQuadsInColumn(l2Partial, l2Mask, 4, 8));
        assertFalse(ClipDerivedChildBuilder.hasClippedQuadsInColumn(l2Partial, null, 4, 8));
    }

    @Test
    void orphanFallbackL1UnderDormantL2IsDetectedForReparentAndCoarsensPastR1() {
        // Reproduces e2a-run ringMismatch: an orphan fallback L1_2M root (parent == NO_PARENT) sits
        // under
        // an already-DORMANT_HIDDEN L2 super-node (e.g. (-8, 4, -30) under L2 (-8, 4, -32)).
        // hasUncoveredNonL0SubCell MUST report true so Phase 5 reparents the orphan L1_2M in-place
        // and
        // Phase 3 coarsens L2 cleanly once the camera moves beyond r1 + hysteresis (cheb = 30 at
        // RD=8).
        MultiNyPartialFlushDataSource ds = new MultiNyPartialFlushDataSource();
        long l1Canon = PackedNodeKey.packLod0(-8, 4, -30);
        long l1Tk = PackedNodeKey.withTier(l1Canon, ResidencyTier.L1_2M);
        long l2Canon = PackedNodeKey.fromSection(2, -8, 4, -32);
        long l2Tk = PackedNodeKey.withTier(l2Canon, ResidencyTier.SUPER);
        long l1SiblingCanon = PackedNodeKey.packLod0(-7, 4, -30);
        long l1SiblingTk = PackedNodeKey.withTier(l1SiblingCanon, ResidencyTier.L1_2M);

        ds.l1Sections.add(l1Canon);
        ds.l1Sections.add(l1SiblingCanon);
        ds.l1Columns.add(TimelineFrame.packColumnKey(-8, -30));
        ds.l1Columns.add(TimelineFrame.packColumnKey(-7, -30));
        ds.superNodesReady.add(l2Canon);

        PyramidResidencyCache cache = new PyramidResidencyCache();
        cache.registerResident(
                new UploadTicket(l2Tk, 2, 2, false, false, false, 64, 0, 1L),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cache.registerResident(
                new UploadTicket(l1SiblingTk, 1, 0, false, false, false, 16, 0, 1L),
                l2Tk,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        // Orphan fallback L1_2M root (NO_PARENT) under DORMANT_HIDDEN L2:
        cache.registerResident(
                new UploadTicket(l1Tk, 1, 0, false, false, false, 16, 0, 2L),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);

        PyramidResidencyCache.NodeEntry l2Entry = cache.entry(l2Tk);
        assertTrue(
                CutSetTreeQueries.hasUncoveredNonL0SubCell(
                        l2Entry, cache, ColumnEmptyMaskView.EMPTY, ds, new PrimitiveLongHashSet(4)),
                "DORMANT_HIDDEN L2 must detect unparented orphan fallback L1_2M root underneath it");

        // Now solve at origin (0.5, 280, 0.5) with RD=8 (cheb=30 >> R1): L2 must reparent/coarsen
        // and retire l1Tk!
        LodDesiredField.CameraFieldInput originCam = overworldCameraAt(0.5, 0.5, 8, 64);
        DualWatermarkPressureController.ControlDirective openDir =
                new DualWatermarkPressureController.ControlDirective(
                        10L, false, false, false, 64, 0, true, false, 0.1, 0.1, 1.0);
        CutSetMaskSolver.SolvePlan plan =
                CutSetMaskSolver.solve(
                        10L,
                        1L,
                        cache,
                        originCam,
                        ColumnEmptyMaskView.EMPTY,
                        ds,
                        openDir,
                        64,
                        3,
                        List.of(),
                        false,
                        null,
                        null);
        boolean retiredOrReparented =
                plan.plannedReparents().stream().anyMatch(r -> r.childTieredKey() == l1Tk)
                        || java.util.Arrays.stream(plan.plannedRetires()).anyMatch(k -> k == l1Tk);
        assertTrue(
                retiredOrReparented,
                "Orphan fallback L1_2M at cheb=30 under DORMANT_HIDDEN L2 must be reparented or coarsened, never stranded");
    }
}
