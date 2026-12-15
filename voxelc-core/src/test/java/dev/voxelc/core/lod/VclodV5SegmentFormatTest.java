package dev.voxelc.core.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

final class VclodV5SegmentFormatTest {

    @Test
    void packFileNameAndSegmentIdRoundTripAndRejectMalformedNames() {
        assertEquals("pack_0000.vclod5", VclodV5SegmentFormat.packFileName(0));
        assertEquals("pack_0042.vclod5", VclodV5SegmentFormat.packFileName(42));
        assertTrue(VclodV5SegmentFormat.isPackFileName("pack_0042.vclod5"));
        assertFalse(VclodV5SegmentFormat.isPackFileName("other_0042.vclod5"));
        assertFalse(VclodV5SegmentFormat.isPackFileName("pack_0042.tmp"));
        assertFalse(VclodV5SegmentFormat.isPackFileName(null));

        assertEquals(42, VclodV5SegmentFormat.parseSegmentId("pack_0042.vclod5", -1));
        assertEquals(-1, VclodV5SegmentFormat.parseSegmentId("pack_-1.vclod5", -1));
        assertEquals(99, VclodV5SegmentFormat.parseSegmentId("pack_abc.vclod5", 99));
    }

    @Test
    void recordPrefixRoundTripsRegardlessOfCallerByteOrderAndRejectsBadMagicOrLength() {
        ByteBuffer buf = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN);
        long pageKey = VclodV5Codec.packPageKey(2, -7, 13);
        VclodV5SegmentFormat.writeRecordPrefix(buf, 4, pageKey, 1024);
        assertEquals(ByteOrder.BIG_ENDIAN, buf.order(), "Must restore caller ByteOrder");

        VclodV5SegmentFormat.RecordPrefix parsed = VclodV5SegmentFormat.readRecordPrefix(buf, 4);
        assertNotNull(parsed);
        assertEquals(pageKey, parsed.pageKey());
        assertEquals(1024, parsed.compressedLen());
        assertEquals(VclodV5SegmentFormat.RECORD_PREFIX_BYTES + VclodV5Codec.HEADER_BYTES + 1024L,
                parsed.totalRecordBytes());

        buf.order(ByteOrder.LITTLE_ENDIAN).putInt(4, 0xDEADBEEF);
        assertNull(VclodV5SegmentFormat.readRecordPrefix(buf, 4));

        VclodV5SegmentFormat.writeRecordPrefix(buf, 4, pageKey, 64);
        buf.order(ByteOrder.LITTLE_ENDIAN).putInt(16, 0);
        assertNull(VclodV5SegmentFormat.readRecordPrefix(buf, 4));

        VclodV5SegmentFormat.writeRecordPrefix(buf, 4, pageKey, 64);
        buf.limit(12);
        assertNull(VclodV5SegmentFormat.readRecordPrefix(buf, 4), "Must respect ByteBuffer.limit()");
    }
}
