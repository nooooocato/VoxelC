package dev.voxelc.adapter.lod;

import dev.voxelc.adapter.storage.Lz4BlockCompressor;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.control.CutSetDelta;
import dev.voxelc.lod.control.HorizonArenaPort;
import dev.voxelc.lod.control.UploadTicket;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Bug 4 regression test verifying {@link AdapterHorizonArenaPort#applyDelta(CutSetDelta)}
 * distinguishes transient {@code payload == null} (RAM LRU miss or 0-quad empty packed entry)
 * from genuine VRAM allocation failure (never incrementing {@code failedCapacityCount}).
 */
final class AdapterNullPayloadNoFailedCapTest {

    @Test
    void nullPayloadAndZeroQuadEntryNeverTriggerFailedCapacity(@TempDir Path tempDir) {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast());
             VmaRegionArena arena = new VmaRegionArena(backend, 16_384, 512)) {
            // Put an empty 0-quad entry at (6, 4, 0); leave (7, 4, 0) absent from RAM (simulating LRU eviction).
            long emptyKey = PackedNodeKey.packLod0(6, 4, 0);
            diskCache.putEntry(new VclodCodec.RegionEntry(
                    emptyKey, (byte) 1, SectionVisibilityBuilder.ALL_VISIBLE, (byte) 0xF0,
                    new int[0], new int[0]), 1_000L);

            VclodPyramidDataSource source = new VclodPyramidDataSource(diskCache);
            AdapterHorizonArenaPort port = new AdapterHorizonArenaPort(arena, source);
            port.updateCameraChunk(0, 0);

            long missingTiered = PackedNodeKey.withTier(PackedNodeKey.packLod0(7, 4, 0), ResidencyTier.L1_2M);
            long emptyTiered = PackedNodeKey.withTier(emptyKey, ResidencyTier.L1_2M);
            long missingSuper = PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 8, 0, 0), ResidencyTier.SUPER);
            List<UploadTicket> tickets = List.of(
                    new UploadTicket(missingTiered, 1, 0, false, false, false, 16, 0, 1L),
                    new UploadTicket(emptyTiered, 1, 0, false, false, false, 1, 0, 1L),
                    new UploadTicket(missingSuper, 2, 2, false, false, false, 32, 0, 1L));

            HorizonArenaPort.ApplyResult res = port.applyDelta(
                    new CutSetDelta(1L, 0L, tickets, new long[0], new long[0], new long[0]));
            assertEquals(0, res.uploadedCount());
            assertEquals(0, res.failedCapacityCount(),
                    "Null payload (RAM miss / 0-quad skip) must NEVER increment failedCapacityCount");
        }
    }
}
