package dev.voxelc.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DiagnosticsSpiTest {

    @BeforeEach
    void setUp() {
        DiagnosticsSpi.reset();
    }

    @AfterEach
    void tearDown() {
        DiagnosticsSpi.reset();
    }

    @Test
    void defaultsToZeroAllocNoOpSingletonsWhenDetached() {
        assertFalse(DiagnosticsSpi.isAgentAttached());
        assertEquals(Optional.empty(), DiagnosticsSpi.activeProviderId());

        TelemetrySink sink = DiagnosticsSpi.telemetrySink();
        assertSame(TelemetrySink.NO_OP, sink);
        assertFalse(sink.isEnabled());
        sink.recordFrame(null);
        sink.recordSpan("meshing", 100L);
        sink.recordCounter("uploads", 1L);

        DetailedHudProvider hud = DiagnosticsSpi.detailedHudProvider();
        assertSame(DetailedHudProvider.NO_OP, hud);
        assertFalse(hud.isAvailable());
        List<String> lines = hud.buildDetailedLines();
        assertTrue(lines.isEmpty());
        assertSame(lines, hud.buildDetailedLines());

        ControlHostBridge host = DiagnosticsSpi.controlHostBridge();
        assertSame(ControlHostBridge.NO_OP, host);
        assertEquals(DebugViewMode.OFF, host.viewMode());
        host.setViewMode(DebugViewMode.SHADED);
        assertEquals(DebugViewMode.OFF, host.viewMode());
        assertFalse(host.isVanillaSuppressionEffective());
        assertFalse(host.rebuildSections());
        assertFalse(host.reloadShaders());
        assertFalse(host.resetDefaults());
        assertEquals(0, host.configRawBits().length);
        assertEquals(0, host.configDefaultBits().length);
        assertFalse(host.applyConfigRawPatch(new int[ConfigKey.COUNT], 1L));

        GpuDiagnosticsReader reader = DiagnosticsSpi.gpuDiagnosticsReader();
        assertSame(GpuDiagnosticsReader.NO_OP, reader);
        assertFalse(reader.isAvailable());
        int[] out = new int[GpuDiagnosticsReader.DIAGNOSTIC_COUNTER_COUNT];
        out[0] = 42;
        assertEquals(0, reader.readCounter(MemorySegment.NULL, 0));
        assertEquals(0, reader.readAllCounters(MemorySegment.NULL, out));
        assertEquals(42, out[0]);
        assertEquals(0L, reader.readTimestamp(MemorySegment.NULL, 0));
    }

    @Test
    void supportsExplicitPremainRegistrationHostAttachAndReset() {
        assertThrows(NullPointerException.class, () -> DiagnosticsSpi.registerProvider(null));

        AtomicReference<ControlHostBridge> attachedHost = new AtomicReference<>();
        AtomicBoolean detached = new AtomicBoolean();
        AtomicReference<FrameTelemetryRecord> recordedFrame = new AtomicReference<>();

        TelemetrySink customSink =
                new TelemetrySink() {
                    @Override
                    public boolean isEnabled() {
                        return true;
                    }

                    @Override
                    public void recordFrame(FrameTelemetryRecord record) {
                        recordedFrame.set(record);
                    }

                    @Override
                    public void recordSpan(String spanName, long durationNanos) {}

                    @Override
                    public void recordCounter(String counterName, long delta) {}
                };

        DetailedHudProvider customHud =
                new DetailedHudProvider() {
                    @Override
                    public boolean isAvailable() {
                        return true;
                    }

                    @Override
                    public List<String> buildDetailedLines() {
                        return List.of("[VoxelC|Agent] active");
                    }
                };

        GpuDiagnosticsReader customReader =
                new GpuDiagnosticsReader() {
                    @Override
                    public boolean isAvailable() {
                        return true;
                    }

                    @Override
                    public int readCounter(MemorySegment segment, int counterIndex) {
                        return segment.get(
                                ValueLayout.JAVA_INT_UNALIGNED,
                                (long) counterIndex * Integer.BYTES);
                    }

                    @Override
                    public int readAllCounters(MemorySegment segment, int[] destination) {
                        int count = Math.min(destination.length, DIAGNOSTIC_COUNTER_COUNT);
                        for (int i = 0; i < count; i++) {
                            destination[i] = readCounter(segment, i);
                        }
                        return count;
                    }

                    @Override
                    public long readTimestamp(MemorySegment segment, int queryIndex) {
                        return segment.get(
                                ValueLayout.JAVA_LONG_UNALIGNED, (long) queryIndex * Long.BYTES);
                    }
                };

        DiagnosticsProvider provider =
                new DiagnosticsProvider() {
                    @Override
                    public String providerId() {
                        return "test-agent";
                    }

                    @Override
                    public TelemetrySink telemetrySink() {
                        return customSink;
                    }

                    @Override
                    public DetailedHudProvider detailedHudProvider() {
                        return customHud;
                    }

                    @Override
                    public GpuDiagnosticsReader gpuDiagnosticsReader() {
                        return customReader;
                    }

                    @Override
                    public void onAttach(ControlHostBridge hostBridge) {
                        attachedHost.set(hostBridge);
                    }

                    @Override
                    public void onDetach() {
                        detached.set(true);
                    }
                };

        ControlHostBridge hostBridge = new StubControlHostBridge(DebugViewMode.SHADED);
        DiagnosticsSpi.registerControlHost(hostBridge);
        DiagnosticsSpi.registerProvider(provider);

        assertTrue(DiagnosticsSpi.isAgentAttached());
        assertEquals(Optional.of("test-agent"), DiagnosticsSpi.activeProviderId());
        assertSame(customSink, DiagnosticsSpi.telemetrySink());
        assertSame(customHud, DiagnosticsSpi.detailedHudProvider());
        assertSame(customReader, DiagnosticsSpi.gpuDiagnosticsReader());
        assertSame(hostBridge, DiagnosticsSpi.controlHostBridge());
        assertSame(hostBridge, attachedHost.get());

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment segment = arena.allocate(GpuDiagnosticsReader.DIAGNOSTIC_BUFFER_BYTES);
            segment.set(ValueLayout.JAVA_INT_UNALIGNED, 0L, 7);
            segment.set(ValueLayout.JAVA_INT_UNALIGNED, 44L, 1234);
            assertEquals(7, DiagnosticsSpi.gpuDiagnosticsReader().readCounter(segment, 0));
            assertEquals(1234, DiagnosticsSpi.gpuDiagnosticsReader().readCounter(segment, 11));
        }

        FrameTelemetryRecord sample =
                new FrameTelemetryRecord(
                        1L,
                        DebugViewMode.SHADED,
                        16.6,
                        1.2,
                        0b11,
                        new double[FrameTelemetryRecord.PASS_COUNT],
                        new int[FrameTelemetryRecord.DIAGNOSTIC_COUNTER_COUNT],
                        2.5,
                        2.7,
                        1920,
                        1080,
                        120,
                        128,
                        4096L,
                        true,
                        HardwareSnapshot.UNKNOWN);
        DiagnosticsSpi.telemetrySink().recordFrame(sample);
        assertSame(sample, recordedFrame.get());

        DiagnosticsSpi.reset();
        assertTrue(detached.get());
        assertFalse(DiagnosticsSpi.isAgentAttached());
        assertSame(TelemetrySink.NO_OP, DiagnosticsSpi.telemetrySink());
        assertSame(DetailedHudProvider.NO_OP, DiagnosticsSpi.detailedHudProvider());
        assertSame(ControlHostBridge.NO_OP, DiagnosticsSpi.controlHostBridge());
        assertSame(GpuDiagnosticsReader.NO_OP, DiagnosticsSpi.gpuDiagnosticsReader());
    }

    @Test
    void discoversProviderViaServiceLoaderWithoutOverridingExplicitRegistration() {
        ClassLoader serviceLoader =
                new InMemoryServiceClassLoader(
                        getClass().getClassLoader(),
                        "META-INF/services/" + DiagnosticsProvider.class.getName(),
                        ServiceLoadedTestProvider.class.getName());

        assertTrue(DiagnosticsSpi.discoverFromServiceLoader(serviceLoader));
        assertTrue(DiagnosticsSpi.isAgentAttached());
        assertEquals(Optional.of("service-loaded-test-agent"), DiagnosticsSpi.activeProviderId());

        DiagnosticsSpi.reset();
        DiagnosticsSpi.registerProvider(
                new DiagnosticsProvider() {
                    @Override
                    public String providerId() {
                        return "premain-agent";
                    }
                });

        assertFalse(DiagnosticsSpi.discoverFromServiceLoader(serviceLoader));
        assertEquals(Optional.of("premain-agent"), DiagnosticsSpi.activeProviderId());
    }

    @Test
    void bridgesAllFiveForeignProxiesAcrossIsolatedChildFirstUrlClassLoader() throws Exception {
        URL apiCodeLocation =
                DiagnosticsSpi.class.getProtectionDomain().getCodeSource().getLocation();
        try (ChildFirstApiClassLoader childCl =
                new ChildFirstApiClassLoader(
                        new URL[] {apiCodeLocation}, getClass().getClassLoader())) {

            Class<?> fSpi = Class.forName(DiagnosticsSpi.class.getName(), true, childCl);
            Class<?> fProviderIface =
                    Class.forName(DiagnosticsProvider.class.getName(), true, childCl);
            Class<?> fSinkIface = Class.forName(TelemetrySink.class.getName(), true, childCl);
            Class<?> fHudIface = Class.forName(DetailedHudProvider.class.getName(), true, childCl);
            Class<?> fReaderIface =
                    Class.forName(GpuDiagnosticsReader.class.getName(), true, childCl);
            Class<?> fHostIface = Class.forName(ControlHostBridge.class.getName(), true, childCl);
            Class<?> fShaderSinkIface =
                    Class.forName(ShaderInspectionSink.class.getName(), true, childCl);
            Class<?> fModeEnum = Class.forName(DebugViewMode.class.getName(), true, childCl);

            assertNotEquals(
                    DiagnosticsSpi.class,
                    fSpi,
                    "Child loader must define an isolated DiagnosticsSpi class");

            AtomicReference<Object> capturedForeignFrame = new AtomicReference<>();
            List<String> capturedSpans = new ArrayList<>();
            AtomicInteger capturedCounterDelta = new AtomicInteger();
            AtomicBoolean providerAttached = new AtomicBoolean();
            AtomicBoolean providerDetached = new AtomicBoolean();
            AtomicReference<Object> currentForeignMode =
                    new AtomicReference<>(
                            Enum.valueOf(
                                    fModeEnum.asSubclass(Enum.class), DebugViewMode.SHADED.name()));
            List<Object> publishedReports = new ArrayList<>();
            AtomicBoolean reportsCleared = new AtomicBoolean();
            AtomicReference<Object> publishedCompileConfig = new AtomicReference<>();

            Object fSink =
                    Proxy.newProxyInstance(
                            childCl,
                            new Class<?>[] {fSinkIface},
                            (_, m, args) ->
                                    switch (m.getName()) {
                                        case "isEnabled" -> true;
                                        case "recordFrame" -> {
                                            capturedForeignFrame.set(args[0]);
                                            yield null;
                                        }
                                        case "recordSpan" -> {
                                            capturedSpans.add(args[0] + ":" + args[1]);
                                            yield null;
                                        }
                                        case "recordCounter" -> {
                                            capturedCounterDelta.addAndGet((int) ((long) args[1]));
                                            yield null;
                                        }
                                        default -> null;
                                    });

            Object fHud =
                    Proxy.newProxyInstance(
                            childCl,
                            new Class<?>[] {fHudIface},
                            (_, m, _) ->
                                    switch (m.getName()) {
                                        case "isAvailable" -> true;
                                        case "buildDetailedLines" -> List.of("[VoxelC|Foreign] ok");
                                        default -> null;
                                    });

            Object fReader =
                    Proxy.newProxyInstance(
                            childCl,
                            new Class<?>[] {fReaderIface},
                            (_, m, args) ->
                                    switch (m.getName()) {
                                        case "isAvailable" -> true;
                                        case "readCounter" ->
                                                ((MemorySegment) args[0])
                                                        .get(
                                                                ValueLayout.JAVA_INT_UNALIGNED,
                                                                (long) ((int) args[1])
                                                                        * Integer.BYTES);
                                        case "readAllCounters" -> {
                                            MemorySegment seg = (MemorySegment) args[0];
                                            int[] dst = (int[]) args[1];
                                            int n =
                                                    Math.min(
                                                            dst.length,
                                                            GpuDiagnosticsReader
                                                                    .DIAGNOSTIC_COUNTER_COUNT);
                                            for (int i = 0; i < n; i++) {
                                                dst[i] =
                                                        seg.get(
                                                                ValueLayout.JAVA_INT_UNALIGNED,
                                                                (long) i * Integer.BYTES);
                                            }
                                            yield n;
                                        }
                                        case "readTimestamp" ->
                                                ((MemorySegment) args[0])
                                                        .get(
                                                                ValueLayout.JAVA_LONG_UNALIGNED,
                                                                (long) ((int) args[1])
                                                                        * Long.BYTES);
                                        default -> null;
                                    });

            Object fShaderSink =
                    Proxy.newProxyInstance(
                            childCl,
                            new Class<?>[] {fShaderSinkIface},
                            (_, m, args) ->
                                    switch (m.getName()) {
                                        case "publishReport" -> {
                                            publishedReports.add(args[0]);
                                            yield null;
                                        }
                                        case "clearReports" -> {
                                            reportsCleared.set(true);
                                            yield null;
                                        }
                                        case "publishCompileConfig" -> {
                                            publishedCompileConfig.set(args[0]);
                                            yield null;
                                        }
                                        default -> null;
                                    });

            Object fHost =
                    Proxy.newProxyInstance(
                            childCl,
                            new Class<?>[] {fHostIface},
                            (_, m, args) ->
                                    switch (m.getName()) {
                                        case "viewMode" -> currentForeignMode.get();
                                        case "setViewMode" -> {
                                            currentForeignMode.set(args[0]);
                                            yield null;
                                        }
                                        case "isVanillaSuppressionEffective" -> true;
                                        case "rebuildSections", "reloadShaders", "resetDefaults" ->
                                                true;
                                        case "configRawBits" -> {
                                            int[] bits = new int[ConfigKey.COUNT];
                                            bits[ConfigKey.VIEW_MODE.ordinal()] =
                                                    ((Enum<?>) currentForeignMode.get()).ordinal();
                                            yield bits;
                                        }
                                        case "configDefaultBits" -> {
                                            int[] bits = new int[ConfigKey.COUNT];
                                            bits[ConfigKey.VIEW_MODE.ordinal()] =
                                                    DebugViewMode.OFF.ordinal();
                                            yield bits;
                                        }
                                        case "configClampedMask" -> 0L;
                                        case "applyConfigRawPatch" -> {
                                            int[] patchBits = (int[]) args[0];
                                            long mask = (long) args[1];
                                            if ((mask & ConfigKey.VIEW_MODE.bit()) != 0L) {
                                                int ord = patchBits[ConfigKey.VIEW_MODE.ordinal()];
                                                Object[] foreignModes =
                                                        currentForeignMode
                                                                .get()
                                                                .getClass()
                                                                .getEnumConstants();
                                                currentForeignMode.set(foreignModes[ord]);
                                            }
                                            yield true;
                                        }
                                        case "inspectCrosshair" -> "{\"hit\":true}";
                                        default -> null;
                                    });

            Object fProvider =
                    Proxy.newProxyInstance(
                            childCl,
                            new Class<?>[] {fProviderIface},
                            (_, m, args) ->
                                    switch (m.getName()) {
                                        case "providerId" -> "isolated-child-agent";
                                        case "telemetrySink" -> fSink;
                                        case "detailedHudProvider" -> fHud;
                                        case "gpuDiagnosticsReader" -> fReader;
                                        case "shaderInspectionSink" -> fShaderSink;
                                        case "shaderIsaInspectionEnabled" -> true;
                                        case "onAttach" -> {
                                            providerAttached.set(args[0] != null);
                                            yield null;
                                        }
                                        case "onDetach" -> {
                                            providerDetached.set(true);
                                            yield null;
                                        }
                                        default -> null;
                                    });

            // Register provider & control host from the foreign ClassLoader into JVM-wide shared
            // state.
            Method regHost = fSpi.getMethod("registerControlHost", fHostIface);
            Method regProv = fSpi.getMethod("registerProvider", fProviderIface);
            regHost.invoke(null, fHost);
            regProv.invoke(null, fProvider);

            assertTrue(DiagnosticsSpi.isAgentAttached());
            assertEquals(Optional.of("isolated-child-agent"), DiagnosticsSpi.activeProviderId());
            assertTrue(providerAttached.get());

            // 1. ForeignTelemetrySink (with 20-pass, 21-component FrameTelemetryRecord +
            // 18-component HardwareSnapshot)
            TelemetrySink sink = DiagnosticsSpi.telemetrySink();
            assertTrue(sink instanceof ForeignTelemetrySink);
            assertTrue(sink.isEnabled());
            double[] timings = new double[FrameTelemetryRecord.PASS_COUNT];
            timings[17] = 0.42;
            timings[18] = 0.19;
            timings[19] = 0.07;
            int[] counters = new int[FrameTelemetryRecord.DIAGNOSTIC_COUNTER_COUNT];
            counters[4] = 9876;
            HardwareSnapshot hwWithMinmax =
                    new HardwareSnapshot(
                            "NVIDIA GeForce RTX 4090",
                            0x10DE,
                            "IMR_DISCRETE",
                            "1.3.280",
                            128,
                            32,
                            49152,
                            24L << 30,
                            true,
                            true,
                            true,
                            true,
                            true,
                            true,
                            16,
                            8,
                            256,
                            16,
                            8);
            FrameTelemetryRecord rec =
                    new FrameTelemetryRecord(
                            42L,
                            DebugViewMode.SHADED,
                            8.33,
                            1.1,
                            (1 << 17) | (1 << 18) | (1 << 19),
                            timings,
                            counters,
                            2.2,
                            2.5,
                            1920,
                            1080,
                            64,
                            128,
                            8192L,
                            3,
                            1,
                            80L,
                            true,
                            hwWithMinmax,
                            123,
                            45);
            sink.recordFrame(rec);
            sink.recordSpan("sky", 1234L);
            sink.recordCounter("uploads", 5L);

            Object foreignRec = capturedForeignFrame.get();
            assertNotNull(foreignRec);
            assertSame(childCl, foreignRec.getClass().getClassLoader());
            assertEquals(42L, foreignRec.getClass().getMethod("frameIndex").invoke(foreignRec));
            assertEquals(3, foreignRec.getClass().getMethod("pcieCopyCount").invoke(foreignRec));
            assertEquals(
                    123, foreignRec.getClass().getMethod("dynamicQuadCount").invoke(foreignRec));
            assertEquals(45, foreignRec.getClass().getMethod("handQuadCount").invoke(foreignRec));
            Object foreignHw =
                    foreignRec.getClass().getMethod("hardwareSnapshot").invoke(foreignRec);
            assertEquals(
                    true, foreignHw.getClass().getMethod("samplerFilterMinmax").invoke(foreignHw));
            assertEquals(true, foreignHw.getClass().getMethod("hasPackedDp4a").invoke(foreignHw));
            double[] foreignTimings =
                    (double[]) foreignRec.getClass().getMethod("passTimingsMs").invoke(foreignRec);
            assertEquals(FrameTelemetryRecord.PASS_COUNT, foreignTimings.length);
            assertEquals(0.42, foreignTimings[17], 1e-9);
            assertEquals(0.19, foreignTimings[18], 1e-9);
            assertEquals(0.07, foreignTimings[19], 1e-9);
            assertEquals(List.of("sky:1234"), capturedSpans);
            assertEquals(5, capturedCounterDelta.get());

            // 2. ForeignDetailedHudProvider
            DetailedHudProvider hud = DiagnosticsSpi.detailedHudProvider();
            assertTrue(hud instanceof ForeignDetailedHudProvider);
            assertTrue(hud.isAvailable());
            assertEquals(List.of("[VoxelC|Foreign] ok"), hud.buildDetailedLines());

            // 3. ForeignGpuReader
            GpuDiagnosticsReader reader = DiagnosticsSpi.gpuDiagnosticsReader();
            assertTrue(reader instanceof ForeignGpuReader);
            assertTrue(reader.isAvailable());
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment seg = arena.allocate(GpuDiagnosticsReader.DIAGNOSTIC_BUFFER_BYTES);
                seg.set(ValueLayout.JAVA_INT_UNALIGNED, 0L, 55);
                seg.set(ValueLayout.JAVA_INT_UNALIGNED, 4L, 77);
                assertEquals(55, reader.readCounter(seg, 0));
                int[] all = new int[GpuDiagnosticsReader.DIAGNOSTIC_COUNTER_COUNT];
                assertEquals(
                        GpuDiagnosticsReader.DIAGNOSTIC_COUNTER_COUNT,
                        reader.readAllCounters(seg, all));
                assertEquals(77, all[1]);
                seg.set(ValueLayout.JAVA_LONG_UNALIGNED, 0L, 0x1234_5678_9ABCL);
                assertEquals(0x1234_5678_9ABCL, reader.readTimestamp(seg, 0));
            }

            // 4. ForeignControlHostBridge
            ControlHostBridge host = DiagnosticsSpi.controlHostBridge();
            assertTrue(host instanceof ForeignControlHostBridge);
            assertEquals(DebugViewMode.SHADED, host.viewMode());
            host.setViewMode(DebugViewMode.WIREFRAME);
            assertEquals(DebugViewMode.WIREFRAME, host.viewMode());
            assertTrue(host.isVanillaSuppressionEffective());
            assertTrue(host.rebuildSections());
            assertTrue(host.reloadShaders());
            assertTrue(host.resetDefaults());
            assertEquals(
                    DebugViewMode.WIREFRAME.ordinal(),
                    host.configRawBits()[ConfigKey.VIEW_MODE.ordinal()]);
            assertEquals(
                    DebugViewMode.OFF.ordinal(),
                    host.configDefaultBits()[ConfigKey.VIEW_MODE.ordinal()]);
            int[] rawPatch = new int[ConfigKey.COUNT];
            rawPatch[ConfigKey.VIEW_MODE.ordinal()] = DebugViewMode.WHITE_AO.ordinal();
            assertTrue(host.applyConfigRawPatch(rawPatch, ConfigKey.VIEW_MODE.bit()));
            assertEquals(DebugViewMode.WHITE_AO, host.viewMode());
            assertEquals("{\"hit\":true}", host.inspectCrosshair());

            // 5. ForeignShaderInspectionSink
            ShaderInspectionSink shaderSink = DiagnosticsSpi.shaderInspectionSink();
            assertTrue(shaderSink instanceof ForeignShaderInspectionSink);
            PipelineExecutableReport report =
                    new PipelineExecutableReport(
                            "ENV_SKY_CLOUDS",
                            "skyAndCloudsMain",
                            "COMPUTE",
                            32,
                            List.of(
                                    new ExecutableStatistic(
                                            "VGPRs", "Register count", "UINT64", "52")),
                            List.of(
                                    new InternalRepresentation(
                                            "SASS",
                                            "Disassembly",
                                            true,
                                            "MOV R0, R1",
                                            new byte[] {1, 2})));
            shaderSink.publishReport(report);
            assertEquals(1, publishedReports.size());
            Object foreignReport = publishedReports.getFirst();
            assertSame(childCl, foreignReport.getClass().getClassLoader());
            assertEquals(
                    "ENV_SKY_CLOUDS",
                    foreignReport.getClass().getMethod("passName").invoke(foreignReport));
            shaderSink.clearReports();
            assertTrue(reportsCleared.get());

            PipelineCompileConfig cfg =
                    new PipelineCompileConfig(
                            "IMR_SSBO_MINMAX",
                            Map.of("RASTER_BATCH_SIZE", "12", "TRANSLUCENT_BATCH_SIZE", "4"),
                            Map.of("kHeavyTileChunkQuads", "256"));
            shaderSink.publishCompileConfig(cfg);
            Object foreignCfg = publishedCompileConfig.get();
            assertNotNull(foreignCfg);
            assertSame(childCl, foreignCfg.getClass().getClassLoader());
            assertEquals(
                    "IMR_SSBO_MINMAX",
                    foreignCfg.getClass().getMethod("backendProfile").invoke(foreignCfg));
            assertEquals(
                    Map.of("RASTER_BATCH_SIZE", "12", "TRANSLUCENT_BATCH_SIZE", "4"),
                    foreignCfg.getClass().getMethod("compileMacros").invoke(foreignCfg));
            assertEquals(
                    Map.of("kHeavyTileChunkQuads", "256"),
                    foreignCfg.getClass().getMethod("specConstants").invoke(foreignCfg));

            // Detach crosses back cleanly
            DiagnosticsSpi.reset();
            assertTrue(providerDetached.get());
        }
    }

    @Test
    void foreignShaderInspectionSinkHandlesMissingPublishCompileConfigGracefully() {
        Object legacySink = new LegacyForeignShaderSink();
        ShaderInspectionSink adapted = new ForeignShaderInspectionSink(legacySink);
        adapted.publishCompileConfig(
                new PipelineCompileConfig("BASELINE_SSBO", Map.of("A", "1"), Map.of()));
        adapted.clearReports();
        assertTrue(((LegacyForeignShaderSink) legacySink).cleared);
    }

    @Test
    void foreignAdapterCacheReplacesOnProviderSwapAndClearsOnReset() throws Exception {
        URL apiCodeLocation =
                DiagnosticsSpi.class.getProtectionDomain().getCodeSource().getLocation();
        try (ChildFirstApiClassLoader childCl =
                new ChildFirstApiClassLoader(
                        new URL[] {apiCodeLocation}, getClass().getClassLoader())) {

            Class<?> fSpi = Class.forName(DiagnosticsSpi.class.getName(), true, childCl);
            Class<?> fProviderIface =
                    Class.forName(DiagnosticsProvider.class.getName(), true, childCl);
            Class<?> fSinkIface = Class.forName(TelemetrySink.class.getName(), true, childCl);
            Class<?> fHudIface = Class.forName(DetailedHudProvider.class.getName(), true, childCl);
            Class<?> fReaderIface =
                    Class.forName(GpuDiagnosticsReader.class.getName(), true, childCl);
            Class<?> fHostIface = Class.forName(ControlHostBridge.class.getName(), true, childCl);
            Class<?> fShaderSinkIface =
                    Class.forName(ShaderInspectionSink.class.getName(), true, childCl);
            Class<?> fModeEnum = Class.forName(DebugViewMode.class.getName(), true, childCl);

            Object fSink1 =
                    Proxy.newProxyInstance(
                            childCl,
                            new Class<?>[] {fSinkIface},
                            (_, m, _) -> "isEnabled".equals(m.getName()) ? true : null);
            Object fSink2 =
                    Proxy.newProxyInstance(
                            childCl,
                            new Class<?>[] {fSinkIface},
                            (_, m, _) -> "isEnabled".equals(m.getName()) ? true : null);
            Object fHud1 =
                    Proxy.newProxyInstance(
                            childCl,
                            new Class<?>[] {fHudIface},
                            (_, m, _) ->
                                    switch (m.getName()) {
                                        case "isAvailable" -> true;
                                        case "buildDetailedLines" -> List.of("hud-1");
                                        default -> null;
                                    });
            Object fHud2 =
                    Proxy.newProxyInstance(
                            childCl,
                            new Class<?>[] {fHudIface},
                            (_, m, _) ->
                                    switch (m.getName()) {
                                        case "isAvailable" -> true;
                                        case "buildDetailedLines" -> List.of("hud-2");
                                        default -> null;
                                    });
            Object fReader1 =
                    Proxy.newProxyInstance(
                            childCl,
                            new Class<?>[] {fReaderIface},
                            (_, m, _) -> "isAvailable".equals(m.getName()) ? true : 0);
            Object fReader2 =
                    Proxy.newProxyInstance(
                            childCl,
                            new Class<?>[] {fReaderIface},
                            (_, m, _) -> "isAvailable".equals(m.getName()) ? true : 0);
            Object fShader1 =
                    Proxy.newProxyInstance(
                            childCl, new Class<?>[] {fShaderSinkIface}, (_, _, _) -> null);
            Object fShader2 =
                    Proxy.newProxyInstance(
                            childCl, new Class<?>[] {fShaderSinkIface}, (_, _, _) -> null);
            Object fHost1 =
                    Proxy.newProxyInstance(
                            childCl,
                            new Class<?>[] {fHostIface},
                            (_, m, _) ->
                                    "viewMode".equals(m.getName())
                                            ? Enum.valueOf(
                                                    fModeEnum.asSubclass(Enum.class),
                                                    DebugViewMode.SHADED.name())
                                            : null);
            Object fHost2 =
                    Proxy.newProxyInstance(
                            childCl,
                            new Class<?>[] {fHostIface},
                            (_, m, _) ->
                                    "viewMode".equals(m.getName())
                                            ? Enum.valueOf(
                                                    fModeEnum.asSubclass(Enum.class),
                                                    DebugViewMode.WIREFRAME.name())
                                            : null);

            Object fProvider1 =
                    Proxy.newProxyInstance(
                            childCl,
                            new Class<?>[] {fProviderIface},
                            (_, m, _) ->
                                    switch (m.getName()) {
                                        case "providerId" -> "provider-1";
                                        case "telemetrySink" -> fSink1;
                                        case "detailedHudProvider" -> fHud1;
                                        case "gpuDiagnosticsReader" -> fReader1;
                                        case "shaderInspectionSink" -> fShader1;
                                        case "shaderIsaInspectionEnabled" -> true;
                                        default -> null;
                                    });
            Object fProvider2 =
                    Proxy.newProxyInstance(
                            childCl,
                            new Class<?>[] {fProviderIface},
                            (_, m, _) ->
                                    switch (m.getName()) {
                                        case "providerId" -> "provider-2";
                                        case "telemetrySink" -> fSink2;
                                        case "detailedHudProvider" -> fHud2;
                                        case "gpuDiagnosticsReader" -> fReader2;
                                        case "shaderInspectionSink" -> fShader2;
                                        case "shaderIsaInspectionEnabled" -> true;
                                        default -> null;
                                    });

            Method regHost = fSpi.getMethod("registerControlHost", fHostIface);
            Method regProv = fSpi.getMethod("registerProvider", fProviderIface);

            regHost.invoke(null, fHost1);
            regProv.invoke(null, fProvider1);

            TelemetrySink sink1 = DiagnosticsSpi.telemetrySink();
            DetailedHudProvider hud1 = DiagnosticsSpi.detailedHudProvider();
            GpuDiagnosticsReader reader1 = DiagnosticsSpi.gpuDiagnosticsReader();
            ControlHostBridge host1 = DiagnosticsSpi.controlHostBridge();
            ShaderInspectionSink shader1 = DiagnosticsSpi.shaderInspectionSink();

            assertSame(sink1, DiagnosticsSpi.telemetrySink());
            assertSame(hud1, DiagnosticsSpi.detailedHudProvider());
            assertSame(reader1, DiagnosticsSpi.gpuDiagnosticsReader());
            assertSame(host1, DiagnosticsSpi.controlHostBridge());
            assertSame(shader1, DiagnosticsSpi.shaderInspectionSink());
            assertEquals(List.of("hud-1"), hud1.buildDetailedLines());
            assertEquals(DebugViewMode.SHADED, host1.viewMode());

            // Replacing foreign adapters must immediately return fresh proxies bound to the new
            // sources
            regHost.invoke(null, fHost2);
            regProv.invoke(null, fProvider2);

            TelemetrySink sink2 = DiagnosticsSpi.telemetrySink();
            DetailedHudProvider hud2 = DiagnosticsSpi.detailedHudProvider();
            GpuDiagnosticsReader reader2 = DiagnosticsSpi.gpuDiagnosticsReader();
            ControlHostBridge host2 = DiagnosticsSpi.controlHostBridge();
            ShaderInspectionSink shader2 = DiagnosticsSpi.shaderInspectionSink();

            assertNotSame(sink1, sink2);
            assertNotSame(hud1, hud2);
            assertNotSame(reader1, reader2);
            assertNotSame(host1, host2);
            assertNotSame(shader1, shader2);
            assertEquals(List.of("hud-2"), hud2.buildDetailedLines());
            assertEquals(DebugViewMode.WIREFRAME, host2.viewMode());

            // Reset must clear cached proxies so re-registering fProvider2/fHost2 creates new
            // proxies
            DiagnosticsSpi.reset();
            assertSame(TelemetrySink.NO_OP, DiagnosticsSpi.telemetrySink());
            assertSame(DetailedHudProvider.NO_OP, DiagnosticsSpi.detailedHudProvider());
            assertSame(GpuDiagnosticsReader.NO_OP, DiagnosticsSpi.gpuDiagnosticsReader());
            assertSame(ControlHostBridge.NO_OP, DiagnosticsSpi.controlHostBridge());
            assertSame(ShaderInspectionSink.NO_OP, DiagnosticsSpi.shaderInspectionSink());

            regHost.invoke(null, fHost2);
            regProv.invoke(null, fProvider2);

            assertNotSame(sink2, DiagnosticsSpi.telemetrySink());
            assertNotSame(hud2, DiagnosticsSpi.detailedHudProvider());
            assertNotSame(reader2, DiagnosticsSpi.gpuDiagnosticsReader());
            assertNotSame(host2, DiagnosticsSpi.controlHostBridge());
            assertNotSame(shader2, DiagnosticsSpi.shaderInspectionSink());
        }
    }

    public static final class LegacyForeignShaderSink {
        boolean cleared;

        public void publishReport(PipelineExecutableReport report) {}

        public void clearReports() {
            cleared = true;
        }
    }

    private static final class ChildFirstApiClassLoader extends URLClassLoader {
        ChildFirstApiClassLoader(URL[] urls, ClassLoader parent) {
            super(urls, parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null && name.startsWith("dev.voxelc.api.")) {
                    try {
                        loaded = findClass(name);
                    } catch (ClassNotFoundException _) {
                        // Fallback to parent
                    }
                }
                if (loaded == null) {
                    loaded = super.loadClass(name, false);
                }
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }
        }
    }

    public static final class ServiceLoadedTestProvider implements DiagnosticsProvider {
        @Override
        public String providerId() {
            return "service-loaded-test-agent";
        }
    }

    private static final class StubControlHostBridge implements ControlHostBridge {
        private DebugViewMode mode;

        private StubControlHostBridge(DebugViewMode initial) {
            this.mode = initial;
        }

        @Override
        public DebugViewMode viewMode() {
            return mode;
        }

        @Override
        public void setViewMode(DebugViewMode mode) {
            this.mode = mode;
        }

        @Override
        public boolean isVanillaSuppressionEffective() {
            return mode.autoSuppressesVanilla();
        }

        @Override
        public boolean rebuildSections() {
            return true;
        }

        @Override
        public boolean reloadShaders() {
            return true;
        }

        @Override
        public boolean resetDefaults() {
            mode = DebugViewMode.OFF;
            return true;
        }

        @Override
        public int[] configRawBits() {
            int[] bits = ConfigTable.defaults().snapshotRawBits();
            bits[ConfigKey.VIEW_MODE.ordinal()] = mode.ordinal();
            return bits;
        }

        @Override
        public int[] configDefaultBits() {
            return ConfigTable.defaults().snapshotRawBits();
        }

        @Override
        public boolean applyConfigRawPatch(int[] rawBits, long presentMask) {
            return presentMask != 0L;
        }
    }

    private static final class InMemoryServiceClassLoader extends ClassLoader {
        private final String resourceName;
        private final byte[] content;

        private InMemoryServiceClassLoader(
                ClassLoader parent, String resourceName, String content) {
            super(parent);
            this.resourceName = resourceName;
            this.content = content.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            if (resourceName.equals(name)) {
                URL url =
                        URL.of(
                                URI.create("memory:///" + resourceName),
                                new URLStreamHandler() {
                                    @Override
                                    protected URLConnection openConnection(URL u) {
                                        return new URLConnection(u) {
                                            @Override
                                            public void connect() {}

                                            @Override
                                            public InputStream getInputStream() {
                                                return new ByteArrayInputStream(content);
                                            }
                                        };
                                    }
                                });
                return Collections.enumeration(List.of(url));
            }
            return super.getResources(name);
        }
    }
}
