package dev.voxelc.adapter.render;

import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.hud.CompactF3HudFormatter;
import dev.voxelc.adapter.port.VulkanBackendPort;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.DetailedHudProvider;
import dev.voxelc.api.DiagnosticsProvider;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.GpuDiagnosticsReader;
import dev.voxelc.api.TelemetrySink;
import dev.voxelc.core.config.TerrainConfig;
import dev.voxelc.core.layout.GpuDiagnosticCountersLayout;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;
import dev.voxelc.core.telemetry.CounterReadbackLedger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end tests verifying GPU counter readback ({@link CounterReadbackLedger}),
 * {@link VoxelCGpuTelemetry} integration into {@link FrameTelemetryRecord} and
 * {@link CompactF3HudFormatter}, and {@code F7} detached-agent handling.
 */
final class Phase3TelemetryAndCountersTest {

    private static final VoxelCControlController.ClientRuntimeHooks NOOP_HOOKS =
            new VoxelCControlController.ClientRuntimeHooks() {
                @Override
                public boolean rebuildSections() {
                    return true;
                }

                @Override
                public boolean reloadShadersImmediate() {
                    return true;
                }

                @Override
                public boolean queueShaderReloadNextFrame() {
                    return true;
                }
            };

    @AfterEach
    void tearDown() {
        DiagnosticsSpi.reset();
    }

    @Test
    void counterReadbackLedgerPopulatesAll20CountersForFrameTelemetryRecord() {
        CounterReadbackLedger ledger = new CounterReadbackLedger();
        ledger.recordFrameSubmission(0L, DebugViewMode.SHADED, true);
        ledger.recordFrameSubmission(1L, DebugViewMode.SHADED, true);
        ledger.recordFrameSubmission(2L, DebugViewMode.SHADED, true);

        ByteBuffer raw = ByteBuffer.allocate(GpuDiagnosticCountersLayout.BYTE_SIZE)
                .order(ByteOrder.LITTLE_ENDIAN);
        raw.putInt(GpuDiagnosticCountersLayout.IDX_VISIBLE_SECTIONS * 4, 16);
        raw.putInt(GpuDiagnosticCountersLayout.IDX_RASTERIZED_QUADS * 4, 420);
        raw.putInt(GpuDiagnosticCountersLayout.IDX_MICRO_RASTERIZED_QUADS * 4, 88);
        raw.putInt(GpuDiagnosticCountersLayout.IDX_ACTIVE_TILES * 4, 64);

        CounterReadbackLedger.ReadbackResult rb = ledger.readback(
                3L, _ -> raw.duplicate().order(ByteOrder.LITTLE_ENDIAN).position(0));
        assertTrue(rb.activeFrame());
        assertTrue(rb.rasterCountersAvailable());

        int[] out = new int[FrameTelemetryRecord.DIAGNOSTIC_COUNTER_COUNT];
        VoxelCGpuTelemetry.fillDiagnosticCounters(rb, out);
        assertEquals(16, out[GpuDiagnosticCountersLayout.IDX_VISIBLE_SECTIONS]);
        assertEquals(420, out[GpuDiagnosticCountersLayout.IDX_RASTERIZED_QUADS]);
        assertEquals(88, out[GpuDiagnosticCountersLayout.IDX_MICRO_RASTERIZED_QUADS]);
        assertEquals(64, out[GpuDiagnosticCountersLayout.IDX_ACTIVE_TILES]);
    }

