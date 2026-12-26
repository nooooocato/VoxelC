package dev.voxelc.lod.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.management.ThreadMXBean;
import dev.voxelc.lod.MacroCard16;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * L2 Windows-11-safe FFM {@code Arena.ofShared()} mmap persistence &amp; quiescence-fence tests for
 * {@link VclodPyramidDiskStore} ({@code FR-4}).
 */
final class VclodMmapQuiescenceTest {

    private static List<VclodV5Codec.PageNodeEntry> samplePageNodes(int pageX, int pageZ) {
        int sx = pageX * 16;
        int sz = pageZ * 16;
        long nk = PackedNodeKey.fromSection(1, sx, 4, sz);
        int[] vq = {
            QuadData.packWord0Raw(0, 0, 0, 8, 8, 2, 0xF0, true),
            QuadData.packWord1Raw(12, false, false, 0, 3, 1)
        };
        int[] cards = {
            MacroCard16.packW0(0, 4, 8, 4, MacroCard16.BIAS_NONE),
            MacroCard16.packW1(16, 4, 18, GeneralQuadLayout.LAYER_CUTOUT, true, false),
            MacroCard16.packW2(0xA2824E, MacroCard16.encodeSurvivalDistMeters(390.0f)),
            MacroCard16.packW3(
                    15,
                    0,
                    0,
                    0,
                    0,
                    MacroCard16.PRIO_P1_FENCE_GRATE,
                    0,
                    false,
                    false,
                    GeneralQuadLayout.ALPHA_CUTOFF_0_5)
        };
        return List.of(
                new VclodV5Codec.PageNodeEntry(
                        nk,
                        (byte) 1,
                        (byte) 0x55,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 64,
                        (short) 96,
                        vq,
                        cards,
                        new int[] {0xFFFFFFFF, 0xFF79C05A}));
    }

    @Test
    void ffmArenaCloseWaitsStrictlyForRenderEpochAndReaderRefcountQuiescence(@TempDir Path tempDir)
            throws Exception {
        try (VclodPyramidDiskStore store =
                new VclodPyramidDiskStore(tempDir, 256 * 1024L, 1, 0x11223344L)) {
            store.advanceRenderEpoch(10L);
            int compBytes =
                    store.writePage(
                            1, 0, 0, 0, 0, samplePageNodes(0, 0), VclodCodec.IDENTITY_KEY_LOOKUP);
            assertTrue(compBytes > 0);

            // Simulate Render Thread holding an active read guard on the mapped segment at epoch
            // 10.
            VclodPyramidDiskStore.ReadGuard guard = store.acquirePageReadGuard(1, 0, 0);
            assertNotNull(guard);
            assertTrue(guard.segmentView().scope().isAlive());

            // Retire segment behind quiescence fence at renderEpoch = 10 while reader guard is
            // still held.
            assertEquals(1, store.retireActiveSegmentsBehindQuiescenceFence());
            assertEquals(1, store.pendingRetiredSegmentCount());

            // Reclaim MUST NOT unmap while reader guard is held (even if epoch were acknowledged)!
            assertEquals(0, store.reclaimQuiescedSegmentsOnIoThread());
            assertTrue(
                    guard.segmentView().scope().isAlive(),
                    "Arena.ofShared() must stay alive while activeReaders > 0");

            // Release reader guard, but Render Thread has NOT yet acknowledged epoch 10 (still at
            // epoch 9):
            guard.close();
            store.acknowledgeRenderEpoch(9L);
            assertEquals(
                    0,
                    store.reclaimQuiescedSegmentsOnIoThread(),
                    "Arena.ofShared() must wait until acknowledgedRenderEpoch >= retiredAtRenderEpoch");

            // Render Thread acknowledges epoch 10 -> IO thread now safely closes Arena.ofShared()!
            store.acknowledgeRenderEpoch(10L);
            assertEquals(1, store.reclaimQuiescedSegmentsOnIoThread());
            assertEquals(0, store.pendingRetiredSegmentCount());
            assertEquals(1L, store.totalSegmentsUnmapped());
            assertFalse(
                    guard.segmentView().scope().isAlive(),
                    "Arena.ofShared() must be cleanly closed after quiescence fence clears");
        }
    }

