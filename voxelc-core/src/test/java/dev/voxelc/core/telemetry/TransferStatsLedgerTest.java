package dev.voxelc.core.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link TransferStatsLedger} covering per-frame PCIe upload/readback byte
 * accounting and {@code vkCmdCopyBuffer}/{@code vkCmdUpdateBuffer} submission counting (Spec FR-5).
 */
class TransferStatsLedgerTest {

    @Test
    void beginsFrameWithZeroedCountersAndAccumulatesUploads() {
        TransferStatsLedger ledger = new TransferStatsLedger();
        assertEquals(0L, ledger.uploadBytes());
        assertEquals(0L, ledger.readbackBytes());
        assertEquals(0, ledger.copyCommandCount());

        ledger.beginFrame();
        ledger.recordUpload(256, 1);
        ledger.recordUpload(80, 1);
        ledger.recordUpload(16_384, 4);

        assertEquals(16_720L, ledger.uploadBytes());
        assertEquals(0L, ledger.readbackBytes());
        assertEquals(6, ledger.copyCommandCount());
        assertEquals(16_720L, ledger.totalBytes());
    }

    @Test
    void countsReadbackSeparatelyButIncludesItInTotalTransferredBytes() {
        TransferStatsLedger ledger = new TransferStatsLedger();
        ledger.beginFrame();
        ledger.recordUpload(4096, 1);
        ledger.recordReadback(80, 1);

        assertEquals(4096L, ledger.uploadBytes());
        assertEquals(80L, ledger.readbackBytes());
        assertEquals(1, ledger.uploadCopyCount());
        assertEquals(1, ledger.readbackCopyCount());
        assertEquals(2, ledger.copyCommandCount(), "total covers upload + readback submissions");
        assertEquals(4176L, ledger.totalBytes());
    }

    @Test
    void beginFrameResetsAllPerFrameCounters() {
        TransferStatsLedger ledger = new TransferStatsLedger();
        ledger.beginFrame();
        ledger.recordUpload(1024, 2);
        ledger.recordReadback(64, 1);

        ledger.beginFrame();
        assertEquals(0L, ledger.uploadBytes());
        assertEquals(0L, ledger.readbackBytes());
        assertEquals(0, ledger.copyCommandCount());
    }

    @Test
    void ignoresZeroOrNegativeLengthsAndNonPositiveCopyCounts() {
        TransferStatsLedger ledger = new TransferStatsLedger();
        ledger.beginFrame();
        ledger.recordUpload(0, 1);
        ledger.recordUpload(-8, 1);
        ledger.recordUpload(64, 1);
        ledger.recordReadback(0, 1);
        ledger.recordReadback(-1, 1);

        // A non-positive length means no transfer happened, so it contributes neither bytes nor
        // copies.
        assertEquals(64L, ledger.uploadBytes(), "only the positive upload contributes bytes");
        assertEquals(0L, ledger.readbackBytes());
        assertEquals(1, ledger.copyCommandCount(), "only the real upload counts as a submission");

        TransferStatsLedger noCopies = new TransferStatsLedger();
        noCopies.beginFrame();
        noCopies.recordUpload(64, 0);
        noCopies.recordReadback(64, -3);
        assertEquals(64L, noCopies.uploadBytes());
        assertEquals(64L, noCopies.readbackBytes());
        assertEquals(0, noCopies.copyCommandCount(), "copyCount <= 0 adds no submission");
    }
}
