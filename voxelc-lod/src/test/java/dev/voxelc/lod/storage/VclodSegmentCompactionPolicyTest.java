package dev.voxelc.lod.storage;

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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit and integration regression tests for live-flight write-amplification and compaction pacing
 * in {@link VclodSegmentCompactionPolicy}, {@link VclodPyramidDiskStore}, and
 * {@link VclodPyramidPageFlusher}.
 */
final class VclodSegmentCompactionPolicyTest {

    private static List<VclodV5Codec.PageNodeEntry> makeNodesForPage(int pageX, int pageZ, int variant, int quadsPerNode) {
        int baseSx = pageX << 4;
        int baseSz = pageZ << 4;
        int[] quads = new int[quadsPerNode * 2];
        for (int i = 0; i < quadsPerNode; i++) {
            int x = ((i + variant) * 2) & 14;
            int y = (((i + variant) >>> 3) * 2) & 14;
            int z = (((i + variant) >>> 6) * 2) & 14;
            quads[i * 2] = QuadData.packWord0Raw(x, y, z, 2, 2, QuadDirection.UP.dir(), 0xF0, false);
            quads[i * 2 + 1] = QuadData.packWord1Raw(5 + ((i + variant) & 7), false, false, 0, 1, 0);
        }
        return List.of(new VclodV5Codec.PageNodeEntry(
                PackedNodeKey.packLod0(baseSx, 4, baseSz),
                (byte) 1,
                (byte) 0x55,
                (byte) 0xF0,
                SectionVisibilityBuilder.ALL_VISIBLE,
                (short) 64,
                (short) 79,
                quads,
                new int[0],
                new int[]{0xFF44AA44 + variant},
                new byte[0]));
    }

