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

    @Test
    void resolveColumnHasVclodUsesCachedLod2MaskForUnbakedColumnsInsidePartiallyPersistedQuadrant(
            @TempDir Path tempDir) {
        int w0 = QuadData.packWord0Raw(0, 0, 0, 16, 16, QuadDirection.UP.dir(), 0xF0, true);
        int w1 = QuadData.packWord1Raw(15, false, false, 9, 0, 2);
        try (VclodRegionDiskCache writer = new VclodRegionDiskCache(tempDir)) {
            writer.switchWorldScope("partial_quad_l2_mask");
            // Seed only cx=24..25, cz=24..25 inside quad(3,3) [cx=24..31, cz=24..31].
            for (int cx = 24; cx <= 25; cx++) {
                for (int cz = 24; cz <= 25; cz++) {
                    writer.putEntry(
                            new VclodCodec.RegionEntry(
                                    PackedNodeKey.packLod0(cx, 3, cz),
                                    (byte) 1,
                                    (byte) 0x3F,
                                    (byte) 0xF0,
                                    new int[] {w0, w1},
                                    new int[] {0xFF66AA33},
                                    new int[0],
                                    (byte) 0,
                                    new byte[0],
                                    false),
                            1L);
                }
            }
            writer.flushAllSync();
        }

        try (VclodRegionDiskCache coldReader = new VclodRegionDiskCache(tempDir)) {
            coldReader.switchWorldScope("partial_quad_l2_mask");
            // Load L2 page (1, 1) covering cx=16..31, cz=16..31 while L1 quad(3,3) remains
            // unloaded.
            coldReader.loadSuperNodePageSync(2, 1, 1);
            List<VclodCodec.RegionEntry> scratch = new ArrayList<>();
            assertTrue(
                    ClientFrameVramAuditService.resolveColumnHasVclod(coldReader, 24, 24, scratch),
                    "Baked column (24,24) in cached L2 page must report hasVclod=true");
            assertFalse(
                    ClientFrameVramAuditService.resolveColumnHasVclod(coldReader, 27, 24, scratch),
                    "Unbaked virgin column (27,24) inside partially-persisted quad(3,3) must"
                            + " report hasVclod=false when clean cached L2 proves zero geometry");

            // Dirtying sibling quadrant (2,3) in the same 16x16 page (1,1) must NOT blind clean
            // unloaded quadrant (3,3)'s cached L2 empty-column proof.
            coldReader.putEntry(
                    new VclodCodec.RegionEntry(
                            PackedNodeKey.packLod0(16, 3, 24),
                            (byte) 1,
                            (byte) 0x3F,
                            (byte) 0xF0,
                            new int[] {w0, w1},
                            new int[] {0xFF66AA33},
                            new int[0],
                            (byte) 0,
                            new byte[0],
                            false),
                    2L);
            assertFalse(
                    ClientFrameVramAuditService.resolveColumnHasVclod(coldReader, 27, 24, scratch),
                    "Dirty sibling quadrant in same 16x16 page must not turn unbaked clean"
                            + " quadrant column (27,24) into false hasVclod=true");
        }
    }

    @Test
    void activeTrailRecordingRequiresLightReadyAndLiveL0OrVclodBacking() {
        assertFalse(
                ClientFrameVramAuditService.shouldRecordActiveTrailColumn(true, false, false),
                "Unlit newly-arrived chunk must not enter active travel trail");
        assertFalse(
                ClientFrameVramAuditService.shouldRecordActiveTrailColumn(true, true, false),
                "Freshly-arrived lit chunk not yet resident in L0 VRAM or VCLOD must not enter"
                        + " active travel trail before first upload");
        assertTrue(
                ClientFrameVramAuditService.shouldRecordActiveTrailColumn(true, true, true),
                "Lit chunk backed by L0 VRAM or VCLOD must enter active travel trail");
        assertFalse(
                ClientFrameVramAuditService.shouldRecordActiveTrailColumn(false, true, true),
                "Unloaded chunk must never be recorded into active travel trail");
    }

    @Test
    void prewarmBandSuperNodePagesResolvesColdPartiallyPersistedUnbakedColumnsOnFirstAudit(
            @TempDir Path tempDir) {
        int w0 = QuadData.packWord0Raw(0, 0, 0, 16, 16, QuadDirection.UP.dir(), 0xF0, true);
        int w1 = QuadData.packWord1Raw(15, false, false, 9, 0, 2);
        try (VclodRegionDiskCache writer = new VclodRegionDiskCache(tempDir)) {
            writer.switchWorldScope("prewarm_band_l2_test");
            for (int cx = 24; cx <= 25; cx++) {
                for (int cz = 24; cz <= 25; cz++) {
                    writer.putEntry(
                            new VclodCodec.RegionEntry(
                                    PackedNodeKey.packLod0(cx, 3, cz),
                                    (byte) 1,
                                    (byte) 0x3F,
                                    (byte) 0xF0,
                                    new int[] {w0, w1},
                                    new int[] {0xFF66AA33},
                                    new int[0],
                                    (byte) 0,
                                    new byte[0],
                                    false),
                            1L);
                }
            }
            writer.flushAllSync();
        }

        try (VclodRegionDiskCache coldReader = new VclodRegionDiskCache(tempDir)) {
            coldReader.switchWorldScope("prewarm_band_l2_test");
            List<VclodCodec.RegionEntry> scratch = new ArrayList<>();
            assertEquals(
                    -1,
                    coldReader.cachedLod2ColumnOccupancy(27, 24),
                    "Before prewarm, cold L2 page must not yet be cached");
            ClientFrameVramAuditService.prewarmBandSuperNodePages(coldReader, 20, 20, 12);
            assertEquals(
                    0,
                    coldReader.cachedLod2ColumnOccupancy(27, 24),
                    "Prewarm must populate L2 page cache so unbaked column (27,24) proves empty"
                            + " on the very first frozen audit");
            assertFalse(
                    ClientFrameVramAuditService.resolveColumnHasVclod(coldReader, 27, 24, scratch),
                    "Unbaked column (27,24) inside cold partially-persisted quadrant must report"
                            + " hasVclod=false after band prewarm");
            assertTrue(
                    ClientFrameVramAuditService.resolveColumnHasVclod(coldReader, 24, 24, scratch),
                    "Baked column (24,24) must still report hasVclod=true after band prewarm");
        }
    }
}