    @Test
    void enforcesRadiusBudgetHardDropGeometryEpochAndSoftServeStaleAcrossReopen(
            @TempDir Path tempDir) throws Exception {
        // 1. Write valid page at (0,0) and stale-optical page at (1,0), plus verify >256c LOD 1
        // budget rejection.
        try (VclodPyramidDiskStore writer =
                new VclodPyramidDiskStore(tempDir, 256 * 1024L, 1, 0xAAAAL)) {
            assertEquals(
                    0,
                    writer.writePage(
                            1, 40, 0, 0, 0, samplePageNodes(20, 0), VclodCodec.IDENTITY_KEY_LOOKUP),
                    "LOD 1 quadrant at chunk 324 (> 256c) must be rejected by disk budget");
            assertTrue(
                    writer.writePageWithPolicy(
                                    1,
                                    0,
                                    0,
                                    0,
                                    0,
                                    samplePageNodes(0, 0),
                                    VclodCodec.IDENTITY_KEY_LOOKUP,
                                    1,
                                    0xAAAAL)
                            > 0);
            assertTrue(
                    writer.writePageWithPolicy(
                                    1,
                                    1,
                                    0,
                                    0,
                                    0,
                                    samplePageNodes(1, 0),
                                    VclodCodec.IDENTITY_KEY_LOOKUP,
                                    1,
                                    0xBBBBL)
                            > 0);
            assertTrue(
                    writer.writePageWithPolicy(
                                    2,
                                    2,
                                    0,
                                    0,
                                    0,
                                    samplePageNodes(2, 0),
                                    VclodCodec.IDENTITY_KEY_LOOKUP,
                                    2,
                                    0xAAAAL)
                            > 0);
        }

        // 2. Reopen with expectedGeometryEpoch=1, expectedOpticalPolicyHash=0xAAAA:
        //    - page (0,0): VALID hit -> off-heap scratch populated
        //    - page (1,0): STALE soft-serve hit (still renders while background rebakes!)
        //    - page (2,0) LOD 2 (epoch=2 != 1): HARD_DROP_GEOMETRY_EPOCH
        try (VclodPyramidDiskStore reader =
                new VclodPyramidDiskStore(tempDir, 256 * 1024L, 1, 0xAAAAL)) {
            VclodPyramidDiskStore.PageLoadOutcome ok =
                    reader.loadPageIntoOffHeapScratch(
                            1, 0, 0, VclodCodec.IDENTITY_ID_RESOLVER, null);
            assertEquals(VclodV5Codec.HeaderStatus.VALID, ok.status());
            assertTrue(ok.hit());
            assertEquals(1, ok.entryCount());
            assertEquals(GeneralQuadLayout.BYTE_SIZE, ok.generalQuadBytes());

            VclodPyramidDiskStore.PageLoadOutcome stale =
                    reader.loadPageIntoOffHeapScratch(
                            1, 1, 0, VclodCodec.IDENTITY_ID_RESOLVER, null);
            assertEquals(VclodV5Codec.HeaderStatus.STALE_OPTICAL_POLICY, stale.status());
            assertTrue(stale.hit(), "Optical policy hash mismatch must soft-serve STALE");
            assertEquals(1L, reader.totalPagesSoftServedStale());

            VclodPyramidDiskStore.PageLoadOutcome dropped =
                    reader.loadPageIntoOffHeapScratch(
                            2, 2, 0, VclodCodec.IDENTITY_ID_RESOLVER, null);
            assertEquals(VclodV5Codec.HeaderStatus.HARD_DROP_GEOMETRY_EPOCH, dropped.status());
            assertFalse(dropped.hit(), "Geometry epoch mismatch must hard-drop");
            assertEquals(1L, reader.totalPagesHardDropped());

            // 3. Incremental live-worker LOD 1 seeding + bottom-up LOD 2..4 rollup writes all 4
            // pyramid tiers,
            //    keeping MacroCard16 at LOD 1..2 and 0 MacroCard16 at LOD 3..4!
            int levels =
                    reader.seedLod1PageAndRollupParents(
                            3, 0, 0, 0, samplePageNodes(3, 0), VclodCodec.IDENTITY_KEY_LOOKUP);
            assertEquals(
                    4,
                    levels,
                    "seedLod1PageAndRollupParents must populate LOD 1, 2, 3, and 4 pages");
            VclodPyramidDiskStore.PageLoadOutcome l2 =
                    reader.loadPageIntoOffHeapScratch(
                            2, 3, 0, VclodCodec.IDENTITY_ID_RESOLVER, null);
            assertTrue(
                    l2.hit() && l2.generalQuadBytes() > 0,
                    "Rolled-up LOD 2 must retain P1 MacroCard16 proxies");
            VclodPyramidDiskStore.PageLoadOutcome l3 =
                    reader.loadPageIntoOffHeapScratch(
                            3, 3, 0, VclodCodec.IDENTITY_ID_RESOLVER, null);
            assertTrue(
                    l3.hit() && l3.generalQuadBytes() == 0,
                    "Rolled-up LOD 3 must be 100% Stream 0 (0 MacroCard16)");
            VclodPyramidDiskStore.PageLoadOutcome l4 =
                    reader.loadPageIntoOffHeapScratch(
                            4, 3, 0, VclodCodec.IDENTITY_ID_RESOLVER, null);
            assertTrue(
                    l4.hit() && l4.generalQuadBytes() == 0,
                    "Rolled-up LOD 4 must be 100% Stream 0 (0 MacroCard16)");

            // 4. Zero-Java-heap steady-state FFM off-heap load verification via
            // MutablePageLoadOutcome.
            VclodPyramidDiskStore.MutablePageLoadOutcome reusableOut =
                    new VclodPyramidDiskStore.MutablePageLoadOutcome();
            for (int w = 0; w < 6; w++) {
                assertTrue(
                        reader.loadPageIntoOffHeapScratch(
                                2, 3, 0, VclodCodec.IDENTITY_ID_RESOLVER, null, reusableOut));
            }
            ThreadMXBean tmx = (ThreadMXBean) ManagementFactory.getThreadMXBean();
            if (tmx.isThreadAllocatedMemorySupported() && tmx.isThreadAllocatedMemoryEnabled()) {
                long tid = Thread.currentThread().threadId();
                long before = tmx.getThreadAllocatedBytes(tid);
                for (int r = 0; r < 10; r++) {
                    assertTrue(
                            reader.loadPageIntoOffHeapScratch(
                                    2, 3, 0, VclodCodec.IDENTITY_ID_RESOLVER, null, reusableOut));
                }
                long after = tmx.getThreadAllocatedBytes(tid);
                assertEquals(
                        0L,
                        after - before,
                        "Steady-state FFM off-heap page load must allocate strictly 0 B on Java heap");
            }
        }

        // 5. Segment remount with a truncated/skipped lower-ID file must not overwrite higher-ID
        // segment or OOB.
        Path remountDir = tempDir.resolve("remount_safe");
        Files.createDirectories(remountDir);
        Files.write(remountDir.resolve("pack_0000.vclod5"), new byte[8]); // skipped (< header)
        try (VclodPyramidDiskStore s1 =
                new VclodPyramidDiskStore(
                        remountDir, 64L * 1024L, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 777L)) {
            assertTrue(
                    s1.writePage(
                                    1,
                                    0,
                                    0,
                                    0,
                                    0,
                                    samplePageNodes(0, 0),
                                    VclodCodec.IDENTITY_KEY_LOOKUP)
                            > 0);
        }
        // Reopen with larger segmentSizeBytes (128 KiB > 64 KiB existing file) and write until
        // rollover.
        try (VclodPyramidDiskStore s2 =
                new VclodPyramidDiskStore(
                        remountDir, 128L * 1024L, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 777L)) {
            assertTrue(s2.hasPage(1, 0, 0), "Existing pack_0001.vclod5 page must survive remount");
            for (int i = 1; i <= 120; i++) {
                assertTrue(
                        s2.writePage(
                                        1,
                                        i,
                                        0,
                                        i * 8,
                                        0,
                                        samplePageNodes(i, 0),
                                        VclodCodec.IDENTITY_KEY_LOOKUP)
                                > 0);
            }
            assertTrue(
                    s2.hasPage(1, 0, 0),
                    "Higher segment rollover must never overwrite pack_0001.vclod5");
        }
    }

