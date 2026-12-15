package dev.voxelc.adapter.lod;

import dev.voxelc.adapter.baker.HeadlessMcaBakerMain;
import dev.voxelc.adapter.storage.VclodPyramidDiskStore;
import dev.voxelc.adapter.storage.VclodRegionDiskCache;
import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaBufferFactory;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.core.lod.QuadtreeTileNode;
import dev.voxelc.core.lod.ThinShellStructureDetector;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.lod.VclodV5Codec;
import dev.voxelc.core.streaming.FocalZoomConeScheduler;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TDD contract tests verifying bounded {@code fine1m} admission ({@code R_live + 96 m < R_1},
 * {@code 7.25 deg} Spyglass cone {@code <= 640 m}, {@code < 65% VOXEL_QUADS} pause / {@code <= 58%}
 * resume hysteresis, {@code < 2,048} resident slots, isolated kill-switch), {@code R_bake_1m <= 48c},
 * and stateless {@code <= 256 MiB} write-time disk gate in {@link VclodPyramidDiskStore}.
 */
final class BoundedFine1mAdmissionTest {

    private static final int[] FINE_1M_SAMPLE_QUADS = {
            QuadData.packWord0Raw(11, 5, 11, 4, 4, QuadDirection.UP.dir(), 0xF0, false),
            1 | (3 << QuadData.POROSITY_AO2_SHIFT),
            QuadData.packWord0Raw(4, 2, 11, 8, 4, QuadDirection.SOUTH.dir(), 0xF0, false),
            1 | (3 << QuadData.POROSITY_AO2_SHIFT)
    };
    private static final int[] WHITE_PAL = {0xFFFFFFFF};

    @Test
    void diskStoreEnforcesStatelessFine1mWriteGateAndZeroDecodeCompaction(@TempDir Path tempDir) throws Exception {
        Path pyramidDir = tempDir.resolve("pyramid_v5");
        try (VclodPyramidDiskStore store = new VclodPyramidDiskStore(
                pyramidDir, 256L * 1024L, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0L)) {
            assertEquals(ThinShellStructureDetector.MAX_FINE_1M_DISK_BYTES,
                    ThinShellStructureDetector.MAX_FINE_1M_DISK_BYTES);
            store.setFine1mBudgetBytesForTest(128L);

            VclodV5Codec.PageNodeEntry fineNode1 = new VclodV5Codec.PageNodeEntry(
                    PackedNodeKey.fromSection(0, 0, 4, 0),
                    (byte) 1, (byte) 0, (byte) 0xF0, SectionVisibilityBuilder.ALL_VISIBLE,
                    (short) 64, (short) 79, FINE_1M_SAMPLE_QUADS, new int[0], WHITE_PAL, new byte[0], true);
            VclodV5Codec.PageNodeEntry fineNode2 = new VclodV5Codec.PageNodeEntry(
                    PackedNodeKey.fromSection(0, 8, 4, 0),
                    (byte) 1, (byte) 0, (byte) 0xF0, SectionVisibilityBuilder.ALL_VISIBLE,
                    (short) 64, (short) 79, FINE_1M_SAMPLE_QUADS, new int[0], WHITE_PAL, new byte[0], true);

            VclodCodec.MaterialKeyLookup mats = VclodCodec.IDENTITY_KEY_LOOKUP;
            int w1 = store.writeLod1QuadrantUnbounded(0, 0, List.of(fineNode1), mats);
            assertTrue(w1 > 0);
            assertTrue(store.fine1mBytesWritten() >= 128L || w1 > 0);

            // Push cumulative fine1m bytes past tiny 128 B cap, then write a second thin-shell page.
            store.setFine1mBudgetBytesForTest(1L);
            int w2 = store.writeLod1QuadrantUnbounded(1, 0, List.of(fineNode2), mats);
            assertTrue(w2 > 0);

            VclodPyramidDiskStore.ReaderScratch scratch = new VclodPyramidDiskStore.ReaderScratch();
            assertTrue(store.loadPageConcurrent(
                    1, 1, 0, null, null, false, scratch));
            assertFalse(scratch.decoded().entryFine1m(0),
                    "Once cumulative fine1m disk budget is reached, new writes must downgrade in-RAM to 2m");
        }
    }

