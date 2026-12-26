package dev.voxelc.lod.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit and integration regression tests for live-flight write-amplification and compaction pacing
 * in {@link VclodSegmentCompactionPolicy}, {@link VclodPyramidDiskStore}, and {@link
 * VclodPyramidPageFlusher}.
 */
final class VclodSegmentCompactionPolicyTest {

    private static List<VclodV5Codec.PageNodeEntry> makeNodesForPage(
            int pageX, int pageZ, int variant, int quadsPerNode) {
        int baseSx = pageX << 4;
        int baseSz = pageZ << 4;
        int[] quads = new int[quadsPerNode * 2];
        for (int i = 0; i < quadsPerNode; i++) {
            int x = ((i + variant) * 2) & 14;
            int y = (((i + variant) >>> 3) * 2) & 14;
            int z = (((i + variant) >>> 6) * 2) & 14;
            quads[i * 2] =
                    QuadData.packWord0Raw(x, y, z, 2, 2, QuadDirection.UP.dir(), 0xF0, false);
            quads[i * 2 + 1] =
                    QuadData.packWord1Raw(5 + ((i + variant) & 7), false, false, 0, 1, 0);
        }
        return List.of(
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.packLod0(baseSx, 4, baseSz),
                        (byte) 1,
                        (byte) 0x55,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 64,
                        (short) 79,
                        quads,
                        new int[0],
                        new int[] {0xFF44AA44 + variant},
                        new byte[0]));
    }

    private static VclodCodec.RegionEntry makeWarmEntry(
            int sx, int sy, int sz, int variant, int quadCount) {
        int[] packed = new int[quadCount * 2];
        for (int i = 0; i < quadCount; i++) {
            int hash = sx * 73 + sy * 31 + sz * 17 + i * 13 + variant * 7;
            int x = (hash & 7) * 2;
            int y = ((hash >>> 3) & 7) * 2;
            int z = ((hash >>> 6) & 7) * 2;
            int dir = Math.floorMod(hash >>> 9, 6);
            packed[i * 2] = QuadData.packWord0Raw(x, y, z, 2, 2, dir, 0xF0, false);
            packed[i * 2 + 1] =
                    QuadData.packWord1Raw(
                            1 + Math.floorMod(hash >>> 12, 32), false, false, 0, 1, 0);
        }
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(sx, sy, sz),
                (byte) 1,
                SectionVisibilityBuilder.ALL_VISIBLE,
                (byte) 0xF0,
                packed,
                new int[] {0xFFFFFFFF, 0xFF448822 + variant},
                new int[0],
                (byte) 0x55,
                new byte[0],
                false);
    }

    @Test
    void liveCompactionEnforcesQuietWindowCooldownHigherThresholdsAndSingleSegmentCap(
            @TempDir Path tempDir) throws Exception {
        long segBytes = 64L * 1024L;
        // Create 17 low-utilization segments (< 40% live each) by filling each 64 KiB segment with
        // overwrites of a scratch key + 1 surviving page so rollover produces 17 distinct low-util
        // segments.
        try (VclodPyramidDiskStore seeder =
                new VclodPyramidDiskStore(
                        tempDir, segBytes, 3, 0x1234L, TestBlockCompressors.identity())) {
            for (int s = 0; s < 17; s++) {
                assertTrue(
                        seeder.writeLod1QuadrantUnbounded(
                                        s * 2,
                                        0,
                                        makeNodesForPage(s, 0, s, 8),
                                        VclodCodec.IDENTITY_KEY_LOOKUP)
                                > 0);
                // Fill remaining capacity of this 64 KiB segment with overwrites of scratch key
                // (999, 0)
                // so the next iteration rolls into a new segment while leaving only 1 small live
                // page here.
                for (int w = 0; w < 36; w++) {
                    seeder.writeLod1QuadrantUnbounded(
                            999,
                            0,
                            makeNodesForPage(999, 0, s * 100 + w, 200),
                            VclodCodec.IDENTITY_KEY_LOOKUP);
                }
            }
        }

        // Reopen: all 17 tiny segments exist (liveUtil << 40%, segCount = 17 >= 16).
        try (VclodPyramidDiskStore store =
                new VclodPyramidDiskStore(tempDir, segBytes, 3, 0x1234L)) {
            assertTrue(
                    store.liveSegmentCount()
                            >= VclodSegmentCompactionPolicy.COMPACT_MIN_SEGMENTS_LOW_UTIL,
                    "Fixture must have >= 16 low-util segments, got " + store.liveSegmentCount());

            // 1. Default 5s quiet-write window AND 60s startup grace (lastCompactionNanos =
            // mountNanos)
            // both block immediate startup compaction storms (Lane 4A/4C fix!).
            assertFalse(
                    store.isCompactionDue(),
                    "Default 5s quiet-write window must block compaction immediately after mount");
            assertEquals(
                    0,
                    store.compactIfFragmented(false),
                    "Non-forced compaction must return 0 during the 5s post-mount quiet window");

            // Lifting quiet window alone must STILL be blocked by the 60s post-mount startup grace!
            store.configureCompactionPacingForTest(
                    VclodSegmentCompactionPolicy.DEFAULT_COMPACTION_COOLDOWN_NANOS, 0L);
            assertFalse(
                    store.isCompactionDue(),
                    "60s startup grace (lastCompactionNanos = mountNanos) must block early compaction after mount");
            assertEquals(
                    0,
                    store.compactIfFragmented(false),
                    "Non-forced compaction must return 0 while within 60s startup grace");

            // 2. Advance past startup grace while keeping 60s cooldown active:
            // non-forced compaction must retire AT MOST 1 segment per cycle, then block for 60s!
            store.setLastCompactionNanosForTest(
                    System.nanoTime()
                            - VclodSegmentCompactionPolicy.DEFAULT_COMPACTION_COOLDOWN_NANOS
                            - 1_000_000L);
            assertTrue(
                    store.isCompactionDue(),
                    "After 60s startup grace with >= 16 low-util segments and quiet window satisfied, compaction is due");
            int retiredFirst = store.compactIfFragmented(false);
            assertEquals(
                    1,
                    retiredFirst,
                    "Live non-forced compaction must retire at most 1 segment per cooldown cycle");

            // 3. Immediate second non-forced compaction is blocked by the 60s cooldown.
            assertFalse(
                    store.isCompactionDue(),
                    "60s cooldown must suppress back-to-back live compactions");
            assertEquals(
                    0,
                    store.compactIfFragmented(false),
                    "Second non-forced compaction within 60s cooldown must return 0");

            // 4. Explicit force=true bypasses cooldown, quiet window, and 1-segment cap cleanly for
            // tests/maintenance.
            int remainingBeforeForce = store.liveSegmentCount();
            int retiredForced = store.compactIfFragmented(true);
            assertEquals(
                    remainingBeforeForce,
                    retiredForced,
                    "Explicit compactIfFragmented(true) must bypass cooldown and single-segment cap");
        }
    }

    @Test
    void deadByteThresholdsIgnoreModerateFragmentationBelow24MiBOr50Percent() {
        // Pure policy verification against 12 MiB @ 60% dead (old 8 MiB / 35% would trigger, new 24
        // MiB / 50% must not)
        // and 25 MiB @ 33% dead (below 50% dead ratio -> must not trigger).
        Path dummy = Path.of("ignored");
        VclodPyramidDiskStore.MappedSegment segA =
                createSyntheticSegment(dummy, 20L * 1024L * 1024L, 8L * 1024L * 1024L);
        assertFalse(
                VclodSegmentCompactionPolicy.exceedsFragmentationThresholds(
                        List.of(segA),
                        8L * 1024L * 1024L,
                        VclodPyramidDiskStore.DEFAULT_SEGMENT_BYTES),
                "12 MiB dead (< 24 MiB floor) must NOT trigger live compaction");

        VclodPyramidDiskStore.MappedSegment segB =
                createSyntheticSegment(dummy, 75L * 1024L * 1024L, 50L * 1024L * 1024L);
        assertFalse(
                VclodSegmentCompactionPolicy.exceedsFragmentationThresholds(
                        List.of(segB),
                        50L * 1024L * 1024L,
                        VclodPyramidDiskStore.DEFAULT_SEGMENT_BYTES),
                "25 MiB dead at 33% dead ratio (< 50%) must NOT trigger live compaction");

        VclodPyramidDiskStore.MappedSegment segC =
                createSyntheticSegment(dummy, 50L * 1024L * 1024L, 20L * 1024L * 1024L);
        assertTrue(
                VclodSegmentCompactionPolicy.exceedsFragmentationThresholds(
                        List.of(segC),
                        20L * 1024L * 1024L,
                        VclodPyramidDiskStore.DEFAULT_SEGMENT_BYTES),
                "30 MiB dead at 60% dead ratio (>= 24 MiB and >= 50%) MUST trigger live compaction");
    }

    private static VclodPyramidDiskStore.MappedSegment createSyntheticSegment(
            Path path, long cursor, long live) {
        var seg =
                new VclodPyramidDiskStore.MappedSegment(
                        0,
                        path,
                        null,
                        java.lang.foreign.Arena.global(),
                        java.lang.foreign.MemorySegment.ofArray(new byte[64]),
                        cursor);
        seg.liveBytes = live;
        return seg;
    }

    @Test
    void liveAsyncFlusherDefersSmallWarmRewritesAndKeepsWriteAmpLowWhilePreservingSyncEdits(
            @TempDir Path tempDir) {
        // Seed a realistic warm 256m page (~40-90 KiB compressed across LOD 1 + LOD 2..4 — right in
        // the
        // 24..128 KiB band that previously caused 3.25x-16.9x write-amp during warm flight!).
        long seededDiskBytes;
        try (VclodRegionDiskCache seed = new VclodRegionDiskCache(tempDir)) {
            for (int cz = 0; cz < 16; cz++) {
                for (int cx = 0; cx < 16; cx++) {
                    List<VclodCodec.RegionEntry> col = new ArrayList<>(2);
                    col.add(makeWarmEntry(cx, 4, cz, cx + cz, 48));
                    col.add(makeWarmEntry(cx, 5, cz, cx * 3 + cz, 48));
                    seed.putColumnAtomic(cx, cz, 0, 7, col, 1_000L);
                }
            }
            seed.flushAllSync();
            seededDiskBytes = seed.totalBytesWritten();
        }
        assertTrue(
                seededDiskBytes >= 24L * 1024L,
                "Warm test page must be >= 24 KiB compressed on disk, got " + seededDiskBytes);

        // Reopen warm cache and simulate moving flight touching a few columns passively
        // (non-syncEdit).
        try (VclodRegionDiskCache warm = new VclodRegionDiskCache(tempDir)) {
            warm.updateCameraBounds(40, 40, 12); // Page (0, 0) is outside RD+2!
            long bytesWrittenBefore = warm.totalBytesWritten();

            // Inject 2 small passive updates (< 3x compressed page size) and run live async flush
            // cycles.
            long t0 = System.nanoTime();
            warm.putColumnAtomic(2, 2, 0, 7, List.of(makeWarmEntry(2, 4, 2, 99, 24)), t0);
            warm.putColumnAtomic(
                    3, 2, 0, 7, List.of(makeWarmEntry(3, 4, 2, 100, 24)), t0 + 500_000_000L);
            warm.scheduleDueFlushesAsync(t0 + 20_000_000_000L);
            long waitStart = System.nanoTime();
            while ((System.nanoTime() - waitStart) < 50_000_000L && warm.totalDiskWrites() == 0L) {
                Thread.onSpinWait();
            }
            long writtenDeltaPassive = warm.totalBytesWritten() - bytesWrittenBefore;
            assertEquals(
                    0L,
                    writtenDeltaPassive,
                    "Small passive delta on warm >= 24 KiB page must be deferred during live async flight (0 write-amp)");

            // Small live async syncEdit ticks (ambient ticks < 60s) on a warm >= 24 KiB page must
            // ALSO defer during
            // short stationary windows so 4C write-amp stays <= 2.0x, while explicit synchronous
            // flushDueRegions still persists!
            warm.putEntry(makeWarmEntry(4, 4, 4, 777, 24), t0 + 21_000_000_000L, true);
            warm.scheduleDueFlushesAsync(t0 + 30_000_000_000L);
            long waitSync = System.nanoTime();
            while ((System.nanoTime() - waitSync) < 30_000_000L && warm.totalDiskWrites() == 0L) {
                Thread.onSpinWait();
            }
            assertEquals(
                    0L,
                    warm.totalBytesWritten() - bytesWrittenBefore,
                    "Small warm syncEdit under 60s age must defer in live async mode to prevent 38x write-amp");

            // Explicit synchronous flushDueRegions (or close()) MUST still flush real syncEdits
            // cleanly!
            int flushed = warm.flushDueRegions(t0 + 30_000_000_000L);
            assertTrue(
                    flushed > 0,
                    "Real syncEdit on warm page must NOT be suppressed by synchronous flushDueRegions");
        }
    }

    @Test
    void unchangedWarmColumnAtomicSkipsDirtyingAndCloseCompletesUnderNinetyFiveMs(
            @TempDir Path tempDir) {
        try (VclodRegionDiskCache seed = new VclodRegionDiskCache(tempDir)) {
            for (int cz = 0; cz < 8; cz++) {
                for (int cx = 0; cx < 8; cx++) {
                    seed.putColumnAtomic(
                            cx, cz, 0, 7, List.of(makeWarmEntry(cx, 4, cz, cx + cz, 32)), 1_000L);
                }
            }
            seed.flushAllSync();
        }

        try (VclodRegionDiskCache warm = new VclodRegionDiskCache(tempDir)) {
            warm.requestAsyncLod1RegionLoad(0, 0);
            long waitStart = System.nanoTime();
            while (!warm.hasLoadedColumnLod1Data(0, 0)
                    && (System.nanoTime() - waitStart) < 2_000_000_000L) {
                Thread.onSpinWait();
            }
            assertTrue(warm.hasLoadedColumnLod1Data(0, 0), "Warm column (0, 0) must load into RAM");
            long genBefore = warm.totalBytesGenerated();
            warm.putColumnAtomic(0, 0, 0, 7, List.of(makeWarmEntry(0, 4, 0, 0, 32)), 2_000L, false);
            assertEquals(
                    0,
                    warm.pendingDirtyRegionCount(),
                    "Re-archiving an unchanged clean warm column must not dirty the page");
            assertEquals(
                    genBefore,
                    warm.totalBytesGenerated(),
                    "Unchanged clean warm column must not inflate totalBytesGenerated");

            // Stage many dirty pages to verify close() deadline stays strictly bounded < 95 ms.
            long now = System.nanoTime();
            for (int p = 1; p <= 24; p++) {
                int baseX = p * 16;
                for (int c = 0; c < 4; c++) {
                    warm.putColumnAtomic(
                            baseX + c,
                            0,
                            0,
                            7,
                            List.of(makeWarmEntry(baseX + c, 4, 0, p * 13 + c, 64)),
                            now);
                }
            }
            long closeStart = System.nanoTime();
            warm.close();
            double closeMs = (System.nanoTime() - closeStart) / 1_000_000.0;
            assertTrue(
                    closeMs < 95.0,
                    "Bounded .vclod close() must complete in < 95 ms even with dirty backlog, took "
                            + closeMs
                            + " ms");
        }
    }

    @Test
    void zeroLiveDeadSegmentsReclaimInBulkWithZeroBytesCopiedBypassing60sCooldown(
            @TempDir Path tempDir) throws Exception {
        long segBytes = 64L * 1024L;
        Path dir = tempDir.resolve("zero_live");
        try (VclodPyramidDiskStore store =
                new VclodPyramidDiskStore(
                        dir,
                        segBytes,
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        0x9999L,
                        TestBlockCompressors.identity())) {
            store.advanceRenderEpoch(10L);
            // Repeatedly overwrite page (1,0,0) across >= 4 segments so older segments become 100%
            // zeroLive.
            for (int v = 0; v < 240; v++) {
                assertTrue(
                        store.writeLod1QuadrantUnbounded(
                                        0,
                                        0,
                                        makeNodesForPage(0, 0, v, 192),
                                        VclodCodec.IDENTITY_KEY_LOOKUP)
                                > 0);
            }
            assertTrue(
                    store.liveSegmentCount() >= 4,
                    "Fixture must spill >= 4 segments, got " + store.liveSegmentCount());
            assertTrue(
                    store.hasZeroLiveSegments(),
                    "Older fully-overwritten segments must be detected as zeroLive");

            // Even with default 60s cooldown + 5s quiet window active right after writes,
            // zeroLive reclamation MUST run immediately in 1 bulk pass with 0 B copied!
            long bytesBefore = store.totalBytesWritten();
            int segsBefore = store.liveSegmentCount();
            assertTrue(
                    store.isCompactionDue(),
                    "zeroLive segments must make compaction immediately due");
            int retired = store.compactIfFragmented(false);
            assertEquals(
                    segsBefore - 1,
                    retired,
                    "All non-active zeroLive segments must retire in one bulk pass");
            assertEquals(
                    0L,
                    store.totalCompactionBytesCopied(),
                    "zeroLive purge must copy strictly 0 bytes");
            assertEquals(
                    bytesBefore,
                    store.totalBytesWritten(),
                    "zeroLive purge must add strictly 0 written bytes");
            assertEquals(retired, store.totalZeroLiveSegmentsReclaimed());
            assertEquals(1, store.liveSegmentCount(), "Only the active segment must remain live");

            store.acknowledgeRenderEpoch(10L);
            assertEquals(retired, store.reclaimQuiescedSegmentsOnIoThread());
            assertEquals(retired, store.totalSegmentsDeleted());
            assertTrue(store.hasPage(1, 0, 0), "Live page in active segment must stay intact");
        }
    }

    @Test
    void liveCopyVictimSelectionPrefersHighestDeadRatioForLowestWriteAmp() {
        Path dummy = Path.of("ignored");
        // Seg A: 16 MiB, 15.2 MiB dead, 0.8 MiB live (95% dead -> 0.05x write cost per freed byte!)
        VclodPyramidDiskStore.MappedSegment segA =
                createSyntheticSegment(dummy, 16L * 1024L * 1024L, 800L * 1024L);
        // Seg B: 32 MiB, 16.5 MiB dead, 15.5 MiB live (51.5% dead -> 0.94x write cost — 19x worse
        // SSD wear!)
        VclodPyramidDiskStore.MappedSegment segB =
                createSyntheticSegment(dummy, 32L * 1024L * 1024L, 15_500L * 1024L);
        VclodPyramidDiskStore.MappedSegment active =
                createSyntheticSegment(dummy, 4L * 1024L * 1024L, 4L * 1024L * 1024L);

        List<VclodPyramidDiskStore.MappedSegment> picked =
                VclodSegmentCompactionPolicy.selectCandidates(
                        List.of(segB, segA, active), active, 16L * 1024L * 1024L, false, true);
        assertEquals(1, picked.size());
        assertTrue(
                picked.getFirst() == segA,
                "Live-copy compaction must pick highest-dead-ratio segment (lowest write-amp) over raw dead bytes");
    }

    @Test
    void idleDiskCachePollReclaimsZeroLiveSegmentsOnReopenAndSkipsRedundantFine1mProbes(
            @TempDir Path tempDir) throws Exception {
        // Seed a store with dead zeroLive segments (overwriting the same quadrant across multiple
        // segments).
        Path pyramidDir = tempDir.resolve("pyramid_v5");
        BlockCompressor comp = TestBlockCompressors.identity();
        try (VclodPyramidDiskStore seeder =
                new VclodPyramidDiskStore(
                        pyramidDir, 64L * 1024L, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0L, comp)) {
            for (int v = 0; v < 240; v++) {
                seeder.writeLod1QuadrantUnbounded(
                        0, 0, makeNodesForPage(0, 0, v, 192), VclodCodec.IDENTITY_KEY_LOOKUP);
            }
            assertTrue(seeder.liveSegmentCount() >= 4);
        }

        // Open via VclodRegionDiskCache: clean reopen must do 0 mount probes AND reclaim zeroLive
        // segments via idle sweep!
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir, comp)) {
            VclodPyramidDiskStore store = cache.pyramidStore();
            assertNotNull(store);
            assertEquals(
                    0L,
                    store.mountFine1mProbes(),
                    "Clean v2 reopen of pure-2m store must perform 0 fine1m mmap probes");
            long now = System.nanoTime();
            long deadline = now + 2_000_000_000L;
            long frame = 1L;
            while (System.nanoTime() < deadline
                    && (store.hasZeroLiveSegments()
                            || store.pendingRetiredSegmentCount() > 0
                            || store.totalSegmentsDeleted() < 3L)) {
                cache.scheduleDueFlushesAsync(now + frame * 2_000_000_000L);
                cache.onRenderFrameEpoch(frame++);
                Thread.onSpinWait();
            }
            assertTrue(
                    store.totalSegmentsDeleted() >= 3L,
                    "Idle cache mount/poll must reclaim all zeroLive segments promptly, deleted="
                            + store.totalSegmentsDeleted());
            assertEquals(
                    0L,
                    store.totalCompactionBytesCopied(),
                    "zeroLive reclamation must write 0 bytes to SSD");
            assertEquals(
                    0L,
                    cache.totalBytesWritten(),
                    "Idle zeroLive reclamation must report 0 written bytes");
        }
    }

    @Test
    void ssdAuditRegressionSuiteCleanIndexMountTailReuseNoFalseRollupAndWorldSwitchWatermark(
            @TempDir Path tempDir) throws Exception {
        BlockCompressor comp = TestBlockCompressors.identity();

        // 1. Short sessions reuse under-filled tail segment (1 file instead of 17 files, 0 dead
        // compaction!)
        Path reuseDir = tempDir.resolve("tail_reuse");
        for (int s = 0; s < 17; s++) {
            try (VclodPyramidDiskStore session =
                    new VclodPyramidDiskStore(
                            reuseDir,
                            256L * 1024L,
                            VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                            0x1111L,
                            comp)) {
                assertTrue(
                        session.writeLod1QuadrantUnbounded(
                                        s * 2,
                                        0,
                                        makeNodesForPage(s, 0, s, 8),
                                        VclodCodec.IDENTITY_KEY_LOOKUP)
                                > 0);
            }
        }
        try (VclodPyramidDiskStore check =
                new VclodPyramidDiskStore(
                        reuseDir,
                        256L * 1024L,
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        0x1111L,
                        comp)) {
            assertEquals(
                    1,
                    check.liveSegmentCount(),
                    "17 tiny sessions must reuse the single under-filled tail segment instead of creating 17 files");
            assertEquals(0L, check.mountFine1mProbes(), "Clean v2 reopen must do 0 fine1m probes");
            assertTrue(
                    check.mountBytesScanned() < check.totalWrittenRecordBytes() / 2L,
                    "Clean segment_dir.idx mount must avoid full-segment scan, scanned="
                            + check.mountBytesScanned()
                            + " vs total="
                            + check.totalWrittenRecordBytes());
        }

        // 2. Downgrading fine1m -> 2m and compacting must NOT trigger false parent rollup or wipe
        // beacons!
        Path rollupDir = tempDir.resolve("no_false_rollup");
        try (VclodRegionDiskCache seed = new VclodRegionDiskCache(rollupDir, comp)) {
            long t0 = 1_000_000_000L;
            for (int i = 0; i < 4; i++) {
                int cx = i * 16;
                seed.putEntry(makeWarmEntry(cx, 4, 0, i + 1, 32), t0);
                seed.updateSectionBeacons(
                        PackedNodeKey.packLod0(cx, 4, 0),
                        List.of(new VclodV5Codec.PageBeacon(cx * 16 + 4, 80, 4, 0xFFEEDD)));
            }
            seed.flushAllSync();
            VclodPyramidDiskStore ps = seed.pyramidStore();
            assertNotNull(ps);
            assertEquals(0, ps.findLod1PagesMissingParentRollup().length);
            // Force compaction -> must NOT falsely flag rolled-up pages as missing parent rollup!
            ps.compactIfFragmented(true);
            assertEquals(
                    0,
                    ps.findLod1PagesMissingParentRollup().length,
                    "Compacting already-rolled-up pages must NOT trigger reopen parent-rollup storms");
        }
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(rollupDir, comp)) {
            VclodPyramidDiskStore ps = reopened.pyramidStore();
            assertNotNull(ps);
            assertEquals(
                    0,
                    ps.findLod1PagesMissingParentRollup().length,
                    "Clean reopen after compaction must find 0 missing parent rollups");
            assertEquals(0L, ps.totalBytesWritten(), "Clean reopen must write 0 bytes");
        }

        // 3. World switch (retireActiveSegmentsBehindQuiescenceFence -> close()) must preserve v2
        // watermark (0 probes on reopen!)
        Path switchDir = tempDir.resolve("world_switch");
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(switchDir, comp)) {
            cache.switchWorldScope("world_a");
            for (int p = 0; p < 5; p++) {
                cache.putEntry(makeWarmEntry(p * 16, 4, 0, p + 5, 24), 1_000L);
            }
            cache.flushAllSync();
            // Switch to world_b (retires world_a behind quiescence fence) and advance frames so
            // old.close() runs!
            cache.switchWorldScope("world_b");
            for (long f = 1L; f <= 8L; f++) {
                cache.onRenderFrameEpoch(f);
            }
        }
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(switchDir, comp)) {
            reopened.switchWorldScope("world_a");
            VclodPyramidDiskStore ps = reopened.pyramidStore();
            assertNotNull(ps);
            assertEquals(
                    0L,
                    ps.mountFine1mProbes(),
                    "World switch must persist valid v2 watermark BEFORE clearing liveSegments (0 reopen probes)");
        }
    }
}
