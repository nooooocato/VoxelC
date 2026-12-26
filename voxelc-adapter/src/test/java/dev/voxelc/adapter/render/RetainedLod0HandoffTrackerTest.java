package dev.voxelc.adapter.render;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.lod.AdapterHorizonArenaPort;
import dev.voxelc.adapter.lod.VclodPyramidDataSource;
import dev.voxelc.adapter.storage.Lz4BlockCompressor;
import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaBufferFactory;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.control.ColumnEmptyMaskTable;
import dev.voxelc.lod.control.LodDesiredField;
import dev.voxelc.lod.control.NestedMonotoneResidencyController;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.ResidencyTier;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Targeted regression tests for Track L-4 real-GPU defects in {@link RetainedLod0HandoffTracker},
 * {@link SectionResidencyCoordinator}, and {@link WorldStreamingStage1Coordinator}:
 *
 * <ol>
 *   <li>Teleporting past {@code liveRd + 6} or stranding a column past {@code r1Blocks} without a
 *       rolled {@code SUPER} parent immediately evicts {@code L0_LIVE} with {@code staleL0 == 0};
 *   <li>Waiting on async {@code L1} baking or sitting in swap-retry backoff produces strictly
 *       {@code 0} {@code l0Mask.mutationVersion()} bumps per frame (preventing full-grid solver
 *       thrash), while empty/tombstone, max-retry, and timed-out columns evict cleanly;
 *   <li>{@link WorldStreamingStage1Coordinator#isHorizonNearPending} / {@link
 *       RetainedLod0HandoffTracker#hasSwapReadyColumns} keeps settling pending until in-range
 *       retained {@code L0 -> L1} swaps finish;
 *   <li>{@link SectionResidencyCoordinator#evictRetentionSectionsIfDue} keeps ordinary {@code
 *       L0_LIVE} strictly bounded to {@code liveRd + 2} and exempts ONLY explicitly retained
 *       columns within {@code liveRd + 6}.
 * </ol>
 */
final class RetainedLod0HandoffTrackerTest {

    private static VclodCodec.RegionEntry makeLod1Entry(int sx, int sy, int sz, int quadCount) {
        int[] quads = new int[quadCount * 2];
        for (int i = 0; i < quadCount; i++) {
            int x = (i * 2) & 14;
            int y = ((i >>> 3) * 2) & 14;
            int z = ((i >>> 6) * 2) & 14;
            quads[i * 2] =
                    QuadData.packWord0Raw(x, y, z, 2, 2, QuadDirection.UP.dir(), 0xF0, false);
            quads[i * 2 + 1] = QuadData.packWord1Raw(5 + (i & 3), false, false, 0, 1, 0);
        }
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(sx, sy, sz),
                (byte) 1,
                SectionVisibilityBuilder.ALL_VISIBLE,
                (byte) 0xF0,
                quads,
                new int[] {0xFFFFFFFF, 0xFF79C05A},
                new int[0],
                (byte) 0x0F,
                new byte[0],
                false);
    }

    private static VclodCodec.RegionEntry makeEmptyLod1Tombstone(int sx, int sy, int sz) {
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(sx, sy, sz),
                (byte) 1,
                SectionVisibilityBuilder.ALL_VISIBLE,
                (byte) 0xF0,
                new int[0],
                new int[0],
                new int[0],
                (byte) 0,
                new byte[0],
                false);
    }

    private static SectionUploadPayload makeLiveLod0Payload(
            int sx, int sy, int sz, long frameIndex, int camSecX, int camSecZ) {
        int quadCount = 4;
        ByteBuffer vq = ByteBuffer.allocate(quadCount * 8).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < quadCount; i++) {
            vq.putInt(
                    QuadData.packWord0Raw(
                            i & 15, (i >>> 4) & 15, 0, 1, 1, QuadDirection.UP.dir(), 0xF0, false));
            vq.putInt(QuadData.packWord1Raw(5, false, false, 0, 0, 0));
        }
        vq.flip();
        return SectionUploadPayload.builder(
                        new VmaRegionArena.SectionKey(sx, sy, sz),
                        frameIndex,
                        _ -> true,
                        k -> Math.max(Math.abs(k.sx() - camSecX), Math.abs(k.sz() - camSecZ)))
                .residencyTier(ResidencyTier.L0_LIVE)
                .lodLevel(0)
                .voxelQuads(vq, quadCount)
                .visibilityMask(SectionVisibilityBuilder.ALL_VISIBLE)
                .build();
    }

    private static RetainedLod0HandoffTracker.ArenaBridge realBridge(
            VmaRegionArena arena,
            AdapterHorizonArenaPort port,
            NestedMonotoneResidencyController controller,
            VclodPyramidDataSource source) {
        return new RetainedLod0HandoffTracker.ArenaBridge() {
            @Override
            public double maxArenaPoolUtilization() {
                return arena.maxPoolUtilization();
            }

            @Override
            public int evictRetainedLod0UnderPressure(
                    long frameIndex,
                    int liveRdDist,
                    int maxVictimSections,
                    float[] frustumPlanes,
                    double camX,
                    double camY,
                    double camZ) {
                int cX = Math.floorDiv((int) Math.floor(camX), 16);
                int cZ = Math.floorDiv((int) Math.floor(camZ), 16);
                return arena.evictRetainedLod0UnderPressure(
                        frameIndex,
                        liveRdDist,
                        maxVictimSections,
                        nk ->
                                frustumPlanes != null
                                        && SectionFrustumCuller.intersectsNode(
                                                frustumPlanes, nk, camX, camY, camZ),
                        (sx, sy, sz) -> Math.max(Math.abs(sx - cX), Math.abs(sz - cZ)));
            }

            @Override
            public void evictChunkColumn(int cx, int cz) {
                arena.evictChunkColumn(cx, cz);
            }

            @Override
            public boolean evictLod0Section(int sx, int sy, int sz) {
                return arena.evictNode(
                        PackedNodeKey.withTier(
                                PackedNodeKey.packLod0(sx, sy, sz), ResidencyTier.L0_LIVE));
            }

            @Override
            public NestedMonotoneResidencyController.StepResult stepHorizonResidency(
                    long frameIndex,
                    LodDesiredField.CameraFieldInput fieldInput,
                    ColumnEmptyMaskTable mask,
                    boolean streamingFrozen) {
                port.updateCameraChunk(
                        Math.floorDiv((int) Math.floor(fieldInput.camX()), 16),
                        Math.floorDiv((int) Math.floor(fieldInput.camZ()), 16));
                return controller.stepFrame(frameIndex, fieldInput, mask, source);
            }

            @Override
            public boolean isNodeActiveInArena(long tieredNodeKey) {
                int slot = arena.findNodeSlot(tieredNodeKey);
                return slot >= 0 && !arena.isSlotHidden(slot);
            }
        };
    }

    @Test
    void teleportPastLiveRdPlusSixAndUncoveredBeyondR1EvictsStrandedRetainedLod0WithZeroStale(
            @TempDir Path tempDir) {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(65_536, 8_192, 256, 256, 256);
        try (VclodRegionDiskCache diskCache =
                        new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast());
                VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            VclodPyramidDataSource source = new VclodPyramidDataSource(diskCache);
            AdapterHorizonArenaPort port = new AdapterHorizonArenaPort(arena, source);
            NestedMonotoneResidencyController controller =
                    new NestedMonotoneResidencyController(port);
            ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
            RetainedLod0HandoffTracker tracker = new RetainedLod0HandoffTracker();
            RetainedLod0HandoffTracker.ArenaBridge bridge =
                    realBridge(arena, port, controller, source);

            // Part A: Retain column (-17, -8) while near camera, then teleport so it sits at
            // cheb=36 > liveRd(8)+6.
            assertTrue(arena.uploadSection(makeLiveLod0Payload(-17, 3, -8, 1L, -10, -8)) != null);
            l0Mask.setSectionState(-17, 3, -8, true, false);
            tracker.retainUnloadedColumn(-17, -8);
            diskCache.putColumnAtomic(-17, -8, 0, 7, List.of(makeLod1Entry(-17, 3, -8, 4)), 1_000L);

            LodDesiredField.CameraFieldInput teleportedCam =
                    new LodDesiredField.CameraFieldInput(
                            19 * 16.0 + 8.0,
                            72.0,
                            -8 * 16.0 + 8.0,
                            1.0,
                            0.0,
                            0.0,
                            70.0f,
                            70.0f,
                            720,
                            1.5f,
                            8,
                            64,
                            false,
                            1.0f,
                            12.0f,
                            4,
                            0,
                            7,
                            true,
                            1.0f);
            tracker.reconcileAndStepHorizon(
                    1L,
                    teleportedCam,
                    8,
                    64,
                    null,
                    false,
                    false,
                    diskCache,
                    l0Mask,
                    bridge,
                    (_, _) -> false,
                    (_, _) -> false);

            assertFalse(
                    arena.containsSection(-17, 3, -8),
                    "Teleporting past liveRd+6 must immediately evict stranded retained L0_LIVE (staleL0 == 0)");
            assertFalse(
                    l0Mask.isColumnLiveLoaded(-17, -8),
                    "Teleported stranded L0 column must clear its l0Mask immediately");
            assertEquals(0, tracker.retainedCount());

            // Part B: Reproduce Lane 2 submergedSeafloor col (-14, -14) at cheb=14 <= 8+6,
            // dist=300m > r1Blocks,
            // with L1 in RAM but NO rolled LOD 4 super-node on disk -> must evict cleanly instead
            // of looping forever.
            assertTrue(arena.uploadSection(makeLiveLod0Payload(-14, 3, -14, 2L, 0, 0)) != null);
            l0Mask.setSectionState(-14, 3, -14, true, false);
            tracker.retainUnloadedColumn(-14, -14);
            diskCache.putColumnAtomic(
                    -14, -14, 0, 7, List.of(makeLod1Entry(-14, 3, -14, 4)), 2_000L);

            LodDesiredField.CameraFieldInput originCam =
                    new LodDesiredField.CameraFieldInput(
                            8.0, 72.0, 8.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 480, 2.0f, 8, 64, false,
                            1.0f, 12.0f, 4, 0, 7, true, 1.0f);
            LodDesiredField.BaselineRingRadii radii =
                    LodDesiredField.solveBaselineRingRadii(originCam);
            assertTrue(
                    Math.hypot(14 * 16.0, 14 * 16.0) > radii.r1Blocks(),
                    "Test geometry must place (-14, -14) beyond r1Blocks=" + radii.r1Blocks());

            tracker.reconcileAndStepHorizon(
                    2L,
                    originCam,
                    8,
                    64,
                    null,
                    false,
                    false,
                    diskCache,
                    l0Mask,
                    bridge,
                    (_, _) -> false,
                    (_, _) -> false);

            assertFalse(
                    arena.containsSection(-14, 3, -14),
                    "Column beyond r1Blocks lacking a rolled SUPER parent must evict immediately (staleL0 == 0)");
            assertFalse(l0Mask.isColumnLiveLoaded(-14, -14));
            assertEquals(0, tracker.retainedCount());
        }
    }

    @Test
    void awaitingAsyncBakeAndSwapRetryBackoffCauseZeroL0MaskMutationBumpsAndEvictEmptyOrTimedOut(
            @TempDir Path tempDir) {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(65_536, 8_192, 128, 128, 128);
        try (VclodRegionDiskCache diskCache =
                        new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast());
                VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
            RetainedLod0HandoffTracker tracker = new RetainedLod0HandoffTracker();

            // Stub bridge where horizon never covers the target column so we can test zero-thrash
            // backoff & retry cap.
            RetainedLod0HandoffTracker.ArenaBridge uncoveredBridge =
                    new RetainedLod0HandoffTracker.ArenaBridge() {
                        @Override
                        public double maxArenaPoolUtilization() {
                            return arena.maxPoolUtilization();
                        }

                        @Override
                        public int evictRetainedLod0UnderPressure(
                                long f, int rd, int maxV, float[] p, double x, double y, double z) {
                            return 0;
                        }

                        @Override
                        public void evictChunkColumn(int cx, int cz) {
                            arena.evictChunkColumn(cx, cz);
                        }

                        @Override
                        public boolean evictLod0Section(int sx, int sy, int sz) {
                            return arena.evictNode(
                                    PackedNodeKey.withTier(
                                            PackedNodeKey.packLod0(sx, sy, sz),
                                            ResidencyTier.L0_LIVE));
                        }

                        @Override
                        public NestedMonotoneResidencyController.StepResult stepHorizonResidency(
                                long f,
                                LodDesiredField.CameraFieldInput in,
                                ColumnEmptyMaskTable m,
                                boolean frozen) {
                            return null;
                        }

                        @Override
                        public boolean isNodeActiveInArena(long tieredNodeKey) {
                            return false;
                        }
                    };

            // Seed unrelated data so hasAnyKnownHorizonData() == true.
            diskCache.putColumnAtomic(20, 0, 0, 7, List.of(makeLod1Entry(20, 4, 0, 2)), 500L);

            LodDesiredField.CameraFieldInput cam =
                    new LodDesiredField.CameraFieldInput(
                            8.0, 72.0, 8.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 1.5f, 8, 32, false,
                            1.0f, 12.0f, 4, 0, 7, true, 1.0f);

            // (a) Waiting on async L1 bake must cause strictly 0 l0Mask.mutationVersion() bumps per
            // frame.
            assertTrue(arena.uploadSection(makeLiveLod0Payload(10, 4, 0, 1L, 0, 0)) != null);
            l0Mask.setSectionState(10, 4, 0, true, false);
            tracker.retainUnloadedColumn(10, 0);
            long verBeforeAwait = l0Mask.mutationVersion();
            for (long f = 1L; f <= 10L; f++) {
                tracker.reconcileAndStepHorizon(
                        f,
                        cam,
                        8,
                        32,
                        null,
                        false,
                        false,
                        diskCache,
                        l0Mask,
                        uncoveredBridge,
                        (_, _) -> false,
                        (_, _) -> true);
            }
            assertEquals(
                    verBeforeAwait,
                    l0Mask.mutationVersion(),
                    "Waiting on async L1 bake must cause strictly 0 l0Mask.mutationVersion() bumps");
            assertTrue(tracker.isRetained(10, 0));

            // (b) Timeout safety valve at MAX_AWAIT_BAKE_FRAMES evicts stuck async-bake column
            // cleanly.
            tracker.reconcileAndStepHorizon(
                    1L + RetainedLod0HandoffTracker.MAX_AWAIT_BAKE_FRAMES,
                    cam,
                    8,
                    32,
                    null,
                    false,
                    false,
                    diskCache,
                    l0Mask,
                    uncoveredBridge,
                    (_, _) -> false,
                    (_, _) -> true);
            assertEquals(
                    0,
                    tracker.retainedCount(),
                    "Retained column exceeding MAX_AWAIT_BAKE_FRAMES must evict cleanly");
            assertFalse(arena.containsSection(10, 4, 0));
            assertFalse(l0Mask.isColumnLiveLoaded(10, 0));

            // (c) All-air/tombstone VCLOD column evicts L0_LIVE immediately on first check.
            assertTrue(arena.uploadSection(makeLiveLod0Payload(9, 4, 0, 200L, 0, 0)) != null);
            l0Mask.setSectionState(9, 4, 0, true, false);
            tracker.retainUnloadedColumn(9, 0);
            diskCache.putColumnAtomic(9, 0, 0, 7, List.of(makeEmptyLod1Tombstone(9, 4, 0)), 2_000L);
            tracker.reconcileAndStepHorizon(
                    200L,
                    cam,
                    8,
                    32,
                    null,
                    false,
                    false,
                    diskCache,
                    l0Mask,
                    uncoveredBridge,
                    (_, _) -> false,
                    (_, _) -> false);
            assertEquals(
                    0,
                    tracker.retainedCount(),
                    "All-air/tombstone VCLOD column must evict retained L0_LIVE immediately");
            assertFalse(arena.containsSection(9, 4, 0));

            // (d) Incomplete swap within liveRd+2 enters SWAP_RETRY_BACKOFF_FRAMES cooldown
            // (0 l0Mask bumps during cooldown) and evicts cleanly after MAX_SWAP_RETRY_ATTEMPTS
            // failed attempts.
            assertTrue(arena.uploadSection(makeLiveLod0Payload(10, 4, 0, 300L, 0, 0)) != null);
            l0Mask.setSectionState(10, 4, 0, true, false);
            tracker.retainUnloadedColumn(10, 0);
            diskCache.putColumnAtomic(10, 0, 0, 7, List.of(makeLod1Entry(10, 4, 0, 4)), 3_000L);

            // Attempt 1 on frame 300 -> fails coverage, restores l0Mask, schedules backoff until
            // 306.
            tracker.reconcileAndStepHorizon(
                    300L,
                    cam,
                    8,
                    32,
                    null,
                    false,
                    false,
                    diskCache,
                    l0Mask,
                    uncoveredBridge,
                    (_, _) -> false,
                    (_, _) -> false);
            assertTrue(tracker.isRetained(10, 0));
            long verAfterFirstAttempt = l0Mask.mutationVersion();

            // Frames 301..305 inside backoff window -> strictly 0 l0Mask mutation bumps!
            for (long f = 301L;
                    f < 300L + RetainedLod0HandoffTracker.SWAP_RETRY_BACKOFF_FRAMES;
                    f++) {
                tracker.reconcileAndStepHorizon(
                        f,
                        cam,
                        8,
                        32,
                        null,
                        false,
                        false,
                        diskCache,
                        l0Mask,
                        uncoveredBridge,
                        (_, _) -> false,
                        (_, _) -> false);
            }
            assertEquals(
                    verAfterFirstAttempt,
                    l0Mask.mutationVersion(),
                    "Swap-retry backoff frames must cause strictly 0 l0Mask.mutationVersion() bumps");

            // Advance through remaining attempts -> clean eviction at MAX_SWAP_RETRY_ATTEMPTS.
            for (int attempt = 2;
                    attempt <= RetainedLod0HandoffTracker.MAX_SWAP_RETRY_ATTEMPTS;
                    attempt++) {
                long f =
                        300L
                                + (attempt - 1L)
                                        * RetainedLod0HandoffTracker.SWAP_RETRY_BACKOFF_FRAMES;
                tracker.reconcileAndStepHorizon(
                        f,
                        cam,
                        8,
                        32,
                        null,
                        false,
                        false,
                        diskCache,
                        l0Mask,
                        uncoveredBridge,
                        (_, _) -> false,
                        (_, _) -> false);
            }
            assertEquals(
                    0,
                    tracker.retainedCount(),
                    "Repeatedly uncoverable retained column must evict cleanly after MAX_SWAP_RETRY_ATTEMPTS");
            assertFalse(arena.containsSection(10, 4, 0));
            assertFalse(l0Mask.isColumnLiveLoaded(10, 0));
        }
    }

    @Test
    void settledHorizonNearPendingWaitsForReadyRetainedSwapsAndClearsOnceSwapped(
            @TempDir Path tempDir) {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(65_536, 8_192, 256, 256, 256);
        try (VclodRegionDiskCache diskCache =
                        new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast());
                VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            VclodPyramidDataSource source = new VclodPyramidDataSource(diskCache);
            AdapterHorizonArenaPort port = new AdapterHorizonArenaPort(arena, source);
            NestedMonotoneResidencyController controller =
                    new NestedMonotoneResidencyController(port);
            ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
            RetainedLod0HandoffTracker tracker = new RetainedLod0HandoffTracker();
            RetainedLod0HandoffTracker.ArenaBridge bridge =
                    realBridge(arena, port, controller, source);

            // Retained column (10, 4, 0) already has ready L1 data in RAM -> pending must report
            // true!
            assertTrue(arena.uploadSection(makeLiveLod0Payload(10, 4, 0, 1L, 0, 0)) != null);
            l0Mask.setSectionState(10, 4, 0, true, false);
            tracker.retainUnloadedColumn(10, 0);
            diskCache.putColumnAtomic(10, 0, 0, 7, List.of(makeLod1Entry(10, 4, 0, 4)), 1_000L);

            assertTrue(
                    tracker.hasSwapReadyColumns(diskCache),
                    "hasSwapReadyColumns must report true while ready L1 handoff is queued");
            assertTrue(
                    WorldStreamingStage1Coordinator.isHorizonNearPending(
                            false,
                            false,
                            false,
                            0.1,
                            0,
                            0,
                            tracker.retainedCount() > 0 || tracker.hasSwapReadyColumns(diskCache)),
                    "isHorizonNearPending must stay true until ready retained L0 -> L1 swaps complete");

            LodDesiredField.CameraFieldInput cam =
                    new LodDesiredField.CameraFieldInput(
                            8.0, 72.0, 8.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 1.5f, 8, 32, false,
                            1.0f, 12.0f, 4, 0, 7, true, 1.0f);
            tracker.reconcileAndStepHorizon(
                    1L,
                    cam,
                    8,
                    32,
                    null,
                    false,
                    false,
                    diskCache,
                    l0Mask,
                    bridge,
                    (_, _) -> false,
                    (_, _) -> false);

            assertEquals(0, tracker.retainedCount());
            assertFalse(tracker.hasSwapReadyColumns(diskCache));
            assertFalse(
                    WorldStreamingStage1Coordinator.isHorizonNearPending(
                            false,
                            false,
                            false,
                            0.1,
                            0,
                            0,
                            tracker.retainedCount() > 0 || tracker.hasSwapReadyColumns(diskCache)),
                    "isHorizonNearPending must clear to false once retained L0 -> L1 swaps finish");
        }
    }

    @Test
    void
            evictRetentionSectionsIfDueBoundsOrdinaryLod0ToLiveRdPlusTwoAndExemptsOnlyTrackedRetainedColumns() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(65_536, 8_192, 256, 256, 256);
        try (VmaRegionArena arena = new VmaRegionArena(backend, cap);
                SectionResidencyCoordinator coordinator =
                        new SectionResidencyCoordinator(new SectionCompileHooks())) {
            coordinator.bindArenaForTest(arena);
            RetainedLod0HandoffTracker tracker = new RetainedLod0HandoffTracker();
            // Explicitly track only columns (12, 0) [within liveRd+MAX_RETAIN_MARGIN_CHUNKS] and
            // (22, 0) [past liveRd+MAX_RETAIN_MARGIN_CHUNKS];
            // leave ordinary L0_LIVE column (0, 12) [cheb=12 > liveRd+2] UNTRACKED!
            int pastMaxRetainCx = 8 + RetainedLod0HandoffTracker.MAX_RETAIN_MARGIN_CHUNKS + 2;
            tracker.retainUnloadedColumn(12, 0);
            tracker.retainUnloadedColumn(pastMaxRetainCx, 0);
            coordinator.setStreamingOutcomeListeners(
                    null,
                    new SectionResidencyCoordinator.ArenaEvictionListener() {
                        @Override
                        public void onArenaSectionEvicted(
                                int sx, int sy, int sz, VmaRegionArena.EvictionReason reason) {}

                        @Override
                        public boolean isRetainedLod0Column(int cx, int cz) {
                            return tracker.isRetained(cx, cz);
                        }
                    });

            // Upload all three at frame 1 so by frame 300 all exceed HOT_SECTION_PROTECTION_FRAMES
            // (180).
            assertTrue(arena.uploadSection(makeLiveLod0Payload(0, 4, 12, 1L, 0, 0)) != null);
            assertTrue(arena.uploadSection(makeLiveLod0Payload(12, 4, 0, 1L, 0, 0)) != null);
            assertTrue(
                    arena.uploadSection(makeLiveLod0Payload(pastMaxRetainCx, 4, 0, 1L, 0, 0))
                            != null);
            assertTrue(arena.maxPoolUtilization() < VmaRegionArena.PRESSURE_LOW_WATER);

            ConfigTable cfg = ConfigTable.defaults();
            cfg.setInt(ConfigKey.MAX_FRUSTUM_DISTANCE, 64, ConfigKey.LAYER_SESSION);
            // liveRdChunks = 8 -> maxLod0Dist = 10, maxRetainedLod0Dist = 8 +
            // MAX_RETAIN_MARGIN_CHUNKS (never blindly retentionDist = 67!).
            coordinator.evictRetentionSectionsIfDue(300L, cfg, 8, null, 8.0, 72.0, 8.0, false);

            assertFalse(
                    arena.containsSection(0, 4, 12),
                    "Ordinary untracked L0_LIVE at cheb=12 (> liveRd+2) must be evicted even below 75% VRAM");
            assertTrue(
                    arena.containsSection(12, 4, 0),
                    "Explicitly retained L0_LIVE at cheb=12 (<= liveRd+MAX_RETAIN_MARGIN_CHUNKS) must be exempted below 75% VRAM");
            assertFalse(
                    arena.containsSection(pastMaxRetainCx, 4, 0),
                    "Even tracked retained L0_LIVE past liveRd+MAX_RETAIN_MARGIN_CHUNKS must be evicted");

            // Hot in-frustum L0_LIVE must NOT be ripped before L1 handoff or grace expiry (avoiding
            // visible moats),
            // while aging past HOT_SECTION_PROTECTION_FRAMES still evicts untracked outer L0_LIVE
            // cleanly.
            assertTrue(arena.uploadSection(makeLiveLod0Payload(14, 4, 0, 301L, 0, 0)) != null);
            assertTrue(arena.uploadSection(makeLiveLod0Payload(13, 4, 0, 301L, 0, 0)) != null);
            tracker.retainUnloadedColumn(13, 0);
            float[] allInFrustumPlanes = new float[24];
            for (int p = 0; p < 6; p++) {
                allInFrustumPlanes[p * 4 + 3] = 1_000_000.0f;
            }
            coordinator.evictRetentionSectionsIfDue(
                    310L, cfg, 8, allInFrustumPlanes, -8.0, 72.0, 8.0, false);
            assertTrue(
                    arena.containsSection(14, 4, 0),
                    "Hot in-frustum L0_LIVE must not be hard-ripped before L1 handoff or grace expiry");
            assertTrue(
                    arena.containsSection(13, 4, 0),
                    "Tracked retained L0_LIVE at cheb=liveRd+6 (14) must remain protected");
            coordinator.evictRetentionSectionsIfDue(
                    301L + VmaRegionArena.HOT_SECTION_PROTECTION_FRAMES,
                    cfg,
                    8,
                    allInFrustumPlanes,
                    -24.0,
                    72.0,
                    8.0,
                    false);
            assertFalse(
                    arena.containsSection(14, 4, 0),
                    "Aged untracked L0_LIVE past liveRd+2 must evict once grace expires");
        }
    }

    @Test
    void
            teleportEvictsStaleLod0ImmediatelyBypassingHotProtectionAndWarmColumnsNeverRetainPastLiveRdPlus2(
                    @TempDir Path tempDir) {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(65_536, 8_192, 256, 256, 256);
        try (VclodRegionDiskCache diskCache =
                        new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast());
                VmaRegionArena arena = new VmaRegionArena(backend, cap);
                SectionResidencyCoordinator coordinator =
                        new SectionResidencyCoordinator(new SectionCompileHooks())) {
            VclodPyramidDataSource source = new VclodPyramidDataSource(diskCache);
            AdapterHorizonArenaPort port = new AdapterHorizonArenaPort(arena, source);
            NestedMonotoneResidencyController controller =
                    new NestedMonotoneResidencyController(port);
            ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
            RetainedLod0HandoffTracker tracker = new RetainedLod0HandoffTracker();
            RetainedLod0HandoffTracker.ArenaBridge bridge =
                    realBridge(arena, port, controller, source);

            // (1) Warm column (11, 0) at cheb = liveRd + 3 (= 11) with loaded L1 data must NEVER
            // stay retained.
            // Cold column (12, 0) at cheb = 12 without loaded L1 (in-flight bake) MAY stay retained
            // while stationary.
            diskCache.putColumnAtomic(11, 0, 0, 7, List.of(makeLod1Entry(11, 4, 0, 4)), 1_000L);
            assertTrue(arena.uploadSection(makeLiveLod0Payload(11, 4, 0, 1L, 0, 0)) != null);
            assertTrue(arena.uploadSection(makeLiveLod0Payload(12, 4, 0, 1L, 0, 0)) != null);
            l0Mask.setSectionState(11, 4, 0, true, false);
            l0Mask.setSectionState(12, 4, 0, true, false);
            tracker.retainUnloadedColumn(11, 0);
            tracker.retainUnloadedColumn(12, 0);

            LodDesiredField.CameraFieldInput originCam =
                    new LodDesiredField.CameraFieldInput(
                            8.0, 72.0, 8.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 1.5f, 8, 32, false,
                            1.0f, 12.0f, 4, 0, 7, true, 1.0f);
            tracker.reconcileAndStepHorizon(
                    1L,
                    originCam,
                    8,
                    32,
                    null,
                    false,
                    false,
                    diskCache,
                    l0Mask,
                    bridge,
                    (_, _) -> false,
                    (cx, cz) -> cx == 12 && cz == 0);
            assertFalse(
                    tracker.isRetained(11, 0),
                    "Warm column with loaded L1 at cheb >= liveRd+3 must be evicted immediately (staleL0 == 0)");
            assertFalse(arena.containsSection(11, 4, 0));
            assertFalse(l0Mask.isColumnLiveLoaded(11, 0));
            assertTrue(
                    tracker.isRetained(12, 0),
                    "Cold column genuinely awaiting in-flight L1 bake at cheb=12 stays retained while stationary");

            // (2) Camera teleport >= 64 m immediately evicts even in-flight cold retained columns
            // at cheb >= liveRd+3!
            LodDesiredField.CameraFieldInput teleportedCam =
                    new LodDesiredField.CameraFieldInput(
                            -72.0, 72.0, 8.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 1.5f, 8, 32, false,
                            1.0f, 12.0f, 4, 0, 7, true, 1.0f);
            tracker.reconcileAndStepHorizon(
                    2L,
                    teleportedCam,
                    8,
                    32,
                    null,
                    false,
                    false,
                    diskCache,
                    l0Mask,
                    bridge,
                    (_, _) -> false,
                    (cx, cz) -> cx == 12 && cz == 0);
            assertEquals(
                    0,
                    tracker.retainedCount(),
                    "Teleport >= 64 m must immediately evict retained columns at cheb >= liveRd+3");
            assertFalse(arena.containsSection(12, 4, 0));
            assertFalse(l0Mask.isColumnLiveLoaded(12, 0));

            // (3) SectionResidencyCoordinator bypasses HOT_SECTION_PROTECTION_FRAMES on teleport
            // (>= 64 m)
            // even for freshly-uploaded in-frustum L0_LIVE sections (idleFrames == 1)!
            coordinator.bindArenaForTest(arena);
            ConfigTable cfg = ConfigTable.defaults();
            cfg.setInt(ConfigKey.MAX_FRUSTUM_DISTANCE, 64, ConfigKey.LAYER_SESSION);
            float[] allVisiblePlanes = new float[SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];
            for (int p = 0; p < 6; p++) {
                allVisiblePlanes[p * 4 + 3] = 1_000_000.0f;
            }
            // Frame 10 at x=160 (chunk 10): upload fresh hot L0_LIVE at chunk (10, 4, 0).
            assertTrue(arena.uploadSection(makeLiveLod0Payload(10, 4, 0, 10L, 10, 0)) != null);
            coordinator.evictRetentionSectionsIfDue(
                    10L, cfg, 8, allVisiblePlanes, 168.0, 72.0, 8.0, false);
            assertTrue(arena.containsSection(10, 4, 0));

            // Frame 11: teleport 200 m back to x=-32 (chunk -2 -> cheb(10, -2) = 12 >=
            // liveRd+3=11),
            // with chunk (10, 4, 0) in-frustum and idleFrames == 1 << HOT_SECTION_PROTECTION_FRAMES
            // (180)!
            coordinator.evictRetentionSectionsIfDue(
                    11L, cfg, 8, allVisiblePlanes, -24.0, 72.0, 8.0, false);
            assertFalse(
                    arena.containsSection(10, 4, 0),
                    "Teleport >= 64 m must bypass HOT_SECTION_PROTECTION_FRAMES and sweep stale in-frustum L0_LIVE");
        }
    }

    @Test
    void activeFlightRetainsBakedLod0UpToLiveRdPlusFourUntilL1UploadsInVram(@TempDir Path tempDir) {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(65_536, 8_192, 256, 256, 256);
        try (VclodRegionDiskCache diskCache =
                        new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast());
                VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            VclodPyramidDataSource source = new VclodPyramidDataSource(diskCache);
            AdapterHorizonArenaPort port = new AdapterHorizonArenaPort(arena, source);
            NestedMonotoneResidencyController controller =
                    new NestedMonotoneResidencyController(port);
            ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
            RetainedLod0HandoffTracker tracker = new RetainedLod0HandoffTracker();
            RetainedLod0HandoffTracker.ArenaBridge bridge =
                    realBridge(arena, port, controller, source);

            // Column (12, 0) at cheb = liveRd(8) + 4 (= 12) finishes baking L1 in RAM during 45 m/s
            // flight!
            diskCache.putColumnAtomic(12, 0, 0, 7, List.of(makeLod1Entry(12, 4, 0, 4)), 1_000L);
            assertTrue(arena.uploadSection(makeLiveLod0Payload(12, 4, 0, 1L, 0, 0)) != null);
            l0Mask.setSectionState(12, 4, 0, true, false);
            tracker.retainUnloadedColumn(12, 0);

            LodDesiredField.CameraFieldInput flyingCam =
                    new LodDesiredField.CameraFieldInput(
                            8.0, 72.0, 8.0, -1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 1.5f, 8, 32, false,
                            1.0f, 12.0f, 4, 0, 7, true, 1.0f);
            // Active 45 m/s backward flight: MUST hand off atomically to L1_2M in VRAM (0-frame
            // gap!)
            // instead of evicting L0 before L1 uploads!
            tracker.reconcileAndStepHorizon(
                    1L,
                    flyingCam,
                    8,
                    32,
                    null,
                    false,
                    false,
                    45.0,
                    diskCache,
                    l0Mask,
                    bridge,
                    (_, _) -> false,
                    (_, _) -> false);

            long expectedL1 =
                    PackedNodeKey.withTier(PackedNodeKey.packLod0(12, 4, 0), ResidencyTier.L1_2M);
            assertTrue(
                    bridge.isNodeActiveInArena(expectedL1),
                    "Active flight at cheb=liveRd+4 must upload L1_2M into VRAM atomically on handoff frame");
            assertFalse(
                    arena.containsSection(12, 4, 0),
                    "L0_LIVE must evict cleanly on the exact same frame L1_2M becomes active in VRAM");
            // Column (15, 0) at cheb = liveRd(8) + 7 (<= MOVING_WARM_RETAIN_MARGIN_CHUNKS=8) also
            // hands off
            // atomically without premature eviction during active flight!
            diskCache.putColumnAtomic(15, 0, 0, 7, List.of(makeLod1Entry(15, 4, 0, 4)), 1_500L);
            assertTrue(arena.uploadSection(makeLiveLod0Payload(15, 4, 0, 2L, 0, 0)) != null);
            l0Mask.setSectionState(15, 4, 0, true, false);
            tracker.retainUnloadedColumn(15, 0);
            tracker.reconcileAndStepHorizon(
                    2L,
                    flyingCam,
                    8,
                    32,
                    null,
                    false,
                    false,
                    45.0,
                    diskCache,
                    l0Mask,
                    bridge,
                    (_, _) -> false,
                    (_, _) -> false);
            long expectedL1Far =
                    PackedNodeKey.withTier(PackedNodeKey.packLod0(15, 4, 0), ResidencyTier.L1_2M);
            assertTrue(
                    bridge.isNodeActiveInArena(expectedL1Far),
                    "Active flight at cheb=liveRd+7 (<=8) must hand off atomically to L1_2M without premature eviction");
            assertFalse(arena.containsSection(15, 4, 0));
            assertEquals(0, tracker.retainedCount());
        }
    }

    @Test
    void
            smoothFlightHoldsActiveWindowAcrossPoseStepsAndRetriesPastAttemptFourWithoutPrematureLod0Eviction(
                    @TempDir Path tempDir) {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(65_536, 8_192, 256, 256, 256);
        try (VclodRegionDiskCache diskCache =
                        new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast());
                VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
            RetainedLod0HandoffTracker tracker = new RetainedLod0HandoffTracker();
            final boolean[] l1UploadedInVram = {false};
            RetainedLod0HandoffTracker.ArenaBridge congestedBridge =
                    new RetainedLod0HandoffTracker.ArenaBridge() {
                        @Override
                        public double maxArenaPoolUtilization() {
                            return 0.25;
                        }

                        @Override
                        public int evictRetainedLod0UnderPressure(
                                long frameIndex,
                                int liveRdDist,
                                int maxVictimSections,
                                float[] frustumPlanes,
                                double camX,
                                double camY,
                                double camZ) {
                            return 0;
                        }

                        @Override
                        public void evictChunkColumn(int cx, int cz) {
                            arena.evictChunkColumn(cx, cz);
                        }

                        @Override
                        public boolean evictLod0Section(int sx, int sy, int sz) {
                            return arena.evictSection(new VmaRegionArena.SectionKey(sx, sy, sz));
                        }

                        @Override
                        public NestedMonotoneResidencyController.StepResult stepHorizonResidency(
                                long frameIndex,
                                LodDesiredField.CameraFieldInput fieldInput,
                                ColumnEmptyMaskTable mask,
                                boolean streamingFrozen) {
                            return null;
                        }

                        @Override
                        public boolean isNodeActiveInArena(long tieredNodeKey) {
                            return l1UploadedInVram[0];
                        }
                    };

            // Column (12, 0) at cheb = liveRd(8) + 4 (= 12) has finished L1 bake in RAM during 45
            // m/s flight.
            diskCache.putColumnAtomic(12, 0, 0, 7, List.of(makeLod1Entry(12, 4, 0, 4)), 1_000L);
            assertTrue(arena.uploadSection(makeLiveLod0Payload(12, 4, 0, 1L, 0, 0)) != null);
            l0Mask.setSectionState(12, 4, 0, true, false);
            tracker.retainUnloadedColumn(12, 0);

            LodDesiredField.CameraFieldInput cam =
                    new LodDesiredField.CameraFieldInput(
                            8.0, 72.0, 8.0, -1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 1.5f, 8, 32, false,
                            1.0f, 12.0f, 4, 0, 7, true, 1.0f);

            // Frame 1: moving at 45 m/s activates smoothFlightHold (60 frames).
            tracker.reconcileAndStepHorizon(
                    1L,
                    cam,
                    8,
                    32,
                    null,
                    false,
                    false,
                    45.0,
                    0L,
                    diskCache,
                    l0Mask,
                    congestedBridge,
                    (_, _) -> false,
                    (_, _) -> false);
            assertTrue(tracker.isActivelyMoving());
            assertTrue(
                    arena.containsSection(12, 4, 0),
                    "L0_LIVE must stay resident while L1 upload is pending");

            // Frames 2..48 (8 failed swap retries at 6-frame backoff + 30-frame speed=0 pose-step
            // pause!):
            // MUST NOT prematurely evict L0_LIVE at attempt #5 during active flight hold!
            for (long f = 2L; f <= 48L; f++) {
                double speed = (f % 35 == 0) ? 45.0 : 0.0;
                tracker.reconcileAndStepHorizon(
                        f,
                        cam,
                        8,
                        32,
                        null,
                        false,
                        false,
                        speed,
                        0L,
                        diskCache,
                        l0Mask,
                        congestedBridge,
                        (_, _) -> false,
                        (_, _) -> false);
                assertTrue(
                        tracker.isActivelyMoving(),
                        "60-frame hold must bridge 100ms pose-step gaps at 300+ FPS");
                assertTrue(
                        arena.containsSection(12, 4, 0),
                        "Smooth flight must retry past attempt #4 (frame "
                                + f
                                + ") without premature L0 eviction");
            }

            // Frame 49 (exact next retry frame 43+6): L1 finishes uploading into VRAM -> atomic
            // handoff evicts L0!
            l1UploadedInVram[0] = true;
            tracker.reconcileAndStepHorizon(
                    49L,
                    cam,
                    8,
                    32,
                    null,
                    false,
                    false,
                    45.0,
                    0L,
                    diskCache,
                    l0Mask,
                    congestedBridge,
                    (_, _) -> false,
                    (_, _) -> false);
            assertFalse(
                    arena.containsSection(12, 4, 0),
                    "L0 must evict immediately once L1 is active in VRAM");
            assertEquals(0, tracker.retainedCount());

            // Stationary tracker (never moved): strictly evicts at MAX_SWAP_RETRY_ATTEMPTS (4) at
            // cheb <= liveRd+2!
            RetainedLod0HandoffTracker stationary = new RetainedLod0HandoffTracker();
            l1UploadedInVram[0] = false;
            diskCache.putColumnAtomic(9, 0, 0, 7, List.of(makeLod1Entry(9, 4, 0, 4)), 1_000L);
            assertTrue(arena.uploadSection(makeLiveLod0Payload(9, 4, 0, 51L, 0, 0)) != null);
            l0Mask.setSectionState(9, 4, 0, true, false);
            stationary.retainUnloadedColumn(9, 0);
            for (long f = 51L; f <= 76L; f++) {
                stationary.reconcileAndStepHorizon(
                        f,
                        cam,
                        8,
                        32,
                        null,
                        false,
                        false,
                        0.0,
                        0L,
                        diskCache,
                        l0Mask,
                        congestedBridge,
                        (_, _) -> false,
                        (_, _) -> false);
            }
            assertFalse(stationary.isActivelyMoving());
            assertFalse(
                    arena.containsSection(9, 4, 0),
                    "Stationary tracker must still strictly cap retries at 4 so staleL0 stays 0");
            assertEquals(0, stationary.retainedCount());
        }
    }

    @Test
    void columnAtomicRetentionEvictsBeyondRdPlusSixOrOrphanedAndHoldsWallClockAcrossHighFpsFrames(
            @TempDir Path tempDir) {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        VmaBufferFactory.ArenaCapacityConfig cap =
                new VmaBufferFactory.ArenaCapacityConfig(65_536, 8_192, 256, 256, 256);
        try (VclodRegionDiskCache diskCache =
                        new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast());
                VmaRegionArena arena = new VmaRegionArena(backend, cap)) {
            VclodPyramidDataSource source = new VclodPyramidDataSource(diskCache);
            AdapterHorizonArenaPort port = new AdapterHorizonArenaPort(arena, source);
            NestedMonotoneResidencyController controller =
                    new NestedMonotoneResidencyController(port);
            ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
            long[] fakeClockNanos = {1_000_000_000L};
            RetainedLod0HandoffTracker tracker =
                    new RetainedLod0HandoffTracker(() -> fakeClockNanos[0]);
            RetainedLod0HandoffTracker.ArenaBridge bridge =
                    realBridge(arena, port, controller, source);

            float[] plusXFrustum = new float[SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];
            plusXFrustum[0] = 1.0f;
            for (int p = 1; p < 6; p++) {
                plusXFrustum[p * 4 + 3] = 1_000_000.0f;
            }
            LodDesiredField.CameraFieldInput cam =
                    new LodDesiredField.CameraFieldInput(
                            8.0, 72.0, 8.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 1.5f, 8, 32, false,
                            1.0f, 12.0f, 4, 0, 7, true, 1.0f);

            // (1) C2ME-lagged liveLoaded=true column at cheb = RD+MAX_RETAIN_MARGIN_CHUNKS+1 ->
            // evicted atomically immediately!
            int pastMaxMarginNegCx = -(8 + RetainedLod0HandoffTracker.MAX_RETAIN_MARGIN_CHUNKS + 1);
            assertTrue(
                    arena.uploadSection(makeLiveLod0Payload(pastMaxMarginNegCx, 4, 0, 1L, 0, 0))
                            != null);
            l0Mask.setSectionState(pastMaxMarginNegCx, 4, 0, true, false);
            tracker.retainUnloadedColumn(pastMaxMarginNegCx, 0);

            // (2) In-frustum unbaked column (+12, 0) at cheb = RD+4 (12) awaiting bake -> MUST stay
            // column-atomically retained!
            assertTrue(arena.uploadSection(makeLiveLod0Payload(12, 4, 0, 1L, 0, 0)) != null);
            assertTrue(arena.uploadSection(makeLiveLod0Payload(12, 5, 0, 1L, 0, 0)) != null);
            l0Mask.setSectionState(12, 4, 0, true, false);
            l0Mask.setSectionState(12, 5, 0, true, false);
            tracker.retainUnloadedColumn(12, 0);

            // (3) Orphaned column (-10, 0) whose l0Mask was cleared -> evicted immediately (0
            // orphaned L0)!
            assertTrue(arena.uploadSection(makeLiveLod0Payload(-10, 4, 0, 1L, 0, 0)) != null);
            tracker.retainUnloadedColumn(-10, 0);

            tracker.reconcileAndStepHorizon(
                    1L,
                    cam,
                    8,
                    32,
                    plusXFrustum,
                    false,
                    false,
                    45.0,
                    0L,
                    diskCache,
                    l0Mask,
                    bridge,
                    (cx, _) -> cx == pastMaxMarginNegCx,
                    (cx, _) -> cx == 12);

            assertFalse(
                    arena.containsSection(pastMaxMarginNegCx, 4, 0),
                    "Column at cheb > RD+MAX_RETAIN_MARGIN_CHUNKS must evict immediately even if liveLoaded=true");
            assertFalse(l0Mask.isColumnLiveLoaded(pastMaxMarginNegCx, 0));
            assertFalse(
                    arena.containsSection(-10, 4, 0),
                    "Retained column with cleared l0Mask must evict orphaned L0_LIVE slots on the same frame");
            assertTrue(
                    arena.containsSection(12, 4, 0) && arena.containsSection(12, 5, 0),
                    "In-frustum unbaked column at cheb=RD+4 must stay column-atomically intact");
            assertTrue(tracker.isRetained(12, 0));

            // (4) Rate-independent wall-clock flight hold bridges >60 high-FPS idle frames (<1.5s),
            //     expires cleanly once BOTH >60 frames AND >=1.5s elapse, and clears immediately on
            // teleport!
            for (long f = 2L; f <= 120L; f++) {
                fakeClockNanos[0] += 2_700_000L; // ~370 FPS -> ~321 ms total across 119 frames
                tracker.reconcileAndStepHorizon(
                        f,
                        cam,
                        8,
                        32,
                        plusXFrustum,
                        false,
                        false,
                        0.0,
                        0L,
                        diskCache,
                        l0Mask,
                        bridge,
                        (_, _) -> false,
                        (cx, _) -> cx == 12);
            }
            assertTrue(
                    tracker.isActivelyMoving(),
                    "Wall-clock flight hold must bridge >60 frames within 1.5s at 370+ FPS");

            fakeClockNanos[0] += RetainedLod0HandoffTracker.ACTIVE_FLIGHT_HOLD_NANOS;
            tracker.reconcileAndStepHorizon(
                    121L,
                    cam,
                    8,
                    32,
                    plusXFrustum,
                    false,
                    false,
                    0.0,
                    0L,
                    diskCache,
                    l0Mask,
                    bridge,
                    (_, _) -> false,
                    (cx, _) -> cx == 12);
            assertFalse(
                    tracker.isActivelyMoving(),
                    "Wall-clock flight hold must expire cleanly once both frame and wall-clock holds elapse");

            // Re-arm active flight and verify teleport clears wall-clock hold on the exact teleport
            // frame.
            tracker.reconcileAndStepHorizon(
                    122L,
                    cam,
                    8,
                    32,
                    plusXFrustum,
                    false,
                    false,
                    45.0,
                    0L,
                    diskCache,
                    l0Mask,
                    bridge,
                    (_, _) -> false,
                    (cx, _) -> cx == 12);
            assertTrue(tracker.isActivelyMoving());
            LodDesiredField.CameraFieldInput teleportedCam =
                    new LodDesiredField.CameraFieldInput(
                            500.0, 72.0, 8.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 1.5f, 8, 32, false,
                            1.0f, 12.0f, 4, 0, 7, true, 1.0f);
            tracker.reconcileAndStepHorizon(
                    123L,
                    teleportedCam,
                    8,
                    32,
                    plusXFrustum,
                    false,
                    false,
                    0.0,
                    0L,
                    diskCache,
                    l0Mask,
                    bridge,
                    (_, _) -> false,
                    (cx, _) -> cx == 12);
            assertFalse(
                    tracker.isActivelyMoving(),
                    "Teleport must immediately clear both frame and wall-clock flight holds");
        }
    }
}
