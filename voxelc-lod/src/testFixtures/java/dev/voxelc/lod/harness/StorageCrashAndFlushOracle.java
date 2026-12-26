package dev.voxelc.lod.harness;

import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.VclodV5SegmentFormat;
import dev.voxelc.lod.harness.TornTailFaultInjector.TailFaultKind;
import dev.voxelc.lod.storage.BlockCompressor;
import dev.voxelc.lod.storage.VclodPyramidDiskStore;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Random;
import java.util.Set;

/**
 * Pure-JDK outside-judge storage soak &amp; crash-recovery oracle operating directly against {@code
 * :voxelc-lod}'s {@link VclodPyramidDiskStore}, {@link VclodRegionDiskCache}, and {@link
 * BlockCompressor} SPI ({@code T-1 FR-2}).
 */
public final class StorageCrashAndFlushOracle {

    /** Default bounded {@code 1 m} static {@code L1} disk LRU cap ({@code 256 MiB}). */
    public static final long DEFAULT_MAX_1M_DISK_BYTES = 256L * 1024L * 1024L;

    private static final long TEST_OPTICAL_HASH = 0x5A17_C0DE_11A0L;
    private static final long SEGMENT_BYTES = 512L * 1024L;

    private StorageCrashAndFlushOracle() {}

    /** Outcome of the randomized torn-tail crash recovery suite. */
    public record TornTailResult(
            int trials,
            int lostCommittedPages,
            int mountErrors,
            int corruptDecodes,
            List<String> violations) {}

    /** Outcome of the multiplayer reconnect / warp {@code 1 m} static {@code L1} LRU soak. */
    public record LruSoakResult(
            long peakDiskBytes,
            long capBytes,
            long evictions,
            boolean reconnectSurvived,
            List<String> violations) {}

    /** Outcome of the dirty-backlog cooperative exit-flush deadline benchmark. */
    public record ExitFlushResult(
            double exitFlushMs,
            int hungOrInterruptedIoThreads,
            int lostCommittedPages,
            List<String> violations) {}

    /**
     * Runs the combined torn-tail crash recovery, MP reconnect {@code 1 m} LRU soak, and {@code <=
     * 100 ms} exit-flush oracle under {@code workDir} with {@code compressor}.
     */
    public static StorageSoakVerdict runFullSoak(
            Path workDir,
            BlockCompressor compressor,
            long seed,
            int tornTailTrials,
            long max1mDiskBytes,
            int reconnectCycles,
            int dirtyBacklogRegions,
            double exitFlushBudgetMs)
            throws IOException {
        Objects.requireNonNull(workDir, "workDir");
        Objects.requireNonNull(compressor, "compressor");
        Files.createDirectories(workDir);

        TornTailResult torn =
                runTornTailRecoveryOracle(
                        workDir.resolve("torn_tail"), compressor, seed, tornTailTrials);
        LruSoakResult lru =
                runMpReconnect1mLruSoak(
                        workDir.resolve("lru_soak"), compressor, max1mDiskBytes, reconnectCycles);
        ExitFlushResult flush =
                runExitFlushDeadlineBenchmark(
                        workDir.resolve("exit_flush"), compressor, dirtyBacklogRegions);

        List<String> allViolations = new ArrayList<>();
        allViolations.addAll(torn.violations());
        allViolations.addAll(lru.violations());
        allViolations.addAll(flush.violations());

        return StorageSoakVerdict.evaluate(
                torn.trials(),
                torn.lostCommittedPages(),
                torn.mountErrors(),
                torn.corruptDecodes(),
                lru.peakDiskBytes(),
                lru.capBytes(),
                lru.evictions(),
                lru.reconnectSurvived(),
                flush.exitFlushMs(),
                exitFlushBudgetMs,
                flush.hungOrInterruptedIoThreads(),
                allViolations);
    }

