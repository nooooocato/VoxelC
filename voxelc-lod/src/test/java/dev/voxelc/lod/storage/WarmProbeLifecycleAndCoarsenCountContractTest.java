package dev.voxelc.lod.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.PyramidPageRecord;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Red-lock contract tests for RF-19 ({@code [R18-B3]} and {@code [R18-B4]}) disk-cache invariants:
 *
 * <ul>
 *   <li>{@link VclodRegionDiskCache#pendingCoarsenBlockingPageCount()} accurately counts dirty
 *       pages with {@link PyramidPageRecord#hasCoarsenBlockingDirty()} and drops to {@code 0} once
 *       flushed or proven already-persisted via read-only warm probe (even while deferred warm
 *       rewrites keep {@link VclodRegionDiskCache#pendingDirtyRegionCount()} &gt; {@code 0});
 *   <li>{@link VclodPyramidPageFlusher#scheduleDuePagesParallel} caps warm probes per sweep to
 *       {@code <= maxPages}, routes them through non-urgent prioritized loads, expires them on
 *       staleness/shutdown, and releases {@code lod1LoadQueued} and {@code pendingAsyncLoads} on
 *       queue eviction, staleness expiration, or {@code closeWithin};
 *   <li>{@link VclodPyramidPageDecoder#loadPageIntoRam} preserves caller-owned {@code
 *       lod1LoadQueued} and {@code fullLoadQueued} async queue tokens.
 * </ul>
 */
final class WarmProbeLifecycleAndCoarsenCountContractTest {

    private static final int MAT_STONE = 15;
    private static final long QUIET_SETTLE_NANOS = 1_500_000_000L;

    private record ProbeHarness(
            VclodPyramidDiskStore store,
            VclodAsyncIoWorker ioWorker,
            AtomicBoolean closing,
            AtomicInteger pendingAsyncLoads,
            VclodPyramidPageFlusher flusher,
            VclodRegionScopeState scope,
            List<PyramidPageRecord> pages)
            implements AutoCloseable {

        static ProbeHarness open(Path seededDir, int pageCount, long nowNanos) throws IOException {
            VclodPyramidDiskStore store =
                    new VclodPyramidDiskStore(
                            seededDir.resolve("pyramid_v5"),
                            VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                            0L);
            VclodAsyncIoWorker ioWorker = new VclodAsyncIoWorker(1);
            AtomicBoolean closing = new AtomicBoolean(false);
            AtomicInteger pendingAsyncLoads = new AtomicInteger(0);
            AtomicLong pyramidDataGeneration = new AtomicLong(0L);
            AtomicLong ramLoadGeneration = new AtomicLong(0L);
            VclodEventQueue eventQueue = new VclodEventQueue();
            VclodPyramidPageDecoder.StoreProvider storeProvider = (s, allow) -> s.pyramidStore;
            VclodPyramidPageDecoder decoder =
                    new VclodPyramidPageDecoder(
                            closing,
                            pyramidDataGeneration,
                            ramLoadGeneration,
                            eventQueue,
                            storeProvider);
            VclodPyramidPageFlusher flusher =
                    new VclodPyramidPageFlusher(
                            VclodRegionDiskCache.DEFAULT_FLUSH_AGE_NANOS,
                            VclodRegionDiskCache.DEFAULT_FLUSH_THRESHOLD_BYTES,
                            ioWorker,
                            closing,
                            pendingAsyncLoads,
                            pyramidDataGeneration,
                            new AtomicLong(),
                            new AtomicLong(),
                            new AtomicLong(),
                            eventQueue,
                            decoder,
                            storeProvider,
                            (s, keep) -> {});
            VclodRegionScopeState scope =
                    new VclodRegionScopeState(
                            "",
                            seededDir,
                            0L,
                            VclodCodec.IDENTITY_KEY_LOOKUP,
                            VclodCodec.IDENTITY_ID_RESOLVER,
                            false);
            scope.pyramidStore = store;
            List<PyramidPageRecord> pages =
                    populateUnprovenWarmDirtyPages(scope, pageCount, nowNanos);
            return new ProbeHarness(
                    store, ioWorker, closing, pendingAsyncLoads, flusher, scope, pages);
        }

        @Override
        public void close() {
            try {
                ioWorker.close();
            } finally {
                store.close();
            }
        }
    }

    private static VclodCodec.RegionEntry singleMaterialRegionEntry(
            int sx, int sy, int sz, int matId) {
        int w0 = QuadData.packWord0Raw(0, 0, 0, 4, 4, QuadDirection.UP.dir(), 0xF0, false);
        int w1 = QuadData.packWord1Raw(matId, false, false, 0, 3, 0);
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(sx, sy, sz),
                (byte) 1,
                SectionVisibilityBuilder.ALL_VISIBLE,
                (byte) 0xF0,
                new int[] {w0, w1},
                new int[] {0xFFFFFFFF});
    }

    private static VclodCodec.RegionEntry variedLod1Entry(
            int sx, int sy, int sz, int salt, int quadCount) {
        int[] quads = new int[quadCount * 2];
        int rng = salt * 0x9E3779B9 + sx * 31 + sy * 17 + sz * 13;
        for (int i = 0; i < quadCount; i++) {
            rng = rng * 1664525 + 1013904223;
            int x = (i + salt) & 7;
            int y = ((i >>> 3) + salt) & 7;
            int z = ((i >>> 6) + salt) & 7;
            int dir = (rng >>> 24) % 6;
            int w0 =
                    QuadData.packWord0Raw(
                            x,
                            y,
                            z,
                            1 + ((rng >>> 16) & 3),
                            1 + ((rng >>> 18) & 3),
                            dir,
                            (rng >>> 20) & 0xFF,
                            false);
            int matId = 1 + ((rng >>> 8) & 0xFF);
            int w1 = QuadData.packWord1Raw(matId, false, false, (rng >>> 4) & 7, 3, 0);
            quads[i * 2] = w0;
            quads[i * 2 + 1] = w1;
        }
        int[] pal = {0xFFFFFFFF, 0xFF79C05A};
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(sx, sy, sz),
                (byte) 1,
                SectionVisibilityBuilder.ALL_VISIBLE,
                (byte) 0xF0,
                quads,
                pal);
    }

    private static List<PyramidPageRecord> populateUnprovenWarmDirtyPages(
            VclodRegionScopeState scope, int pageCount, long nowNanos) {
        List<PyramidPageRecord> pages = new ArrayList<>(pageCount);
        for (int px = 0; px < pageCount; px++) {
            PyramidPageRecord page = scope.getOrCreatePage(px, 0);
            page.recordPersistedQuadrant(1, 0);
            page.quadrant(0).lastFlushedDiskBytes = 64L * 1024L;
            int chunkX = px << 4;
            int chunkZ = 0;
            VclodCodec.RegionEntry entry = singleMaterialRegionEntry(chunkX, 4, chunkZ, MAT_STONE);
            page.putEntry(
                    0,
                    PackedNodeKey.columnKey(0, chunkX, chunkZ),
                    new PyramidPageRecord.SectionLodKey(entry.sectionKey(), (byte) 1),
                    entry,
                    nowNanos,
                    false);
            scope.dirtyPages.put(page.pageCoordKey, page);
            assertTrue(
                    page.hasUnprovenWarmDirtyQuadrant(),
                    "Precondition: page (" + px + ", 0) must be an unproven warm dirty quadrant");
            assertFalse(
                    page.lod1LoadedFromDisk,
                    "Precondition: page (" + px + ", 0) must not be loaded from disk yet");
            pages.add(page);
        }
        return pages;
    }

    private static CountDownLatch blockSingleReader(VclodAsyncIoWorker ioWorker)
            throws InterruptedException {
        CountDownLatch blockerEntered = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);
        boolean submitted =
                ioWorker.submitLoad(() -> {
                    blockerEntered.countDown();
                    try {
                        releaseBlocker.await(5L, TimeUnit.SECONDS);
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                });
        assertTrue(submitted, "Reader blocker task must be accepted by VclodAsyncIoWorker");
        assertTrue(
                blockerEntered.await(5L, TimeUnit.SECONDS),
                "Single reader thread must enter blocker task promptly");
        return releaseBlocker;
    }

    private static int countLod1QueuedPages(List<PyramidPageRecord> pages) {
        int count = 0;
        for (PyramidPageRecord page : pages) {
            if (page.lod1LoadQueued.get()) {
                count++;
            }
        }
        return count;
    }

    @Test
    void pendingCoarsenBlockingPageCountTracksUnpersistedAndClearsAfterReadOnlyWarmProbe(
            @TempDir Path tempDir) throws Exception {
        try (VclodRegionDiskCache seeder = new VclodRegionDiskCache(tempDir)) {
            assertEquals(
                    0,
                    seeder.pendingCoarsenBlockingPageCount(),
                    "Fresh cache must report 0 coarsen-blocking dirty pages");

            seeder.putEntry(variedLod1Entry(0, 4, 0, 1, 160), 1_000L);
            assertTrue(
                    seeder.hasDirtyLod1Page(0, 0),
                    "Unpersisted dirty page (0, 0) must report hasDirtyLod1Page == true");
            assertEquals(
                    1,
                    seeder.pendingCoarsenBlockingPageCount(),
                    "Unpersisted dirty page (0, 0) must be counted by"
                            + " pendingCoarsenBlockingPageCount()");

            for (int cz = 0; cz < 8; cz++) {
                for (int cx = 0; cx < 4; cx++) {
                    seeder.putEntry(variedLod1Entry(cx, 4, cz, cx * 29 + cz * 13 + 1, 160), 1_000L);
                    seeder.putEntry(variedLod1Entry(cx, 5, cz, cx * 37 + cz * 17 + 5, 160), 1_000L);
                }
            }
            assertEquals(
                    1,
                    seeder.pendingCoarsenBlockingPageCount(),
                    "Multiple columns in the same unpersisted page (0, 0) must still count as 1"
                            + " blocking page");

            seeder.flushAllSync();
            assertEquals(
                    0,
                    seeder.pendingCoarsenBlockingPageCount(),
                    "Flushing all dirty pages must clear pendingCoarsenBlockingPageCount() to 0");
            assertTrue(
                    seeder.pyramidStore().sumLod1CompressedBytesForPage(0, 0) >= 24 * 1024,
                    "Precondition: seeded Quadrant (0, 0) must exceed 24 KiB compressed warm-defer"
                            + " threshold");
        }

        try (VclodRegionDiskCache warm = new VclodRegionDiskCache(tempDir)) {
            assertEquals(
                    0,
                    warm.pendingCoarsenBlockingPageCount(),
                    "Clean reopened warm cache must report 0 coarsen-blocking dirty pages");

            warm.updateCameraBounds(48, 48, 12);
            long now = System.nanoTime();
            warm.putColumnAtomic(
                    0, 0, 0, 8, List.of(variedLod1Entry(0, 4, 0, 901, 40)), now, false);

            assertTrue(
                    warm.hasDirtyLod1Page(0, 0),
                    "Unproven warm passive rewrite must block coarsening before read-only probe");
            assertEquals(
                    1,
                    warm.pendingCoarsenBlockingPageCount(),
                    "Unproven warm dirty page (0, 0) must increment"
                            + " pendingCoarsenBlockingPageCount() to 1");
            assertTrue(
                    warm.pendingDirtyRegionCount() > 0,
                    "Warm passive rewrite must keep pendingDirtyRegionCount() > 0");

            warm.scheduleDueFlushesAsync(now + 3_000_000_000L);
            long deadline = System.nanoTime() + 5_000_000_000L;
            while ((warm.hasDirtyLod1Page(0, 0) || warm.pendingCoarsenBlockingPageCount() > 0)
                    && System.nanoTime() < deadline) {
                Thread.sleep(10L);
            }

            assertFalse(
                    warm.hasDirtyLod1Page(0, 0),
                    "Read-only warm probe must clear hasDirtyLod1Page(0, 0) promptly");
            assertEquals(
                    0,
                    warm.pendingCoarsenBlockingPageCount(),
                    "Read-only warm probe must clear pendingCoarsenBlockingPageCount() to 0");
            assertTrue(
                    warm.pendingDirtyRegionCount() > 0,
                    "Warm passive rewrite on already-persisted column must stay deferred in RAM");
            assertEquals(
                    0L,
                    warm.totalBytesWritten(),
                    "Read-only warm probe must write 0 bytes to disk");

            // While page (0, 0) remains a non-blocking deferred warm rewrite in dirtyPages,
            // staging a genuinely unpersisted page (1, 0) must report count == 1 (not 2).
            warm.putEntry(singleMaterialRegionEntry(16, 4, 0, MAT_STONE), now + 4_000_000_000L);
            assertEquals(
                    1,
                    warm.pendingCoarsenBlockingPageCount(),
                    "Only coarsen-blocking dirty pages must be counted, excluding proven warm"
                            + " deferred pages");

            warm.flushAllSync();
            assertEquals(
                    0,
                    warm.pendingCoarsenBlockingPageCount(),
                    "Flushing remaining dirty pages must return pendingCoarsenBlockingPageCount()"
                            + " to 0");
        }
    }

    @Test
    void scheduleDuePagesParallelCapsWarmProbesAndReleasesTokensOnDropOrScopeSwitch(
            @TempDir Path tempDir) throws Exception {
        Path seededDir = tempDir.resolve("seeded_six_pages");
        try (VclodRegionDiskCache seeder = new VclodRegionDiskCache(seededDir)) {
            for (int px = 0; px < 6; px++) {
                seeder.putEntry(singleMaterialRegionEntry(px << 4, 4, 0, MAT_STONE), 1_000L);
            }
            seeder.flushAllSync();
        }

        // Subcase A + B1: Per-sweep cap (<= maxPages=2) and non-urgent band eviction cleanup when
        // BAND_URGENT tasks saturate MAX_QUEUED_READS.
        long nowA = System.nanoTime();
        try (ProbeHarness harness = ProbeHarness.open(seededDir, 6, nowA)) {
            CountDownLatch releaseBlocker = blockSingleReader(harness.ioWorker());
            try {
                harness.flusher()
                        .scheduleDuePagesParallel(
                                harness.scope(), nowA + 10_000_000_000L, 2, QUIET_SETTLE_NANOS);

                int queuedProbes = harness.pendingAsyncLoads().get();
                assertTrue(
                        queuedProbes >= 1 && queuedProbes <= 2,
                        "scheduleDuePagesParallel(maxPages=2) must cap queued warm probes to"
                                + " [1..2], got "
                                + queuedProbes);
                assertEquals(
                        queuedProbes,
                        countLod1QueuedPages(harness.pages()),
                        "Queued page lod1LoadQueued token count must match pendingAsyncLoads");

                long droppedBefore = harness.ioWorker().droppedStaleReads();
                for (int i = 0; i < VclodAsyncIoWorker.MAX_QUEUED_READS; i++) {
                    harness.ioWorker().submitLoad(() -> {});
                }
                assertTrue(
                        harness.ioWorker().droppedStaleReads() - droppedBefore >= queuedProbes,
                        "BAND_URGENT flood must evict non-urgent warm probes");
                assertEquals(
                        0,
                        harness.pendingAsyncLoads().get(),
                        "Evicted warm probes must decrement pendingAsyncLoads to 0 via"
                                + " onDroppedOrExpired");
                assertEquals(
                        0,
                        countLod1QueuedPages(harness.pages()),
                        "Evicted warm probes must release lod1LoadQueued tokens via"
                                + " onDroppedOrExpired");
            } finally {
                releaseBlocker.countDown();
            }

            harness.ioWorker().drainPendingSync();
            assertEquals(0, harness.pendingAsyncLoads().get());
            for (PyramidPageRecord page : harness.pages()) {
                assertFalse(
                        page.lod1LoadQueued.get(),
                        "Evicted page must not leak lod1LoadQueued == true");
                assertFalse(
                        page.lod1LoadedFromDisk,
                        "Evicted warm probe must not decode page from disk");
            }
        }

        // Subcase B2: Staleness expiration (closing becomes true while queued) must expire probes
        // before running and release tokens without decoding pages from disk.
        long nowB2 = System.nanoTime();
        try (ProbeHarness harness = ProbeHarness.open(seededDir, 6, nowB2)) {
            CountDownLatch releaseBlocker = blockSingleReader(harness.ioWorker());
            int queuedProbes;
            long droppedBefore = harness.ioWorker().droppedStaleReads();
            try {
                harness.flusher()
                        .scheduleDuePagesParallel(
                                harness.scope(), nowB2 + 10_000_000_000L, 2, QUIET_SETTLE_NANOS);
                queuedProbes = harness.pendingAsyncLoads().get();
                assertTrue(queuedProbes >= 1 && queuedProbes <= 2);
                harness.closing().set(true);
            } finally {
                releaseBlocker.countDown();
            }

            harness.ioWorker().drainPendingSync();
            assertTrue(
                    harness.ioWorker().droppedStaleReads() - droppedBefore >= queuedProbes,
                    "Stale warm probes must expire via staleCheck before task execution");
            assertEquals(
                    0,
                    harness.pendingAsyncLoads().get(),
                    "Expired warm probes must release pendingAsyncLoads to 0");
            for (PyramidPageRecord page : harness.pages()) {
                assertFalse(
                        page.lod1LoadQueued.get(),
                        "Expired warm probe must release lod1LoadQueued");
                assertFalse(
                        page.lod1LoadedFromDisk,
                        "Expired warm probe must not decode retired/closing scope page from disk");
            }
        }

        // Subcase B3: ioWorker.closeWithin(...) dropping queued probes must invoke
        // onDroppedOrExpired so pendingAsyncLoads and lod1LoadQueued never leak.
        long nowB3 = System.nanoTime();
        try (ProbeHarness harness = ProbeHarness.open(seededDir, 6, nowB3)) {
            CountDownLatch releaseBlocker = blockSingleReader(harness.ioWorker());
            try {
                harness.flusher()
                        .scheduleDuePagesParallel(
                                harness.scope(), nowB3 + 10_000_000_000L, 2, QUIET_SETTLE_NANOS);
                int queuedProbes = harness.pendingAsyncLoads().get();
                assertTrue(queuedProbes >= 1 && queuedProbes <= 2);

                harness.ioWorker().closeWithin(TimeUnit.MILLISECONDS.toNanos(50L));
            } finally {
                releaseBlocker.countDown();
            }

            assertEquals(
                    0,
                    harness.pendingAsyncLoads().get(),
                    "closeWithin drop must release pendingAsyncLoads to 0 via onDroppedOrExpired");
            for (PyramidPageRecord page : harness.pages()) {
                assertFalse(
                        page.lod1LoadQueued.get(),
                        "closeWithin drop must release lod1LoadQueued via onDroppedOrExpired");
                assertFalse(
                        page.lod1LoadedFromDisk,
                        "Dropped warm probe must not decode page from disk");
            }
        }
    }

    @Test
    void loadPageIntoRamPreservesCallerOwnedQueueTokens(@TempDir Path tempDir) throws Exception {
        try (VclodRegionDiskCache seeder = new VclodRegionDiskCache(tempDir)) {
            seeder.putEntry(singleMaterialRegionEntry(0, 4, 0, MAT_STONE), 1_000L);
            seeder.putEntry(singleMaterialRegionEntry(16, 4, 0, MAT_STONE), 1_000L);
            seeder.flushAllSync();
        }

        try (VclodPyramidDiskStore store =
                new VclodPyramidDiskStore(
                        tempDir.resolve("pyramid_v5"), VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0L)) {
            AtomicBoolean closing = new AtomicBoolean(false);
            AtomicLong pyramidDataGeneration = new AtomicLong(0L);
            AtomicLong ramLoadGeneration = new AtomicLong(0L);
            VclodEventQueue eventQueue = new VclodEventQueue();
            VclodPyramidPageDecoder decoder =
                    new VclodPyramidPageDecoder(
                            closing,
                            pyramidDataGeneration,
                            ramLoadGeneration,
                            eventQueue,
                            (s, allow) -> s.pyramidStore);

            VclodRegionScopeState scope =
                    new VclodRegionScopeState(
                            "",
                            tempDir,
                            0L,
                            VclodCodec.IDENTITY_KEY_LOOKUP,
                            VclodCodec.IDENTITY_ID_RESOLVER,
                            false);
            scope.pyramidStore = store;
            decoder.registerPyramidStoreRegions(scope, store, false);

            // Case 1: fullMultiLod == true must preserve both caller-owned queue tokens.
            PyramidPageRecord fullPage = scope.getPage(0, 0);
            assertNotNull(fullPage, "Precondition: page (0, 0) must be registered from disk store");
            assertFalse(fullPage.fullLoadedFromDisk);
            fullPage.lod1LoadQueued.set(true);
            fullPage.fullLoadQueued.set(true);

            decoder.loadPageIntoRam(scope, fullPage, true);

            assertTrue(
                    fullPage.fullLoadedFromDisk,
                    "loadPageIntoRam(scope, page, true) must mark fullLoadedFromDisk == true");
            assertTrue(
                    fullPage.lod1LoadQueued.get(),
                    "loadPageIntoRam(fullMultiLod=true) must preserve caller-owned lod1LoadQueued"
                            + " token");
            assertTrue(
                    fullPage.fullLoadQueued.get(),
                    "loadPageIntoRam(fullMultiLod=true) must preserve caller-owned fullLoadQueued"
                            + " token");

            // Case 2: fullMultiLod == false must preserve both caller-owned queue tokens.
            PyramidPageRecord lod1Page = scope.getPage(1, 0);
            assertNotNull(lod1Page, "Precondition: page (1, 0) must be registered from disk store");
            assertFalse(lod1Page.lod1LoadedFromDisk);
            lod1Page.lod1LoadQueued.set(true);
            lod1Page.fullLoadQueued.set(true);

            decoder.loadPageIntoRam(scope, lod1Page, false);

            assertTrue(
                    lod1Page.lod1LoadedFromDisk,
                    "loadPageIntoRam(scope, page, false) must mark lod1LoadedFromDisk == true");
            assertTrue(
                    lod1Page.lod1LoadQueued.get(),
                    "loadPageIntoRam(fullMultiLod=false) must preserve caller-owned lod1LoadQueued"
                            + " token");
            assertTrue(
                    lod1Page.fullLoadQueued.get(),
                    "loadPageIntoRam(fullMultiLod=false) must preserve caller-owned fullLoadQueued"
                            + " token");
        }
    }
}
