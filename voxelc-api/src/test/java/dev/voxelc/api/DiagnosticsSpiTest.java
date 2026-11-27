package dev.voxelc.api;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
        assertTrue(host.configValues().isEmpty());
        assertTrue(host.configDefaults().isEmpty());
        assertFalse(host.applyConfigPatch(Map.of("viewMode", "SHADED")));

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

        TelemetrySink customSink = new TelemetrySink() {
            @Override
            public boolean isEnabled() {
                return true;
            }

            @Override
            public void recordFrame(FrameTelemetryRecord record) {
                recordedFrame.set(record);
            }

            @Override
            public void recordSpan(String spanName, long durationNanos) {
            }

            @Override
            public void recordCounter(String counterName, long delta) {
            }
        };

        DetailedHudProvider customHud = new DetailedHudProvider() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public List<String> buildDetailedLines() {
                return List.of("[VoxelC|Agent] active");
            }
        };

        GpuDiagnosticsReader customReader = new GpuDiagnosticsReader() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public int readCounter(MemorySegment segment, int counterIndex) {
                return segment.get(ValueLayout.JAVA_INT_UNALIGNED, (long) counterIndex * Integer.BYTES);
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
                return segment.get(ValueLayout.JAVA_LONG_UNALIGNED, (long) queryIndex * Long.BYTES);
            }
        };

        DiagnosticsProvider provider = new DiagnosticsProvider() {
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

        FrameTelemetryRecord sample = new FrameTelemetryRecord(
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
                HardwareSnapshot.UNKNOWN
        );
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
        ClassLoader serviceLoader = new InMemoryServiceClassLoader(
                getClass().getClassLoader(),
                "META-INF/services/" + DiagnosticsProvider.class.getName(),
                ServiceLoadedTestProvider.class.getName()
        );

        assertTrue(DiagnosticsSpi.discoverFromServiceLoader(serviceLoader));
        assertTrue(DiagnosticsSpi.isAgentAttached());
        assertEquals(Optional.of("service-loaded-test-agent"), DiagnosticsSpi.activeProviderId());

        DiagnosticsSpi.reset();
        DiagnosticsSpi.registerProvider(new DiagnosticsProvider() {
            @Override
            public String providerId() {
                return "premain-agent";
            }
        });

        assertFalse(DiagnosticsSpi.discoverFromServiceLoader(serviceLoader));
        assertEquals(Optional.of("premain-agent"), DiagnosticsSpi.activeProviderId());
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
        public Map<String, Object> configValues() {
            return Map.of("viewMode", mode.name());
        }

        @Override
        public Map<String, Object> configDefaults() {
            return Map.of("viewMode", DebugViewMode.OFF.name());
        }

        @Override
        public boolean applyConfigPatch(Map<String, Object> patch) {
            return !patch.isEmpty();
        }
    }

    private static final class InMemoryServiceClassLoader extends ClassLoader {
        private final String resourceName;
        private final byte[] content;

        private InMemoryServiceClassLoader(ClassLoader parent, String resourceName, String content) {
            super(parent);
            this.resourceName = resourceName;
            this.content = content.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            if (resourceName.equals(name)) {
                URL url = URL.of(
                        java.net.URI.create("memory:///" + resourceName),
                        new URLStreamHandler() {
                            @Override
                            protected URLConnection openConnection(URL u) {
                                return new URLConnection(u) {
                                    @Override
                                    public void connect() {
                                    }

                                    @Override
                                    public InputStream getInputStream() {
                                        return new ByteArrayInputStream(content);
                                    }
                                };
                            }
                        }
                );
                return Collections.enumeration(List.of(url));
            }
            return super.getResources(name);
        }
    }
}