    /**
     * Appends committed {@code .vclod5} pages, injects random-offset torn tails / uncommitted magic
     * / corrupt trailers, remounts {@link VclodPyramidDiskStore}, and verifies {@code 0} lost
     * committed pages, {@code 0} mount errors, and {@code 0} corrupt decodes.
     */
    public static TornTailResult runTornTailRecoveryOracle(
            Path storeRoot, BlockCompressor compressor, long seed, int trials) throws IOException {
        Objects.requireNonNull(storeRoot, "storeRoot");
        Objects.requireNonNull(compressor, "compressor");
        Random rng = new Random(seed);
        TailFaultKind[] kinds = TailFaultKind.values();
        int lostCommitted = 0;
        int mountErrors = 0;
        int corruptDecodes = 0;
        List<String> violations = new ArrayList<>();

        for (int t = 0; t < trials; t++) {
            Path trialDir = storeRoot.resolve("trial_" + t);
            Files.createDirectories(trialDir);
            int committedCount = 5;
            long cursor = 0L;
            long lastStart = 0L;
            long lastEnd = 0L;
            try (VclodPyramidDiskStore store =
                    new VclodPyramidDiskStore(
                            trialDir,
                            SEGMENT_BYTES,
                            VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                            TEST_OPTICAL_HASH,
                            compressor)) {
                for (int p = 0; p < committedCount + 1; p++) {
                    lastStart = cursor;
                    int comp =
                            store.writeLod1QuadrantUnbounded(
                                    p,
                                    0,
                                    syntheticFine1mNodes(p, 0, t * 31 + p),
                                    VclodCodec.IDENTITY_KEY_LOOKUP);
                    if (comp <= 0) {
                        mountErrors++;
                        addViolation(violations, "trial=" + t + ":write_failed_page_" + p);
                        break;
                    }
                    cursor += VclodV5SegmentFormat.totalRecordBytes(comp);
                    lastEnd = cursor;
                }
            } catch (Exception ex) {
                mountErrors++;
                addViolation(violations, "trial=" + t + ":initial_write_error=" + ex.getMessage());
                continue;
            }

            Path seg0 = trialDir.resolve(VclodV5SegmentFormat.packFileName(0));
            TailFaultKind faultKind = kinds[t % kinds.length];
            TornTailFaultInjector.injectTailFault(seg0, lastStart, lastEnd, faultKind, rng);

            try (VclodPyramidDiskStore remounted =
                    new VclodPyramidDiskStore(
                            trialDir,
                            SEGMENT_BYTES,
                            VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                            TEST_OPTICAL_HASH,
                            compressor)) {
                VclodPyramidDiskStore.ReaderScratch scratch =
                        new VclodPyramidDiskStore.ReaderScratch();
                for (int p = 0; p < committedCount; p++) {
                    if (!remounted.hasPage(1, p, 0)) {
                        lostCommitted++;
                        addViolation(
                                violations,
                                "trial=" + t + ":lost_committed_page=" + p + ",kind=" + faultKind);
                        continue;
                    }
                    boolean loaded =
                            remounted.loadPageConcurrent(
                                    1,
                                    p,
                                    0,
                                    VclodCodec.IDENTITY_ID_RESOLVER,
                                    (_, _) -> false,
                                    false,
                                    scratch);
                    if (!loaded
                            || !scratch.outcome().hit()
                            || scratch.decoded().decodedEntryCount() <= 0) {
                        corruptDecodes++;
                        addViolation(
                                violations,
                                "trial=" + t + ":corrupt_decode_page=" + p + ",kind=" + faultKind);
                    }
                }
            } catch (Exception ex) {
                mountErrors++;
                addViolation(violations, "trial=" + t + ":remount_exception=" + ex.getMessage());
            }
        }
        return new TornTailResult(
                trials, lostCommitted, mountErrors, corruptDecodes, List.copyOf(violations));
    }

