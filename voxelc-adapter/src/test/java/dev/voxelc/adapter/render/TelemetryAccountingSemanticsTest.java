package dev.voxelc.adapter.render;

import dev.voxelc.core.telemetry.TransferStatsLedger;
import dev.voxelc.core.telemetry.VulkanTimestampProfiler;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression coverage for the two accounting defects found by comparing live GTX 1070 telemetry
 * against the spec formulas:
 *
 * <ol>
 *   <li>{@link VoxelCGpuTelemetry#gpuTotalMs()} preferred the enclosing {@code FRAME_SPAN} window
 *       over the disjoint pass sum, which made {@code gpuTotalMs == gpuSpanMs} and pinned
 *       {@code unattributedGpuMs} to {@code 0} — violating the Honest Metrics guideline.</li>
 *   <li>{@link TransferStatsLedger#copyCommandCount()} folded device-to-host readback copies into
 *       the host-to-device upload count, so "copies" could not be read as "upload submissions".</li>
 * </ol>
 */
class TelemetryAccountingSemanticsTest {

    @Test
    void profilerSnapshotKeepsDisjointSumDistinctFromEnclosingSpan() {
        VulkanTimestampProfiler profiler = new VulkanTimestampProfiler(1000.0f);
        profiler.beginFrame(0L, true);
        profiler.markPassWritten(0L, VulkanTimestampProfiler.Pass.CLEAR);
        profiler.markPassWritten(0L, VulkanTimestampProfiler.Pass.RASTER_LARRABEE);
        profiler.markPassWritten(0L, VulkanTimestampProfiler.Pass.HIZ_BUILD);
        profiler.markPassWritten(0L, VulkanTimestampProfiler.Pass.FRAME_SPAN);

        VulkanTimestampProfiler.Snapshot snap = profiler.readback(3L, (_, _, _, out) -> {
            writePair(out, VulkanTimestampProfiler.Pass.CLEAR, 0L, 1000L, 1L);        // 1.0 ms
            writePair(out, VulkanTimestampProfiler.Pass.RASTER_LARRABEE, 1000L, 3000L, 1L); // 2.0 ms
            writePair(out, VulkanTimestampProfiler.Pass.HIZ_BUILD, 1000L, 1800L, 1L);  // 0.8 ms nested
            writePair(out, VulkanTimestampProfiler.Pass.FRAME_SPAN, 0L, 5000L, 1L);    // 5.0 ms enclosing
            return true;
        });

        // The profiler must expose the disjoint sum, which is strictly less than the enclosing span.
        assertEquals(3.0, snap.gpuTotalMs(), 1e-6);
        assertEquals(5.0, snap.gpuSpanMs(), 1e-6);
        assertEquals(2.0, snap.unattributedGpuMs(), 1e-6);
        assertNotEquals(snap.gpuTotalMs(), snap.gpuSpanMs(),
                "disjoint sum must never be collapsed into the enclosing span");
    }

    @Test
    void transferLedgerSeparatesUploadCopiesFromReadbackCopies() {
        TransferStatsLedger ledger = new TransferStatsLedger();
        ledger.beginFrame();
        ledger.recordUpload(128, 1);
        ledger.recordUpload(256, 1);
        ledger.recordReadback(80, 1);

        assertEquals(384L, ledger.uploadBytes());
        assertEquals(80L, ledger.readbackBytes());
        assertEquals(2, ledger.uploadCopyCount(), "upload submissions must exclude readback copies");
        assertEquals(1, ledger.readbackCopyCount());
        assertEquals(3, ledger.copyCommandCount(), "total submissions still covers upload + readback");
    }

    @Test
    void transferLedgerResetsBothCopyTalliesPerFrame() {
        TransferStatsLedger ledger = new TransferStatsLedger();
        ledger.beginFrame();
        ledger.recordUpload(64, 1);
        ledger.recordReadback(80, 1);

        ledger.beginFrame();
        assertEquals(0L, ledger.uploadBytes());
        assertEquals(0L, ledger.readbackBytes());
        assertEquals(0, ledger.uploadCopyCount());
        assertEquals(0, ledger.readbackCopyCount());
        assertEquals(0, ledger.copyCommandCount());
    }

    @Test
    void liveStyleSampleReportsDisjointTotalAndNonZeroUnattributed() {
        // Mirrors the real GTX 1070 numbers: span 4.4980, disjoint sum 4.2046, unattributed 0.2934.
        double spanMs = 4.4980;
        Map<VulkanTimestampProfiler.Pass, Double> perPass = new HashMap<>();
        perPass.put(VulkanTimestampProfiler.Pass.CLEAR, 0.0723);
        perPass.put(VulkanTimestampProfiler.Pass.QUAD_SETUP, 0.6992);
        perPass.put(VulkanTimestampProfiler.Pass.TILE_PREFIX_SUM, 0.0430);
        perPass.put(VulkanTimestampProfiler.Pass.TILE_SCATTER, 0.2291);
        perPass.put(VulkanTimestampProfiler.Pass.RASTER_LARRABEE, 1.1008);
        perPass.put(VulkanTimestampProfiler.Pass.HIZ_BUILD, 0.2796);
        perPass.put(VulkanTimestampProfiler.Pass.PHASE2, 0.2050);
        perPass.put(VulkanTimestampProfiler.Pass.BLIT_VOXEL, 0.5192);
        perPass.put(VulkanTimestampProfiler.Pass.BLIT_GENERAL, 0.6035);
        perPass.put(VulkanTimestampProfiler.Pass.TRANSLUCENT, 0.5497);
        perPass.put(VulkanTimestampProfiler.Pass.RESOLVE, 0.1331);
        perPass.put(VulkanTimestampProfiler.Pass.QUAD_SETUP_DYNAMIC, 0.0440);
        perPass.put(VulkanTimestampProfiler.Pass.TRANSFER, 0.0057);

        double disjoint = perPass.entrySet().stream()
                .filter(e -> e.getKey().includedInGpuTotal())
                .mapToDouble(Map.Entry::getValue)
                .sum();

        assertEquals(4.2046, disjoint, 1e-3);
        assertTrue(disjoint < spanMs, "disjoint sum must be below the enclosing span");
        double unattributed = Math.max(0.0, spanMs - disjoint);
        assertTrue(unattributed > 0.29 && unattributed < 0.30,
                "unattributed must be ~0.2934 ms, got " + unattributed);
    }

    private static void writePair(long[] out, VulkanTimestampProfiler.Pass pass, long start, long end, long avail) {
        int s = pass.startQueryOffset() * 2;
        int e = pass.endQueryOffset() * 2;
        out[s] = start;
        out[s + 1] = avail;
        out[e] = end;
        out[e + 1] = avail;
    }
}