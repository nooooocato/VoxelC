package dev.voxelc.lod.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.harness.InMemoryHorizonArenaOracle;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.ResidencyTier;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("fast")
final class WorldJoinSkeletonPreloadFixTest {

    @Test
    void skeletonFirstAdmissionNeverStarvesOuterL4RootsBehindPartialL0Straddler() {
        // Player spawns at page (0,0) which straddles live L0 chunks (PARTIAL coverage -> recursive
        // split costs ~30+ slots),
        // surrounded by 7 non-L0 baked L4 pages (cov == NONE, costing 1 slot each).
        // Under a tight maxNewAdmissionsPerFrame = 12 budget, skeleton-first admission MUST land
        // all 7 outer L4
        // skeleton roots on Frame 1 instead of letting the single PARTIAL straddler consume
        // remaining -> 0 and starve them!
        int w0 = QuadData.packWord0Raw(0, 0, 0, 16, 16, QuadDirection.UP.dir(), 0xF0, true);
        int w1 = QuadData.packWord1Raw(15, false, false, 9, 0, 2);
        Map<Long, VclodV5Codec.PageNodeEntry> entries = new HashMap<>();
        int[][] pageCoords = {{0, 0}, {1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {-1, 1}, {1, -1}};
        for (int[] p : pageCoords) {
            long l4Key = PackedNodeKey.pack(4, p[0], p[1], 0);
            entries.put(
                    l4Key,
                    new VclodV5Codec.PageNodeEntry(
                            l4Key,
                            (byte) 4,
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
                            8));
        }
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNodeData(long key, ResidencyTier tier) {
                        return entries.containsKey(PackedNodeKey.stripTier(key));
                    }

                    @Override
                    public int deltaXzU8(long key) {
                        return 8;
                    }

                    @Override
                    public int deltaYU8(long key) {
                        return 8;
                    }

                    @Override
                    public int estimatedVoxelQuads(long key, ResidencyTier tier) {
                        return 1;
                    }

                    @Override
                    public int estimatedGeneralQuads(long key, ResidencyTier tier) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long key) {
                        long stripped = PackedNodeKey.stripTier(key);
                        VclodV5Codec.PageNodeEntry exact = entries.get(stripped);
                        if (exact != null) {
                            return exact;
                        }
                        long l4 =
                                PackedNodeKey.fromSection(
                                        4,
                                        PackedNodeKey.originSectionX(stripped),
                                        PackedNodeKey.originSectionY(stripped),
                                        PackedNodeKey.originSectionZ(stripped));
                        return entries.get(l4);
                    }

                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long key) {
                        long stripped = PackedNodeKey.stripTier(key);
                        long l4 =
                                PackedNodeKey.fromSection(
                                        4,
                                        PackedNodeKey.originSectionX(stripped),
                                        PackedNodeKey.originSectionY(stripped),
                                        PackedNodeKey.originSectionZ(stripped));
                        VclodV5Codec.PageNodeEntry entry = entries.get(l4);
                        if (entry == null) {
                            return false;
                        }
                        if (PackedNodeKey.nodeShift(stripped) == 4) {
                            return true;
                        }
                        return ClipDerivedChildBuilder.hasClippedQuadsInChildBounds(
                                entry,
                                ClipDerivedChildBuilder.computeSubCellMask64(entry),
                                ClipDerivedChildBuilder.computeExactCellMask4096(entry),
                                stripped);
                    }