    @Test
    void compactsDeadSegmentsDeletesRetiredFilesAndTruncatesTailOnClose(@TempDir Path tempDir)
            throws Exception {
        Path compactDir = tempDir.resolve("compact_test");
        long liveBytesExpected;
        try (VclodPyramidDiskStore store =
                new VclodPyramidDiskStore(
                        compactDir, 64L * 1024L, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0x1234L)) {
            store.advanceRenderEpoch(5L);
            // Overwrite the same 2 pages with distinct content across multiple 64 KiB segments so
            // older segments die.
            for (int version = 0; version < 220; version++) {
                List<VclodV5Codec.PageNodeEntry> nodes = samplePageNodesWithTag(0, 0, version);
                assertTrue(
                        store.writePage(1, 0, 0, 0, 0, nodes, VclodCodec.IDENTITY_KEY_LOOKUP) > 0);
            }
            assertTrue(
                    store.liveSegmentCount() >= 2,
                    "Repeated overwrites must spill across multiple segments");
            assertTrue(store.totalWrittenRecordBytes() > store.liveIndexedRecordBytes() * 4L);

            int retired = store.compactIfFragmented(true);
            assertTrue(retired >= 2, "Compaction must retire fragmented/dead segments");
            assertEquals(1L, store.totalCompactions());
            // Quiescence fence clears -> dead segments unmapped and deleted from disk!
            store.acknowledgeRenderEpoch(5L);
            assertEquals(retired, store.reclaimQuiescedSegmentsOnIoThread());
            assertTrue(
                    store.totalSegmentsDeleted() >= retired,
                    "Retired compacted segments must be deleted after quiescence");
            assertEquals(1, store.liveSegmentCount());
            assertEquals(
                    store.liveIndexedRecordBytes(),
                    store.totalWrittenRecordBytes(),
                    "Compacted store must have 0 dead record bytes");
            liveBytesExpected = store.liveIndexedRecordBytes();

            VclodPyramidDiskStore.PageLoadOutcome ok =
                    store.loadPageIntoOffHeapScratch(
                            1, 0, 0, VclodCodec.IDENTITY_ID_RESOLVER, null);
            assertTrue(
                    ok.hit() && ok.entryCount() == 1,
                    "Live page must remain readable after compaction");
        }
        // After close, surviving pack file must be truncated strictly to writeCursor (0 tail slack)
        // and reopen cleanly.
        List<Path> remainingPacks;
        try (var stream = Files.list(compactDir)) {
            remainingPacks =
                    stream.filter(p -> p.getFileName().toString().endsWith(".vclod5")).toList();
        }
        assertEquals(1, remainingPacks.size(), "Only the compacted segment must remain on disk");
        assertEquals(
                liveBytesExpected,
                Files.size(remainingPacks.getFirst()),
                "Closed segment must be truncated to exact writeCursor (0 pre-allocated tail slack)");

        try (VclodPyramidDiskStore reopened =
                new VclodPyramidDiskStore(
                        compactDir, 64L * 1024L, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0x1234L)) {
            assertTrue(reopened.hasPage(1, 0, 0));
            assertEquals(liveBytesExpected, reopened.liveIndexedRecordBytes());
            VclodPyramidDiskStore.PageLoadOutcome ok =
                    reopened.loadPageIntoOffHeapScratch(
                            1, 0, 0, VclodCodec.IDENTITY_ID_RESOLVER, null);
            assertTrue(ok.hit() && ok.entryCount() == 1);
        }
    }

    private static List<VclodV5Codec.PageNodeEntry> samplePageNodesWithTag(
            int pageX, int pageZ, int tag) {
        int sx = pageX * 16;
        int sz = pageZ * 16;
        long nk = PackedNodeKey.fromSection(0, sx, 4, sz);
        int[] vq = new int[400]; // 200 quads -> ~1.6 KiB raw per version so 220 versions span
        // multiple 64 KiB segments
        for (int i = 0; i < 200; i++) {
            vq[i * 2] =
                    QuadData.packWord0Raw(
                            (i + tag) & 15,
                            (i >>> 4) & 15,
                            (tag >>> 2) & 15,
                            1,
                            1,
                            i % 6,
                            0xF0,
                            true);
            vq[i * 2 + 1] = QuadData.packWord1Raw(1 + ((i + tag) & 63), false, false, 0, 0, 1);
        }
        return List.of(
                new VclodV5Codec.PageNodeEntry(
                        nk,
                        (byte) 1,
                        (byte) 0x55,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 64,
                        (short) 80,
                        vq,
                        new int[0],
                        new int[] {0xFFFFFFFF}));
    }
}