    /**
     * Simulates multiplayer travel, {@code /tp} warps, and disconnect/reconnect cycles against a
     * {@code <= max1mDiskBytes} (default {@code 256 MiB}) bounded {@code 1 m} static {@code L1}
     * LRU.
     */
    public static LruSoakResult runMpReconnect1mLruSoak(
            Path storeRoot, BlockCompressor compressor, long max1mDiskBytes, int reconnectCycles)
            throws IOException {
        Objects.requireNonNull(storeRoot, "storeRoot");
        Objects.requireNonNull(compressor, "compressor");
        long effectiveCap = max1mDiskBytes > 0L ? max1mDiskBytes : DEFAULT_MAX_1M_DISK_BYTES;
        Files.createDirectories(storeRoot);

        // Measure one quadrant record footprint so we generate enough churn to actively trigger LRU
        // eviction
        long oneRecordBytes;
        try (VclodPyramidDiskStore probe =
                new VclodPyramidDiskStore(
                        storeRoot.resolve("probe"),
                        SEGMENT_BYTES,
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        TEST_OPTICAL_HASH,
                        compressor,
                        effectiveCap)) {
            int comp =
                    probe.writeLod1QuadrantUnbounded(
                            0, 0, syntheticFine1mNodes(0, 0, 1), VclodCodec.IDENTITY_KEY_LOOKUP);
            oneRecordBytes = VclodV5SegmentFormat.totalRecordBytes(Math.max(1, comp));
        }
        int pagesPerCycle =
                (int) Math.clamp((effectiveCap / Math.max(1L, oneRecordBytes)) + 3L, 4L, 256L);
        Path lruDir = storeRoot.resolve("live");
        Files.createDirectories(lruDir);

        long peakBytes = 0L;
        long evictions = 0L;
        boolean survived = true;
        List<String> violations = new ArrayList<>();
        int hotRx = 0;

        for (int cycle = 0; cycle < Math.max(1, reconnectCycles); cycle++) {
            try (VclodPyramidDiskStore store =
                    new VclodPyramidDiskStore(
                            lruDir,
                            SEGMENT_BYTES,
                            VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                            TEST_OPTICAL_HASH,
                            compressor,
                            effectiveCap)) {
                int baseRx = cycle * pagesPerCycle;
                for (int i = 0; i < pagesPerCycle; i++) {
                    int rx = (baseRx + i) * 2;
                    store.writeLod1QuadrantUnbounded(
                            rx,
                            0,
                            syntheticFine1mNodes(rx, 0, rx + 7),
                            VclodCodec.IDENTITY_KEY_LOOKUP);
                    peakBytes = Math.max(peakBytes, store.fine1mDiskLruBytes());
                    if (store.fine1mDiskLruBytes() > effectiveCap) {
                        addViolation(
                                violations,
                                "lru_cap_exceeded(bytes="
                                        + store.fine1mDiskLruBytes()
                                        + ",cap="
                                        + effectiveCap
                                        + ")");
                    }
                }
                // Simulate /tp warp + hot revisit of last-written quadrant so it remains hottest in
                // LRU
                hotRx = (baseRx + pagesPerCycle - 1) * 2;
                VclodPyramidDiskStore.ReaderScratch scratch =
                        new VclodPyramidDiskStore.ReaderScratch();
                if (!store.loadPageConcurrent(
                        1,
                        hotRx,
                        0,
                        VclodCodec.IDENTITY_ID_RESOLVER,
                        (_, _) -> false,
                        false,
                        scratch)) {
                    survived = false;
                    addViolation(
                            violations, "hot_page_missing_before_disconnect(rx=" + hotRx + ")");
                }
                // Verify evicted oldest quadrant was downgraded in-place to 2m (NOT wiped from
                // disk)
                if (store.fine1mDiskLruEvictions() > 0L) {
                    int evictedRx = baseRx * 2;
                    if (!store.hasPage(1, evictedRx, 0)
                            || !store.loadPageConcurrent(
                                    1,
                                    evictedRx,
                                    0,
                                    VclodCodec.IDENTITY_ID_RESOLVER,
                                    (_, _) -> false,
                                    false,
                                    scratch)
                            || scratch.decoded().decodedEntryCount() <= 0) {
                        survived = false;
                        addViolation(
                                violations,
                                "evicted_quadrant_lost_2m_terrain(rx=" + evictedRx + ")");
                    } else {
                        for (int e = 0; e < scratch.decoded().decodedEntryCount(); e++) {
                            if (scratch.decoded().entryFine1m(e)) {
                                survived = false;
                                addViolation(
                                        violations,
                                        "evicted_quadrant_still_fine1m(rx=" + evictedRx + ")");
                                break;
                            }
                        }
                    }
                }
                peakBytes = Math.max(peakBytes, store.fine1mDiskLruBytes());
                evictions = Math.max(evictions, store.fine1mDiskLruEvictions());
            }

            // Reconnect: reopen store and confirm the hot 1m page survived disconnect and cap
            // remains intact
            try (VclodPyramidDiskStore reconnected =
                    new VclodPyramidDiskStore(
                            lruDir,
                            SEGMENT_BYTES,
                            VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                            TEST_OPTICAL_HASH,
                            compressor,
                            effectiveCap)) {
                peakBytes = Math.max(peakBytes, reconnected.fine1mDiskLruBytes());
                if (reconnected.fine1mDiskLruBytes() > effectiveCap) {
                    addViolation(
                            violations,
                            "lru_cap_exceeded_on_reconnect(bytes="
                                    + reconnected.fine1mDiskLruBytes()
                                    + ",cap="
                                    + effectiveCap
                                    + ")");
                }
                if (!reconnected.hasPage(1, hotRx, 0)) {
                    survived = false;
                    addViolation(violations, "hot_page_lost_on_reconnect(rx=" + hotRx + ")");
                }
            }
        }
        return new LruSoakResult(
                peakBytes, effectiveCap, evictions, survived, List.copyOf(violations));
    }