    private static VclodCodec.RegionEntry makeWarmEntry(int sx, int sy, int sz, int variant, int quadCount) {
        int[] packed = new int[quadCount * 2];
        for (int i = 0; i < quadCount; i++) {
            int hash = sx * 73 + sy * 31 + sz * 17 + i * 13 + variant * 7;
            int x = (hash & 7) * 2;
            int y = ((hash >>> 3) & 7) * 2;
            int z = ((hash >>> 6) & 7) * 2;
            int dir = Math.floorMod(hash >>> 9, 6);
            packed[i * 2] = QuadData.packWord0Raw(x, y, z, 2, 2, dir, 0xF0, false);
            packed[i * 2 + 1] = QuadData.packWord1Raw(1 + Math.floorMod(hash >>> 12, 32), false, false, 0, 1, 0);
        }
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(sx, sy, sz),
                (byte) 1,
                SectionVisibilityBuilder.ALL_VISIBLE,
                (byte) 0xF0,
                packed,
                new int[]{0xFFFFFFFF, 0xFF448822 + variant},
                new int[0],
                (byte) 0x55,
                new byte[0],
                false);
    }

    @Test
    void liveCompactionEnforcesQuietWindowCooldownHigherThresholdsAndSingleSegmentCap(@TempDir Path tempDir)
            throws Exception {
        long segBytes = 64L * 1024L;
        // Create 17 small low-utilization segments by mounting/writing 1 small page per session.
        for (int s = 0; s < 17; s++) {
            try (VclodPyramidDiskStore session = new VclodPyramidDiskStore(tempDir, segBytes, 3, 0x1234L)) {
                assertTrue(session.writeLod1QuadrantUnbounded(
                        s * 2, 0, makeNodesForPage(s, 0, s, 8), VclodCodec.IDENTITY_KEY_LOOKUP) > 0);
            }
        }

        // Reopen: all 17 tiny segments exist (liveUtil << 40%, segCount = 17 >= 16).
        try (VclodPyramidDiskStore store = new VclodPyramidDiskStore(tempDir, segBytes, 3, 0x1234L)) {
            assertTrue(store.liveSegmentCount() >= VclodSegmentCompactionPolicy.COMPACT_MIN_SEGMENTS_LOW_UTIL,
                    "Fixture must have >= 16 low-util segments, got " + store.liveSegmentCount());

            // 1. Default 5s quiet-write window after mount blocks immediate startup compaction storms (Lane 4C fix!).
            assertFalse(store.isCompactionDue(),
                    "Default 5s quiet-write window must block compaction immediately after mount");
            assertEquals(0, store.compactIfFragmented(false),
                    "Non-forced compaction must return 0 during the 5s post-mount quiet window");

            // 2. Lift quiet window for deterministic testing while keeping 60s cooldown active:
            // non-forced compaction must retire AT MOST 1 segment per cycle, then block for 60s!
            store.configureCompactionPacingForTest(
                    VclodSegmentCompactionPolicy.DEFAULT_COMPACTION_COOLDOWN_NANOS, 0L);
            assertTrue(store.isCompactionDue(),
                    "With >= 16 low-util segments and quiet window satisfied, live compaction becomes due");
            int retiredFirst = store.compactIfFragmented(false);
            assertEquals(1, retiredFirst,
                    "Live non-forced compaction must retire at most 1 segment per cooldown cycle");

            // 3. Immediate second non-forced compaction is blocked by the 60s cooldown.
            assertFalse(store.isCompactionDue(),
                    "60s cooldown must suppress back-to-back live compactions");
            assertEquals(0, store.compactIfFragmented(false),
                    "Second non-forced compaction within 60s cooldown must return 0");

            // 4. Explicit force=true bypasses cooldown, quiet window, and 1-segment cap cleanly for tests/maintenance.
            int remainingBeforeForce = store.liveSegmentCount();
            int retiredForced = store.compactIfFragmented(true);
            assertEquals(remainingBeforeForce, retiredForced,
                    "Explicit compactIfFragmented(true) must bypass cooldown and single-segment cap");
        }
    }

    @Test
    void deadByteThresholdsIgnoreModerateFragmentationBelow24MiBOr50Percent() {
        // Pure policy verification against 12 MiB @ 60% dead (old 8 MiB / 35% would trigger, new 24 MiB / 50% must not)
        // and 25 MiB @ 33% dead (below 50% dead ratio -> must not trigger).
        Path dummy = Path.of("ignored");
        VclodPyramidDiskStore.MappedSegment segA = createSyntheticSegment(dummy, 20L * 1024L * 1024L, 8L * 1024L * 1024L);
        assertFalse(VclodSegmentCompactionPolicy.exceedsFragmentationThresholds(
                List.of(segA), 8L * 1024L * 1024L, VclodPyramidDiskStore.DEFAULT_SEGMENT_BYTES),
                "12 MiB dead (< 24 MiB floor) must NOT trigger live compaction");

        VclodPyramidDiskStore.MappedSegment segB = createSyntheticSegment(dummy, 75L * 1024L * 1024L, 50L * 1024L * 1024L);
        assertFalse(VclodSegmentCompactionPolicy.exceedsFragmentationThresholds(
                List.of(segB), 50L * 1024L * 1024L, VclodPyramidDiskStore.DEFAULT_SEGMENT_BYTES),
                "25 MiB dead at 33% dead ratio (< 50%) must NOT trigger live compaction");

        VclodPyramidDiskStore.MappedSegment segC = createSyntheticSegment(dummy, 50L * 1024L * 1024L, 20L * 1024L * 1024L);
        assertTrue(VclodSegmentCompactionPolicy.exceedsFragmentationThresholds(
                List.of(segC), 20L * 1024L * 1024L, VclodPyramidDiskStore.DEFAULT_SEGMENT_BYTES),
                "30 MiB dead at 60% dead ratio (>= 24 MiB and >= 50%) MUST trigger live compaction");
    }

    private static VclodPyramidDiskStore.MappedSegment createSyntheticSegment(Path path, long cursor, long live) {
        var seg = new VclodPyramidDiskStore.MappedSegment(
                0, path, null, java.lang.foreign.Arena.global(),
                java.lang.foreign.MemorySegment.ofArray(new byte[64]), cursor);
        seg.liveBytes = live;
        return seg;
    }

    @Test
    void liveAsyncFlusherDefersSmallWarmRewritesAndKeepsWriteAmpLowWhilePreservingSyncEdits(@TempDir Path tempDir) {
        // Seed a realistic warm 256m page (~40-90 KiB compressed across LOD 1 + LOD 2..4 — right in the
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
        assertTrue(seededDiskBytes >= 24L * 1024L,
                "Warm test page must be >= 24 KiB compressed on disk, got " + seededDiskBytes);

        // Reopen warm cache and simulate moving flight touching a few columns passively (non-syncEdit).
        try (VclodRegionDiskCache warm = new VclodRegionDiskCache(tempDir)) {
            warm.updateCameraBounds(40, 40, 12); // Page (0, 0) is outside RD+2!
            long bytesWrittenBefore = warm.totalBytesWritten();

            // Inject 2 small passive updates (< 3x compressed page size) and run live async flush cycles.
            long t0 = System.nanoTime();
            warm.putColumnAtomic(2, 2, 0, 7, List.of(makeWarmEntry(2, 4, 2, 99, 24)), t0);
            warm.putColumnAtomic(3, 2, 0, 7, List.of(makeWarmEntry(3, 4, 2, 100, 24)), t0 + 500_000_000L);
            warm.scheduleDueFlushesAsync(t0 + 20_000_000_000L);
            long waitStart = System.nanoTime();
            while ((System.nanoTime() - waitStart) < 50_000_000L && warm.totalDiskWrites() == 0L) {
                Thread.onSpinWait();
            }
            long writtenDeltaPassive = warm.totalBytesWritten() - bytesWrittenBefore;
            assertEquals(0L, writtenDeltaPassive,
                    "Small passive delta on warm >= 24 KiB page must be deferred during live async flight (0 write-amp)");

            // A real player syncEdit on the same warm page MUST still flush cleanly!
            warm.putEntry(makeWarmEntry(4, 4, 4, 777, 24), t0 + 21_000_000_000L, true);
            int flushed = warm.flushDueRegions(t0 + 30_000_000_000L);
            assertTrue(flushed > 0, "Real syncEdit on warm page must NOT be suppressed by warm-delta deferral");
        }
    }
}
