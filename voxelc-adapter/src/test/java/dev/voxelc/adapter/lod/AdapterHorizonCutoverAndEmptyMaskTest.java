package dev.voxelc.adapter.lod;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.storage.Lz4BlockCompressor;
import dev.voxelc.adapter.world.CowSectionStreamDriver;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.visibility.CameraView;
import dev.voxelc.core.visibility.RenderDebugFilter;
import dev.voxelc.core.visibility.SectionVisibilityTraverser;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.control.ColumnEmptyMaskTable;
import dev.voxelc.lod.control.ColumnEmptyMaskView;
import dev.voxelc.lod.control.CutSetDelta;
import dev.voxelc.lod.control.HorizonArenaPort;
import dev.voxelc.lod.control.LodDesiredField;
import dev.voxelc.lod.control.NestedMonotoneResidencyController;
import dev.voxelc.lod.control.UploadTicket;
import dev.voxelc.lod.harness.StorageCrashAndFlushOracle;
import dev.voxelc.lod.harness.StorageSoakVerdict;
import dev.voxelc.lod.storage.BlockCompressor;
import dev.voxelc.lod.storage.BlockCompressors;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.ResidencyTier;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * L0/L2 tests for Track {@code L-1b} Phase 2 Wave 2-A cut-over:
 *
 * <ul>
 *   <li>{@link AdapterHorizonArenaPort} {@code CutSetDelta} wiring ({@code unhide -> retire ->
 *       upload -> hide}), active-only {@code uSectionOrder} via {@code mutationVersion}, and {@code
 *       N+3} quarantine drain;
 *   <li>{@code 64b+} per-column {@code l0CpuEmptyMask} ({@code > 64}-section tall worlds, {@code
 *       lightReady} seeding, {@code ALL_VISIBLE} &amp; {@code NONE_VISIBLE} 0-quad demolition
 *       clearing ghost {@code L1});
 *   <li>{@link Lz4BlockCompressor} edge injection &amp; {@link StorageCrashAndFlushOracle} with
 *       real LZ4;
 *   <li>Under-roof {@code cameraUnderSolidRoofHint} {@code L1} suppression and zero sprint-FOV
 *       churn.
 * </ul>
 */
final class AdapterHorizonCutoverAndEmptyMaskTest {