    /**
     * Benchmarks graceful shutdown ({@link VclodRegionDiskCache#close()}) under a dirty backlog,
     * auditing {@code exitFlushMs}, {@code 0} hung/interrupted IO threads, and {@code 0} lost
     * previously-committed pages upon reopen.
     */
    public static ExitFlushResult runExitFlushDeadlineBenchmark(
            Path cacheRoot, BlockCompressor compressor, int dirtyBacklogRegions)
            throws IOException {
        Objects.requireNonNull(cacheRoot, "cacheRoot");
        Objects.requireNonNull(compressor, "compressor");
        Files.createDirectories(cacheRoot);

        // One-shot classloading/JIT warmup so steady-state shutdown latency is measured honestly
        try (VclodRegionDiskCache warmup =
                new VclodRegionDiskCache(cacheRoot.resolve("warmup"), compressor)) {
            warmup.putEntry(syntheticRamEntry(0, 4, 0), 1_000L, true);
            warmup.flushDueRegions(10_000_000_000L);
        }

        Path liveDir = cacheRoot.resolve("live");
        Files.createDirectories(liveDir);
        Set<Thread> baselineThreads = new HashSet<>(Thread.getAllStackTraces().keySet());

        VclodRegionDiskCache cache =
                new VclodRegionDiskCache(
                        liveDir,
                        VclodRegionDiskCache.DEFAULT_FLUSH_AGE_NANOS,
                        VclodRegionDiskCache.DEFAULT_FLUSH_THRESHOLD_BYTES,
                        DEFAULT_MAX_1M_DISK_BYTES,
                        VclodRegionDiskCache.MAX_CLEAN_RAM_REGIONS,
                        compressor);

        // Commit baseline pages first so we verify 0 lost previously-committed pages across close()
        int committedRegions = 3;
        for (int r = 0; r < committedRegions; r++) {
            cache.putEntry(syntheticRamEntry(r * 16, 4, 0), 1_000L + r, true);
        }
        cache.flushDueRegions(10_000_000_000L);

        int backlog = Math.max(4, dirtyBacklogRegions);
        for (int r = 0; r < backlog; r++) {
            int cx = (r + committedRegions) * 16;
            cache.putEntry(syntheticRamEntry(cx, 4, 0), 20_000_000_000L + r, r < 2);
        }
        cache.scheduleDueFlushesAsync(30_000_000_000L);

        boolean wasInterruptedBefore = Thread.currentThread().isInterrupted();
        long t0 = System.nanoTime();
        cache.close();
        double elapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
        boolean interruptedAfter = Thread.currentThread().isInterrupted();

        int hungOrInterrupted = 0;
        List<String> violations = new ArrayList<>();
        if (!wasInterruptedBefore && interruptedAfter) {
            hungOrInterrupted++;
            violations.add("caller_thread_interrupted_by_close");
        }
        for (Thread th : Thread.getAllStackTraces().keySet()) {
            if (!baselineThreads.contains(th)
                    && th.isAlive()
                    && th.getName().startsWith("voxelc-vclod-")) {
                hungOrInterrupted++;
                violations.add("hung_io_thread=" + th.getName());
            }
        }

        // Verify previously committed pages remained intact after cooperative shutdown
        int lostCommitted = 0;
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(liveDir, compressor)) {
            for (int r = 0; r < committedRegions; r++) {
                if (!reopened.hasPersistedRegion((r * 16) >> 3, 0)) {
                    lostCommitted++;
                    violations.add("lost_committed_region_after_close=" + (r * 2));
                }
            }
        }

