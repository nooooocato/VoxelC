package dev.voxelc.adapter.world;

import dev.voxelc.adapter.lod.AdapterHorizonArenaPort;
import dev.voxelc.adapter.lod.VclodPyramidDataSource;
import dev.voxelc.adapter.storage.Lz4BlockCompressor;
import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L0 regression tests for {@link LiveColumnArchivePolicy}:
 * <ul>
 *   <li>Pre-teleport {@code ClientChunkCache.updateViewCenter} out-of-range column enumeration
 *       (preventing Vanilla {@code drop()} + {@code queueLightRemoval()} from discarding unarchived chunks);</li>
 *   <li>Retention-evicted {@code L0_LIVE} column atomic archiving via {@code putColumnAtomic}
 *       into {@link VclodRegionDiskCache} and immediate {@link NestedMonotoneResidencyController} {@code L1} handoff.</li>
 * </ul>
 */
final class LiveColumnArchivePolicyTest {

    @Test
    void viewCenterShiftEnumeratesTeleportedOutOfRangeColumnsIncludingSeafloorAndFastFwdDisc() {
        int storageRadius = LiveColumnArchivePolicy.calculateClientStorageRadius(12);
        assertEquals(15, storageRadius);

        // Normal 1..4-chunk walk/flight server catch-ups do not trigger teleport sweep.
        assertFalse(LiveColumnArchivePolicy.shouldArchiveOnViewCenterShift(0, 0, 1, 0));
        assertFalse(LiveColumnArchivePolicy.shouldArchiveOnViewCenterShift(0, 0, 4, 0));
        Set<Long> walkCols = new HashSet<>();
        LiveColumnArchivePolicy.forEachOutOfRangeColumnOnViewCenterShift(
                0, 0, 4, 0, storageRadius, (cx, cz) -> walkCols.add(PackedNodeKey.columnKey(0, cx, cz)));
        assertTrue(walkCols.isEmpty());

        // Teleport from Leg C (0, 56) back to Leg D (0, 0) visits every column in the (0, 56) +/- 15 square.
        assertTrue(LiveColumnArchivePolicy.shouldArchiveOnViewCenterShift(0, 56, 0, 0));
        Set<Long> legDCols = new HashSet<>();
        LiveColumnArchivePolicy.forEachOutOfRangeColumnOnViewCenterShift(
                0, 56, 0, 0, storageRadius, (cx, cz) -> legDCols.add(PackedNodeKey.columnKey(0, cx, cz)));
        assertEquals(31 * 31, legDCols.size());
        assertTrue(legDCols.contains(PackedNodeKey.columnKey(0, 0, 43)));
        assertTrue(legDCols.contains(PackedNodeKey.columnKey(0, 0, 52)));
        assertTrue(legDCols.contains(PackedNodeKey.columnKey(0, -12, 48)));

        // Partial teleport from warmWaypoint (-18, -14) to (-27, -38) captures (-18, -16) while skipping overlap.
        Set<Long> oceanCols = new HashSet<>();
        LiveColumnArchivePolicy.forEachOutOfRangeColumnOnViewCenterShift(
                -18, -14, -27, -38, storageRadius, (cx, cz) -> oceanCols.add(PackedNodeKey.columnKey(0, cx, cz)));
        assertTrue(oceanCols.contains(PackedNodeKey.columnKey(0, -18, -16)),
                "(-18, -16) falls outside (-27, -38) +/- 15 and must be archived before updateViewCenter");
        assertFalse(oceanCols.contains(PackedNodeKey.columnKey(0, -18, -25)),
                "(-18, -25) stays within (-27, -38) +/- 15 so Vanilla drop() still handles it");
    }

