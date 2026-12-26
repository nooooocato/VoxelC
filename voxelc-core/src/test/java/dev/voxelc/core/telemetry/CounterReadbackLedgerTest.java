package dev.voxelc.core.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.layout.GpuDiagnosticCountersLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

class CounterReadbackLedgerTest {

    @Test
    void isolatesOffFramesAndPreventsStaleReadbackLeakage() {
        CounterReadbackLedger ledger = new CounterReadbackLedger();

        ByteBuffer[] ring = new ByteBuffer[CounterReadbackLedger.FRAMES_IN_FLIGHT];
        for (int i = 0; i < ring.length; i++) {
            ring[i] =
                    ByteBuffer.allocate(GpuDiagnosticCountersLayout.BYTE_SIZE)
                            .order(ByteOrder.LITTLE_ENDIAN);
            GpuDiagnosticCountersLayout.writeClearInitialState(ring[i], 0);
        }

        // Frame 0: SHADED with raster dispatched -> writes real counters into slot 0
        ledger.recordFrameSubmission(0L, DebugViewMode.SHADED, true);
        ring[0].putInt(GpuDiagnosticCountersLayout.IDX_VISIBLE_SECTIONS * 4, 42);
        ring[0].putInt(GpuDiagnosticCountersLayout.IDX_MIN_ACTIVE_TILE_QUADS * 4, 3);
        ring[0].putInt(GpuDiagnosticCountersLayout.IDX_HEAVIEST_TILE_ID * 4, 0); // real tile 0!

        // Frame 1: OFF -> slot 1 must be isolated even if stale bytes remain in ring[1]
        ledger.recordFrameSubmission(1L, DebugViewMode.OFF, false);
        ring[1].putInt(GpuDiagnosticCountersLayout.IDX_VISIBLE_SECTIONS * 4, 999);

        // Frame 2: SHADED with raster NOT dispatched -> active=true, rasterCountersAvailable=false
        ledger.recordFrameSubmission(2L, DebugViewMode.SHADED, false);
        ring[2].putInt(GpuDiagnosticCountersLayout.IDX_VISIBLE_SECTIONS * 4, 10);

        // Before frame 3, readback is unavailable
        assertEquals(
                CounterReadbackLedger.ReadbackResult.UNAVAILABLE,
                ledger.readback(2L, slot -> ring[slot]));

        // Frame 3 reads Frame 0 (slot 0)
        CounterReadbackLedger.ReadbackResult res0 = ledger.readback(3L, slot -> ring[slot]);
        assertTrue(res0.activeFrame());
        assertTrue(res0.rasterCountersAvailable());
        assertNotNull(res0.counters());
        assertEquals(42L, res0.counters().visibleSections());
        assertEquals(3L, res0.counters().minActiveTileQuads());
        assertTrue(res0.counters().minActiveTileQuadsMeasured());
        assertEquals(0, res0.counters().heaviestTileId());
        assertTrue(res0.counters().heaviestTileIdMeasured());

        // Frame 4 reads Frame 1 (OFF) -> must be UNAVAILABLE (never leaks 999)
        CounterReadbackLedger.ReadbackResult res1 = ledger.readback(4L, slot -> ring[slot]);
        assertFalse(res1.activeFrame());
        assertFalse(res1.rasterCountersAvailable());
        assertNull(res1.counters());

        // Frame 5 reads Frame 2 (active, but raster did not run -> occupancy counters [15..19]
        // unavailable)
        CounterReadbackLedger.ReadbackResult res2 = ledger.readback(5L, slot -> ring[slot]);
        assertTrue(res2.activeFrame());
        assertFalse(res2.rasterCountersAvailable());
        assertNotNull(res2.counters());
        assertEquals(10L, res2.counters().visibleSections());
        assertFalse(res2.counters().minActiveTileQuadsMeasured());
        assertEquals(0L, res2.counters().minActiveTileQuads());
        assertFalse(res2.counters().heaviestTileIdMeasured());
        assertEquals(-1, res2.counters().heaviestTileId());
    }

    @Test
    void samplesFrameIntervalAndClampsLongPausesAbove2Seconds() {
        CounterReadbackLedger ledger = new CounterReadbackLedger();

        // First sample establishes baseline -> 0.0
        assertEquals(0.0, ledger.sampleFrameIntervalMs(1_000_000_000L), 1e-6);

        // 16.666 ms frame
        assertEquals(16.666, ledger.sampleFrameIntervalMs(1_016_666_000L), 1e-3);

        // 2500 ms pause -> clamped to 0.0
        assertEquals(0.0, ledger.sampleFrameIntervalMs(3_516_666_000L), 1e-6);

        // Next normal 8.0 ms frame works immediately
        assertEquals(8.0, ledger.sampleFrameIntervalMs(3_524_666_000L), 1e-6);
    }
}
