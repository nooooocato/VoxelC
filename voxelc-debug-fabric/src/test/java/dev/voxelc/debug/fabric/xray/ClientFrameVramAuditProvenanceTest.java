package dev.voxelc.debug.fabric.xray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression tests for {@link ClientFrameVramAuditService} frozen provenance rules (A1) and
 * persisted disk-backed {@code .vclod5} column detection (A2).
 */
final class ClientFrameVramAuditProvenanceTest {

    @Test
    void pendingFrozenInitialUploadNeverMasksActiveTrailOrDispatchedSections() {
        // Pre-freeze inActiveTrail=true column MUST NEVER be masked, regardless of state/waitLight!
        for (WorldSectionResidencyTable.State state :
                new WorldSectionResidencyTable.State[] {
                    WorldSectionResidencyTable.State.UNKNOWN,
                    WorldSectionResidencyTable.State.DIRTY,
                    WorldSectionResidencyTable.State.DISPATCHED
                }) {
            assertFalse(
                    ClientFrameVramAuditService.isPendingFrozenInitialUpload(
                            true, true, true, 4, 0, false, false, state),
                    "Pre-freeze inActiveTrail=true column with state="
                            + state
                            + " must NEVER be classified as pendingFrozenInitialUpload");
            assertFalse(
                    ClientFrameVramAuditService.isPendingFrozenInitialUpload(
                            true, true, true, 4, 0, false, true, state),
                    "Pre-freeze inActiveTrail=true column with waitLight=true and state="
                            + state
                            + " must NEVER be classified as pendingFrozenInitialUpload");
        }

        // State.DISPATCHED MUST NEVER be masked even when !inActiveTrail or waitLight=true!
        assertFalse(
                ClientFrameVramAuditService.isPendingFrozenInitialUpload(
                        true,
                        true,
                        false,
                        4,
                        0,
                        false,
                        false,
                        WorldSectionResidencyTable.State.DISPATCHED),
                "State.DISPATCHED section must NEVER be masked as pendingFrozenInitialUpload");
        assertFalse(
                ClientFrameVramAuditService.isPendingFrozenInitialUpload(
                        true,
                        true,
                        false,
                        4,
                        0,
                        false,
                        true,
                        WorldSectionResidencyTable.State.DISPATCHED),
                "State.DISPATCHED section with waitLight=true must NEVER be masked");

        // Post-freeze brand-new chunk (!inActiveTrail, !hasGpu, UNKNOWN/DIRTY/waitLight) IS masked.
        assertTrue(
                ClientFrameVramAuditService.isPendingFrozenInitialUpload(
                        true,
                        true,
                        false,
                        4,
                        0,
                        false,
                        false,
                        WorldSectionResidencyTable.State.UNKNOWN));
        assertTrue(
                ClientFrameVramAuditService.isPendingFrozenInitialUpload(
                        true,
                        true,
                        false,
                        4,
                        0,
                        false,
                        false,
                        WorldSectionResidencyTable.State.DIRTY));
        assertTrue(
                ClientFrameVramAuditService.isPendingFrozenInitialUpload(
                        true,
                        true,
                        false,
                        4,
                        0,
                        false,
                        true,
                        WorldSectionResidencyTable.State.READY));

        // Has GPU or unfrozen or evicted -> always false.
        assertFalse(
                ClientFrameVramAuditService.isPendingFrozenInitialUpload(
                        true,
                        true,
                        false,
                        4,
                        0,
                        true,
                        false,
                        WorldSectionResidencyTable.State.UNKNOWN));
        assertFalse(
                ClientFrameVramAuditService.isPendingFrozenInitialUpload(
                        false,
                        true,
                        false,
                        4,
                        0,
                        false,
                        false,
                        WorldSectionResidencyTable.State.UNKNOWN));
    }