    @Test
    void retentionEvictionArchivesUnarchivedLiveColumnAtomicallyAndHandoffsToLod1(@TempDir Path tempDir) {
        assertTrue(LiveColumnArchivePolicy.shouldArchiveRetentionEvictedColumn(
                true, 4, VmaRegionArena.EvictionReason.RETENTION_SWEEP, false));
        assertFalse(LiveColumnArchivePolicy.shouldArchiveRetentionEvictedColumn(
                true, 4, VmaRegionArena.EvictionReason.RETENTION_SWEEP, true));
        assertFalse(LiveColumnArchivePolicy.shouldArchiveRetentionEvictedColumn(
                true, 4, VmaRegionArena.EvictionReason.PRESSURE, false));
        assertFalse(LiveColumnArchivePolicy.shouldArchiveRetentionEvictedColumn(
                false, 4, VmaRegionArena.EvictionReason.RETENTION_SWEEP, false));
        assertTrue(LiveColumnArchivePolicy.shouldArchiveUnloadingColumn(true, 4));
        assertFalse(LiveColumnArchivePolicy.shouldArchiveUnloadingColumn(false, 4));

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast());
             VmaRegionArena arena = new VmaRegionArena(backend, 16_384, 512)) {
            int cx = -18;
            int sy = 4;
            int cz = -16;
            int[] archiveCalls = {0};

            // Attach retention eviction hook mirroring ClientFramePipeline.onArenaSectionEvicted.
            arena.setDetailedEvictionListener((sx, secY, sz, evictedLod, reason) -> {
                if (evictedLod == 0 && LiveColumnArchivePolicy.shouldArchiveRetentionEvictedColumn(
                        true, 4, reason, diskCache.hasLoadedColumnLod1Data(sx, sz))) {
                    archiveCalls[0]++;
                    int w0 = QuadData.packWord0Raw(0, 4, 0, 4, 4, QuadDirection.UP.dir(), 0xF0, false);
                    int w1 = QuadData.packWord1Raw(5, false, false, 0, 3, 0);
                    VclodCodec.RegionEntry entry = new VclodCodec.RegionEntry(
                            PackedNodeKey.packLod0(sx, secY, sz),
                            (byte) 1,
                            SectionVisibilityBuilder.ALL_VISIBLE,
                            (byte) 0xF0,
                            new int[]{w0, w1},
                            new int[]{0xFFFFFFFF, 0xFF79C05A});
                    diskCache.putColumnAtomic(sx, sz, -4, 15, List.of(entry), 1_000L, false);
                }
            });

            // Upload live L0_LIVE section at (-18, 4, -16) without any prior .vclod5 archive.
            ByteBuffer voxelBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            voxelBuf.putInt(QuadData.packWord0Raw(0, 4, 0, 4, 4, QuadDirection.UP.dir(), 0xF0, false));
            voxelBuf.putInt(QuadData.packWord1Raw(5, false, false, 0, 3, 0));
            voxelBuf.flip();
            SectionUploadPayload l0Payload = SectionUploadPayload.builder(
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
            int evicted = arena.evictOutOfRetentionWithGraceByNode(
                    64, 64, 64, 10, 50L, 4L,
                    nk -> false,
                    (sx, secY, sz) -> Math.max(Math.abs(sx - (-6)), Math.abs(sz - (-9))));
            assertEquals(1, evicted);
            assertEquals(1, archiveCalls[0], "Retention eviction must archive unarchived L0 column atomically once");
            assertTrue(diskCache.hasLoadedColumnLod1Data(cx, cz),
                    "Evicted live column must immediately have canonical L1 data in VclodRegionDiskCache");

            // NestedMonotoneResidencyController immediately promotes (-18, 4, -16) to L1 with 0 missing-tile holes.
            VclodPyramidDataSource source = new VclodPyramidDataSource(diskCache);
            AdapterHorizonArenaPort port = new AdapterHorizonArenaPort(arena, source);
            port.updateCameraChunk(-6, -9);
            NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(port);
            LodDesiredField.CameraFieldInput field = new LodDesiredField.CameraFieldInput(
                    -95.0, 54.0, -135.0,
                    -0.5736, -0.5736, -0.8192,
                    70.0f, 70.0f, 720, 1.5f,
                    12, 64, false, 1.0f, 12.0f, 4, -4, 15, true);
            NestedMonotoneResidencyController.StepResult step = controller.stepFrame(
                    51L, field, new ColumnEmptyMaskTable(), source);
            assertTrue(step.applyResult().uploadedCount() > 0,
                    "Controller must upload L1 for retention-archived (-18, 4, -16)");
            long tieredL1 = PackedNodeKey.withTier(PackedNodeKey.packLod0(cx, sy, cz), ResidencyTier.L1_2M);
            assertTrue(arena.findNodeSlot(tieredL1) >= 0,
                    "Retention-archived (-18, 4, -16) must become resident in L1 VRAM without NO_ROOT_TILE");
        }
    }
}
