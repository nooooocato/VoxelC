package dev.voxelc.lod.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Deterministic L0 regression suite reproducing the long backward-flight L1->L2 discontinuity bug:
 *
 * <ol>
 *   <li>Fallback {@code L1_2M} eviction past {@code r1 + 24 m} based solely on partial {@code L4}
 *       existence (or when {@code L4/L3} is already {@code DORMANT_HIDDEN}) leaving permanent
 *       {@code 4x4} {@code L2} / {@code 8x8} {@code L3} holes;
 *   <li>{@code deferredL0UrgentKeys} losing {@code dataRevisionChanged}-triggered dormant parent
 *       backfills after a 1-frame async super-node load deferral;
 *   <li>Multi-page progressive partial-page baking + backward flight over 5 sequential {@code
 *       16x16} pages with delayed east-half rollups and 2-frame async super-node load latency;
 *   <li>{@code PyramidResidencyCache.auditInvariants} blind spot skipping missing children when
 *       {@code !mayHitL0 && !hadL0SkippedChild}, plus {@code hiddenEmptyRefined} recovery at L2
 *       distance.
 * </ol>
 */
final class PartialPageRollupAndBackwardFlightContinuityTest {

    private static final int SY = 4;

    private static final class ProgressivePyramidDataSource implements PyramidDataSource {
        final Set<Long> l1Sections = new HashSet<>();
        final Set<Long> l1Columns = new HashSet<>();
        final Set<Long> superNodesReady = new HashSet<>();
        final Set<Long> superNodesOnDiskNotLoaded = new HashSet<>();
        final Map<Long, Integer> asyncLoadReadyAtStep = new HashMap<>();
        long revision = 1L;
        int currentStep;
        int asyncLoadLatencySteps = 0;

        private final VclodV5Codec.PageNodeEntry template;