    @Test
    void frozenUnloadedColumnStillQueriesServerChunkStatusInsteadOfHardcodingFalse() {
        AtomicInteger queries = new AtomicInteger();
        // streamingFrozen && !liveLoaded -> pendingFrozenInitialUpload is false -> MUST query
        // server!
        assertTrue(
                ClientFrameVramAuditService.resolveServerChunkGenerated(
                        false,
                        false,
                        false,
                        false,
                        true,
                        true,
                        () -> {
                            queries.incrementAndGet();
                            return true;
                        }),
                "Frozen unloaded column with server ChunkStatus.FULL must report"
                        + " serverChunkGenerated=true so checkUnbakedMoats remains active");
        assertEquals(1, queries.get(), "Server chunk status supplier must be queried when frozen");

        assertFalse(
                ClientFrameVramAuditService.resolveServerChunkGenerated(
                        false,
                        false,
                        false,
                        false,
                        true,
                        true,
                        () -> {
                            queries.incrementAndGet();
                            return false;
                        }),
                "Frozen unloaded column not yet generated on server must report"
                        + " serverChunkGenerated=false");
        assertEquals(2, queries.get());

        // True pendingFrozenInitialUpload bypasses server query cleanly.
        assertFalse(
                ClientFrameVramAuditService.resolveServerChunkGenerated(
                        true,
                        false,
                        false,
                        false,
                        true,
                        true,
                        () -> {
                            queries.incrementAndGet();
                            return true;
                        }));
        assertEquals(2, queries.get(), "pendingFrozenInitialUpload must not query server");
    }

    @Test
    void resolveColumnHasVclodDetectsPersistedDiskRegionEvenWhenNotLoadedInRam(
            @TempDir Path tempDir) {
        int w0 = QuadData.packWord0Raw(0, 0, 0, 16, 16, QuadDirection.UP.dir(), 0xF0, true);
        int w1 = QuadData.packWord1Raw(15, false, false, 9, 0, 2);
        long secKey = PackedNodeKey.packLod0(24, 4, 24);
        VclodCodec.RegionEntry entry =
                new VclodCodec.RegionEntry(
                        secKey,
                        (byte) 1,
                        (byte) 0x3F,
                        (byte) 0xF0,
                        new int[] {w0, w1},
                        new int[] {0xFF66AA33},
                        new int[0],
                        (byte) 0,
                        new byte[0],
                        false);

        try (VclodRegionDiskCache writer = new VclodRegionDiskCache(tempDir)) {
            writer.switchWorldScope("audit_disk_test");
            writer.putEntry(entry, 1L);
            writer.flushAllSync();
        }

        // Reopen cold so the persisted region at (cx=24, cz=24) [rx=3, rz=3] is on disk ONLY
        // (!isRegionLoadedInRam)!
        try (VclodRegionDiskCache coldReader = new VclodRegionDiskCache(tempDir)) {
            coldReader.switchWorldScope("audit_disk_test");
            int rx = 24 >> VclodRegionDiskCache.REGION_SHIFT;
            int rz = 24 >> VclodRegionDiskCache.REGION_SHIFT;
            assertTrue(
                    coldReader.hasPersistedRegion(rx, rz),
                    "Reopened cache must see persisted region on disk");
            assertFalse(
                    coldReader.isRegionLoadedInRam(rx, rz),
                    "Cold reopened region must not yet be loaded in RAM");

            List<VclodCodec.RegionEntry> scratch = new ArrayList<>();
            assertTrue(
                    ClientFrameVramAuditService.resolveColumnHasVclod(coldReader, 24, 24, scratch),
                    "Persisted far-ring .vclod5 column must report hasVclod=true even when not"
                            + " loaded in RAM");
            assertFalse(
                    ClientFrameVramAuditService.resolveColumnHasVclod(
                            coldReader, 120, 120, scratch),
                    "Truly virgin region with no RAM or persisted disk data must report"
                            + " hasVclod=false");
        }
    }
}
