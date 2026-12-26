package dev.voxelc.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Constructor;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Guards the reflection contract used by {@link DiagnosticsSpiBridge} to rebuild {@link
 * FrameTelemetryRecord} in a foreign class loader.
 *
 * <p>{@code DiagnosticsSpiBridge} used {@code getConstructors()[0]}, which became unstable once a
 * backward-compatible overload was added: the JVM does not guarantee constructor order, so a
 * foreign-loader rebuild could have selected the 16-arg constructor and silently dropped the PCIe
 * counters. It now selects by component count, which this test pins down.
 */
class FrameTelemetryRecordConstructorShapeTest {

    @Test
    void recordExposesExactlyOneCanonicalAndTwoLegacyPublicConstructors() {
        Constructor<?>[] constructors = FrameTelemetryRecord.class.getConstructors();
        long canonical =
                Arrays.stream(constructors).filter(c -> c.getParameterCount() == 21).count();
        long legacy19 =
                Arrays.stream(constructors).filter(c -> c.getParameterCount() == 19).count();
        long legacy16 =
                Arrays.stream(constructors).filter(c -> c.getParameterCount() == 16).count();

        assertEquals(1L, canonical, "exactly one 21-arg canonical constructor");
        assertEquals(1L, legacy19, "exactly one 19-arg backward-compatible constructor");
        assertEquals(1L, legacy16, "exactly one 16-arg backward-compatible constructor");
        assertEquals(
                3L,
                constructors.length,
                "no extra public constructors may appear without updating DiagnosticsSpiBridge");
    }

    @Test
    void canonicalConstructorComponentOrderIsStableForReflection() {
        Constructor<?> canonical =
                Arrays.stream(FrameTelemetryRecord.class.getConstructors())
                        .filter(c -> c.getParameterCount() == 21)
                        .findFirst()
                        .orElseThrow();
        Class<?>[] types = canonical.getParameterTypes();

        assertEquals(long.class, types[0], "frameIndex");
        assertEquals(DebugViewMode.class, types[1], "viewMode");
        assertEquals(int.class, types[4], "measuredPassesMask");
        assertEquals(int.class, types[12], "activeSectionSlotBound");
        assertEquals(long.class, types[13], "stagingUploadBytes");
        assertEquals(int.class, types[14], "pcieCopyCount");
        assertEquals(int.class, types[15], "pcieReadbackCopyCount");
        assertEquals(long.class, types[16], "pcieReadbackBytes");
        assertEquals(boolean.class, types[17], "rasterCountersAvailable");
        assertEquals(HardwareSnapshot.class, types[18], "hardwareSnapshot");
        assertEquals(int.class, types[19], "dynamicQuadCount");
        assertEquals(int.class, types[20], "handQuadCount");
        assertNotNull(types[18]);
    }

    @Test
    void legacyConstructorsDelegateWithZeroedPcieAndQuadCounts() {
        double[] timings = new double[FrameTelemetryRecord.PASS_COUNT];
        int[] counters = new int[FrameTelemetryRecord.DIAGNOSTIC_COUNTER_COUNT];

        FrameTelemetryRecord viaLegacy16 =
                new FrameTelemetryRecord(
                        1L,
                        DebugViewMode.SHADED,
                        16.0,
                        1.0,
                        0,
                        timings,
                        counters,
                        1.0,
                        1.0,
                        800,
                        600,
                        10,
                        20,
                        4096L,
                        true,
                        HardwareSnapshot.UNKNOWN);
        FrameTelemetryRecord viaLegacy19 =
                new FrameTelemetryRecord(
                        1L,
                        DebugViewMode.SHADED,
                        16.0,
                        1.0,
                        0,
                        timings,
                        counters,
                        1.0,
                        1.0,
                        800,
                        600,
                        10,
                        20,
                        4096L,
                        0,
                        0,
                        0L,
                        true,
                        HardwareSnapshot.UNKNOWN);
        FrameTelemetryRecord viaCanonical =
                new FrameTelemetryRecord(
                        1L,
                        DebugViewMode.SHADED,
                        16.0,
                        1.0,
                        0,
                        timings,
                        counters,
                        1.0,
                        1.0,
                        800,
                        600,
                        10,
                        20,
                        4096L,
                        0,
                        0,
                        0L,
                        true,
                        HardwareSnapshot.UNKNOWN,
                        0,
                        0);

        assertEquals(viaCanonical.stagingUploadBytes(), viaLegacy16.stagingUploadBytes());
        assertEquals(viaCanonical.pcieCopyCount(), viaLegacy16.pcieCopyCount());
        assertEquals(viaCanonical.pcieReadbackCopyCount(), viaLegacy16.pcieReadbackCopyCount());
        assertEquals(viaCanonical.pcieReadbackBytes(), viaLegacy16.pcieReadbackBytes());
        assertEquals(viaCanonical.totalPcieBytes(), viaLegacy16.totalPcieBytes());
        assertEquals(0, viaLegacy16.dynamicQuadCount());
        assertEquals(0, viaLegacy16.handQuadCount());
        assertEquals(0, viaLegacy19.dynamicQuadCount());
        assertEquals(0, viaLegacy19.handQuadCount());
        assertTrue(viaLegacy16.totalPcieCopyCount() == 0);
    }
}