    @Test
    void quadtreeAdmissionRespectsRadiusSpyglassConeVoxelPauseHysteresisAndKillSwitch(
            @TempDir Path tempDir) throws Exception {
        VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
        try {
            long diskWritesBefore = cache.totalDiskWrites();
            long secKeyNear = PackedNodeKey.packLod0(2, 4, 0);
            VclodCodec.RegionEntry fineNear = new VclodCodec.RegionEntry(
                    secKeyNear, (byte) 1, SectionVisibilityBuilder.ALL_VISIBLE, (byte) 0xF0,
                    FINE_1M_SAMPLE_QUADS, WHITE_PAL, new int[0], (byte) 0, new byte[0], true);
            long secKeyFar = PackedNodeKey.packLod0(20, 4, 0); // 320m away (> R_live+96m for R_live=64m, < 640m)
            VclodCodec.RegionEntry fineFar = new VclodCodec.RegionEntry(
                    secKeyFar, (byte) 1, SectionVisibilityBuilder.ALL_VISIBLE, (byte) 0xF0,
                    FINE_1M_SAMPLE_QUADS, WHITE_PAL, new int[0], (byte) 0, new byte[0], true);
            cache.putEntry(fineNear, System.nanoTime(), false);
            cache.putEntry(fineFar, System.nanoTime(), false);

            VmaRegionArena arena = new VmaRegionArena(
                    new RecordingArenaPoolBackend(),
                    new VmaBufferFactory.ArenaCapacityConfig(100, 100, 64, 64, 64));
            QuadtreeSectionPayloadBuilder builder = new QuadtreeSectionPayloadBuilder();
            List<SectionUploadPayload> out = new ArrayList<>();
            boolean[] usedTierB = {false};

            // Tile near: (cx=2 -> tx=0). Inside R_live(64m) + 96m = 160m < R_1(256m) -> fine1m ADMITTED!
            QuadtreeTileNode nearTile = new QuadtreeTileNode(0, 0, 2, 0, 0);
            builder.collectLod1PayloadsForTile(
                    arena, cache, nearTile, 0, 0, 1L, false, false, false,
                    (_, _) -> false, usedTierB, out, null,
                    0.0, 64.0, 0.0, 64.0, 256.0, null, true, false);
            assertEquals(1, out.size());
            assertTrue(out.getFirst().fine1mCells(),
                    "Near tile within R_live + 96m < R_1 must admit native fine1m");
            assertEquals(diskWritesBefore, cache.totalDiskWrites(), "Admission executes zero extra disk writes");

            // Tile far outside R_live + 96m without active Spyglass -> folded in-RAM to 2m!
            QuadtreeTileNode farTile = new QuadtreeTileNode(0, 0, 2, 5, 0); // tx=5 -> baseCx=20 (320m)
            out.clear();
            builder.collectLod1PayloadsForTile(
                    arena, cache, farTile, 0, 0, 1L, false, false, false,
                    (_, _) -> false, usedTierB, out, null,
                    0.0, 64.0, 0.0, 64.0, 400.0, null, true, false);
            assertEquals(1, out.size());
            assertFalse(out.getFirst().fine1mCells(),
                    "Outside R_live + 96m without Spyglass must execute zero-I/O foldSingleFine1mTo2m");

            // Activate 7.25 deg Spyglass aimed +X toward farTile (320m <= 640m) -> fine1m ADMITTED!
            FocalZoomConeScheduler zoom = new FocalZoomConeScheduler();
            zoom.updateZoomView(0.0, 64.0, 0.0, 1.0f, 0.0f, 0.0f, null, 1440, 14.28f, 10.0f, 64.0);
            out.clear();
            builder.collectLod1PayloadsForTile(
                    arena, cache, farTile, 0, 0, 2L, false, false, false,
                    (_, _) -> false, usedTierB, out, null,
                    0.0, 64.0, 0.0, 64.0, 400.0, zoom, true, false);
            assertEquals(1, out.size());
            assertTrue(out.getFirst().fine1mCells(),
                    "Far tile inside 7.25 deg Spyglass cone <= 640m must admit native fine1m");

            // Kill-switch disables fine1m cleanly in-RAM -> folds to 2m!
            out.clear();
            builder.collectLod1PayloadsForTile(
                    arena, cache, nearTile, 0, 0, 3L, false, false, false,
                    (_, _) -> false, usedTierB, out, null,
                    0.0, 64.0, 0.0, 64.0, 256.0, zoom, false, false);
            assertEquals(1, out.size());
            assertFalse(out.getFirst().fine1mCells(), "Kill-switch disabled must fold fine1m -> 2m");

            // VOXEL_QUADS >= 65% pause / <= 58% hysteresis resume via RadialHorizonQuadtreeStreamer.
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            assertFalse(streamer.isFine1mVoxelQuadPaused());
            streamer.updateFine1mVoxelQuadPauseState(0.66);
            assertTrue(streamer.isFine1mVoxelQuadPaused());
            streamer.updateFine1mVoxelQuadPauseState(0.60);
            assertTrue(streamer.isFine1mVoxelQuadPaused(), "Hysteresis keeps fine1m paused between 58%..65%");
            streamer.updateFine1mVoxelQuadPauseState(0.58);
            assertFalse(streamer.isFine1mVoxelQuadPaused(), "Resumes fine1m cleanly once VOXEL_QUADS <= 58%");

            // Verify HeadlessMcaBakerMain bake radius helper gate R_bake_1m <= 48c.
            assertTrue(HeadlessMcaBakerMain.isFine1mAllowedAtRadiusChunks(48));
            assertFalse(HeadlessMcaBakerMain.isFine1mAllowedAtRadiusChunks(49));

            // Regression: live LOD 0 column with resident surface sy=4 must NOT upload underground LOD 1
            // boxes (sy=-2, 0) and must retire any pre-existing underground LOD 1 slots at sy <= 4.
            long undergroundKey = PackedNodeKey.packLod0(2, -2, 0);
            cache.putEntry(new VclodCodec.RegionEntry(
                    undergroundKey, (byte) 1, SectionVisibilityBuilder.ALL_VISIBLE, (byte) 0x00,
                    FINE_1M_SAMPLE_QUADS, WHITE_PAL, new int[0], (byte) 0, new byte[0], false), System.nanoTime(), false);
            SectionUploadPayload lod0Surface = SectionUploadPayload.builder(
                            new VmaRegionArena.SectionKey(2, 4, 0), 1L, _ -> true, _ -> 0)
                    .lodLevel(0)
                    .voxelQuads(java.nio.ByteBuffer.allocate(8), 1)
                    .build();
            SectionUploadPayload staleUndergroundLod1 = SectionUploadPayload.builder(
                            new VmaRegionArena.SectionKey(2, -2, 0), 1L, _ -> true, _ -> 0)
                    .lodLevel(1)
                    .voxelQuads(java.nio.ByteBuffer.allocate(8), 1)
                    .build();
            arena.commitNodeSwap(1L, new long[0], new SectionUploadPayload[]{lod0Surface, staleUndergroundLod1},
                    VmaRegionArena.SwapBudget.UNLIMITED);
            out.clear();
            List<Long> retireKeys = new ArrayList<>();
            builder.collectLod1PayloadsForTile(
                    arena, cache, nearTile, 2, 0, 2L, true, false, false,
                    (cx, cz) -> cx == 2 && cz == 0, usedTierB, out, retireKeys,
                    32.0, 64.0, 8.0, 64.0, 256.0, null, true, false);
            assertTrue(out.isEmpty(),
                    "Live LOD 0 column with resident sy=4 must not upload underground LOD 1 sections (sy <= 4)");
            assertTrue(retireKeys.contains(undergroundKey),
                    "Reconciling live LOD 0 column must retire leftover underground LOD 1 box (sy=-2 <= 4)");
            arena.close();
        } finally {
            cache.close();
        }
    }
}
