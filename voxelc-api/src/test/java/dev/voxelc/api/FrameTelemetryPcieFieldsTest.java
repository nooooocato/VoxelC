package dev.voxelc.api;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * Verifies the FR-5 {@link FrameTelemetryRecord} extension with {@code pcieCopyCount} and {@code
 * pcieReadbackBytes}, including backward-compatible construction from the pre-FR-5 16-component
 * canonical constructor.
 */
class FrameTelemetryPcieFieldsTest {

    private static int[] counters() {
        return new int[FrameTelemetryRecord.DIAGNOSTIC_COUNTER_COUNT];
    }

    private static double[] timings() {
        return new double[FrameTelemetryRecord.PASS_COUNT];
    }

    @Test
    void canonicalConstructorCarriesPcieCopyCountAndReadbackBytes() {
        FrameTelemetryRecord record =
                new FrameTelemetryRecord(
                        7L,
                        DebugViewMode.SHADED,
                        16.6,
                        1.2,
                        0b11,
                        timings(),
                        counters(),
                        2.5,
                        2.7,
                        1920,
                        1080,
                        300,
                        320,
                        65_536L,
                        12,
                        1,
                        4_096L,
                        true,
                        HardwareSnapshot.UNKNOWN);

        assertEquals(12, record.pcieCopyCount());
        assertEquals(1, record.pcieReadbackCopyCount());
        assertEquals(13, record.totalPcieCopyCount());
        assertEquals(4_096L, record.pcieReadbackBytes());
        assertEquals(65_536L, record.stagingUploadBytes());
        assertEquals(300, record.residentSections());
    }

    @Test
    void legacyConstructorStillWorksAndDefaultsPcieFieldsToZero() {
        FrameTelemetryRecord legacy =
                new FrameTelemetryRecord(
                        8L,
                        DebugViewMode.SHADED,
                        16.6,
                        1.2,
                        0b11,
                        timings(),
                        counters(),
                        2.5,
                        2.7,
                        1920,
                        1080,
                        300,
                        320,
                        65_536L,
                        true,
                        HardwareSnapshot.UNKNOWN);

        assertEquals(0, legacy.pcieCopyCount());
        assertEquals(0, legacy.pcieReadbackCopyCount());
        assertEquals(0, legacy.totalPcieCopyCount());
        assertEquals(0L, legacy.pcieReadbackBytes());
        assertEquals(65_536L, legacy.stagingUploadBytes());
    }

    @Test
    void negativePcieValuesAreRejected() {
        assertThrowsIllegalArgument(-1, 0, 0L);
        assertThrowsIllegalArgument(0, -1, 0L);
        assertThrowsIllegalArgument(0, 0, -1L);
    }

    @Test
    void totalPcieBytesSumsUploadAndReadback() {
        FrameTelemetryRecord record =
                new FrameTelemetryRecord(
                        9L,
                        DebugViewMode.SHADED,
                        16.6,
                        1.2,
                        0b11,
                        timings(),
                        counters(),
                        2.5,
                        2.7,
                        1920,
                        1080,
                        300,
                        320,
                        65_536L,
                        12,
                        1,
                        4_096L,
                        true,
                        HardwareSnapshot.UNKNOWN);

        assertEquals(69_632L, record.totalPcieBytes());
    }

    private static void assertThrowsIllegalArgument(
            int uploadCopies, int readbackCopies, long readbackBytes) {
        try {
            new FrameTelemetryRecord(
                    10L,
                    DebugViewMode.SHADED,
                    16.6,
                    1.2,
                    0b11,
                    timings(),
                    counters(),
                    2.5,
                    2.7,
                    1920,
                    1080,
                    300,
                    320,
                    65_536L,
                    uploadCopies,
                    readbackCopies,
                    readbackBytes,
                    true,
                    HardwareSnapshot.UNKNOWN);
            throw new AssertionError(
                    "Expected IllegalArgumentException for pcieCopyCount="
                            + uploadCopies
                            + ", pcieReadbackCopyCount="
                            + readbackCopies
                            + ", pcieReadbackBytes="
                            + readbackBytes);
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }
}
