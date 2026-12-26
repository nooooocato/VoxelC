package dev.voxelc.core.arena;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.telemetry.TransferStatsLedger;
import dev.voxelc.core.vulkan.compute.SectionSortOrder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link SectionSortOrder.ChunkUploadSink#recordingTo} attributes every chunked {@code
 * vkCmdUpdateBuffer} to the PCIe ledger, which is what makes {@code sectionOrder} re-sorts show up
 * as upload bandwidth in FR-5 telemetry.
 */
class SectionSortOrderTransferRecordingTest {

    @Test
    void recordingToCountsEachChunkAsOneUploadWithItsExactByteLength() {
        TransferStatsLedger ledger = new TransferStatsLedger();
        ledger.beginFrame();
        SectionSortOrder sortOrder = new SectionSortOrder();
        List<Long> offsets = new ArrayList<>();

        SectionSortOrder.ChunkUploadSink recorder =
                new SectionSortOrder.ChunkUploadSink() {
                    @Override
                    public void updateBuffer(
                            long dstBuffer, long dstOffsetBytes, ByteBuffer chunkData) {
                        offsets.add(dstOffsetBytes);
                    }
                }.recordingTo(ledger);

        // 5000 slots -> one full 16 KiB chunk (4096 slots) plus a 904-slot tail.
        int count = 5000;
        int[] slots = new int[count];
        for (int i = 0; i < count; i++) {
            slots[i] = i;
        }
        sortOrder.uploadFilteredSlots(0x1000L, slots, count, recorder);

        int expectedFirst = SectionSortOrder.CHUNK_BYTES;
        int expectedSecond = (count - SectionSortOrder.CHUNK_INTS) * Integer.BYTES;
        assertEquals(
                expectedFirst + expectedSecond,
                ledger.uploadBytes(),
                "ledger must see exactly the bytes written");
        assertEquals(2, ledger.uploadCopyCount(), "one vkCmdUpdateBuffer per chunk");
        assertEquals(0, ledger.readbackCopyCount());
        assertEquals(2, offsets.size());
        assertEquals(0L, offsets.get(0));
        assertEquals((long) SectionSortOrder.CHUNK_BYTES, offsets.get(1));
    }

    @Test
    void recordingToLeavesTheUnderlyingSinkUntouched() {
        TransferStatsLedger ledger = new TransferStatsLedger();
        ledger.beginFrame();
        SectionSortOrder sortOrder = new SectionSortOrder();
        List<ByteBuffer> seen = new ArrayList<>();

        SectionSortOrder.ChunkUploadSink recording =
                ((SectionSortOrder.ChunkUploadSink)
                                (dstBuffer, dstOffsetBytes, chunkData) ->
                                        seen.add(chunkData.duplicate()))
                        .recordingTo(ledger);

        int count = 10;
        int[] slots = new int[count];
        for (int i = 0; i < count; i++) {
            slots[i] = count - i; // 10, 9, 8, ... 1
        }
        sortOrder.uploadFilteredSlots(0x2000L, slots, count, recording);

        assertEquals(1, seen.size(), "a 10-slot order fits in one chunk");
        ByteBuffer chunk = seen.getFirst().order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(10, chunk.getInt(0), "slots are copied verbatim, in order");
        assertEquals(1, chunk.getInt(4 * 9), "last slot is the final array entry");
        assertEquals((long) (count * Integer.BYTES), ledger.uploadBytes());
        assertEquals(1, ledger.uploadCopyCount());
    }

    @Test
    void emptySlotCountWritesNothingAndChargesNothing() {
        TransferStatsLedger ledger = new TransferStatsLedger();
        ledger.beginFrame();
        SectionSortOrder sortOrder = new SectionSortOrder();

        int written =
                sortOrder.uploadFilteredSlots(
                        0x3000L,
                        new int[0],
                        0,
                        ((SectionSortOrder.ChunkUploadSink)
                                        (_, _, _) -> {
                                            throw new AssertionError(
                                                    "no chunk should be uploaded for count=0");
                                        })
                                .recordingTo(ledger));

        assertEquals(0, written);
        assertEquals(0L, ledger.uploadBytes());
        assertEquals(0, ledger.uploadCopyCount());
        assertTrue(ledger.totalBytes() == 0L);
    }
}
