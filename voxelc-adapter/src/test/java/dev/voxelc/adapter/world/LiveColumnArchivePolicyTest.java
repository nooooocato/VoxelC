package dev.voxelc.adapter.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.lod.AdapterHorizonArenaPort;
import dev.voxelc.adapter.lod.VclodPyramidDataSource;
import dev.voxelc.adapter.storage.Lz4BlockCompressor;
import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.streaming.StreamingFreezeState;
import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.core.streaming.WorldStreamingScheduler;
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
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * L0 regression tests for {@link LiveColumnArchivePolicy}:
 *
 * <ul>
 *   <li>Pre-teleport {@code ClientChunkCache.updateViewCenter} out-of-range column enumeration
 *       (preventing Vanilla {@code drop()} + {@code queueLightRemoval()} from discarding unarchived
 *       chunks);
 *   <li>Retention-evicted {@code L0_LIVE} column atomic archiving via {@code putColumnAtomic} into
 *       {@link VclodRegionDiskCache} and immediate {@link NestedMonotoneResidencyController} {@code
 *       L1} handoff.
 * </ul>
 */
final class LiveColumnArchivePolicyTest {

    @Test
    void viewCenterShiftEnumeratesTeleportedOutOfRangeColumnsIncludingSeafloorAndFastFwdDisc() {
        int storageRadius = LiveColumnArchivePolicy.calculateClientStorageRadius(12);
        assertEquals(15, storageRadius);

        // Zero-move is a no-op; ANY >= 1-chunk view-center shift (including 1..7-chunk fast-flight
        // server
        // catch-ups) MUST enumerate the exact trailing strip leaving storage.inRange() before
        // drop() skips it!
        assertFalse(LiveColumnArchivePolicy.shouldArchiveOnViewCenterShift(0, 0, 0, 0));
        assertTrue(LiveColumnArchivePolicy.shouldArchiveOnViewCenterShift(0, 0, 1, 0));
        assertTrue(LiveColumnArchivePolicy.shouldArchiveOnViewCenterShift(0, 0, -3, 0));
        assertTrue(LiveColumnArchivePolicy.shouldArchiveOnViewCenterShift(0, 0, -6, 0));

        // Exhaustive exact-partition + 0-duplicate parity against naive O(R^2) across 1, 3, 6,
        // diagonal, and teleport shifts.
        int[][] shifts = {
            {0, 0, 1, 0}, {0, 0, -3, 0}, {0, 0, -6, 0}, {5, -7, 3, -4}, {0, 56, 0, 0}
        };
        for (int[] s : shifts) {
            Set<Long> actual = new HashSet<>();
            int[] visitCount = {0};
            LiveColumnArchivePolicy.forEachOutOfRangeColumnOnViewCenterShift(
                    s[0],
                    s[1],
                    s[2],
                    s[3],
                    storageRadius,
                    (cx, cz) -> {
                        visitCount[0]++;
                        actual.add(PackedNodeKey.columnKey(0, cx, cz));
                    });
            Set<Long> expected = new HashSet<>();
            for (int cz = s[1] - storageRadius; cz <= s[1] + storageRadius; cz++) {
                for (int cx = s[0] - storageRadius; cx <= s[0] + storageRadius; cx++) {
                    if (Math.max(Math.abs(cx - s[2]), Math.abs(cz - s[3])) > storageRadius) {
                        expected.add(PackedNodeKey.columnKey(0, cx, cz));
                    }
                }
            }
            assertEquals(
                    expected.size(),
                    visitCount[0],
                    "Must visit each out-of-range column exactly once");
            assertEquals(
                    expected,
                    actual,
                    "Out-of-range strip must match exact storage.inRange() complement");
        }

        // Teleport from Leg C (0, 56) back to Leg D (0, 0) visits every column in the (0, 56) +/-
        // 15 square.
        assertTrue(LiveColumnArchivePolicy.shouldArchiveOnViewCenterShift(0, 56, 0, 0));
        Set<Long> legDCols = new HashSet<>();
        LiveColumnArchivePolicy.forEachOutOfRangeColumnOnViewCenterShift(
                0,
                56,
                0,
                0,
                storageRadius,
                (cx, cz) -> legDCols.add(PackedNodeKey.columnKey(0, cx, cz)));
        assertEquals(31 * 31, legDCols.size());
        assertTrue(legDCols.contains(PackedNodeKey.columnKey(0, 0, 43)));
        assertTrue(legDCols.contains(PackedNodeKey.columnKey(0, 0, 52)));
        assertTrue(legDCols.contains(PackedNodeKey.columnKey(0, -12, 48)));

        // Partial teleport from warmWaypoint (-18, -14) to (-27, -38) captures (-18, -16) while
        // skipping overlap.
        Set<Long> oceanCols = new HashSet<>();
        LiveColumnArchivePolicy.forEachOutOfRangeColumnOnViewCenterShift(
                -18,
                -14,
                -27,
                -38,
                storageRadius,
                (cx, cz) -> oceanCols.add(PackedNodeKey.columnKey(0, cx, cz)));
        assertTrue(
                oceanCols.contains(PackedNodeKey.columnKey(0, -18, -16)),
                "(-18, -16) falls outside (-27, -38) +/- 15 and must be archived before updateViewCenter");
        assertFalse(
                oceanCols.contains(PackedNodeKey.columnKey(0, -18, -25)),
                "(-18, -25) stays within (-27, -38) +/- 15 so Vanilla drop() still handles it");
    }