    private static VclodCodec.RegionEntry sampleLod1Entry(int cx, int sy, int cz) {
        int w0 = QuadData.packWord0Raw(0, 4, 0, 4, 4, QuadDirection.UP.dir(), 0xF0, false);
        int w1 = QuadData.packWord1Raw(5, false, false, 0, 3, 0);
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(cx, sy, cz),
                (byte) 1,
                SectionVisibilityBuilder.ALL_VISIBLE,
                (byte) 0xF0,
                new int[] {w0, w1},
                new int[] {0xFFFFFFFF, 0xFF79C05A});
    }

    private static float[] allPassFrustumPlanes() {
        float[] planes = new float[SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];
        for (int i = 0; i < 6; i++) {
            planes[i * 4 + 3] = 1_000_000.0f;
        }
        return planes;
    }

    @Test
    void horizonArenaPortAppliesDeltaOrderMaintainsActiveOnlyTraversalAndDrainsNPlus3Quarantine(
            @TempDir Path tempDir) {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache diskCache =
                        new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast());
                VmaRegionArena arena = new VmaRegionArena(backend, 16_384, 512)) {
            int cx = 6;
            int sy = 4;
            int cz = 0;
            diskCache.putEntry(sampleLod1Entry(cx, sy, cz), 1_000L);

            VclodPyramidDataSource source = new VclodPyramidDataSource(diskCache);
            AdapterHorizonArenaPort port = new AdapterHorizonArenaPort(arena, source);
            port.updateCameraChunk(0, 0);

            long canonKey = PackedNodeKey.packLod0(cx, sy, cz);
            long tieredL1 = PackedNodeKey.withTier(canonKey, ResidencyTier.L1_2M);
            UploadTicket ticket = new UploadTicket(tieredL1, 1, 0, false, false, false, 1, 0, 1L);

            // Frame 1: upload AND immediately hide in same CutSetDelta -> canonical order (uploads
            // -> hideKeys) leaves slot hidden!
            long verBefore = arena.mutationVersion();
            HorizonArenaPort.ApplyResult res1 =
                    port.applyDelta(
                            new CutSetDelta(
                                    1L,
                                    0L,
                                    List.of(ticket),
                                    new long[] {tieredL1},
                                    new long[0],
                                    new long[0]));
            assertEquals(1, res1.uploadedCount());
            assertEquals(1, res1.hiddenCount());
            assertEquals(0, res1.failedCapacityCount());
            int slot = arena.findNodeSlot(tieredL1);
            assertTrue(slot >= 0, "Tiered L1_2M slot must be resident in VmaRegionArena");
            assertEquals(
                    -1,
                    arena.findSectionSlot(cx, sy, cz),
                    "findSectionSlot must remain strictly L0_LIVE-only");
            assertTrue(
                    arena.isNodeHidden(tieredL1),
                    "Upload + hide in same delta must leave node hidden");
            assertTrue(arena.mutationVersion() > verBefore, "Hide must bump mutationVersion");

            // Active-only uSectionOrder traversal MUST emit 0 hidden slots!
            SectionVisibilityTraverser traverser = new SectionVisibilityTraverser();
            int[] outSlots = new int[64];
            int countHidden =
                    traverser.traverse(
                            arena,
                            CameraView.of(8.0, 68.0, 8.0, allPassFrustumPlanes(), 6, 32),
                            outSlots);
            assertEquals(
                    0, countHidden, "Hidden dormant horizon slot must not emit into uSectionOrder");

            // Idempotent hide on already-hidden node -> 0 spurious mutationVersion bumps!
            long verAfterHide = arena.mutationVersion();
            HorizonArenaPort.ApplyResult resIdempotent =
                    port.applyDelta(
                            new CutSetDelta(
                                    2L,
                                    0L,
                                    List.of(),
                                    new long[] {tieredL1},
                                    new long[0],
                                    new long[0]));
            assertEquals(0, resIdempotent.hiddenCount());
            assertEquals(verAfterHide, arena.mutationVersion());

            // Unhide -> active in uSectionOrder with 0 B allocation!
            HorizonArenaPort.ApplyResult resUnhide =
                    port.applyDelta(
                            new CutSetDelta(
                                    3L,
                                    0L,
                                    List.of(),
                                    new long[0],
                                    new long[] {tieredL1},
                                    new long[0]));
            assertEquals(1, resUnhide.unhiddenCount());
            assertFalse(arena.isNodeHidden(tieredL1));
            int countVisible =
                    traverser.traverse(
                            arena,
                            CameraView.of(8.0, 68.0, 8.0, allPassFrustumPlanes(), 6, 32),
                            outSlots);
            assertEquals(1, countVisible, "Unhidden horizon slot must emit into uSectionOrder");
            assertEquals(slot, outSlots[0]);

            // Under-roof cameraUnderSolidRoofHint suppresses unhidden L1 inside bfsRadius (cheb=6
            // <= bfs=6)!
            int countUnderRoof =
                    traverser.traverse(
                            arena,
                            CameraView.of(
                                    8.0,
                                    68.0,
                                    8.0,
                                    allPassFrustumPlanes(),
                                    6,
                                    32,
                                    false,
                                    RenderDebugFilter.ALL,
                                    0.0f,
                                    true),
                            outSlots);
            assertEquals(
                    0,
                    countUnderRoof,
                    "Under-roof hint must suppress unhidden L1 inside bfsRadius");

            // Retire -> N+3 quarantine -> drain after 3 frames!
            // Advance arena frame index to 4L (matching NestedMonotoneResidencyController.stepFrame
            // start-of-frame drain)
            assertEquals(0, port.drainQuarantine(4L));
            HorizonArenaPort.ApplyResult resRetire =
                    port.applyDelta(
                            new CutSetDelta(
                                    4L,
                                    0L,
                                    List.of(),
                                    new long[0],
                                    new long[0],
                                    new long[] {tieredL1}));
            assertEquals(1, resRetire.retiredCount());
            assertTrue(port.snapshotPressure(4L).quarantinePendingSlots() >= 1);
            assertEquals(
                    0,
                    port.drainQuarantine(6L),
                    "Slot must remain quarantined before N+3 (frame 4 + 3 = 7)");
            assertTrue(port.drainQuarantine(7L) >= 1, "Slot must reclaim cleanly at/after N+3");
            assertEquals(0, port.snapshotPressure(7L).quarantinePendingSlots());
        }
    }

    @Test
    void sixtyFourPlusBitL0CpuEmptyMaskHandlesTallWorldsAndEliminatesGhostL1OnDemolition(
            @TempDir Path tempDir) {
        CowSectionStreamDriver driver = new CowSectionStreamDriver();
        int cx = 8;
        int cz = 0;
        int tallMinSecY = -16;
        // 96 vertical sections (> 64!) covering [-16 .. +79]
        boolean[] airFlags = new boolean[96];
        for (int i = 0; i < airFlags.length; i++) {
            airFlags[i] = true;
        }
        airFlags[0] = false; // sy = -16 (word 0, bit 0)
        airFlags[20] = false; // sy = 4   (word 0, bit 20)
        airFlags[64] = false; // sy = 48  (word 1, bit 0 — past 64-bit boundary!)
        airFlags[95] = false; // sy = 79  (word 1, bit 31)

        driver.seedColumnEmptyMaskOnLightReady(cx, cz, tallMinSecY, airFlags);
        ColumnEmptyMaskView view = driver.l0EmptyMaskView();
        assertTrue(view.isColumnLiveLoaded(cx, cz));
        assertTrue(view.isL0Empty(cx, -15, cz), "Air section in word 0 must be seeded empty");
        assertTrue(
                view.isL0Empty(cx, 65, cz),
                "Air section in word 1 (> 64 sections) must be seeded empty");
        assertFalse(
                view.isL0Known(cx, -16, cz),
                "Uncompiled non-air section stays unknown until L0 arrives");
        assertFalse(
                view.isL0Known(cx, 48, cz),
                "Uncompiled >64 section stays unknown until L0 arrives");
        assertFalse(
                view.isL0Known(cx, 79, cz),
                "Uncompiled top section stays unknown until L0 arrives");

        // 1. Live L0 upload arrives for sy=4 and sy=79 -> occupied (known=true, empty=false)
        driver.onSectionUploadOutcome(cx, 4, cz, (byte) 0, true, false);
        driver.onSectionUploadOutcome(cx, 79, cz, (byte) 0, true, false);
        assertTrue(view.isL0Occupied(cx, 4, cz));
        assertTrue(view.isL0Occupied(cx, 79, cz));

        // 2. Wire into real NestedMonotoneResidencyController + VmaRegionArena with an L1_2M
        // building at (cx, 4, cz)!
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache diskCache =
                        new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast());
                VmaRegionArena arena = new VmaRegionArena(backend, 16_384, 512)) {
            diskCache.putEntry(sampleLod1Entry(cx, 4, cz), 1_000L);
            VclodPyramidDataSource source = new VclodPyramidDataSource(diskCache);
            AdapterHorizonArenaPort port = new AdapterHorizonArenaPort(arena, source);
            NestedMonotoneResidencyController controller =
                    new NestedMonotoneResidencyController(port);

            LodDesiredField.CameraFieldInput cam =
                    new LodDesiredField.CameraFieldInput(
                            0.0, 68.0, 0.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 1.5f, 4, 24, false,
                            1.0f, 12.0f, 1, 4, 4, false);

            // Initially clear L0 so L1_2M becomes active in arena
            driver.onChunkUnload(cx, cz);
            controller.stepFrame(1L, cam, view, source);
            long tieredL1 =
                    PackedNodeKey.withTier(PackedNodeKey.packLod0(cx, 4, cz), ResidencyTier.L1_2M);
            assertTrue(
                    arena.findNodeSlot(tieredL1) >= 0,
                    "L1_2M proxy must be resident before demolition");
            assertFalse(
                    arena.isNodeHidden(tieredL1), "L1_2M proxy must be active when L0 is unloaded");

            // Sprint FOV toggle (70 -> 80.5 -> 70) must cause 0 delta churn!
            LodDesiredField.CameraFieldInput sprintCam =
                    new LodDesiredField.CameraFieldInput(
                            0.0, 68.0, 0.0, 1.0, 0.0, 0.0, 70.0f, 80.5f, 720, 1.5f, 4, 24, false,
                            1.0f, 12.0f, 1, 4, 4, false);
            NestedMonotoneResidencyController.StepResult sprintStep =
                    controller.stepFrame(2L, sprintCam, view, source);
            assertTrue(
                    sprintStep.emittedDelta().isEmpty(),
                    "Sprint FOV 70 -> 80.5 deg must cause strictly 0 ring-tile churn");

            // Demolish building at (cx, 4, cz) to 0-quad empty (covers BOTH ALL_VISIBLE air and
            // NONE_VISIBLE buried!)
            driver.onSectionUploadOutcome(cx, 4, cz, (byte) 0, false, true);
            assertTrue(
                    view.isL0Empty(cx, 4, cz), "0-quad demolition must mark l0CpuEmptyMask empty");

            // Controller MUST immediately suppress L1_2M proxy (0 ghost buildings!)
            controller.stepFrame(3L, cam, view, source);
            assertTrue(
                    arena.isNodeHidden(tieredL1),
                    "Demolished 0-quad L0 section must immediately hide underlying L1 proxy (0 ghost buildings)");

            // Unload chunk -> L0 mask removed -> L1_2M immediately unhides (0 holes!)
            driver.onChunkUnload(cx, cz);
            assertFalse(view.isColumnLiveLoaded(cx, cz));
            controller.stepFrame(4L, cam, view, source);
            assertFalse(
                    arena.isNodeHidden(tieredL1),
                    "Unloading L0 chunk must immediately unhide dormant L1 proxy (0 holes)");

            // World reset clears all tracked columns
            driver.seedColumnEmptyMaskOnLightReady(cx, cz, tallMinSecY, airFlags);
            assertTrue(driver.l0EmptyMaskTable().liveColumnCount() > 0);
            driver.onWorldReset();
            assertEquals(0, driver.l0EmptyMaskTable().liveColumnCount());
        }
    }

    @Test
    void lz4BlockCompressorEdgeInjectionRoundTripsAndPassesRealStorageOracle(@TempDir Path tempDir)
            throws Exception {
        assertInstanceOf(
                Lz4BlockCompressor.class,
                BlockCompressors.discoverFast(),
                "ServiceLoader on adapter classpath must resolve Lz4BlockCompressor for fast()");
        assertInstanceOf(
                Lz4BlockCompressor.class,
                BlockCompressors.discoverHigh(),
                "ServiceLoader on adapter classpath must resolve Lz4BlockCompressor for high()");
        assertTrue(TerrainCoordinator.MAX_QUEUED_CODEC_TASKS >= 2048);

        byte[] payload =
                "VoxelC-L1b-LZ4-SPI-RoundTrip-Payload-0123456789-"
                        .repeat(64)
                        .getBytes(StandardCharsets.UTF_8);
        for (BlockCompressor comp : List.of(Lz4BlockCompressor.fast(), Lz4BlockCompressor.hc6())) {
            // byte[] round-trip
            byte[] dst = new byte[comp.maxCompressedLength(payload.length)];
            int compLen = comp.compress(payload, 0, payload.length, dst, 0, dst.length);
            assertTrue(compLen > 0 && compLen < payload.length);
            byte[] restored = new byte[payload.length];
            int decLen = comp.decompress(dst, 0, compLen, restored, 0, restored.length);
            assertEquals(payload.length, decLen);
            assertArrayEquals(payload, restored);

            // ByteBuffer round-trip
            ByteBuffer srcBuf = ByteBuffer.wrap(payload);
            ByteBuffer compBuf = ByteBuffer.allocate(comp.maxCompressedLength(payload.length));
            int bbCompLen =
                    comp.compress(srcBuf, 0, payload.length, compBuf, 0, compBuf.capacity());
            ByteBuffer decBuf = ByteBuffer.allocate(payload.length);
            int bbDecLen = comp.decompress(compBuf, 0, bbCompLen, decBuf, 0, payload.length);
            assertEquals(payload.length, bbDecLen);
            assertArrayEquals(payload, decBuf.array());
        }

        // Run T-1 StorageCrashAndFlushOracle end-to-end with real Lz4BlockCompressor.fast()!
        StorageSoakVerdict verdict =
                StorageCrashAndFlushOracle.runFullSoak(
                        tempDir.resolve("lz4_soak"),
                        Lz4BlockCompressor.fast(),
                        0x1A2B_3C4DL,
                        6,
                        8L * 1024L,
                        2,
                        12,
                        StorageSoakVerdict.DEFAULT_EXIT_FLUSH_BUDGET_MS);
        assertTrue(
                verdict.passed(),
                "Real Lz4BlockCompressor + 1B storage must pass T-1 oracle: " + verdict.toJson());
        assertTrue(
                verdict.exitFlushMs() <= 100.0,
                "exitFlushMs must be <= 100 ms, got " + verdict.exitFlushMs());
        assertEquals(0, verdict.tornTailLostCommittedPages());
        assertEquals(0, verdict.hungOrInterruptedIoThreads());
    }

    @Test
    void loadedRegionMissingNativeLod1SynthesizesDerivedChildFromCachedAncestorSuperNode(
            @TempDir Path tempDir) throws Exception {
        // Reproduce Root Cause 1: region (1, -2) is already loaded in RAM with neighbor chunk (9,
        // 4, -11),
        // while RD-edge diagonal corner (10, 4, -11) lacks a native L1 entry in RAM yet IS covered
        // by its
        // cached parent LOD 2 super-node (8, 4, -12) covering [8..11, 4..7, -12..-9].
        int[] pal = {0xFFFFFFFF};
        // Full 16x16 +Y top quads at y=0 (sy=4) AND y=4 (sy=5) inside the 4x4 chunk LOD 2
        // super-node:
        // - Unbaked corner (10, 4, -11) MUST synthesize a DERIVED child (0 missingCols);
        // - Baked column (9, -11) already has native L1 at sy=4 and NO native L1 at sy=5, so sy=5
        // MUST NOT
        //   mint (or retain after async region load) a bogus LOD 2 DERIVED child that causes
        // mixed-LOD columns!
        int fullSuperSy4W0 = (2 << 20) | (15 << 16) | (15 << 12);
        int fullSuperSy5W0 = (2 << 20) | (15 << 16) | (15 << 12) | (4 << 4);
        int solidW1 = 1 | (3 << QuadData.POROSITY_AO2_SHIFT);
        long parentLod2Key = PackedNodeKey.fromSection(2, 10, 4, -11); // origin (8, 4, -12)
        long neighborLod1Key = PackedNodeKey.packLod0(9, 4, -11);
        long bakedColEmptySliceKey = PackedNodeKey.packLod0(9, 5, -11);
        long missingCornerLod1Key = PackedNodeKey.packLod0(10, 4, -11);

        try (VclodRegionDiskCache seeder =
                new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast())) {
            seeder.switchWorldScope("sp_derived_corner__minecraft:overworld");
            // Seed ONLY neighbor (9, 4, -11) into L1 region (1, -2); leave corner (10, 4, -11)
            // absent from native L1!
            seeder.putEntry(
                    new VclodCodec.RegionEntry(
                            neighborLod1Key,
                            (byte) 1,
                            SectionVisibilityBuilder.ALL_VISIBLE,
                            (byte) 0xF0,
                            new int[] {(2 << 20) | (7 << 16) | (7 << 12), solidW1},
                            pal),
                    1L);
            seeder.flushAllSync();
            // Directly write a full-footprint LOD 2 super-node covering [8..11, 4..7, -12..-9] at
            // sy=4 and sy=5.
            seeder.pyramidStore()
                    .writePage(
                            2,
                            0,
                            -1,
                            0,
                            0,
                            List.of(
                                    new dev.voxelc.lod.VclodV5Codec.PageNodeEntry(
                                            parentLod2Key,
                                            (byte) 2,
                                            (byte) 0x0F,
                                            (byte) 0xF0,
                                            SectionVisibilityBuilder.ALL_VISIBLE,
                                            (short) 64,
                                            (short) 95,
                                            new int[] {
                                                fullSuperSy4W0, solidW1, fullSuperSy5W0, solidW1
                                            },
                                            new int[0],
                                            pal)),
                            VclodCodec.IDENTITY_KEY_LOOKUP);
        }

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache =
                        new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast());
                VmaRegionArena arena = new VmaRegionArena(backend, 16_384, 256)) {
            cache.switchWorldScope("sp_derived_corner__minecraft:overworld");
            // Warm ONLY LOD 2 page (0, -1) first so frame 1 straddling bootstrap runs BEFORE L1
            // region (1, -2)
            // finishes async loading — reproducing temporary DERIVED proxies on (9, 4, -11) and (9,
            // 5, -11)!
            cache.loadSuperNodePageSync(2, 0, -1);

            VclodPyramidDataSource source = new VclodPyramidDataSource(cache);
            AdapterHorizonArenaPort port = new AdapterHorizonArenaPort(arena, source);
            NestedMonotoneResidencyController controller =
                    new NestedMonotoneResidencyController(port);
            ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
            // Mark (8, 4, -11) inside the same shift=2 tile as live L0 so parent LOD 2 straddles RD
            // edge.
            l0Mask.setSectionState(8, 4, -11, true, false);

            LodDesiredField.CameraFieldInput cam =
                    new LodDesiredField.CameraFieldInput(
                            8.0, 72.0, 8.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 1.5f, 12, 32, false,
                            1.0f, 12.0f, 2, 4, 7, false);
            // Frame 1 triggers async load of region (1, -2) while synthesizing temporary DERIVED
            // children.
            controller.stepFrame(1L, cam, l0Mask, source);

            long deadline = System.nanoTime() + 5_000_000_000L;
            while (!cache.isRegionLoadedInRam(1, -2) && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertTrue(
                    cache.isRegionLoadedInRam(1, -2),
                    "Region (1,-2) must finish async load into RAM");
            assertFalse(
                    source.hasNodeData(missingCornerLod1Key, ResidencyTier.L1_2M),
                    "Corner (10,4,-11) must genuinely lack native L1 data in RAM");
            assertFalse(
                    source.isDataLoadPending(missingCornerLod1Key, ResidencyTier.L1_2M),
                    "Region (1,-2) is already loaded in RAM so disk load must not be pending");
            assertTrue(
                    source.hasNonEmptyTerrainInBounds(missingCornerLod1Key),
                    "Unbaked column (10,-11) must report terrain via cached parent super-node");
            assertFalse(
                    source.hasNonEmptyTerrainInBounds(bakedColEmptySliceKey),
                    "Baked column (9,-11) already has native L1 at sy=4; empty slice sy=5 must NOT fall back to L2");

            NestedMonotoneResidencyController.StepResult last = null;
            for (long f = 2; f <= 8; f++) {
                last = controller.stepFrame(f, cam, l0Mask, source);
            }

            long missingCornerTiered =
                    PackedNodeKey.withTier(missingCornerLod1Key, ResidencyTier.L1_2M);
            long neighborTiered = PackedNodeKey.withTier(neighborLod1Key, ResidencyTier.L1_2M);
            long bakedEmptySliceTiered =
                    PackedNodeKey.withTier(bakedColEmptySliceKey, ResidencyTier.L1_2M);
            assertTrue(
                    arena.findNodeSlot(missingCornerTiered) >= 0,
                    "Corner (10,4,-11) lacking native L1 must synthesize a resident DERIVED child in VRAM (0 missingCols)"
                            + " [telemetry="
                            + controller.cache().telemetrySnapshot()
                            + ", lastRollback="
                            + (last != null && last.capacityRollbackExecuted())
                            + ", lastFailedCap="
                            + (last != null ? last.applyResult().failedCapacityCount() : -1)
                            + ", lastUploads="
                            + (last != null ? last.emittedDelta().uploads().size() : -1)
                            + "]");
            assertFalse(arena.isNodeHidden(missingCornerTiered));
            assertTrue(controller.cache().isDerivedChild(missingCornerTiered));
            assertEquals(
                    0,
                    last != null ? last.applyResult().failedCapacityCount() : 0,
                    "Empty or satisfied DERIVED tickets must never trigger false FAILED_CAPACITY rollbacks");

            // Explicit regression check: a 0-quad DERIVED ticket for an empty sky cell must report
            // failedCapacityCount == 0.
            long emptySkyDerivedTiered =
                    PackedNodeKey.withTier(PackedNodeKey.packLod0(10, 7, -11), ResidencyTier.L1_2M);
            UploadTicket emptyDerivedTicket =
                    new UploadTicket(emptySkyDerivedTiered, 2, 0, false, true, false, 1, 0, 9L);
            HorizonArenaPort.ApplyResult emptyDerivedRes =
                    port.applyDelta(
                            new CutSetDelta(
                                    9L,
                                    0L,
                                    List.of(emptyDerivedTicket),
                                    new long[0],
                                    new long[0],
                                    new long[0]));
            assertEquals(
                    0,
                    emptyDerivedRes.failedCapacityCount(),
                    "0-quad DERIVED clip must not increment failedCapacityCount or trigger owning-root rollback");

            assertTrue(
                    arena.findNodeSlot(neighborTiered) >= 0,
                    "Neighbor (9,4,-11) must upgrade to resident native L1");
            assertFalse(
                    controller.cache().isDerivedChild(neighborTiered),
                    "Neighbor (9,4,-11) must have upgraded from DERIVED to native L1");
            assertEquals(
                    -1,
                    arena.findNodeSlot(bakedEmptySliceTiered),
                    "Obsolete temporary DERIVED proxy at (9,5,-11) in baked column (9,-11) must be retired (0 mixedCols)");
        }
    }

    @Test
    void worldJoinSkeletonPreloadIgnoresSkyAirBeforeLod1LoadsAndSkipsEmptyAirDerivedOctants(
            @TempDir Path tempDir) {
        int[] pal = {0xFFFFFFFF};
        int solidW1 = 1 | (3 << QuadData.POROSITY_AO2_SHIFT);
        // Seed ocean/ground at sy=3 across page (0, 0) while sy=8..15 is pure sky air (0 terrain!).
        try (VclodRegionDiskCache seeder =
                new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast())) {
            seeder.switchWorldScope("sp_skeleton_preload__minecraft:overworld");
            for (int sx = 0; sx < 16; sx += 2) {
                for (int sz = 0; sz < 16; sz += 2) {
                    seeder.putEntry(
                            new VclodCodec.RegionEntry(
                                    PackedNodeKey.packLod0(sx, 3, sz),
                                    (byte) 1,
                                    SectionVisibilityBuilder.ALL_VISIBLE,
                                    (byte) 0xF0,
                                    new int[] {(2 << 20) | (7 << 16) | (7 << 12), solidW1},
                                    pal),
                            1L);
                }
            }
            seeder.flushAllSync();
        }

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache =
                        new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast());
                VmaRegionArena arena = new VmaRegionArena(backend, 32_768, 512)) {
            cache.switchWorldScope("sp_skeleton_preload__minecraft:overworld");
            // Warm ONLY LOD 4 page (0, 0) — simulating world join where L4 loads first while
            // L3/L2/L1 are still async!
            cache.loadSuperNodePageSync(4, 0, 0);
            assertFalse(
                    cache.isRegionLoadedInRam(0, 0),
                    "L1 quadrant (0, 0) must still be unloaded in RAM");

            VclodPyramidDataSource source = new VclodPyramidDataSource(cache);
            AdapterHorizonArenaPort port = new AdapterHorizonArenaPort(arena, source);
            NestedMonotoneResidencyController controller =
                    new NestedMonotoneResidencyController(port);
            ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
            // Simulate seedColumnEmptyMaskFromSections marking sky air sy=8..15 known-empty on
            // chunk load
            // BEFORE any L0 terrain section uploads!
            for (int sx = 0; sx < 16; sx++) {
                for (int sz = 0; sz < 16; sz++) {
                    for (int sy = 8; sy < 16; sy++) {
                        l0Mask.setSectionState(sx, sy, sz, true, true);
                    }
                }
            }

            assertFalse(
                    source.hasNonEmptyTerrainInBounds(PackedNodeKey.packLod0(4, 15, 4)),
                    "Unloaded L1 quadrant must consult cached L4 ancestor so empty sky air sy=15 returns false");
            assertTrue(
                    source.hasNonEmptyTerrainInBounds(PackedNodeKey.packLod0(4, 3, 4)),
                    "Unloaded L1 quadrant must still report true for real terrain slice sy=3");

            LodDesiredField.CameraFieldInput cam =
                    new LodDesiredField.CameraFieldInput(
                            128.0, 180.0, 128.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 1.5f, 16, 64,
                            false, 1.0f, 12.0f, 4, -4, 19, false);
            // Frame 1: L4(0, 0, 0) MUST admit immediately as ACTIVE Skeleton Preload despite sky
            // air mask!
            controller.stepFrame(1L, cam, l0Mask, source);
            long l4Tiered =
                    PackedNodeKey.withTier(PackedNodeKey.pack(4, 0, 0, 0), ResidencyTier.SUPER);
            assertTrue(
                    arena.findNodeSlot(l4Tiered) >= 0 && !arena.isNodeHidden(l4Tiered),
                    "Frame 1 must immediately render ACTIVE L4 Skeleton Preload inside RD despite sky-air empty mask");

            // Frame 2: First L0 terrain section (0, 3, 0) lands while L3/L2/L1 are still unloaded
            // ->
            // PARTIAL split must synthesize DERIVED children and skip empty-air octants (sy=8..15)
            // instead of hiding L4 void!
            l0Mask.setSectionState(0, 3, 0, true, false);
            controller.stepFrame(2L, cam, l0Mask, source);
            assertTrue(
                    arena.residentCount() > 1,
                    "Partial L0 upload while L3/L2 are unloaded must split into DERIVED Skeleton Preload children rather than going void");
        }
    }

    @Test
    void packedDeltaXzYU16InvalidatesWhenAsyncSuperPageLoadAdvancesRamLoadGeneration(
            @TempDir Path tempDir) throws Exception {
        int[] pal = {0xFF55AA44};
        int solidW1 = 1 | (3 << QuadData.POROSITY_AO2_SHIFT);
        // Seed page (0,0) with varying heights across chunks so L4 carries non-zero quantized
        // (delta_xz, delta_y).
        try (VclodRegionDiskCache seeder =
                new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast())) {
            seeder.switchWorldScope("sp_delta_ramgen__minecraft:overworld");
            for (int sx = 0; sx < 16; sx += 2) {
                for (int sz = 0; sz < 16; sz += 2) {
                    int sy = ((sx + sz) & 2) == 0 ? 2 : 6;
                    seeder.putEntry(
                            new VclodCodec.RegionEntry(
                                    PackedNodeKey.packLod0(sx, sy, sz),
                                    (byte) 1,
                                    SectionVisibilityBuilder.ALL_VISIBLE,
                                    (byte) 0xF0,
                                    new int[] {(2 << 20) | (7 << 16) | (7 << 12), solidW1},
                                    pal),
                            1L);
                }
            }
            seeder.flushAllSync();
        }

        try (VclodRegionDiskCache reopened =
                new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast())) {
            reopened.switchWorldScope("sp_delta_ramgen__minecraft:overworld");
            VclodPyramidDataSource source = new VclodPyramidDataSource(reopened);
            long l4Key = PackedNodeKey.pack(4, 0, 0, 0);

            // Before async L4 page load: packedDeltaXzYU16 caches 0 (page absent from RAM).
            long dataGenBefore = reopened.pyramidDataGeneration();
            assertEquals(0, source.packedDeltaXzYU16(l4Key));

            // Async L4 disk load completes -> bumps ramLoadGeneration ONLY (pyramidDataGeneration
            // unchanged!).
            reopened.prefetchNearbyL4SkeletonPages(8, 8, 32);
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (reopened.hasPendingAsyncLoads() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(
                    dataGenBefore,
                    reopened.pyramidDataGeneration(),
                    "Read-only L4 load must not bump write-side pyramidDataGeneration");
            assertTrue(
                    source.packedDeltaXzYU16(l4Key) > 0,
                    "packedDeltaXzYU16 must invalidate cached 0 when ramLoadGeneration/readableDataVersion advances");
        }
    }

    @Test
    void partialPersistedWarmQuadrantNeverBlindsSuperNodeCoverageOrEmptySlice(
            @TempDir Path tempDir) {
        int[] pal = {0xFFFFFFFF, 0xFF79C05A};
        // Seed cx in {0,1,4,5,6,7}, cz in [0..7] (>= 24 KiB LZ4-compressed), leaving cx in {2,3}
        // UNPERSISTED inside L2 super-node (0, 0, 0) [cx=0..3, cz=0..3]!
        try (VclodRegionDiskCache seeder =
                new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast())) {
            java.util.Random rng = new java.util.Random(20261230L);
            for (int cz = 0; cz < 8; cz++) {
                for (int cx : new int[] {0, 1, 4, 5, 6, 7}) {
                    for (int sy = 2; sy <= 3; sy++) {
                        int[] quads = new int[256];
                        for (int i = 0; i < 128; i++) {
                            quads[i * 2] =
                                    (2 << 20)
                                            | ((rng.nextInt(8)) << 8)
                                            | ((rng.nextInt(8)) << 4)
                                            | rng.nextInt(8);
                            quads[i * 2 + 1] = (1 + rng.nextInt(0x7FFF)) | (3 << 26);
                        }
                        seeder.putEntry(
                                new VclodCodec.RegionEntry(
                                        PackedNodeKey.packLod0(cx, sy, cz),
                                        (byte) 1,
                                        SectionVisibilityBuilder.ALL_VISIBLE,
                                        (byte) 0xF0,
                                        quads,
                                        pal),
                                1L);
                    }
                }
            }
            seeder.flushAllSync();
            int diskBytes =
                    seeder.pyramidStore().sumLod1CompressedBytesForPage(0, 0)
                            + seeder.pyramidStore().pageCompressedBytes(2, 0, 0);
            assertTrue(
                    diskBytes >= 24 * 1024,
                    "Seeded partial quadrant must exceed 24 KiB warm-defer floor, got "
                            + diskBytes);
        }

        try (VclodRegionDiskCache warm =
                new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast())) {
            warm.loadSuperNodePageSync(2, 0, 0);
            VclodPyramidDataSource source = new VclodPyramidDataSource(warm);
            // Stage brand-new unpersisted column (3, 1) into partially-persisted warm quadrant
            // (0,0).
            VclodCodec.RegionEntry newCol =
                    new VclodCodec.RegionEntry(
                            PackedNodeKey.packLod0(3, 2, 1),
                            (byte) 1,
                            SectionVisibilityBuilder.ALL_VISIBLE,
                            (byte) 0xF0,
                            new int[] {(2 << 20) | (7 << 16) | (7 << 12), 1 | (3 << 26)},
                            pal);
            warm.putColumnAtomic(3, 1, 0, 8, java.util.List.of(newCol), System.nanoTime(), false);

            long l2Zero = PackedNodeKey.fromSection(2, 0, 0, 0);
            assertFalse(
                    source.superNodeCoversFallbackColumn(l2Zero, PackedNodeKey.packLod0(3, 2, 1)),
                    "Unpersisted column (3, 1) must NOT be falsely reported as covered by partial"
                            + " L2(0,0,0)");
            assertFalse(
                    source.isSuperRootConfirmedEmptyAtSlice(PackedNodeKey.pack(2, 0, 0, 2)),
                    "Dirty page must NOT short-circuit isSuperRootConfirmedEmptyAtSlice to true");
            assertTrue(
                    source.superNodeCoversFallbackColumn(l2Zero, PackedNodeKey.packLod0(1, 2, 1)),
                    "Already-persisted column (1, 1) covered by L2(0,0,0) exactCellMask4096 must"
                            + " still return true so coarsening never deadlocks");
        }
    }

    @Test
    void derivedChildUploadRespectsTicketLodLevelInsteadOfFallingThroughToCoarserParent(
            @TempDir Path tempDir) {
        int[] pal = {0xFFFFFFFF, 0xFF79C05A};
        int solidW1 = 1 | (3 << QuadData.POROSITY_AO2_SHIFT);
        try (VclodRegionDiskCache seeder =
                new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast())) {
            seeder.switchWorldScope("derived_lod_pin");
            for (int sy : new int[] {3, 4}) {
                seeder.putEntry(
                        new VclodCodec.RegionEntry(
                                PackedNodeKey.packLod0(0, sy, 0),
                                (byte) 1,
                                SectionVisibilityBuilder.ALL_VISIBLE,
                                (byte) 0xF0,
                                new int[] {(2 << 20) | (7 << 16) | (7 << 12), solidW1},
                                pal),
                        1L);
            }
            seeder.flushAllSync();
        }

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cold =
                        new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast());
                VmaRegionArena arena = new VmaRegionArena(backend, 16_384, 256)) {
            cold.switchWorldScope("derived_lod_pin");
            // Cache ONLY L3 (L2 is intentionally unloaded from VclodSuperNodePageCache).
            cold.loadSuperNodePageSync(3, 0, 0);
            VclodPyramidDataSource source = new VclodPyramidDataSource(cold);
            AdapterHorizonArenaPort port = new AdapterHorizonArenaPort(arena, source);

            long childTiered =
                    PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 4, 0), ResidencyTier.L1_2M);
            UploadTicket lod2DerivedTicket =
                    new UploadTicket(childTiered, 2, 0, false, true, false, 1, 0, 1L);
            HorizonArenaPort.ApplyResult res =
                    port.applyDelta(
                            new CutSetDelta(
                                    1L,
                                    0L,
                                    List.of(lod2DerivedTicket),
                                    new long[0],
                                    new long[0],
                                    new long[0]));
            assertEquals(
                    HorizonArenaPort.ApplyResult.OUTCOME_MISSING_LRU,
                    res.outcomeAt(0),
                    "Derived ticket pinned to lodLevel=2 must NOT silently fall through to L3 and"
                            + " upload mismatched lodLevel=3 into GPU VRAM");
            assertEquals(
                    -1,
                    arena.findNodeSlot(childTiered),
                    "Mismatched L3 payload must not occupy slot for lodLevel=2 derived ticket");
        }
    }
}
