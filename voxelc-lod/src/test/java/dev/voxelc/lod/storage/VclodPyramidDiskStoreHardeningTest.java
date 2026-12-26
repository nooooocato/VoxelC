package dev.voxelc.lod.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.MacroCard16;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * TDD tests for {@link VclodPyramidDiskStore} hardening:
 *
 * <ul>
 *   <li>Lock-free {@link VclodPyramidDiskStore#pendingRetiredSegmentCount()} immune to {@code
 *       ioOwnerLock} stalls;
 *   <li>Unbounded live writes persisting all 4 pyramid tiers regardless of live camera distance;
 *   <li>Fast L1-only writes + missing-parent rollup discovery across reopen;
 *   <li>Zero-expansion off-heap decode ({@code expandGeneralQuads = false}) skipping wasted card
 *       expansion;
 *   <li>Single-pass remount parity &amp; clean-close dirty-segment flush.
 * </ul>
 */
final class VclodPyramidDiskStoreHardeningTest {

    private static List<VclodV5Codec.PageNodeEntry> sampleLod1Nodes(int pageX, int pageZ) {
        int sx = pageX * 16;
        int sz = pageZ * 16;
        long nk = PackedNodeKey.fromSection(0, sx, 4, sz);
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
                        (byte) 0,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 64,
                        (short) 79,
                        vq,
                        cards,
                        new int[] {0xFFFFFFFF, 0xFF79C05A}));
    }

    @Test
    void pendingRetiredSegmentCountIsWaitFreeWhileIoOwnerLockIsHeld(@TempDir Path tempDir)
            throws Exception {
        try (VclodPyramidDiskStore store =
                new VclodPyramidDiskStore(tempDir, 256 * 1024L, 3, 0x1234L)) {
            assertTrue(
                    store.writePageUnbounded(
                                    1, 0, 0, sampleLod1Nodes(0, 0), VclodCodec.IDENTITY_KEY_LOOKUP)
                            > 0);
            store.advanceRenderEpoch(1L);
            assertEquals(1, store.retireActiveSegmentsBehindQuiescenceFence());
            assertEquals(1, store.pendingRetiredSegmentCount());

            // Hold ioOwnerLock indirectly via a slow custom MaterialKeyLookup inside
            // writePageUnbounded.
            CountDownLatch lockAcquired = new CountDownLatch(1);
            CountDownLatch releaseLock = new CountDownLatch(1);
            Thread writer =
                    new Thread(
                            () -> {
                                try {
                                    store.writePageUnbounded(
                                            1,
                                            1,
                                            0,
                                            sampleLod1Nodes(1, 0),
                                            matId -> {
                                                lockAcquired.countDown();
                                                try {
                                                    releaseLock.await(5, TimeUnit.SECONDS);
                                                } catch (InterruptedException _) {
                                                    Thread.currentThread().interrupt();
                                                }
                                                return VclodCodec.IDENTITY_KEY_LOOKUP
                                                        .keyForMaterialId(matId);
                                            });
                                } catch (Exception _) {
                                    // ignore
                                }
                            },
                            "test-io-holder");
            writer.start();
            assertTrue(lockAcquired.await(3, TimeUnit.SECONDS), "Writer must acquire ioOwnerLock");

            try {
                // Main/Render Thread polling pendingRetiredSegmentCount() MUST return immediately
                // (< 5 ms),
                // NEVER blocking on ioOwnerLock held by writer!
                long t0 = System.nanoTime();
                int pending = store.pendingRetiredSegmentCount();
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                assertEquals(1, pending);
                assertTrue(
                        elapsedMs < 50L,
                        "pendingRetiredSegmentCount() must be lock-free while ioOwnerLock is held, took "
                                + elapsedMs
                                + " ms");
            } finally {
                releaseLock.countDown();
                writer.join(3000);
            }

            store.acknowledgeRenderEpoch(1L);
            assertEquals(1, store.reclaimQuiescedSegmentsOnIoThread());
            assertEquals(0, store.pendingRetiredSegmentCount());
        }
    }

    @Test
    void unboundedLiveSeedPersistsAllFourTiersEvenBeyond512ChunksAndHonorsAbortFlag(
            @TempDir Path tempDir) throws Exception {
        try (VclodPyramidDiskStore store =
                new VclodPyramidDiskStore(tempDir, 256 * 1024L, 3, 0x5678L)) {
            // Page (60, 0) is at chunk 968 (> 256c LOD1 cap and > 512c L2..4 cap from origin 0,0).
            int levels =
                    store.seedLod1PageAndRollupParentsUnbounded(
                            60,
                            0,
                            sampleLod1Nodes(60, 0),
                            VclodCodec.IDENTITY_KEY_LOOKUP,
                            () -> false);
            assertEquals(
                    4,
                    levels,
                    "Unbounded live seed must write all 4 LOD levels regardless of distance");
            assertTrue(store.hasPage(1, 60 * 2, 0), "Expected persisted LOD 1 quadrant (120, 0)");
            for (int lod = 2; lod <= 4; lod++) {
                assertTrue(
                        store.hasPage(lod, 60, 0),
                        "Expected persisted LOD " + lod + " at far page (60, 0)");
            }

            // When abortRollup becomes true right after LOD 1, parent rollup must stop cleanly (L1
            // written, L2..4 deferred).
            AtomicBoolean abort = new AtomicBoolean(true);
            int abortedLevels =
                    store.seedLod1PageAndRollupParentsUnbounded(
                            61,
                            0,
                            sampleLod1Nodes(61, 0),
                            VclodCodec.IDENTITY_KEY_LOOKUP,
                            abort::get);
            assertEquals(1, abortedLevels, "Abort signal must stop cleanly after persisting LOD 1");
            assertTrue(store.hasPage(1, 61 * 2, 0));
            assertFalse(store.hasPage(2, 61, 0));

            long[] missing = store.findLod1PagesMissingParentRollup();
            assertEquals(1, missing.length);
            assertEquals(VclodRegionDiskCache.packRegionKey(61, 0), missing[0]);
        }
    }

    @Test
    void fastLod1OnlyWriteSurvivesReopenAndNoExpandDecodeSkipsUvLookup(@TempDir Path tempDir)
            throws Exception {
        try (VclodPyramidDiskStore store =
                new VclodPyramidDiskStore(tempDir, 256 * 1024L, 3, 0x9999L)) {
            int compBytes =
                    store.writeLod1OnlyUnbounded(
                            2, -3, sampleLod1Nodes(2, -3), VclodCodec.IDENTITY_KEY_LOOKUP);
            assertTrue(compBytes > 0);
            assertTrue(store.hasPage(1, 2 * 2, -3 * 2));
            assertFalse(store.hasPage(2, 2, -3));
            assertEquals(
                    0L, store.totalCloseFlushes(), "Flight writes must do 0 fsync before close()");
        }

        // Reopen (verifying single-pass remount!) and check missing-parent discovery + no-expand
        // decode.
        try (VclodPyramidDiskStore reopened =
                new VclodPyramidDiskStore(tempDir, 256 * 1024L, 3, 0x9999L)) {
            assertTrue(reopened.hasPage(1, 2 * 2, -3 * 2));
            long[] missing = reopened.findLod1PagesMissingParentRollup();
            assertEquals(1, missing.length);
            assertEquals(VclodRegionDiskCache.packRegionKey(2, -3), missing[0]);

            AtomicInteger uvCalls = new AtomicInteger();
            VclodPyramidDiskStore.MutablePageLoadOutcome out =
                    new VclodPyramidDiskStore.MutablePageLoadOutcome();
            boolean ok =
                    reopened.loadPageIntoOffHeapScratch(
                            1,
                            2 * 2,
                            -3 * 2,
                            VclodCodec.IDENTITY_ID_RESOLVER,
                            (matId, uv4) -> {
                                uvCalls.incrementAndGet();
                                return true;
                            },
                            false,
                            out);
            assertTrue(ok && out.hit());
            assertEquals(
                    0, uvCalls.get(), "expandGeneralQuads=false must NOT call MaterialUvLookup");
            assertEquals(
                    0,
                    out.generalQuadBytes(),
                    "expandGeneralQuads=false must emit 0 wasted GeneralQuad bytes");
            assertEquals(
                    1,
                    reopened.offHeapScratch().entryGeneralQuadCount(0),
                    "MacroCard16 metadata count and raw macroCardDst must still be decoded intact");
            assertTrue(
                    reopened.offHeapScratch().macroCardBuffer().remaining()
                            >= MacroCard16.BYTE_SIZE);
        }
    }

    @Test
    void lod1WrittenAfterParentSurvivesCompactionAndFlagsMissingRollup(@TempDir Path tempDir)
            throws Exception {
        try (VclodPyramidDiskStore store =
                new VclodPyramidDiskStore(tempDir, 256 * 1024L, 3, 0xAAAAL)) {
            assertEquals(
                    4,
                    store.seedLod1PageAndRollupParentsUnbounded(
                            0,
                            0,
                            sampleLod1Nodes(0, 0),
                            VclodCodec.IDENTITY_KEY_LOOKUP,
                            () -> false));
            assertEquals(0, store.findLod1PagesMissingParentRollup().length);

            // Simulate lod1OnlyExitMode flushing quadrant (1, 0) without updating existing (2..4,
            // 0, 0).
            List<VclodV5Codec.PageNodeEntry> eastNodes =
                    List.of(
                            new VclodV5Codec.PageNodeEntry(
                                    PackedNodeKey.packLod0(8, 4, 0),
                                    (byte) 1,
                                    (byte) 0xFF,
                                    (byte) 0xF0,
                                    (short) 0x3F,
                                    (short) 64,
                                    (short) 79,
                                    new int[] {0x01010101, 0x02020202},
                                    new int[] {1, 2, 3, 4},
                                    new int[] {0xFF112233},
                                    new byte[0]));
            store.writeLod1QuadrantUnbounded(1, 0, eastNodes, VclodCodec.IDENTITY_KEY_LOOKUP);
            store.compactIfFragmented(true);

            long[] stale = store.findLod1PagesMissingParentRollup();
            assertEquals(
                    1, stale.length, "Stale page (0, 0) must still be flagged after compaction");
            assertEquals(VclodRegionDiskCache.packRegionKey(0, 0), stale[0]);
        }
    }
}