    @Test
    void retentionEvictionArchivesUnarchivedLiveColumnAtomicallyAndHandoffsToLod1(
            @TempDir Path tempDir) {
        assertTrue(
                LiveColumnArchivePolicy.shouldArchiveRetentionEvictedColumn(
                        true, 4, VmaRegionArena.EvictionReason.RETENTION_SWEEP, false));
        assertFalse(
                LiveColumnArchivePolicy.shouldArchiveRetentionEvictedColumn(
                        true, 4, VmaRegionArena.EvictionReason.RETENTION_SWEEP, true));
        assertFalse(
                LiveColumnArchivePolicy.shouldArchiveRetentionEvictedColumn(
                        true, 4, VmaRegionArena.EvictionReason.PRESSURE, false));
        assertFalse(
                LiveColumnArchivePolicy.shouldArchiveRetentionEvictedColumn(
                        false, 4, VmaRegionArena.EvictionReason.RETENTION_SWEEP, false));
        assertTrue(LiveColumnArchivePolicy.shouldArchiveUnloadingColumn(true, 4));
        assertFalse(LiveColumnArchivePolicy.shouldArchiveUnloadingColumn(false, 4));

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache diskCache =
                        new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast());
                VmaRegionArena arena = new VmaRegionArena(backend, 16_384, 512)) {
            int cx = -18;
            int sy = 4;
            int cz = -16;
            int[] archiveCalls = {0};

            // Attach retention eviction hook mirroring ClientFramePipeline.onArenaSectionEvicted.
            arena.setDetailedEvictionListener((sx, secY, sz, evictedLod, reason) -> {
                if (evictedLod == 0
                        && LiveColumnArchivePolicy.shouldArchiveRetentionEvictedColumn(
                                true, 4, reason, diskCache.hasLoadedColumnLod1Data(sx, sz))) {
                    archiveCalls[0]++;
                    int w0 =
                            QuadData.packWord0Raw(
                                    0, 4, 0, 4, 4, QuadDirection.UP.dir(), 0xF0, false);
                    int w1 = QuadData.packWord1Raw(5, false, false, 0, 3, 0);
                    VclodCodec.RegionEntry entry =
                            new VclodCodec.RegionEntry(
                                    PackedNodeKey.packLod0(sx, secY, sz),
                                    (byte) 1,
                                    SectionVisibilityBuilder.ALL_VISIBLE,
                                    (byte) 0xF0,
                                    new int[] {w0, w1},
                                    new int[] {0xFFFFFFFF, 0xFF79C05A});
                    diskCache.putColumnAtomic(sx, sz, -4, 15, List.of(entry), 1_000L, false);
                }
            });

            // Upload live L0_LIVE section at (-18, 4, -16) without any prior .vclod5 archive.
            ByteBuffer voxelBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            voxelBuf.putInt(
                    QuadData.packWord0Raw(0, 4, 0, 4, 4, QuadDirection.UP.dir(), 0xF0, false));
            voxelBuf.putInt(QuadData.packWord1Raw(5, false, false, 0, 3, 0));
            voxelBuf.flip();
            SectionUploadPayload l0Payload =
                    SectionUploadPayload.builder(
                                    new VmaRegionArena.SectionKey(cx, sy, cz),
                                    1L,
                                    _ -> true,
                                    k -> Math.max(Math.abs(k.sx() - (-6)), Math.abs(k.sz() - (-9))))
                            .residencyTier(ResidencyTier.L0_LIVE)
                            .lodLevel(0)
                            .voxelQuads(voxelBuf, 1)
                            .visibilityMask(SectionVisibilityBuilder.ALL_VISIBLE)
                            .build();
            assertTrue(arena.uploadSection(l0Payload) != null);
            assertFalse(diskCache.hasLoadedColumnLod1Data(cx, cz));

            // Retention sweep from (-6, -9) with maxLod0Dist=10 evicts (-18, 4, -16) (cheb=12 > 10)
            // and must trigger exactly one column-atomic archive into VclodRegionDiskCache.
            int evicted =
                    arena.evictOutOfRetentionWithGraceByNode(
                            64,
                            64,
                            64,
                            10,
                            50L,
                            4L,
                            nk -> false,
                            (sx, secY, sz) -> Math.max(Math.abs(sx - (-6)), Math.abs(sz - (-9))));
            assertEquals(1, evicted);
            assertEquals(
                    1,
                    archiveCalls[0],
                    "Retention eviction must archive unarchived L0 column atomically once");
            assertTrue(
                    diskCache.hasLoadedColumnLod1Data(cx, cz),
                    "Evicted live column must immediately have canonical L1 data in VclodRegionDiskCache");

            // NestedMonotoneResidencyController immediately promotes (-18, 4, -16) to L1 with 0
            // missing-tile holes.
            VclodPyramidDataSource source = new VclodPyramidDataSource(diskCache);
            AdapterHorizonArenaPort port = new AdapterHorizonArenaPort(arena, source);
            port.updateCameraChunk(-6, -9);
            NestedMonotoneResidencyController controller =
                    new NestedMonotoneResidencyController(port);
            LodDesiredField.CameraFieldInput field =
                    new LodDesiredField.CameraFieldInput(
                            -95.0, 54.0, -135.0, -0.5736, -0.5736, -0.8192, 70.0f, 70.0f, 720, 1.5f,
                            12, 64, false, 1.0f, 12.0f, 4, -4, 15, true);
            NestedMonotoneResidencyController.StepResult step =
                    controller.stepFrame(51L, field, new ColumnEmptyMaskTable(), source);
            assertTrue(
                    step.applyResult().uploadedCount() > 0,
                    "Controller must upload L1 for retention-archived (-18, 4, -16)");
            long tieredL1 =
                    PackedNodeKey.withTier(PackedNodeKey.packLod0(cx, sy, cz), ResidencyTier.L1_2M);
            assertTrue(
                    arena.findNodeSlot(tieredL1) >= 0,
                    "Retention-archived (-18, 4, -16) must become resident in L1 VRAM without NO_ROOT_TILE");
        }
    }

    @Test
    void unbackedOuterRdCornerSchedulesAtLod0AndDrainsSurfaceCapCleanlyWithoutInFlightDeadlock() {
        WorldStreamingScheduler scheduler = new WorldStreamingScheduler();
        float[] rings = {192.0f, 512.0f, 1024.0f, 2048.0f};
        boolean[] backed = {false};
        scheduler.setColumnLod1BackedPredicate((cx, cz) -> backed[0]);
        scheduler.updateCamera(8.0, 132.0, 8.0, 0.016, rings);

        // Corner column (-7, 12): cheb=12 <= RD+1 (13), dist=222m > R_0=192m.
        int cx = -7;
        int cz = 12;
        scheduler.setColumnTopSectionY(cx, cz, 5);
        scheduler.onSectionDirty(cx, 5, cz, WorldSectionResidencyTable.DIRTY_GEO);
        scheduler.onSectionDirty(cx, 4, cz, WorldSectionResidencyTable.DIRTY_GEO);
        scheduler.onSectionDirty(
                cx, 2, cz, WorldSectionResidencyTable.DIRTY_GEO); // subsurface gated by surface cap

        long[] keys = new long[8];
        byte[] lods = new byte[8];
        int[] flags = new int[8];
        long[] gens = new long[8];

        // 1) Unbacked corner: surface cap polls at targetLod == 0 (inFlightLod == 0), so empty
        // lod=0 upload
        //    outcome settles cleanly without wedging Surface-Before-Cave Gate!
        int polled1 = scheduler.pollNextBatch(8, keys, lods, flags, gens);
        assertEquals(2, polled1, "Surface cap (sy=5,4) must poll first while sy=2 awaits cap");
        for (int i = 0; i < polled1; i++) {
            assertEquals(
                    0,
                    lods[i],
                    "Unbacked RD corner must poll at targetLod=0 matching inFlightLod=0");
            int sy = PackedNodeKey.originSectionY(keys[i]);
            assertTrue(
                    scheduler.onSectionUploadOutcome(cx, sy, cz, (byte) 0, false, true),
                    "Empty lod=0 outcome must settle IN_FLIGHT surface cap cleanly (never deadlock)");
        }
        assertFalse(scheduler.residency().isColumnSurfaceCapPending(cx, cz, 5));

        int polled2 = scheduler.pollNextBatch(8, keys, lods, flags, gens);
        assertEquals(
                1, polled2, "Subsurface sy=2 must immediately unblock once surface cap settles");
        assertEquals(0, lods[0]);
        assertTrue(scheduler.onSectionUploadOutcome(cx, 2, cz, (byte) 0, true, false));
        assertEquals(
                0,
                scheduler.inRangeDirtyCount(),
                "All corner sections must drain cleanly to 0 dirty");

        // 2) Columns strictly outside RD (cheb = 13 > 12) must stay at targetLod == 1 (no extra L0
        // ring allocs).
        assertEquals(1, scheduler.currentTargetLodForSection(-7, 5, 13, -1));

        // 3) Once backed by L1 in .vclod5, the exact same corner column schedules at targetLod ==
        // 1.
        backed[0] = true;
        assertEquals(1, scheduler.currentTargetLodForSection(cx, 5, cz, -1));

        // 4) If an async region load reveals a previously assumed-backed column is absent,
        // forceReconcileResidentLods
        //    re-dirties settled empty lod=1 sections back to lod=0 immediately without camera
        // motion.
        scheduler.onSectionDirty(-7, 5, 12, WorldSectionResidencyTable.DIRTY_GEO);
        int polledBacked = scheduler.pollNextBatch(8, keys, lods, flags, gens);
        assertEquals(1, polledBacked);
        assertEquals(1, lods[0]);
        assertTrue(
                scheduler.onSectionCompleted(
                        keys[0], scheduler.worldEpoch(), gens[0], (byte) 1, true));
        assertEquals(0, scheduler.inRangeDirtyCount());

        backed[0] = false;
        assertTrue(
                scheduler.forceReconcileResidentLods() >= 1,
                "forceReconcileResidentLods must re-dirty settled empty lod=1 corner when region load shows L1 absent");
        assertTrue(scheduler.inRangeDirtyCount() >= 1);
    }

    @Test
    void putColumnAtomicAdvancesDataGenerationForNewColumnInExistingPage(@TempDir Path tempDir) {
        try (VclodRegionDiskCache diskCache =
                new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast())) {
            long gen0 = diskCache.pyramidDataGeneration();
            VclodCodec.RegionEntry colA =
                    new VclodCodec.RegionEntry(
                            PackedNodeKey.packLod0(-7, 4, 12),
                            (byte) 1,
                            SectionVisibilityBuilder.ALL_VISIBLE,
                            (byte) 0xF0,
                            new int[] {0x10203040, 0x00000001},
                            new int[0]);
            diskCache.putColumnAtomic(-7, 12, -4, 15, List.of(colA), 1_000L);
            long gen1 = diskCache.pyramidDataGeneration();
            assertTrue(gen1 > gen0, "First column in page must advance pyramidDataGeneration");

            // Second brand-new column (-7, 13) in the SAME existing page (-1, 0) must ALSO advance
            // generation immediately.
            VclodCodec.RegionEntry colB =
                    new VclodCodec.RegionEntry(
                            PackedNodeKey.packLod0(-7, 4, 13),
                            (byte) 1,
                            SectionVisibilityBuilder.ALL_VISIBLE,
                            (byte) 0xF0,
                            new int[] {0x10203040, 0x00000001},
                            new int[0]);
            diskCache.putColumnAtomic(-7, 13, -4, 15, List.of(colB), 2_000L);
            long gen2 = diskCache.pyramidDataGeneration();
            assertTrue(
                    gen2 > gen1,
                    "New column in existing page must immediately advance pyramidDataGeneration");

            // Re-archiving already-present column (-7, 13) without syncEdit must not churn
            // generation.
            diskCache.putColumnAtomic(-7, 13, -4, 15, List.of(colB), 3_000L);
            assertEquals(gen2, diskCache.pyramidDataGeneration());
        }
    }

    @Test
    void frozenUnloadArchivesColumnIntoDiskCacheWhileDeferringGpuEvictionUntilUnfreeze(
            @TempDir Path tempDir) {
        LiveColumnArchivePolicy.UnloadDisposition frozenHorizon =
                LiveColumnArchivePolicy.classifyUnloadingColumn(true, true, 4);
        assertTrue(
                frozenHorizon.archiveColumn(),
                "Frozen unload with horizon enabled must still archive L1 before MC destroys LevelChunk");
        assertTrue(
                frozenHorizon.deferGpuUnload(), "Frozen unload must defer VRAM/cut-set eviction");
        assertFalse(frozenHorizon.hardEvictNow());

        LiveColumnArchivePolicy.UnloadDisposition frozenDisabled =
                LiveColumnArchivePolicy.classifyUnloadingColumn(true, false, 4);
        assertFalse(frozenDisabled.archiveColumn());
        assertTrue(frozenDisabled.deferGpuUnload());
        assertFalse(frozenDisabled.hardEvictNow());

        LiveColumnArchivePolicy.UnloadDisposition liveHorizon =
                LiveColumnArchivePolicy.classifyUnloadingColumn(false, true, 4);
        assertTrue(liveHorizon.archiveColumn());
        assertFalse(liveHorizon.deferGpuUnload());
        assertFalse(liveHorizon.hardEvictNow());

        LiveColumnArchivePolicy.UnloadDisposition liveDisabled =
                LiveColumnArchivePolicy.classifyUnloadingColumn(false, false, 4);
        assertFalse(liveDisabled.archiveColumn());
        assertFalse(liveDisabled.deferGpuUnload());
        assertTrue(liveDisabled.hardEvictNow());

        // End-to-end freeze -> unload -> unfreeze handoff: VRAM stays frozen while RAM L1 is
        // captured,
        // then unfreeze evicts L0_LIVE and immediately promotes archived L1 with 0 black void
        // chasms.
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        StreamingFreezeState freezeState = new StreamingFreezeState();
        try (VclodRegionDiskCache diskCache =
                        new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast());
                VmaRegionArena arena = new VmaRegionArena(backend, 16_384, 512)) {
            int cx = -18;
            int sy = 4;
            int cz = -16;
            ByteBuffer voxelBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            voxelBuf.putInt(
                    QuadData.packWord0Raw(0, 4, 0, 4, 4, QuadDirection.UP.dir(), 0xF0, false));
            voxelBuf.putInt(QuadData.packWord1Raw(5, false, false, 0, 3, 0));
            voxelBuf.flip();
            SectionUploadPayload l0Payload =
                    SectionUploadPayload.builder(
                                    new VmaRegionArena.SectionKey(cx, sy, cz),
                                    1L,
                                    _ -> true,
                                    k -> 0)
                            .residencyTier(ResidencyTier.L0_LIVE)
                            .lodLevel(0)
                            .voxelQuads(voxelBuf, 1)
                            .visibilityMask(SectionVisibilityBuilder.ALL_VISIBLE)
                            .build();
            assertTrue(arena.uploadSection(l0Payload) != null);

            freezeState.freeze(0.0, 96.0, 0.0, 1L);
            if (frozenHorizon.archiveColumn()) {
                int w0 = QuadData.packWord0Raw(0, 4, 0, 4, 4, QuadDirection.UP.dir(), 0xF0, false);
                int w1 = QuadData.packWord1Raw(5, false, false, 0, 3, 0);
                VclodCodec.RegionEntry entry =
                        new VclodCodec.RegionEntry(
                                PackedNodeKey.packLod0(cx, sy, cz),
                                (byte) 1,
                                SectionVisibilityBuilder.ALL_VISIBLE,
                                (byte) 0xF0,
                                new int[] {w0, w1},
                                new int[] {0xFFFFFFFF, 0xFF79C05A});
                diskCache.putColumnAtomic(cx, cz, -4, 15, List.of(entry), 1_000L, false);
            }
            if (frozenHorizon.deferGpuUnload()) {
                freezeState.recordDeferredUnload(cx, cz);
            }
            // While frozen, L0 stays untouched in VRAM AND L1 is safely captured in RAM diskCache!
            assertTrue(
                    arena.findNodeSlot(
                                    PackedNodeKey.withTier(
                                            PackedNodeKey.packLod0(cx, sy, cz),
                                            ResidencyTier.L0_LIVE))
                            >= 0);
            assertTrue(diskCache.hasLoadedColumnLod1Data(cx, cz));

            // Unfreeze drains deferred unloads, evicts L0_LIVE, and promotes archived L1
            // immediately!
            freezeState.unfreeze(2L);
            freezeState.drainDeferredUnloads(arena::evictChunkColumn);
            VclodPyramidDataSource source = new VclodPyramidDataSource(diskCache);
            AdapterHorizonArenaPort port = new AdapterHorizonArenaPort(arena, source);
            port.updateCameraChunk(-6, -9);
            NestedMonotoneResidencyController controller =
                    new NestedMonotoneResidencyController(port);
            LodDesiredField.CameraFieldInput field =
                    new LodDesiredField.CameraFieldInput(
                            -95.0, 54.0, -135.0, -0.5736, -0.5736, -0.8192, 70.0f, 70.0f, 720, 1.5f,
                            12, 64, false, 1.0f, 12.0f, 4, -4, 15, true);
            controller.stepFrame(2L, field, new ColumnEmptyMaskTable(), source);
            long tieredL1 =
                    PackedNodeKey.withTier(PackedNodeKey.packLod0(cx, sy, cz), ResidencyTier.L1_2M);
            assertTrue(
                    arena.findNodeSlot(tieredL1) >= 0,
                    "After unfreeze, frozen-unloaded column must immediately promote from archived L1 without chasm");
        }
    }
}
