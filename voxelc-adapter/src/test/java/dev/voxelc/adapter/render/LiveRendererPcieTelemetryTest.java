package dev.voxelc.adapter.render;

import dev.voxelc.adapter.control.VoxelCControlController;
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
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression coverage for FR-5's {@code VoxelCLiveRenderer.publishTelemetry} fix: the record
 * must carry real per-frame PCIe staging bytes / copy counts instead of the hard-coded
 * {@code 0L}, and {@code activeSectionSlotBound} must be the dispatched slot bound rather than
 * a duplicate of {@code residentSections}.
 */
final class LiveRendererPcieTelemetryTest {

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
    void builtRecordForwardsPcieCountersVerbatimAndNeverStagesZero() {
        TerrainConfig config = new TerrainConfig();
        config.setViewMode(DebugViewMode.SHADED);
        VoxelCControlController controller = new VoxelCControlController(config, NOOP_HOOKS);

        try (VoxelCLiveRenderer renderer = new VoxelCLiveRenderer(
                controller,
                fakeActivePort(),
                new TerrainCoordinator(),
                RefuxSlangBackend::new,
                System::nanoTime)) {
            FrameTelemetryRecord rec = renderer.buildTelemetryRecord(
                    DebugViewMode.SHADED, 16.5, 1.25, 1280, 720,
                    300, 28_672L, 7, 1, 80L);

            // PCIe counters must be forwarded verbatim — the old code hard-coded stagingUploadBytes = 0L.
            assertEquals(28_672L, rec.stagingUploadBytes(),
                    "stagingUploadBytes must never be hard-coded to 0");
            assertEquals(7, rec.pcieCopyCount());
            assertEquals(1, rec.pcieReadbackCopyCount());
            assertEquals(8, rec.totalPcieCopyCount());
            assertEquals(80L, rec.pcieReadbackBytes());
            assertEquals(28_752L, rec.totalPcieBytes());
            assertEquals(300, rec.residentSections());
        }
    }

    @Test
    void activeRecordUsesDispatchedSlotBoundWhileOffRecordFallsBackToResidentSections() {
        TerrainConfig config = new TerrainConfig();
        config.setViewMode(DebugViewMode.SHADED);
        VoxelCControlController controller = new VoxelCControlController(config, NOOP_HOOKS);

        try (VoxelCLiveRenderer renderer = new VoxelCLiveRenderer(
                controller,
                fakeActivePort(),
                new TerrainCoordinator(),
                RefuxSlangBackend::new,
                System::nanoTime)) {
            FrameTelemetryRecord active = renderer.buildTelemetryRecord(
                    DebugViewMode.SHADED, 16.5, 1.25, 1280, 720, 300, 1024L, 3, 0, 0L);
            assertEquals(300, active.residentSections());
            // No frame has been dispatched yet in a headless test, so the dispatched bound is 0 —
            // crucially NOT a copy of residentSections (the pre-FR-5 bug).
            assertEquals(0, active.activeSectionSlotBound(),
                    "activeSectionSlotBound must come from the dispatch path, not residentSections");

            FrameTelemetryRecord off = renderer.buildTelemetryRecord(
                    DebugViewMode.OFF, 16.5, 1.25, 1280, 720, 300, 0L, 0, 0, 0L);
            // OFF frames dispatch nothing, so the resident count is the only meaningful bound.
            assertEquals(300, off.activeSectionSlotBound());
        }
    }

    @Test
    void takeoverFreeFrameStillCarriesConsistentSectionCounts() {
        List<FrameTelemetryRecord> records = new ArrayList<>();
        DiagnosticsSpi.registerProvider(recordingProvider(records));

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
            assertEquals(renderer.residentSections(), rec.residentSections());
            assertTrue(rec.activeSectionSlotBound() >= 0,
                    "activeSectionSlotBound must be a real count, got " + rec.activeSectionSlotBound());
            assertTrue(rec.activeSectionSlotBound() <= dev.voxelc.core.layout.PrimId.MAX_RESIDENT_SECTIONS,
                    "activeSectionSlotBound exceeds hard ceiling: " + rec.activeSectionSlotBound());
        }
    }

    @Test
    void publishedOffFrameRecordDefaultsPcieToZeroWhenNothingIsStaged() {
        List<FrameTelemetryRecord> records = new ArrayList<>();
        DiagnosticsSpi.registerProvider(recordingProvider(records));

        TerrainConfig config = new TerrainConfig();
        config.setViewMode(DebugViewMode.OFF);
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
            // OFF frames stage nothing at all, so the counters must be exactly zero rather than stale.
            assertEquals(0L, rec.stagingUploadBytes());
            assertEquals(0, rec.pcieCopyCount());
            assertEquals(0, rec.pcieReadbackCopyCount());
            assertEquals(0L, rec.pcieReadbackBytes());
        }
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

    private static DiagnosticsProvider recordingProvider(List<FrameTelemetryRecord> sink) {
        return new DiagnosticsProvider() {
            @Override
            public String providerId() {
                return "pcie-test-agent";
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
                        sink.add(record);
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
        };
    }
}