                    @Override
                    public long dataRevision() {
                        return 1L;
                    }
                };

        InMemoryHorizonArenaOracle arena = new InMemoryHorizonArenaOracle();
        DualWatermarkPressureController.ControlConfig cfg =
                new DualWatermarkPressureController.ControlConfig(
                        DualWatermarkPressureController.DEFAULT_PAUSE_ADMIT_THRESHOLD,
                        DualWatermarkPressureController.DEFAULT_UNLATCH_EVICT_THRESHOLD,
                        DualWatermarkPressureController.DEFAULT_UNLATCH_ADMIT_THRESHOLD,
                        DualWatermarkPressureController.DEFAULT_PROACTIVE_COARSEN_EVICT,
                        DualWatermarkPressureController.DEFAULT_PAUSED_TARGET_EVICT,
                        3,
                        12,
                        64,
                        DualWatermarkPressureController.DEFAULT_MIN_COMPILE_TIME_MS);
        NestedMonotoneResidencyController ctrl = new NestedMonotoneResidencyController(arena, cfg);

        // Live L0 chunk at (0, 0..3, 0) inside page (0,0) makes page (0,0) PARTIAL!
        ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
        for (int sy = 0; sy < 4; sy++) {
            l0Mask.setSectionState(0, sy, 0, true, false);
        }

        LodDesiredField.CameraFieldInput cam =
                new LodDesiredField.CameraFieldInput(
                        128.0, 200.0, 128.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 1.5f, 16, 64, false,
                        1.0f, 12.0f, 4, -4, 19, false);

        ctrl.stepFrame(1L, cam, l0Mask, ds);

        int outerResident = 0;
        for (int i = 1; i < pageCoords.length; i++) {
            long l4Tiered =
                    PackedNodeKey.withTier(
                            PackedNodeKey.pack(4, pageCoords[i][0], pageCoords[i][1], 0),
                            ResidencyTier.SUPER);
            if (ctrl.cache().isResident(l4Tiered)) {
                outerResident++;
            }
        }
        assertEquals(
                7,
                outerResident,
                "All 7 surrounding L4 skeleton pages (cov=NONE) MUST admit on Frame 1 instead of being starved by page (0,0)'s PARTIAL split");
        var audit = ctrl.cache().auditInvariants(l0Mask, ds);
        assertTrue(audit.isClean(), () -> "Expected clean audit, got: " + audit);
    }

    @Test
    void ramLoadGenerationWakesRefineSweepImmediatelyWithoutDataRevisionMutation() {
        int w0 = QuadData.packWord0Raw(0, 0, 0, 16, 16, QuadDirection.UP.dir(), 0xF0, true);
        int w1 = QuadData.packWord1Raw(15, false, false, 9, 0, 2);
        long l4Key = PackedNodeKey.pack(4, 0, 0, 0);
        VclodV5Codec.PageNodeEntry l4Entry =
                new VclodV5Codec.PageNodeEntry(
                        l4Key,
                        (byte) 4,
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
        AtomicBoolean l3Ready = new AtomicBoolean(false);
        AtomicLong ramGen = new AtomicLong(0L);
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNodeData(long key, ResidencyTier tier) {
                        long s = PackedNodeKey.stripTier(key);
                        int sh = PackedNodeKey.nodeShift(s);
                        if (sh == 4) {
                            return s == l4Key;
                        }
                        if (sh == 3 && l3Ready.get()) {
                            return PackedNodeKey.originSectionX(s) >= 0
                                    && PackedNodeKey.originSectionX(s) < 16
                                    && PackedNodeKey.originSectionY(s) == 0
                                    && PackedNodeKey.originSectionZ(s) >= 0
                                    && PackedNodeKey.originSectionZ(s) < 16;
                        }
                        return false;
                    }

                    @Override
                    public int deltaXzU8(long key) {
                        return 8;
                    }

                    @Override
                    public int deltaYU8(long key) {
                        return 8;
                    }

                    @Override
                    public int estimatedVoxelQuads(long key, ResidencyTier tier) {
                        return 1;
                    }

                    @Override
                    public int estimatedGeneralQuads(long key, ResidencyTier tier) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long key) {
                        return null;
                    }

                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long key) {
                        long s = PackedNodeKey.stripTier(key);
                        int ox = PackedNodeKey.originSectionX(s);
                        int oy = PackedNodeKey.originSectionY(s);
                        int oz = PackedNodeKey.originSectionZ(s);
                        return ox >= 0 && ox < 16 && oy == 0 && oz >= 0 && oz < 16;
                    }

                    @Override
                    public long dataRevision() {
                        return 1L;
                    }

                    @Override
                    public long ramLoadGeneration() {
                        return ramGen.get();
                    }
                };

        InMemoryHorizonArenaOracle arena = new InMemoryHorizonArenaOracle();
        NestedMonotoneResidencyController ctrl = new NestedMonotoneResidencyController(arena);
        LodDesiredField.CameraFieldInput cam =
                new LodDesiredField.CameraFieldInput(
                        128.0, 120.0, 128.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 1.5f, 4, 64, false,
                        1.0f, 12.0f, 4, 0, 15, false);

        // Frames 1..4: L4 admits on Frame 1; L3 not loaded yet so pacing marks refine sweep quiet
        // with dataRev=1.
        for (long f = 1; f <= 4; f++) {
            ctrl.stepFrame(f, cam, ColumnEmptyMaskView.EMPTY, ds);
        }
        assertEquals(
                1,
                ctrl.cache().telemetrySnapshot().activeSuperCount(),
                "Only L4 should be active before L3 loads");

        // Async L3 disk read completes -> bumps ramLoadGeneration ONLY (dataRevision remains 1L!).
        l3Ready.set(true);
        ramGen.incrementAndGet();
        ctrl.stepFrame(5L, cam, ColumnEmptyMaskView.EMPTY, ds);

        assertTrue(
                ctrl.cache().telemetrySnapshot().activeSuperCount() >= 4,
                "Bumping ramLoadGeneration alone must immediately wake paced refinement L4 -> L3");
    }

    @Test
    void ramLoadGenerationWakesDormantParentBackfillInPhase2WithoutDataRevisionMutation() {
        long l4Key = PackedNodeKey.pack(4, 0, 0, 0);
        long l3A = PackedNodeKey.fromSection(3, 0, 0, 0);
        long l3B = PackedNodeKey.fromSection(3, 8, 0, 0);
        AtomicBoolean l3BLoaded = new AtomicBoolean(false);
        AtomicLong ramGen = new AtomicLong(1L);
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNodeData(long key, ResidencyTier tier) {
                        long s = PackedNodeKey.stripTier(key);
                        if (s == l4Key || s == l3A) {
                            return true;
                        }
                        return s == l3B && l3BLoaded.get();
                    }

                    @Override
                    public int deltaXzU8(long key) {
                        return 8;
                    }

                    @Override
                    public int deltaYU8(long key) {
                        return 8;
                    }

                    @Override
                    public int estimatedVoxelQuads(long key, ResidencyTier tier) {
                        return 1;
                    }

                    @Override
                    public int estimatedGeneralQuads(long key, ResidencyTier tier) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long key) {
                        return null;
                    }

                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long key) {
                        long s = PackedNodeKey.stripTier(key);
                        if (s == l4Key || s == l3A) {
                            return true;
                        }
                        return s == l3B && l3BLoaded.get();
                    }

                    @Override
                    public long dataRevision() {
                        return 1L;
                    }

                    @Override
                    public long ramLoadGeneration() {
                        return ramGen.get();
                    }
                };

        InMemoryHorizonArenaOracle arena = new InMemoryHorizonArenaOracle();
        NestedMonotoneResidencyController ctrl = new NestedMonotoneResidencyController(arena);
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        LodDesiredField.CameraFieldInput cam =
                new LodDesiredField.CameraFieldInput(
                        128.0, 120.0, 128.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 1.5f, 4, 64, false,
                        1.0f, 12.0f, 4, 0, 15, false);

        // Frames 1..5: L4 admits and refines into L3A (L4 becomes DORMANT_HIDDEN with childCount=1,
        // L3B not loaded yet).
        for (long f = 1; f <= 5; f++) {
            ctrl.stepFrame(f, cam, mask, ds);
        }
        long l3BTiered = PackedNodeKey.withTier(l3B, ResidencyTier.SUPER);
        assertTrue(
                ctrl.cache().isResident(PackedNodeKey.withTier(l3A, ResidencyTier.SUPER)),
                "L3A must be resident before L3B finishes async disk read");
        assertTrue(
                !ctrl.cache().isResident(l3BTiered),
                "L3B must not be resident before async disk read");

        // Async disk read delivers L3B -> bumps ramLoadGeneration ONLY (dataRevision stays 1L!).
        l3BLoaded.set(true);
        ramGen.incrementAndGet();
        ctrl.stepFrame(6L, cam, mask, ds);

        assertTrue(
                ctrl.cache().isResident(l3BTiered),
                "Phase-2 dormant backfill must wake on ramLoadGeneration change alone and admit L3B");
    }

    @Test
    void prefetchNearbyL4SkeletonPagesWarmsFarFromOriginPagesAndBumpsRamLoadGen(@TempDir Path tmp)
            throws Exception {
        int[] pal = {0xFF55AA44};
        int w0 = QuadData.packWord0Raw(0, 0, 0, 16, 16, QuadDirection.UP.dir(), 0xF0, true);
        int w1 = 1 | (3 << QuadData.POROSITY_AO2_SHIFT);
        // Seed 4 pages far from world origin (around px=-223, pz=275 => cx=-3565, cz=4405) AND 1
        // page at (0,0).
        int[][] nearPages = {{-223, 275}, {-222, 275}, {-223, 274}, {-224, 275}};
        try (VclodRegionDiskCache seeder = new VclodRegionDiskCache(tmp)) {
            seeder.switchWorldScope("sp_prefetch_test__minecraft_overworld");
            for (int[] p : nearPages) {
                seeder.putEntry(
                        new VclodCodec.RegionEntry(
                                PackedNodeKey.packLod0((p[0] << 4) + 2, 4, (p[1] << 4) + 2),
                                (byte) 1,
                                SectionVisibilityBuilder.ALL_VISIBLE,
                                (byte) 0xF0,
                                new int[] {w0, w1},
                                pal),
                        1L);
            }
            seeder.putEntry(
                    new VclodCodec.RegionEntry(
                            PackedNodeKey.packLod0(2, 4, 2),
                            (byte) 1,
                            SectionVisibilityBuilder.ALL_VISIBLE,
                            (byte) 0xF0,
                            new int[] {w0, w1},
                            pal),
                    1L);
            seeder.flushAllSync();
        }

        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tmp)) {
            reopened.switchWorldScope("sp_prefetch_test__minecraft_overworld");
            long dataGenBefore = reopened.pyramidDataGeneration();
            long ramGenBefore = reopened.ramLoadGeneration();

            int queued = reopened.prefetchNearbyL4SkeletonPages(-3565, 4405, 64);
            assertEquals(
                    4,
                    queued,
                    "Must prefetch all 4 nearby L4 skeleton pages while ignoring far (0,0)");

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (reopened.hasPendingAsyncLoads() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            for (int[] p : nearPages) {
                assertTrue(
                        reopened.isSuperNodePageLoaded(4, p[0], p[1]),
                        "Prefetched nearby L4 page ("
                                + p[0]
                                + ","
                                + p[1]
                                + ") must be resident in RAM");
            }
            assertEquals(
                    dataGenBefore,
                    reopened.pyramidDataGeneration(),
                    "Read-only L4 prefetch must not spuriously mutate pyramidDataGeneration");
            assertTrue(
                    reopened.ramLoadGeneration() > ramGenBefore,
                    "Completed async L4 prefetch must advance ramLoadGeneration");
        }
    }

    @Test
    void ramLoadGenerationWakesFallbackLod1AdmissionPacedWithoutDataRevisionMutation() {
        long rootCanon = PackedNodeKey.pack(4, 0, 0, 0);
        long l1Canon = PackedNodeKey.packLod0(5, 4, 0);
        AtomicBoolean l1Loaded = new AtomicBoolean(false);
        AtomicLong ramGen = new AtomicLong(1L);
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNodeData(long key, ResidencyTier tier) {
                        return l1Loaded.get()
                                && tier == ResidencyTier.L1_2M
                                && PackedNodeKey.stripTier(key) == l1Canon;
                    }

                    @Override
                    public int deltaXzU8(long key) {
                        return 0;
                    }

                    @Override
                    public int deltaYU8(long key) {
                        return 0;
                    }

                    @Override
                    public int estimatedVoxelQuads(long key, ResidencyTier tier) {
                        return 4;
                    }

                    @Override
                    public int estimatedGeneralQuads(long key, ResidencyTier tier) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long key) {
                        return null;
                    }

                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long key) {
                        return l1Loaded.get() && PackedNodeKey.stripTier(key) == l1Canon;
                    }

                    @Override
                    public boolean hasAnyLod1InColumn(int sx, int sz) {
                        return l1Loaded.get() && sx == 5 && sz == 0;
                    }

                    @Override
                    public boolean hasAnyLod1InColumnYRange(int sx, int sz, int minSy, int maxSy) {
                        return l1Loaded.get() && sx == 5 && sz == 0 && 4 >= minSy && 4 < maxSy;
                    }

                    @Override
                    public long dataRevision() {
                        return 1L;
                    }

                    @Override
                    public long ramLoadGeneration() {
                        return ramGen.get();
                    }
                };

        RootHorizonGridScanner scanner = new RootHorizonGridScanner();
        PyramidResidencyCache cache = new PyramidResidencyCache();
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        LodDesiredField.CameraFieldInput cam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 96.0, 8.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 1.5f, 4, 64, false, 1.0f,
                        12.0f, 4, 0, 15, false);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(cam);

        // Frame 1: L1 region not loaded yet -> fallback scan finds 0 and caches sameChunk baseline.
        java.util.List<UploadTicket> frame1Uploads = new java.util.ArrayList<>();
        scanner.admitBoundedFallbackLod1RootsPaced(
                java.util.List.of(rootCanon),
                4,
                1L,
                cam,
                radii,
                mask,
                ds,
                false,
                cache,
                8,
                frame1Uploads,
                new java.util.ArrayList<>(),
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new boolean[] {false});
        assertTrue(frame1Uploads.isEmpty());

        // Async L1 region finishes loading -> bumps ramLoadGeneration ONLY (dataRevision stays
        // 1L!).
        l1Loaded.set(true);
        ramGen.incrementAndGet();
        java.util.List<UploadTicket> frame2Uploads = new java.util.ArrayList<>();
        scanner.admitBoundedFallbackLod1RootsPaced(
                java.util.List.of(rootCanon),
                4,
                2L,
                cam,
                radii,
                mask,
                ds,
                false,
                cache,
                8,
                frame2Uploads,
                new java.util.ArrayList<>(),
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new boolean[] {false});
        assertEquals(
                1,
                frame2Uploads.size(),
                "admitBoundedFallbackLod1RootsPaced must wake on readableDataVersion/ramLoadGeneration alone");
    }

    @Test
    void stationaryFarHorizonL4RootsNeverStarveNearFieldRefinementAfterSkeletonEstablished() {
        // Stationary horizon=256 (many far L4 roots still pending beyond Frame 1) under a tight
        // warm
        // admission budget (12/frame): once >= 16 coarse L4 roots are already resident on screen,
        // near-field L4 -> L3 refinement MUST make immediate progress alongside far L4 root
        // loading!
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNodeData(long key, ResidencyTier tier) {
                        int shift = PackedNodeKey.nodeShift(key);
                        int ny = PackedNodeKey.ny(key);
                        if (tier == ResidencyTier.SUPER) {
                            return shift >= 2 && ny == 0;
                        }
                        return shift == 0 && PackedNodeKey.originSectionY(key) == 4;
                    }

                    @Override
                    public int deltaXzU8(long key) {
                        return 96;
                    }

                    @Override
                    public int deltaYU8(long key) {
                        return 96;
                    }

                    @Override
                    public int estimatedVoxelQuads(long key, ResidencyTier tier) {
                        return 8;
                    }

                    @Override
                    public int estimatedGeneralQuads(long key, ResidencyTier tier) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long key) {
                        return null;
                    }

                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long key) {
                        int shift = PackedNodeKey.nodeShift(key);
                        return shift >= 2
                                ? PackedNodeKey.ny(key) == 0
                                : PackedNodeKey.originSectionY(key) == 4;
                    }

                    @Override
                    public long dataRevision() {
                        return 1L;
                    }
                };

        InMemoryHorizonArenaOracle arena = new InMemoryHorizonArenaOracle();
        DualWatermarkPressureController.ControlConfig cfg =
                new DualWatermarkPressureController.ControlConfig(
                        DualWatermarkPressureController.DEFAULT_PAUSE_ADMIT_THRESHOLD,
                        DualWatermarkPressureController.DEFAULT_UNLATCH_EVICT_THRESHOLD,
                        DualWatermarkPressureController.DEFAULT_UNLATCH_ADMIT_THRESHOLD,
                        DualWatermarkPressureController.DEFAULT_PROACTIVE_COARSEN_EVICT,
                        DualWatermarkPressureController.DEFAULT_PAUSED_TARGET_EVICT,
                        3,
                        12,
                        64,
                        DualWatermarkPressureController.DEFAULT_MIN_COMPILE_TIME_MS);
        NestedMonotoneResidencyController ctrl = new NestedMonotoneResidencyController(arena, cfg);
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        LodDesiredField.CameraFieldInput cam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 120.0, 8.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 1.5f, 12, 256, false,
                        1.0f, 12.0f, 4, 0, 15, false);

        // Run 6 stationary frames under tight 12-slot/frame warm budget (far-rim L4 roots > 200
        // remain pending).
        boolean sawRefinedL3 = false;
        for (long f = 1L; f <= 6L; f++) {
            var res = ctrl.stepFrame(f, cam, mask, ds);
            for (UploadTicket u : res.emittedDelta().uploads()) {
                if (u.lodLevel() <= 3) {
                    sawRefinedL3 = true;
                }
            }
        }
        assertTrue(
                ctrl.cache().telemetrySnapshot().activeSuperCount() >= 16,
                "Initial coarse skeleton must populate quickly");
        assertTrue(
                sawRefinedL3,
                "Once >= 16 L4 skeleton roots are resident, stationary far-rim L4 overflow must NOT starve near-field L4->L3 refinement");
    }

    @Test
    void derivedUpgradeO1SkipAndBoundedRefineForwardProgressPreventLivelockUnderWarmDeadline() {
        java.util.concurrent.atomic.AtomicBoolean nativeL1Ready =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicLong ramGen =
                new java.util.concurrent.atomic.AtomicLong(5L);
        java.util.concurrent.atomic.AtomicInteger l1Probes =
                new java.util.concurrent.atomic.AtomicInteger();
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNodeData(long key, ResidencyTier tier) {
                        int shift = PackedNodeKey.nodeShift(key);
                        if (shift == 0) {
                            l1Probes.incrementAndGet();
                            return nativeL1Ready.get();
                        }
                        return shift >= 2 && PackedNodeKey.ny(key) == 0;
                    }

                    @Override
                    public int deltaXzU8(long key) {
                        return 96;
                    }

                    @Override
                    public int deltaYU8(long key) {
                        return 96;
                    }

                    @Override
                    public int estimatedVoxelQuads(long key, ResidencyTier tier) {
                        return 8;
                    }

                    @Override
                    public int estimatedGeneralQuads(long key, ResidencyTier tier) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long key) {
                        return null;
                    }

                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long key) {
                        int shift = PackedNodeKey.nodeShift(key);
                        return shift >= 2
                                ? PackedNodeKey.ny(key) == 0
                                : PackedNodeKey.originSectionY(key) == 4;
                    }

                    @Override
                    public long dataRevision() {
                        return 1L;
                    }

                    @Override
                    public long ramLoadGeneration() {
                        return ramGen.get();
                    }
                };

        // 1) L0_MASK_RECONCILE_ONLY (maxUpgrades=0) must do 0 DERIVED lookups & 0 upgrades.
        PyramidResidencyCache directCache = new PyramidResidencyCache();
        for (int i = 0; i < 64; i++) {
            long tk = PackedNodeKey.withTier(PackedNodeKey.packLod0(i, 4, 0), ResidencyTier.L1_2M);
            directCache.registerResident(
                    new UploadTicket(tk, 1, 0, false, true, false, 8, 0, 1L),
                    PyramidResidencyCache.NO_PARENT,
                    PyramidResidencyCache.NodeResidencyState.ACTIVE,
                    false,
                    false);
        }
        CutSetSolverPacingState pacing = new CutSetSolverPacingState();
        List<UploadTicket> zeroUps = new ArrayList<>();
        CutSetCowReplacementPlanner.upgradeDerivedNodesToNative(
                1L,
                directCache,
                ds,
                ds.readableDataVersion(),
                false,
                pacing,
                0L,
                0,
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new ArrayList<>(),
                zeroUps,
                new ArrayList<>(),
                new boolean[] {false});
        assertEquals(
                0, l1Probes.get(), "maxUpgradesPerFrame == 0 must skip derivedEntries() in O(1)");
        assertTrue(zeroUps.isEmpty());

        // 2) After one clean sweep over 64 unready DERIVED proxies, unchanged readableDataVersion()
        // skips in O(1).
        CutSetCowReplacementPlanner.upgradeDerivedNodesToNative(
                2L,
                directCache,
                ds,
                ds.readableDataVersion(),
                false,
                pacing,
                0L,
                16,
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new ArrayList<>(),
                zeroUps,
                new ArrayList<>(),
                new boolean[] {false});
        assertEquals(
                64, l1Probes.get(), "Initial sweep inspects all 64 unready DERIVED entries once");
        l1Probes.set(0);
        CutSetCowReplacementPlanner.upgradeDerivedNodesToNative(
                3L,
                directCache,
                ds,
                ds.readableDataVersion(),
                false,
                pacing,
                0L,
                16,
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new ArrayList<>(),
                zeroUps,
                new ArrayList<>(),
                new boolean[] {false});
        assertEquals(
                0,
                l1Probes.get(),
                "Unchanged readableDataVersion() must skip DERIVED scan in O(1)");

        // 3) Bumping ramLoadGeneration() wakes upgradeDerivedNodesToNative immediately.
        nativeL1Ready.set(true);
        ramGen.incrementAndGet();
        List<UploadTicket> wakeUps = new ArrayList<>();
        CutSetCowReplacementPlanner.upgradeDerivedNodesToNative(
                4L,
                directCache,
                ds,
                ds.readableDataVersion(),
                false,
                pacing,
                0L,
                16,
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new ArrayList<>(),
                wakeUps,
                new ArrayList<>(),
                new boolean[] {false});
        assertEquals(
                16,
                wakeUps.size(),
                "ramLoadGeneration bump must wake DERIVED->NATIVE upgrade immediately");

        // 3b) Consecutive-deferral hysteresis: first 3 expired-deadline refine attempts defer
        // strictly (protecting
        // warm cruise RT P99), while the 4th attempt unlocks bounded forward progress to prevent
        // livelock.
        CutSetSolverPacingState hysteresisPacing = new CutSetSolverPacingState();
        long expiredDeadline = System.nanoTime() - 1_000L;
        for (int attempt = 0;
                attempt < CutSetSolverPacingState.MAX_CONSECUTIVE_REFINE_BUDGET_DEFERRALS;
                attempt++) {
            assertTrue(
                    hysteresisPacing.shouldDeferRefineForCruisePhaseOrBudget(
                            false, false, 0, expiredDeadline, expiredDeadline),
                    "Ordinary busy warm frame must honor expired deadline before starvation threshold");
        }
        assertTrue(
                !hysteresisPacing.shouldDeferRefineForCruisePhaseOrBudget(
                        false, false, 0, expiredDeadline, expiredDeadline),
                "After MAX_CONSECUTIVE_REFINE_BUDGET_DEFERRALS consecutive deferrals, refine must unlock forward progress");

        // 4) Even under an extreme 1 ns expired warm deadline, active L3 inside r2 MUST refine
        // (zero livelock!).
        nativeL1Ready.set(false);
        InMemoryHorizonArenaOracle arena = new InMemoryHorizonArenaOracle();
        NestedMonotoneResidencyController ctrl = new NestedMonotoneResidencyController(arena);
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        LodDesiredField.CameraFieldInput cam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 120.0, 8.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 1.5f, 12, 64, false,
                        1.0f, 12.0f, 4, 0, 15, false);
        // Frame 1..2 establish L4 -> L3 under normal budget; Frame 3..12 enforce 1 ns warm
        // deadline.
        ctrl.stepFrame(1L, cam, mask, ds);
        ctrl.stepFrame(2L, cam, mask, ds);
        long nearL3 =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(3, 0, 0, 0), ResidencyTier.SUPER);
        ctrl.setFrameSolveBudgetNanos(1L, false);
        for (long f = 3L; f <= 16L; f++) {
            ctrl.stepFrame(f, cam, mask, ds);
        }
        PyramidResidencyCache.NodeEntry e3 = ctrl.cache().entry(nearL3);
        assertNotNull(e3, "Near L3 node must be admitted");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                e3.state,
                "Near L3 inside r2 must still refine to DORMANT_HIDDEN under tight warm deadline without livelocking");
    }
}