        ProgressivePyramidDataSource() {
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

        void addL1(int sx, int sz) {
            l1Sections.add(PackedNodeKey.stripTier(PackedNodeKey.packLod0(sx, SY, sz)));
            l1Columns.add(TimelineFrame.packColumnKey(sx, sz));
        }

        void addSuperReady(int shift, int sx, int sz) {
            long ck = PackedNodeKey.stripTier(PackedNodeKey.fromSection(shift, sx, SY, sz));
            superNodesOnDiskNotLoaded.remove(ck);
            asyncLoadReadyAtStep.remove(ck);
            superNodesReady.add(ck);
        }

        void addSuperOnDiskUnloaded(int shift, int sx, int sz) {
            long ck = PackedNodeKey.stripTier(PackedNodeKey.fromSection(shift, sx, SY, sz));
            if (!superNodesReady.contains(ck)) {
                superNodesOnDiskNotLoaded.add(ck);
            }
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
                    // Mirrors VclodPyramidPageDecoder.loadSuperNodePage: async load completion does
                    // NOT bump dataRevision!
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
            int sy0 = PackedNodeKey.originSectionY(ck);
            int sy1 = sy0 + PackedNodeKey.extentSections(ck);
            if (SY < sy0 || SY >= sy1) {
                return false;
            }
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
            return SY >= minSyInclusive && SY < maxSyExclusive && hasAnyLod1InColumn(sx, sz);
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
            return 32;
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

    private static LodDesiredField.CameraFieldInput cameraAt(
            double camX, double camZ, int vanillaRdChunks, int horizonChunks) {
        return new LodDesiredField.CameraFieldInput(
                camX,
                76.0,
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
                SY,
                SY,
                false);
    }

    @Test
    void fallbackL1PastR1IsNeverEvictedWithoutCoveringL2AndBackfillsDormantL3Atomically() {
        InMemoryHorizonArenaOracle arena = new InMemoryHorizonArenaOracle();
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        ProgressivePyramidDataSource ds = new ProgressivePyramidDataSource();

        // Seed page (0,0) [0..15, 0..15]: L4, L3(0,0), and 3 of 4 L2 tiles under L3(0,0) are rolled
        // up.
        // The 4th L2 tile (4..7, 4..7) has ONLY native L1 in RAM (not rolled up to L2 yet).
        for (int sx = 0; sx < 8; sx++) {
            for (int sz = 0; sz < 8; sz++) {
                ds.addL1(sx, sz);
            }
        }
        ds.addSuperReady(4, 0, 0);
        ds.addSuperReady(3, 0, 0);
        ds.addSuperReady(2, 0, 0);
        ds.addSuperReady(2, 0, 4);
        ds.addSuperReady(2, 4, 0);
        // Deliberately omit L2(4, 4)!

        // Step 1-5: Camera close enough to refine L4 -> L3 -> 3 L2s and admit fallback L1_2M in
        // (4..7, 4..7).
        LodDesiredField.CameraFieldInput nearCam = cameraAt(160.0, 64.0, 4, 48);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(nearCam);
        for (long f = 1; f <= 6; f++) {
            controller.stepFrame(f, nearCam, mask, ds);
        }
        assertTrue(
                arena.hasActiveCoverageForColumn(5, 5),
                "Unrolled L2 tile (4..7, 4..7) must be covered by fallback L1_2M near r1");

        // Step 7-12: Fly backward past r1 + 24m (fallbackMaxDist) while L2(4, 4) is STILL unrolled!
        // L4(0,0) exists on disk, so buggy evictOutOfHorizonRoots nuked fallback L1_2M here!
        double pastFallbackX = 128.0 + radii.r1Blocks() + 80.0;
        LodDesiredField.CameraFieldInput farCam = cameraAt(pastFallbackX, 64.0, 4, 64);
        for (long f = 7; f <= 12; f++) {
            controller.stepFrame(f, farCam, mask, ds);
            assertTrue(
                    arena.hasActiveCoverageForColumn(5, 5),
                    "Fallback L1_2M past r1+24m must NEVER be evicted while covering L2(4,4) is absent (frame="
                            + f
                            + ")");
            assertEquals(0, arena.countActiveSpatialOverlaps(), "Zero overlaps at frame " + f);
        }

        // Step 13-18: Now L2(4, 4) finishes rolling up on disk!
        ds.addSuperReady(2, 4, 4);
        ds.revision++;
        for (long f = 13; f <= 18; f++) {
            controller.stepFrame(f, farCam, mask, ds);
            assertTrue(
                    arena.hasActiveCoverageForColumn(5, 5),
                    "Column (5,5) must stay continuously covered during L1->L2 backfill handoff (frame="
                            + f
                            + ")");
            assertEquals(
                    0,
                    arena.countActiveSpatialOverlaps(),
                    "Zero overlaps during handoff at frame " + f);
        }
        long l2MissingTk =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 4, SY, 4), ResidencyTier.SUPER);
        long l3Tk =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(3, 0, SY, 0), ResidencyTier.SUPER);
        boolean coveredByL2OrCoarsenedL3 =
                controller.cache().isResident(l2MissingTk)
                        || (controller.cache().entry(l3Tk) != null
                                && controller.cache().entry(l3Tk).state
                                        == PyramidResidencyCache.NodeResidencyState.ACTIVE);
        assertTrue(
                coveredByL2OrCoarsenedL3,
                "Once L2(4,4) rolls up, dormant L3(0,0) must either backfill L2(4,4) or coarsen cleanly");
        assertEquals(
                0,
                controller.cache().auditInvariants(mask, ds).holeCount(),
                "Audit must report strictly 0 holes after L2(4,4) rollup");
    }