    @Test
    void liveRendererPublishesTelemetryRecordAndFormatsCompactF3HudEndToEnd() {
        List<FrameTelemetryRecord> records = new ArrayList<>();
        DiagnosticsSpi.registerProvider(new DiagnosticsProvider() {
            @Override
            public String providerId() {
                return "e2e-test-agent";
            }

            @Override
            public TelemetrySink telemetrySink() {
                return new TelemetrySink() {
                    @Override
                    public boolean isEnabled() {
                        return true;
                    }

                    @Override
                    public void recordFrame(FrameTelemetryRecord record) {
                        records.add(record);
                    }

                    @Override
                    public void recordSpan(String spanName, long durationNanos) {
                    }

                    @Override
                    public void recordCounter(String counterName, long delta) {
                    }
                };
            }

            @Override
            public DetailedHudProvider detailedHudProvider() {
                return DetailedHudProvider.NO_OP;
            }

            @Override
            public GpuDiagnosticsReader gpuDiagnosticsReader() {
                return GpuDiagnosticsReader.NO_OP;
            }
        });

        TerrainConfig config = new TerrainConfig();
        config.setViewMode(DebugViewMode.SHADED);
        VoxelCControlController controller = new VoxelCControlController(config, NOOP_HOOKS);
        try (VoxelCLiveRenderer renderer = new VoxelCLiveRenderer(
                controller,
                fakeActivePort(),
                new TerrainCoordinator(),
                RefuxSlangBackend::new,
                System::nanoTime)) {
            renderer.onLevelRenderFrame(1280, 720);
            assertEquals(1, records.size());
            FrameTelemetryRecord rec = records.getFirst();
            assertEquals(1280, rec.viewportWidth());
            assertEquals(720, rec.viewportHeight());
            assertEquals(FrameTelemetryRecord.PASS_COUNT, rec.passTimingsMs().length);
            assertEquals(FrameTelemetryRecord.DIAGNOSTIC_COUNTER_COUNT, rec.diagnosticCounters().length);

            List<String> hudLines = CompactF3HudFormatter.buildHudLines(
                    renderer.buildCompactHudSnapshot(), false);
            assertEquals(4, hudLines.size());
        }
    }

    @Test
    void toggleDetailedF3WorksCleanlyEvenWhenAgentIsDetached() {
        TerrainConfig config = new TerrainConfig();
        VoxelCControlController controller = new VoxelCControlController(config, NOOP_HOOKS);
        assertFalse(DiagnosticsSpi.isAgentAttached());
        assertTrue(controller.toggleDetailedF3());
        assertTrue(config.detailedF3Mode());
        assertFalse(controller.toggleDetailedF3());
    }

    private static VulkanBackendPort fakeActivePort() {
        return new VulkanBackendPort() {
            @Override
            public boolean isVulkanBackendActive() {
                return true;
            }

            @Override
            public long physicalDeviceHandle() {
                return 0x101L;
            }

            @Override
            public long deviceHandle() {
                return 0x100L;
            }

            @Override
            public long currentCommandBufferHandle() {
                return 0x200L;
            }

            @Override
            public Set<String> enabledFeatures() {
                return Set.of("INT64_ATOMICS");
            }

            @Override
            public boolean isBufferInt64AtomicsEnabled() {
                return true;
            }

            @Override
            public boolean isSharedInt64AtomicsEnabled() {
                return false;
            }

            @Override
            public boolean isBindlessTexturesEnabled() {
                return false;
            }

            @Override
            public boolean isSubgroupSizeControlEnabled() {
                return false;
            }
        };
    }

    @Test
    void perfLogWriterWritesToLogsAndRotatesPreviousSessionToGzip(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir)
            throws Exception {
        java.nio.file.Path perfPath = tempDir.resolve("logs").resolve("voxelc-perf.log");
        try (VoxelCPerfLogWriter w1 = VoxelCPerfLogWriter.forGameDirectory(tempDir)) {
            w1.appendLine("frame=1 gpuSpanMs=1.250 visibleSections=285");
        }
        assertTrue(java.nio.file.Files.isRegularFile(perfPath));
        assertTrue(java.nio.file.Files.readString(perfPath).contains("frame=1 gpuSpanMs=1.250"));

        try (VoxelCPerfLogWriter w2 = VoxelCPerfLogWriter.forGameDirectory(tempDir)) {
            w2.appendLine("frame=2 gpuSpanMs=0.590 visibleSections=320");
        }
        assertTrue(java.nio.file.Files.readString(perfPath).contains("frame=2 gpuSpanMs=0.590"));
        try (var stream = java.nio.file.Files.list(tempDir.resolve("logs"))) {
            long gzCount = stream.filter(p -> p.getFileName().toString().endsWith(".log.gz")).count();
            assertEquals(1L, gzCount, "Previous session voxelc-perf.log must rotate to .log.gz");
        }
    }
}