        return new ExitFlushResult(
                elapsedMs, hungOrInterrupted, lostCommitted, List.copyOf(violations));
    }

    private static List<VclodV5Codec.PageNodeEntry> syntheticFine1mNodes(int rx, int rz, int seed) {
        int sx = rx * 8;
        int sz = rz * 8;
        long key = PackedNodeKey.fromSection(0, sx, 4, sz);
        int[] vq = new int[32];
        for (int i = 0; i < 16; i++) {
            int cx = i & 7;
            int cz = (i >>> 3) & 1;
            vq[i * 2] =
                    QuadData.packWord0Raw(cx, (i + seed) & 7, cz, cx + 1, cz + 1, 2, 0xF0, true);
            vq[i * 2 + 1] = QuadData.packWord1Raw(1 + ((seed + i) & 7), false, false, 0, 3, 1);
        }
        return List.of(
                new VclodV5Codec.PageNodeEntry(
                        key,
                        (byte) 1,
                        (byte) 0,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 64,
                        (short) 79,
                        vq,
                        new int[0],
                        new int[] {0xFFFFFFFF, 0xFF79C05A},
                        new byte[0],
                        true,
                        2,
                        4,
                        true));
    }

    private static VclodCodec.RegionEntry syntheticRamEntry(int sx, int sy, int sz) {
        long key = PackedNodeKey.packLod0(sx, sy, sz);
        int[] quads = {
            QuadData.packWord0Raw(0, 0, 0, 4, 4, 2, 0xF0, true),
            QuadData.packWord1Raw(3, false, false, 0, 3, 1)
        };
        return new VclodCodec.RegionEntry(
                key,
                (byte) 1,
                SectionVisibilityBuilder.ALL_VISIBLE,
                (byte) 0xF0,
                quads,
                new int[] {0xFFFFFFFF, 0xFF79C05A},
                new int[0],
                (byte) 0,
                new byte[0],
                true);
    }

    private static void addViolation(List<String> list, String msg) {
        if (list.size() < 24) {
            list.add(String.format(Locale.ROOT, "%s", msg));
        }
    }
}