    @Test
    void deferredDormantSuperBackfillNeverDropsAfterAsyncLoadCompletesOnSubsequentFrame() {
        InMemoryHorizonArenaOracle arena = new InMemoryHorizonArenaOracle();
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        ProgressivePyramidDataSource ds = new ProgressivePyramidDataSource();
        ds.asyncLoadLatencySteps = 2;

        // L4(0,0) & L3(0,0) are split into 3 L2 children; L3(0,0) touches L0 at (0,0) so it stays
        // PARTIAL
        // (cannot fall back to coarsening L3 when L2(4,4) is async-loading!).
        for (int sx = 0; sx < 8; sx++) {
            for (int sz = 0; sz < 8; sz++) {
                ds.addL1(sx, sz);
            }
        }
        ds.addSuperReady(4, 0, 0);
        ds.addSuperReady(3, 0, 0);
        ds.addSuperReady(2, 0, 0);
        ds.addSuperReady(2, 0, 4);
        ds.addSuperReady(2, 4, 0);

        // Refine L3(0,0) BEFORE L0 enters (0,0) so L3.hadL0SkippedChild is strictly false!
        LodDesiredField.CameraFieldInput cam = cameraAt(280.0, 64.0, 4, 48);
        for (int f = 1; f <= 5; f++) {
            ds.advanceAsyncLoads(f);
            controller.stepFrame(f, cam, mask, ds);
        }
        long l3Tk =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(3, 0, SY, 0), ResidencyTier.SUPER);
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                controller.cache().entry(l3Tk).state);
        assertFalse(
                controller.cache().entry(l3Tk).hadL0SkippedChild,
                "Precondition: L3(0,0) was refined without L0 overlap so hadL0SkippedChild must be false");

        // Now L0 enters (0,0), making L3(0,0) PARTIAL so fillMissingSubCells cannot fall back to
        // coarsening L3!
        mask.setSectionState(0, SY, 0, true, false);
        ds.advanceAsyncLoads(6);
        controller.stepFrame(6, cam, mask, ds);

        // Rollup publishes L2(4,4) on disk (not yet decoded into RAM -> 2-frame async load
        // latency).
        ds.addSuperOnDiskUnloaded(2, 4, 4);
        ds.revision++;

        // Step 7: dataRevisionChanged=true discovers L3(0,0) missing L2(4,4), triggers async load,
        // defers!
        // Step 8: still loading, dataRevisionChanged=false!
        // Step 9: async load completes WITHOUT bumping dataRevision (exact VclodPyramidPageDecoder
        // behavior)!
        // Step 10-12: dormant L3(0,0) MUST still be retried and upload L2(4,4)!
        for (int f = 7; f <= 14; f++) {
            ds.advanceAsyncLoads(f);
            controller.stepFrame(f, cam, mask, ds);
        }

        long l2Key =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 4, SY, 4), ResidencyTier.SUPER);
        assertTrue(
                controller.cache().isResident(l2Key),
                "Deferred dormant L3(0,0) must NOT drop L2(4,4) backfill after async load finishes with unchanged dataRevision");
        assertTrue(
                arena.hasActiveCoverageForColumn(5, 5),
                "Column (5,5) must be actively covered once L2(4,4) finishes async loading");
        assertEquals(0, controller.cache().auditInvariants(mask, ds).holeCount());
    }

    @Test
    void longBackwardFlightOverProgressivePartialPagesMaintainsZeroL1L2BandGaps() {
        InMemoryHorizonArenaOracle arena = new InMemoryHorizonArenaOracle();
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        ProgressivePyramidDataSource ds = new ProgressivePyramidDataSource();
        ds.asyncLoadLatencySteps = 2;

        final int rdChunks = 4;
        final int totalPages = 5; // cx = 0..79 (1,280 m), cz = 0..15 (256 m)
        final int minCz = 0;
        final int maxCz = 15;
        Set<Long> bakedCols = new HashSet<>();
        Set<Integer> westRolledPages = new HashSet<>();
        Set<Integer> eastRolledPages = new HashSet<>();

        int frame = 0;
        // Fly continuously in +X from cx=4 to cx=76 (80+ chunks = 1,200+ meters) so trailing pages
        // cross r1 & r2!
        for (int step = 0; step < 160; step++) {
            double camX = 64.0 + step * 7.5; // ~0.5 chunks/frame
            int camCx = Math.floorDiv((int) Math.floor(camX), 16);

            // Update live L0 mask to [camCx - rd .. camCx + rd] x [0..15]
            for (int cx = 0; cx < totalPages * 16; cx++) {
                boolean inL0 = Math.abs(cx - camCx) <= rdChunks;
                for (int cz = minCz; cz <= maxCz; cz++) {
                    if (inL0) {
                        mask.setSectionState(cx, SY, cz, true, false);
                        if (bakedCols.add(TimelineFrame.packColumnKey(cx, cz))) {
                            ds.addL1(cx, cz);
                            ds.revision++;
                        }
                    } else if (mask.isColumnLiveLoaded(cx, cz)) {
                        mask.removeColumn(cx, cz);
                    }
                }
            }

            // Simulate progressive partial-page rollup:
            //   - West half (cx % 16 in 0..7) rolls up as soon as camCx passes pageX*16 + 10
            //   - East half (cx % 16 in 8..15) rolls up delayed when camCx passes pageX*16 + 22
            for (int px = 0; px < totalPages; px++) {
                int baseX = px << 4;
                if (camCx >= baseX + 10 && westRolledPages.add(px)) {
                    ds.addSuperOnDiskUnloaded(4, baseX, 0);
                    ds.addSuperOnDiskUnloaded(3, baseX, 0);
                    ds.addSuperOnDiskUnloaded(3, baseX, 8);
                    for (int dx = 0; dx < 8; dx += 4) {
                        for (int dz = 0; dz < 16; dz += 4) {
                            ds.addSuperOnDiskUnloaded(2, baseX + dx, dz);
                        }
                    }
                    ds.revision++;
                }
                if (camCx >= baseX + 22 && eastRolledPages.add(px)) {
                    ds.addSuperOnDiskUnloaded(3, baseX + 8, 0);
                    ds.addSuperOnDiskUnloaded(3, baseX + 8, 8);
                    for (int dx = 8; dx < 16; dx += 4) {
                        for (int dz = 0; dz < 16; dz += 4) {
                            ds.addSuperOnDiskUnloaded(2, baseX + dx, dz);
                        }
                    }
                    ds.revision++;
                }
            }

            frame++;
            ds.advanceAsyncLoads(frame);
            LodDesiredField.CameraFieldInput cam = cameraAt(camX, 128.0, rdChunks, 96);
            controller.stepFrame(frame, cam, mask, ds);
            assertEquals(
                    0,
                    arena.countActiveSpatialOverlaps(),
                    "Zero overlaps during backward flight frame " + frame);
        }

        // Let final async loads / N+3 quarantine settle at end of flight
        LodDesiredField.CameraFieldInput finalCam = cameraAt(64.0 + 159 * 7.5, 128.0, rdChunks, 96);
        for (int settle = 0; settle < 25; settle++) {
            frame++;
            ds.advanceAsyncLoads(frame);
            controller.stepFrame(frame, finalCam, mask, ds);
        }

        // Verify EVERY SINGLE baked column outside L0 across all 5 pages (0..79 x 0..15) is
        // actively covered!
        int missingCols = 0;
        StringBuilder sampleMissing = new StringBuilder();
        for (long colKey : bakedCols) {
            int cx = TimelineFrame.unpackColumnX(colKey);
            int cz = TimelineFrame.unpackColumnZ(colKey);
            if (mask.isColumnLiveLoaded(cx, cz)) {
                continue;
            }
            if (!arena.hasActiveCoverageForColumn(cx, cz)) {
                missingCols++;
                if (missingCols <= 10) {
                    sampleMissing.append("(").append(cx).append(",").append(cz).append(") ");
                }
            }
        }
        assertEquals(
                0,
                missingCols,
                "Long backward flight over progressive partial pages left "
                        + missingCols
                        + " uncovered baked column(s): "
                        + sampleMissing);
        PyramidResidencyCache.InvariantAudit audit = controller.cache().auditInvariants(mask, ds);
        assertEquals(
                0,
                audit.holeCount(),
                "Cache invariant audit must report 0 holes after long backward flight");
        assertEquals(0, audit.overlapCount(), "Cache invariant audit must report 0 overlaps");
    }

    @Test
    void auditDetectsMissingDormantChildWithoutL0FlagAndHiddenEmptyRefinedL2UnhidesAtL2Distance() {
        PyramidResidencyCache cache = new PyramidResidencyCache();
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        ProgressivePyramidDataSource ds = new ProgressivePyramidDataSource();

        // 1. Construct a DORMANT_HIDDEN L3(0,0) with hadL0SkippedChild=false missing L2(4,4) that
        // exists in ds!
        ds.addSuperReady(3, 0, 0);
        ds.addSuperReady(2, 0, 0);
        ds.addSuperReady(2, 0, 4);
        ds.addSuperReady(2, 4, 0);
        ds.addSuperReady(2, 4, 4);
        long l3Tk =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(3, 0, SY, 0), ResidencyTier.SUPER);
        cache.registerResident(
                new UploadTicket(l3Tk, 3, 3, false, false, false, 32, 0, 1L),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        for (int[] xz : new int[][] {{0, 0}, {0, 4}, {4, 0}}) {
            long l2Tk =
                    PackedNodeKey.withTier(
                            PackedNodeKey.fromSection(2, xz[0], SY, xz[1]), ResidencyTier.SUPER);
            cache.registerResident(
                    new UploadTicket(l2Tk, 2, 2, false, false, false, 32, 0, 1L),
                    l3Tk,
                    PyramidResidencyCache.NodeResidencyState.ACTIVE,
                    false,
                    false);
        }
        PyramidResidencyCache.InvariantAudit brokenAudit = cache.auditInvariants(mask, ds);
        assertTrue(
                brokenAudit.holeCount() > 0,
                "auditInvariants must detect missing non-empty child L2(4,4) even when !mayHitL0 && !hadL0SkippedChild");

        // 2. A hiddenEmptyRefined L2 node (childCount==0) must unhide back to ACTIVE when camera
        // moves past r1+24m.
        InMemoryHorizonArenaOracle arena = new InMemoryHorizonArenaOracle();
        NestedMonotoneResidencyController ctrl = new NestedMonotoneResidencyController(arena);
        long l4Tk =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(4, 0, SY, 0), ResidencyTier.SUPER);
        long l2Tk =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, SY, 0), ResidencyTier.SUPER);
        ds.addSuperReady(4, 0, 0);
        ctrl.cache()
                .registerResident(
                        new UploadTicket(l4Tk, 4, 4, false, false, false, 32, 0, 1L),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                        false,
                        false);
        ctrl.cache()
                .registerResident(
                        new UploadTicket(l3Tk, 3, 3, false, false, false, 32, 0, 1L),
                        l4Tk,
                        PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                        false,
                        false);
        ctrl.cache()
                .registerResident(
                        new UploadTicket(l2Tk, 2, 2, false, false, false, 32, 0, 1L),
                        l3Tk,
                        PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                        false,
                        false);
        ctrl.cache().setHiddenEmptyRefined(l2Tk, true);
        arena.applyDelta(
                new CutSetDelta(
                        1L,
                        0L,
                        java.util.List.of(
                                new UploadTicket(l4Tk, 4, 4, false, false, false, 32, 0, 1L),
                                new UploadTicket(l3Tk, 3, 3, false, false, false, 32, 0, 1L),
                                new UploadTicket(l2Tk, 2, 2, false, false, false, 32, 0, 1L)),
                        new long[] {l4Tk, l3Tk, l2Tk},
                        new long[0],
                        new long[0]));

        // Move camera well into L2 band (past r1 + 24m, inside r2) so L2(0,0) is distance-eligible
        // to coarsen/unhide.
        LodDesiredField.CameraFieldInput probeCam = cameraAt(0.0, 0.0, 4, 64);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(probeCam);
        LodDesiredField.CameraFieldInput l2BandCam =
                cameraAt(64.0 + radii.r1Blocks() + 80.0, 32.0, 4, 64);
        for (long f = 2; f <= 6; f++) {
            ctrl.stepFrame(f, l2BandCam, mask, ds);
        }
        assertFalse(
                ctrl.cache().entry(l2Tk) != null
                        && ctrl.cache().entry(l2Tk).state
                                == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN
                        && ctrl.cache().entry(l2Tk).hiddenEmptyRefined,
                "hiddenEmptyRefined L2 must unhide back to ACTIVE (or coarsen into L3) once camera leaves r1 band");
        assertTrue(
                arena.hasActiveCoverageForColumn(1, 1),
                "Column (1,1) must be actively covered at L2 distance");
    }

    /**
     * Live-GPU JFR regression: when {@code scanGrid} + root admission exhausts the warm {@code 220
     * us} {@code solveDeadlineNanos} while {@code DORMANT_HIDDEN} {@code L4} roots inside {@code
     * r1} populate {@code missingFallbackRoots}, {@code admitDeferredFallbackLod1Roots} previously
     * saw {@code remNs <= 0} and called {@code finishRootAdmissionPass(false)}, wiping {@code
     * hasCleanScan=false}. On every subsequent frame {@code scanGrid} re-ran, burned the warm
     * deadline again, deferred all refinements, and livelocked forever ({@code L4} stuck unrefined
     * at {@code cheb=30}, {@code hasPendingWork()==true}).
     */
    @Test
    void warmSolveBudgetExhaustionAfterRootScanNeverLivelocksRefinementOrQuiescence() {
        InMemoryHorizonArenaOracle arena = new InMemoryHorizonArenaOracle();
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        ProgressivePyramidDataSource ds = new ProgressivePyramidDataSource();

        // Populate two adjacent 16x16 pages plus an unrolled frontier page (-1, 0) inside r1 so
        // missingFallbackRoots is genuinely non-empty during the full scanGrid under exhausted
        // budget.
        for (int sx = -16; sx < 32; sx++) {
            for (int sz = 0; sz < 16; sz++) {
                ds.addL1(sx, sz);
            }
        }
        for (int px = 0; px <= 1; px++) {
            int bx = px << 4;
            ds.addSuperReady(4, bx, 0);
            for (int dx3 = 0; dx3 < 16; dx3 += 8) {
                for (int dz3 = 0; dz3 < 16; dz3 += 8) {
                    ds.addSuperReady(3, bx + dx3, dz3);
                }
            }
            for (int dx2 = 0; dx2 < 16; dx2 += 4) {
                for (int dz2 = 0; dz2 < 16; dz2 += 4) {
                    ds.addSuperReady(2, bx + dx2, dz2);
                }
            }
        }
        mask.setSectionState(4, SY, 8, true, false);
        LodDesiredField.CameraFieldInput cam = cameraAt(64.0, 128.0, 4, 48);

        // Bootstrap page (0,0) so it becomes a resident DORMANT_HIDDEN L4 root inside r1.
        for (long f = 1; f <= 4; f++) {
            controller.stepFrame(f, cam, mask, ds);
        }
        long page0L4Tk =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(4, 0, SY, 0), ResidencyTier.SUPER);
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                controller.cache().entry(page0L4Tk).state,
                "Precondition: page (0,0) L4 root must be DORMANT_HIDDEN inside r1");

        // Add neighbor page (2, 0) [cx=32..47] inside r2 whose L4->L3->L2 must refine.
        ds.addSuperReady(4, 32, 0);
        for (int dx3 = 0; dx3 < 16; dx3 += 8) {
            for (int dz3 = 0; dz3 < 16; dz3 += 8) {
                ds.addSuperReady(3, 32 + dx3, dz3);
            }
        }
        for (int dx2 = 0; dx2 < 16; dx2 += 4) {
            for (int dz2 = 0; dz2 < 16; dz2 += 4) {
                ds.addSuperReady(2, 32 + dx2, dz2);
            }
        }
        ds.revision++;

        // Admit L4(32,0) under generous budget, then force a full root rescan with 1 ns warm
        // deadline.
        controller.stepFrame(5, cam, mask, ds);
        controller.rootScanner().invalidate();
        long fullScansBefore = controller.rootScanner().fullScans();

        controller.setFrameSolveBudgetNanos(1L, false);
        controller.stepFrame(6, cam, mask, ds);
        long fullScansAfterFrame6 = controller.rootScanner().fullScans();
        assertEquals(
                fullScansBefore + 1L,
                fullScansAfterFrame6,
                "Frame 6 must run exactly one full scan");

        // Even while warm deadline remains tight (1 ns) on Frame 7, Frame 6 MUST have committed
        // hasCleanScan=true
        // because root admission finished cleanly (!rootPending); Frame 7 must NOT re-run full
        // scanGrid!
        controller.stepFrame(7, cam, mask, ds);
        assertEquals(
                fullScansAfterFrame6,
                controller.rootScanner().fullScans(),
                "Exhausting warm budget before deferred fallback must NOT wipe hasCleanScan and livelock scanGrid");

        // Restore realistic warm budget (10 ms) and confirm L4(32,0) refines and settles to
        // hasPendingWork()==false (256 fallback cols at 80 us/frame cold-JIT floor needs >=16
        // frames).
        controller.setFrameSolveBudgetNanos(10_000_000L, false);
        NestedMonotoneResidencyController.StepResult last = null;
        for (long f = 8; f <= 200; f++) {
            last = controller.stepFrame(f, cam, mask, ds);
            if (!last.hasPendingWork()) {
                break;
            }
        }
        long page2L4Tk =
                PackedNodeKey.withTier(
                        PackedNodeKey.fromSection(4, 32, SY, 0), ResidencyTier.SUPER);
        assertNotNull(controller.cache().entry(page2L4Tk));
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                controller.cache().entry(page2L4Tk).state,
                "Page (2,0) L4 inside r2 must refine to DORMANT_HIDDEN once scanGrid stops livelocking");
        assertNotNull(last);
        assertFalse(
                last.hasPendingWork(),
                "Controller must settle cleanly to hasPendingWork()==false after deferred fallback completes");
    }
}
