package dev.voxelc.adapter.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.storage.Lz4BlockCompressor;
import dev.voxelc.core.arena.VmaBufferFactory;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.control.ColumnEmptyMaskTable;
import dev.voxelc.lod.control.CutSetDelta;
import dev.voxelc.lod.control.HorizonArenaPort;
import dev.voxelc.lod.control.LodDesiredField;
import dev.voxelc.lod.control.NestedMonotoneResidencyController;
import dev.voxelc.lod.control.PyramidDataSource;
import dev.voxelc.lod.control.UploadTicket;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.ResidencyTier;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * FM-2 regression tests verifying {@link AdapterHorizonArenaPort#applyDelta(CutSetDelta)} populates
 * exact per-upload {@code byte[] uploadOutcomes} ({@code UPLOADED}, {@code FAILED_CAPACITY}, {@code
 * MISSING_LRU}, {@code EMPTY_GEOMETRY}, {@code EMPTY_SHED}) using reusable zero-alloc scratch,
 * preserves {@code forRefinement} parents, retires partial siblings, and registers zero ghost
 * {@code ACTIVE} entries.
 */
final class AdapterNullPayloadNoFailedCapTest {

    private static VclodCodec.RegionEntry nonEmptyLod1Entry(int sx, int sy, int sz) {
        int w0 = QuadData.packWord0Raw(0, 4, 0, 4, 4, QuadDirection.UP.dir(), 0xF0, false);
        int w1 = QuadData.packWord1Raw(5, false, false, 0, 3, 0);
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(sx, sy, sz),
                (byte) 1,
                SectionVisibilityBuilder.ALL_VISIBLE,
                (byte) 0xF0,
                new int[] {w0, w1},
                new int[] {0xFFFFFFFF, 0xFF79C05A});
    }

    @Test
    void uploadOutcomesDistinguishMissingLruEmptyGeometryUploadedFailedCapAndReuseScratch(
            @TempDir Path tempDir) {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache diskCache =
                        new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast());
                VmaRegionArena arena = new VmaRegionArena(backend, 16_384, 512)) {
            long validKey = PackedNodeKey.packLod0(5, 4, 0);
            long emptyKey = PackedNodeKey.packLod0(6, 4, 0);
            diskCache.putEntry(nonEmptyLod1Entry(5, 4, 0), 1_000L);
            diskCache.putEntry(
                    new VclodCodec.RegionEntry(
                            emptyKey,
                            (byte) 1,
                            SectionVisibilityBuilder.ALL_VISIBLE,
                            (byte) 0xF0,
                            new int[0],
                            new int[0]),
                    1_000L);

            VclodPyramidDataSource source = new VclodPyramidDataSource(diskCache);
            AdapterHorizonArenaPort port = new AdapterHorizonArenaPort(arena, source);
            port.updateCameraChunk(0, 0);

            long validTiered = PackedNodeKey.withTier(validKey, ResidencyTier.L1_2M);
            long missingTiered =
                    PackedNodeKey.withTier(PackedNodeKey.packLod0(7, 4, 0), ResidencyTier.L1_2M);
            long emptyTiered = PackedNodeKey.withTier(emptyKey, ResidencyTier.L1_2M);
            long missingSuper =
                    PackedNodeKey.withTier(
                            PackedNodeKey.fromSection(2, 8, 0, 0), ResidencyTier.SUPER);
            List<UploadTicket> tickets =
                    List.of(
                            new UploadTicket(validTiered, 1, 0, false, false, false, 1, 0, 1L),
                            new UploadTicket(missingTiered, 1, 0, false, false, false, 16, 0, 1L),
                            new UploadTicket(emptyTiered, 1, 0, false, false, false, 1, 0, 1L),
                            new UploadTicket(missingSuper, 2, 2, false, false, false, 32, 0, 1L));

            HorizonArenaPort.ApplyResult res1 =
                    port.applyDelta(
                            new CutSetDelta(
                                    1L, 0L, tickets, new long[0], new long[0], new long[0]));
            assertEquals(1, res1.uploadedCount());
            assertEquals(
                    0,
                    res1.failedCapacityCount(),
                    "Null payload (RAM miss / 0-quad skip) must NEVER increment failedCapacityCount");
            assertTrue(res1.hasUploadOutcomes(4));
            assertEquals(HorizonArenaPort.ApplyResult.OUTCOME_UPLOADED, res1.outcomeAt(0));
            assertEquals(HorizonArenaPort.ApplyResult.OUTCOME_MISSING_LRU, res1.outcomeAt(1));
            assertEquals(HorizonArenaPort.ApplyResult.OUTCOME_EMPTY_GEOMETRY, res1.outcomeAt(2));
            assertEquals(HorizonArenaPort.ApplyResult.OUTCOME_MISSING_LRU, res1.outcomeAt(3));

            HorizonArenaPort.ApplyResult res2 =
                    port.applyDelta(
                            new CutSetDelta(
                                    2L,
                                    0L,
                                    List.of(tickets.get(1)),
                                    new long[0],
                                    new long[0],
                                    new long[0]));
            assertSame(
                    res1.uploadOutcomes(),
                    res2.uploadOutcomes(),
                    "AdapterHorizonArenaPort must reuse zero-alloc byte[] uploadOutcomeScratch across frames");
            assertEquals(1, res2.uploadOutcomeCount());
            assertEquals(HorizonArenaPort.ApplyResult.OUTCOME_MISSING_LRU, res2.outcomeAt(0));
        }
    }

    @Test
    void failedOrMissingChildPreservesParentActiveAndRetiresPartialSiblingsWithZeroGhosts(
            @TempDir Path tempDir) {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache diskCache =
                        new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast());
                VmaRegionArena arena = new VmaRegionArena(backend, 16_384, 512)) {
            // Seed two L1 siblings under L2 (0, 4, 0) and flush so L2 super-node exists on disk +
            // RAM.
            diskCache.putColumnAtomic(0, 0, 0, 7, List.of(nonEmptyLod1Entry(0, 4, 0)), 1_000L);
            diskCache.putColumnAtomic(1, 0, 0, 7, List.of(nonEmptyLod1Entry(1, 4, 0)), 1_000L);
            diskCache.flushAllSync();

            VclodPyramidDataSource source = new VclodPyramidDataSource(diskCache);
            AdapterHorizonArenaPort port = new AdapterHorizonArenaPort(arena, source);
            port.updateCameraChunk(0, 0);

            long l2Canon = PackedNodeKey.fromSection(2, 0, 4, 0);
            long l2Tiered = PackedNodeKey.withTier(l2Canon, ResidencyTier.SUPER);
            // Warm-decode L2 super-node into RAM cache.
            VclodV5Codec.PageNodeEntry l2Entry = source.findSuperNodeEntry(l2Canon, true);
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (l2Entry == null && System.nanoTime() < deadline) {
                diskCache.drainRecentlyLoadedSuperNodePages(_ -> {});
                l2Entry = source.findSuperNodeEntry(l2Canon, false);
                Thread.onSpinWait();
            }
            assertTrue(l2Entry != null, "Flushed L2 super-node must decode into RAM");

            // Drive NestedMonotoneResidencyController -> AdapterHorizonArenaPort -> VmaRegionArena:
            // Frame 1 (far): admit L2 parent ACTIVE in VmaRegionArena.
            NestedMonotoneResidencyController controller =
                    new NestedMonotoneResidencyController(port);
            ColumnEmptyMaskTable l0Mask = new ColumnEmptyMaskTable();
            LodDesiredField.CameraFieldInput farCam =
                    new LodDesiredField.CameraFieldInput(
                            240.0, 72.0, 240.0, -0.7071, 0.0, -0.7071, 70.0f, 70.0f, 720, 2.5f, 2,
                            32, false, 1.0f, 12.0f, 2, 0, 7, true, 1.0f);
            controller.stepFrame(1L, farCam, l0Mask, source);
            assertTrue(
                    arena.findNodeSlot(l2Tiered) >= 0,
                    "L2 parent must be resident in VmaRegionArena");
            assertFalse(arena.isNodeHidden(l2Tiered), "L2 parent must be ACTIVE at far distance");

            // Frame 2 (near): approach L2 so controller refines L2 -> L1 siblings (0,4,0) &
            // (1,4,0),
            // while a simulated RAM LRU miss causes (1,4,0) to return OUTCOME_MISSING_LRU!
            // Wrap VclodPyramidDataSource only in hasNodeData/hasNonEmptyTerrainInBounds to keep
            // (1,4,0)
            // reported present during planning while missing from RAM during upload (exact FM-2
            // race!).
            long sibling0 =
                    PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 4, 0), ResidencyTier.L1_2M);
            long sibling1 =
                    PackedNodeKey.withTier(PackedNodeKey.packLod0(1, 4, 0), ResidencyTier.L1_2M);
            long missedKey = PackedNodeKey.packLod0(2, 4, 0);
            VclodPyramidDataSource racedSource = source;
            PyramidDataSource fm2RaceSource =
                    new PyramidDataSource() {
                        @Override
                        public boolean hasNodeData(long k, ResidencyTier t) {
                            return PackedNodeKey.stripTier(k) == missedKey
                                    || racedSource.hasNodeData(k, t);
                        }

                        @Override
                        public int deltaXzU8(long k) {
                            return racedSource.deltaXzU8(k);
                        }

                        @Override
                        public int deltaYU8(long k) {
                            return racedSource.deltaYU8(k);
                        }

                        @Override
                        public int estimatedVoxelQuads(long k, ResidencyTier t) {
                            return 4;
                        }

                        @Override
                        public int estimatedGeneralQuads(long k, ResidencyTier t) {
                            return 0;
                        }

                        @Override
                        public VclodV5Codec.PageNodeEntry cachedParentEntry(long k) {
                            return racedSource.cachedParentEntry(k);
                        }

                        @Override
                        public boolean hasNonEmptyTerrainInBounds(long k) {
                            return PackedNodeKey.stripTier(k) == missedKey
                                    || racedSource.hasNonEmptyTerrainInBounds(k);
                        }

                        @Override
                        public long dataRevision() {
                            return racedSource.dataRevision() + 1L;
                        }
                    };

            LodDesiredField.CameraFieldInput nearCam =
                    new LodDesiredField.CameraFieldInput(
                            16.0, 72.0, 16.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 0.5f, 1, 32, false,
                            1.0f, 12.0f, 2, 0, 7, true, 1.0f);
            NestedMonotoneResidencyController.StepResult step =
                    controller.stepFrame(2L, nearCam, l0Mask, fm2RaceSource);

            assertEquals(
                    0,
                    step.applyResult().failedCapacityCount(),
                    "MISSING_LRU child must NOT be misclassified as FAILED_CAPACITY");
            assertTrue(
                    step.capacityRollbackExecuted(),
                    "FM-2 rollback must execute to restore L2 parent and retire partial L1 siblings");
            assertTrue(
                    step.hasPendingWork(),
                    "MISSING_LRU must keep hasPendingWork=true for next-frame retry");
            assertFalse(
                    arena.isNodeHidden(l2Tiered),
                    "Parent L2 must remain ACTIVE in VmaRegionArena when sibling (2,4,0) hits MISSING_LRU");
            assertEquals(
                    -1,
                    arena.findNodeSlot(sibling0),
                    "Partial uploaded sibling (0,4,0) must be retired cleanly");
            assertEquals(
                    -1,
                    arena.findNodeSlot(sibling1),
                    "Partial uploaded sibling (1,4,0) must be retired cleanly");
            assertFalse(
                    controller
                            .cache()
                            .isResident(PackedNodeKey.withTier(missedKey, ResidencyTier.L1_2M)),
                    "LRU-missed child must NEVER register a ghost ACTIVE entry");
            assertEquals(0, controller.cache().auditInvariants(l0Mask, fm2RaceSource).holeCount());
            assertEquals(
                    0, controller.cache().auditInvariants(l0Mask, fm2RaceSource).overlapCount());
        }
    }

    @Test
    void failedCapacityOutcomeIsReportedAccuratelyAndControllerLeavesZeroGhostActiveEntries(
            @TempDir Path tempDir) {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // Tiny 2-section-slot arena: 1 slot used by L1_A, leaving room for only 1 more slot
        // (triggers real FAILED_CAPACITY).
        VmaBufferFactory.ArenaCapacityConfig tinyConfig =
                new VmaBufferFactory.ArenaCapacityConfig(4_096, 1_024, 2, 2, 2);
        try (VclodRegionDiskCache diskCache =
                        new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast());
                VmaRegionArena arena = new VmaRegionArena(backend, tinyConfig)) {
            diskCache.putColumnAtomic(4, 0, 0, 7, List.of(nonEmptyLod1Entry(4, 4, 0)), 1_000L);
            diskCache.putColumnAtomic(5, 0, 0, 7, List.of(nonEmptyLod1Entry(5, 4, 0)), 1_000L);
            diskCache.putColumnAtomic(6, 0, 0, 7, List.of(nonEmptyLod1Entry(6, 4, 0)), 1_000L);

            VclodPyramidDataSource source = new VclodPyramidDataSource(diskCache);
            AdapterHorizonArenaPort port = new AdapterHorizonArenaPort(arena, source);
            port.updateCameraChunk(0, 0);

            long k4 = PackedNodeKey.withTier(PackedNodeKey.packLod0(4, 4, 0), ResidencyTier.L1_2M);
            long k5 = PackedNodeKey.withTier(PackedNodeKey.packLod0(5, 4, 0), ResidencyTier.L1_2M);
            long k6 = PackedNodeKey.withTier(PackedNodeKey.packLod0(6, 4, 0), ResidencyTier.L1_2M);
            HorizonArenaPort.ApplyResult res =
                    port.applyDelta(
                            new CutSetDelta(
                                    1L,
                                    0L,
                                    List.of(
                                            new UploadTicket(
                                                    k4, 1, 0, false, false, false, 1, 0, 1L),
                                            new UploadTicket(
                                                    k5, 1, 0, false, false, false, 1, 0, 1L),
                                            new UploadTicket(
                                                    k6, 1, 0, false, false, false, 1, 0, 1L)),
                                    new long[0],
                                    new long[0],
                                    new long[0]));

            assertEquals(2, res.uploadedCount());
            assertEquals(1, res.failedCapacityCount());
            assertEquals(HorizonArenaPort.ApplyResult.OUTCOME_UPLOADED, res.outcomeAt(0));
            assertEquals(HorizonArenaPort.ApplyResult.OUTCOME_UPLOADED, res.outcomeAt(1));
            assertEquals(HorizonArenaPort.ApplyResult.OUTCOME_FAILED_CAPACITY, res.outcomeAt(2));

            // Also verify NestedMonotoneResidencyController with an empty-geometry L1 entry creates
            // 0 ghost ACTIVE entries.
            arena.reset();
            long emptySec = PackedNodeKey.packLod0(9, 4, 0);
            diskCache.putEntry(
                    new VclodCodec.RegionEntry(
                            emptySec,
                            (byte) 1,
                            SectionVisibilityBuilder.ALL_VISIBLE,
                            (byte) 0xF0,
                            new int[0],
                            new int[0]),
                    2_000L);
            NestedMonotoneResidencyController ctrl = new NestedMonotoneResidencyController(port);
            LodDesiredField.CameraFieldInput cam =
                    new LodDesiredField.CameraFieldInput(
                            144.0, 72.0, 8.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 1.5f, 4, 24, false,
                            1.0f, 12.0f, 4, 0, 7, true, 1.0f);
            ctrl.stepFrame(10L, cam, new ColumnEmptyMaskTable(), source);
            assertFalse(
                    ctrl.cache().isResident(PackedNodeKey.withTier(emptySec, ResidencyTier.L1_2M)),
                    "0-quad empty L1 entry must never register a ghost ACTIVE entry in PyramidResidencyCache");
        }
    }
}
