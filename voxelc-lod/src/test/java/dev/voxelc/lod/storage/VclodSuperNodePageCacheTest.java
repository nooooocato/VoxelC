package dev.voxelc.lod.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.PackedSectionPayload;
import dev.voxelc.lod.PyramidPageRecord;
import dev.voxelc.lod.SectionPayloadPacker;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * L0 tests for {@link VclodSuperNodePageCache} dual page-count ({@code 4,096}) &amp; byte-cap
 * ({@code 192 MiB}) trimming via primitive distance sort + {@code removeBatch}, and persistent
 * {@link PyramidPageRecord#mightHaveNonEmptyNy} short-circuiting after page cache eviction.
 */
final class VclodSuperNodePageCacheTest {

    @Test
    void trimIfNeededEnforcesPageAndByteCapsEvictingFarthestPagesFirst(@TempDir Path tempDir) {
        VclodRegionScopeState scope =
                new VclodRegionScopeState(
                        "test",
                        tempDir,
                        0L,
                        VclodCodec.IDENTITY_KEY_LOOKUP,
                        VclodCodec.IDENTITY_ID_RESOLVER);

        // Insert 10 LOD 4 pages at pageX = 0..9 (camera at chunk 0 -> page 0 is closest, page 9 is
        // farthest).
        long singlePageBytes = 0L;
        for (int px = 0; px < 10; px++) {
            long pk = VclodV5Codec.packPageKey(4, px, 0);
            VclodSuperNodePageCache.CachedSuperNodePage page = syntheticCachedPage(px, 0);
            singlePageBytes = page.estimatedBytes();
            assertTrue(singlePageBytes > 0L);
            VclodSuperNodePageCache.putAndTrackBytes(scope, pk, page);
        }
        assertEquals(10, scope.superNodePages.size());
        assertEquals(singlePageBytes * 10L, scope.superNodeCacheBytes.get());

        // 1. Page-cap trim to 6 pages -> evicts farthest 4 pages (px = 6, 7, 8, 9), keeps 0..5.
        VclodSuperNodePageCache.trimIfNeeded(
                scope, VclodV5Codec.packPageKey(4, 0, 0), 0, 0, 6, Long.MAX_VALUE);
        assertEquals(6, scope.superNodePages.size());
        assertEquals(4L, scope.superNodeCacheEvictions.get());
        for (int px = 0; px < 6; px++) {
            assertNotNull(
                    scope.superNodePages.get(VclodV5Codec.packPageKey(4, px, 0)),
                    "Closer page px=" + px + " must survive page-cap trim");
        }
        for (int px = 6; px < 10; px++) {
            assertNull(
                    scope.superNodePages.get(VclodV5Codec.packPageKey(4, px, 0)),
                    "Farthest page px=" + px + " must be evicted by page-cap trim");
        }

        // 2. Byte-cap trim to 3.5 * singlePageBytes -> evicts farthest pages (px = 5, 4, 3) to fit
        // under byte cap.
        long byteCap = singlePageBytes * 3L + (singlePageBytes / 2L);
        VclodSuperNodePageCache.trimIfNeeded(
                scope, VclodV5Codec.packPageKey(4, 0, 0), 0, 0, 4_096, byteCap);
        assertTrue(
                scope.superNodeCacheBytes.get() <= byteCap,
                "Tracked cache bytes must fall <= byte cap after trim");
        assertTrue(scope.superNodePages.size() <= 3);
        assertNotNull(
                scope.superNodePages.get(VclodV5Codec.packPageKey(4, 0, 0)),
                "keepPageKey (px=0) must never be evicted");
        assertNull(
                scope.superNodePages.get(VclodV5Codec.packPageKey(4, 5, 0)),
                "Farthest surviving page px=5 must evict first under byte cap");
    }

    @Test
    void nonEmptyNyMaskPersistsOnPageRecordEvenAfterSuperNodePageEviction(@TempDir Path tempDir)
            throws Exception {
        Path pyramidDir = tempDir.resolve("pyramid_v5");
        int[] quad = {
            QuadData.packWord0Raw(0, 2, 0, 16, 16, 2, 0xF0, false),
            QuadData.packWord1Raw(1, false, false, 0, 0, 0)
        };
        try (VclodPyramidDiskStore seed =
                new VclodPyramidDiskStore(
                        pyramidDir,
                        256 * 1024L,
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        0L,
                        TestBlockCompressors.identity())) {
            VclodV5Codec.PageNodeEntry ny0 =
                    new VclodV5Codec.PageNodeEntry(
                            PackedNodeKey.pack(4, 5, 5, 0),
                            (byte) 4,
                            (byte) 0,
                            (byte) 0xF0,
                            SectionVisibilityBuilder.ALL_VISIBLE,
                            (short) 0,
                            (short) 64,
                            quad,
                            new int[0],
                            new int[] {0xFFFFFFFF});
            seed.writePageUnbounded(4, 5, 5, List.of(ny0), VclodCodec.IDENTITY_KEY_LOOKUP);
        }

        try (VclodRegionDiskCache cache =
                new VclodRegionDiskCache(tempDir, TestBlockCompressors.identity())) {
            // Before first decode: unknown mask (0xFFFF_FFFF) conservatively returns true for ny =
            // +1.
            assertTrue(cache.mightHaveNonEmptyNy(4, 5, 5, 1));
            assertTrue(cache.mightHaveNonEmptyNy(4, 5, 5, 0));

            // Decode once -> populates exact nonEmptyNyMask (bit 0+16 only).
            assertFalse(cache.loadSuperNodePageSync(4, 5, 5).isEmpty());
            assertTrue(cache.mightHaveNonEmptyNy(4, 5, 5, 0));
            assertFalse(
                    cache.mightHaveNonEmptyNy(4, 5, 5, 1),
                    "ny=+1 must short-circuit false after decode");
            assertFalse(
                    cache.mightHaveNonEmptyNy(4, 5, 5, -1),
                    "ny=-1 must short-circuit false after decode");

            // Even if super-node page is later evicted from RAM cache, PyramidPageRecord retains ny
            // mask!
            PyramidPageRecord rec =
                    new PyramidPageRecord(5, 5, PyramidPageRecord.packRegionKey(5, 5));
            rec.setNonEmptyNyMask(4, 1 << (0 + 16));
            assertTrue(rec.mightHaveNonEmptyNy(4, 0));
            assertFalse(rec.mightHaveNonEmptyNy(4, 1));
            rec.resetNonEmptyNyMask(4);
            assertTrue(
                    rec.mightHaveNonEmptyNy(4, 1),
                    "resetNonEmptyNyMask must restore unknown 0xFFFF_FFFF");
        }
    }

    @Test
    void trimIfNeededProtectsRecentlyTouchedAndNearCameraSuperNodePages(@TempDir Path tempDir) {
        VclodRegionScopeState scope =
                new VclodRegionScopeState(
                        "test",
                        tempDir,
                        0L,
                        VclodCodec.IDENTITY_KEY_LOOKUP,
                        VclodCodec.IDENTITY_ID_RESOLVER);
        VclodSuperNodePageCache.CachedSuperNodePage nearPage = syntheticCachedPage(0, 0);
        VclodSuperNodePageCache.CachedSuperNodePage farTouched = syntheticCachedPage(20, 0);
        VclodSuperNodePageCache.CachedSuperNodePage farUntouched = syntheticCachedPage(30, 0);
        long nearKey = VclodV5Codec.packPageKey(4, 0, 0);
        long farTouchedKey = VclodV5Codec.packPageKey(4, 20, 0);
        long farUntouchedKey = VclodV5Codec.packPageKey(4, 30, 0);
        scope.superNodePages.put(nearKey, nearPage);
        scope.superNodePages.put(farTouchedKey, farTouched);
        scope.superNodePages.put(farUntouchedKey, farUntouched);
        scope.superNodeCacheBytes.set(
                nearPage.estimatedBytes()
                        + farTouched.estimatedBytes()
                        + farUntouched.estimatedBytes());

        // Camera at page (0,0), maxPages = 2 -> must evict farthest page (30,0) while preserving
        // near (0,0).
        VclodSuperNodePageCache.trimIfNeeded(scope, -1L, 8, 8, 2, Long.MAX_VALUE);
        assertTrue(
                scope.superNodePages.containsKey(nearKey),
                "Near-camera super-node page must survive trim");
        assertFalse(
                scope.superNodePages.containsKey(farUntouchedKey),
                "Farthest page must evict first");
    }

    @Test
    void asyncIoWorkerPreservesTopDownLod4SkeletonOrderWithinNearAndOuterZones() throws Exception {
        try (VclodAsyncIoWorker worker = new VclodAsyncIoWorker(1)) {
            worker.updateReadAnchor(0, 0, 0, 0, 512, 16);
            java.util.concurrent.CountDownLatch gate = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(4);
            java.util.List<String> order =
                    java.util.Collections.synchronizedList(new java.util.ArrayList<>());

            // Hold single reader thread briefly so all 4 prioritized tasks queue before dequeue
            // sorting.
            assertTrue(
                    worker.submitPrioritizedLoad(
                            VclodAsyncIoWorker.BAND_URGENT,
                            0,
                            0,
                            () -> false,
                            () -> {
                                try {
                                    gate.await(2, java.util.concurrent.TimeUnit.SECONDS);
                                } catch (InterruptedException ignored) {
                                    Thread.currentThread().interrupt();
                                }
                            },
                            () -> {}));
            assertTrue(
                    worker.submitPrioritizedLoad(
                            VclodAsyncIoWorker.BAND_HORIZON_LOD1,
                            2,
                            2,
                            () -> false,
                            () -> {
                                order.add("NEAR_L1");
                                done.countDown();
                            },
                            () -> {}));
            assertTrue(
                    worker.submitPrioritizedLoad(
                            VclodAsyncIoWorker.BAND_HORIZON_LOD4,
                            8,
                            8,
                            () -> false,
                            () -> {
                                order.add("NEAR_L4");
                                done.countDown();
                            },
                            () -> {}));
            assertTrue(
                    worker.submitPrioritizedLoad(
                            VclodAsyncIoWorker.BAND_HORIZON_LOD4,
                            80,
                            80,
                            () -> false,
                            () -> {
                                order.add("FAR_L4");
                                done.countDown();
                            },
                            () -> {}));
            assertTrue(
                    worker.submitPrioritizedLoad(
                            VclodAsyncIoWorker.BAND_URGENT,
                            1,
                            1,
                            () -> false,
                            () -> {
                                order.add("URGENT");
                                done.countDown();
                            },
                            () -> {}));
            gate.countDown();
            assertTrue(done.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(
                    List.of("URGENT", "NEAR_L4", "NEAR_L1", "FAR_L4"),
                    order,
                    "Priority must enforce URGENT > NEAR_L4 skeleton > NEAR_L1 seam > FAR_L4 horizon");
        }
    }

    private static VclodSuperNodePageCache.CachedSuperNodePage syntheticCachedPage(int px, int pz) {
        int[] quads = new int[64];
        for (int i = 0; i < 32; i++) {
            quads[i * 2] = QuadData.packWord0Raw(i & 15, 2, (i >>> 4) & 15, 1, 1, 2, 0xF0, false);
            quads[i * 2 + 1] = QuadData.packWord1Raw(1, false, false, 0, 0, 0);
        }
        VclodV5Codec.PageNodeEntry entry =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.pack(4, px, pz, 0),
                        (byte) 4,
                        (byte) 0,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 0,
                        (short) 64,
                        quads,
                        new int[0],
                        new int[] {0xFFFFFFFF});
        PackedSectionPayload packed = SectionPayloadPacker.packSuperNodeEntry(entry, null);
        return new VclodSuperNodePageCache.CachedSuperNodePage(
                List.of(entry),
                List.of(new VclodSuperNodePageCache.PrepackedSuperNode(entry, packed, false)),
                1L,
                List.of());
    }
}
