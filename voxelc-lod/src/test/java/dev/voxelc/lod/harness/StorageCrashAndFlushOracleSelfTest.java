package dev.voxelc.lod.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.storage.BlockCompressor;
import dev.voxelc.lod.storage.TestBlockCompressors;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * L0 positive soak against {@code 1B}'s real {@code .vclod5} storage engine plus negative
 * fault-injection self-tests for {@link StorageCrashAndFlushOracle} and {@link StorageSoakVerdict}.
 */
final class StorageCrashAndFlushOracleSelfTest {

    @Test
    void realStorageEnginePassesFullTornTailLruReconnectAnd100MsExitFlushSoak(@TempDir Path tempDir)
            throws Exception {
        BlockCompressor compressor = TestBlockCompressors.identity();
        long scaledLruCapBytes = 4L * 1024L;
        StorageSoakVerdict verdict =
                StorageCrashAndFlushOracle.runFullSoak(
                        tempDir,
                        compressor,
                        0xC0FFEE_55L,
                        8,
                        scaledLruCapBytes,
                        3,
                        16,
                        StorageSoakVerdict.DEFAULT_EXIT_FLUSH_BUDGET_MS);

        assertTrue(
                verdict.passed(),
                "Real 1B storage engine must pass full soak: " + verdict.toJson());
        assertEquals(8, verdict.tornTailTrials());
        assertEquals(0, verdict.tornTailLostCommittedPages());
        assertEquals(0, verdict.mountErrors());
        assertEquals(0, verdict.corruptDecodes());
        assertTrue(verdict.lruPeakDiskBytes() <= scaledLruCapBytes);
        assertTrue(verdict.lruEvictions() >= 1L, "Scaled LRU cap must exercise real eviction");
        assertTrue(verdict.lruReconnectSurvived());
        assertFalse(verdict.lruCapExceeded());
        assertTrue(
                verdict.exitFlushMs() <= StorageSoakVerdict.DEFAULT_EXIT_FLUSH_BUDGET_MS,
                "exitFlushMs=" + verdict.exitFlushMs());
        assertFalse(verdict.exitFlushExceeded());
        assertEquals(0, verdict.hungOrInterruptedIoThreads());
        assertTrue(verdict.toJson().contains("\"passed\":true"));
    }

    @Test
    void negativeFaultInjectionsFlipVerdictOnEveryStorageFailureMode() {
        // 1. Corrupt torn-tail / corrupt decode
        StorageSoakVerdict corruptTail =
                StorageSoakVerdict.evaluate(
                        4,
                        0,
                        0,
                        2,
                        1024L,
                        4096L,
                        1L,
                        true,
                        12.0,
                        100.0,
                        0,
                        List.of("corrupt_decode"));
        assertFalse(corruptTail.passed());
        assertTrue(corruptTail.failedInvariants().contains("corruptDecodes>0"));

        // 2. Dropped previously-committed pages
        StorageSoakVerdict droppedPages =
                StorageSoakVerdict.evaluate(
                        4,
                        3,
                        0,
                        0,
                        1024L,
                        4096L,
                        1L,
                        true,
                        12.0,
                        100.0,
                        0,
                        List.of("lost_committed"));
        assertFalse(droppedPages.passed());
        assertTrue(droppedPages.failedInvariants().contains("tornTailLostCommittedPages>0"));

        // 3. 1m disk LRU cap overrun
        StorageSoakVerdict lruOverrun =
                StorageSoakVerdict.evaluate(
                        4, 0, 0, 0, 5000L, 4096L, 1L, true, 12.0, 100.0, 0, List.of("cap_overrun"));
        assertFalse(lruOverrun.passed());
        assertTrue(lruOverrun.lruCapExceeded());
        assertTrue(lruOverrun.failedInvariants().contains("lruDiskBytes>cap"));

        // 4. Reconnect 1m survival failure
        StorageSoakVerdict reconnectLost =
                StorageSoakVerdict.evaluate(
                        4,
                        0,
                        0,
                        0,
                        1024L,
                        4096L,
                        1L,
                        false,
                        12.0,
                        100.0,
                        0,
                        List.of("hot_page_lost"));
        assertFalse(reconnectLost.passed());
        assertTrue(reconnectLost.failedInvariants().contains("lruReconnectSurvived=false"));

        // 5. > 100 ms exit-flush close stall
        StorageSoakVerdict closeStall =
                StorageSoakVerdict.evaluate(
                        4,
                        0,
                        0,
                        0,
                        1024L,
                        4096L,
                        1L,
                        true,
                        145.2,
                        100.0,
                        0,
                        List.of("close_stall"));
        assertFalse(closeStall.passed());
        assertTrue(closeStall.exitFlushExceeded());
        assertTrue(closeStall.failedInvariants().contains("exitFlushMs>budget"));

        // 6. Hung / interrupted IO thread on shutdown
        StorageSoakVerdict hungThread =
                StorageSoakVerdict.evaluate(
                        4,
                        0,
                        0,
                        0,
                        1024L,
                        4096L,
                        1L,
                        true,
                        12.0,
                        100.0,
                        1,
                        List.of("hung_io_thread"));
        assertFalse(hungThread.passed());
        assertTrue(hungThread.failedInvariants().contains("hungOrInterruptedIoThreads>0"));
    }
}
