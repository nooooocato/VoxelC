package dev.voxelc.adapter.render;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.TestHostPorts;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.DetailedHudProvider;
import dev.voxelc.api.DiagnosticsProvider;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.GpuDiagnosticsReader;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.TelemetrySink;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import dev.voxelc.testutil.StubShaderCompilerBackend;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Fast L0 unit tests for {@link VoxelCLiveRenderer} state transitions, frame interval sampling,
 * failure fallback, and world/resource lifecycle without invoking native Slang compilation.
 */
final class VoxelCLiveRendererUnitTest {

    private static final VoxelCControlController.ClientRuntimeHooks NOOP_HOOKS =
            new VoxelCControlController.ClientRuntimeHooks() {
                @Override
                public boolean rebuildSections() {
                    return true;
                }

                @Override
                public boolean queueShaderReloadNextFrame() {
                    return true;
                }
            };

    @AfterEach
    void resetSpi() {
        DiagnosticsSpi.reset();
    }

    @Test
    void buildComputeCompileMacrosForwardsAllAdaptiveParameters() {
        HardwareSnapshot hw =
                new HardwareSnapshot(
                        "NVIDIA GeForce GTX 1070",
                        0x10DE,
                        "IMR_DESKTOP",
                        "1.3.0",
                        15,
                        32,
                        49152,
                        8L << 30,
                        true,
                        false,
                        true,
                        true,
                        24,
                        12,
                        512,
                        12,
                        8);
        Map<String, String> macros = ShaderPipelineManager.buildComputeCompileMacros(hw, true);
        assertEquals("12", macros.get("RASTER_BATCH_SIZE"));
        assertEquals("8", macros.get("TRANSLUCENT_BATCH_SIZE"));
        assertEquals("512", macros.get("CUTOUT_COMPACT_CAP"));
        assertFalse(macros.containsKey("USE_SHARED_INT64_ATOMICS"));

        // FR-1 & FR-2: micro thresholds (Tier C) and specialization constants (Tier B) must NOT
        // be compile macros, otherwise changing them would invalidate the SPIR-V compile cache.
        assertFalse(
                macros.containsKey("MICRO_MAX_PIXELS"),
                "MICRO_MAX_PIXELS must not be a compile macro");
        assertFalse(
                macros.containsKey("MICRO_CUTOUT_MAX_PIXELS"),
                "MICRO_CUTOUT_MAX_PIXELS must not be a compile macro");
        assertFalse(
                macros.containsKey("HEAVY_TILE_CHUNK_QUADS"),
                "HEAVY_TILE_CHUNK_QUADS must travel via Tier B SpecializationConstants");
        assertFalse(
                macros.containsKey("ENABLE_CUTOUT_ALPHA_MASK"),
                "ENABLE_CUTOUT_ALPHA_MASK must travel via Tier B SpecializationConstants");

        HardwareSnapshot mobile =
                new HardwareSnapshot(
                        "Mali-G78",
                        0x13B5,
                        "TBDR_MOBILE",
                        "1.2.0",
                        14,
                        16,
                        32768,
                        4L << 30,
                        true,
                        false,
                        true,
                        false,
                        16,
                        8,
                        256,
                        8,
                        4);
        Map<String, String> mobileMacros =
                ShaderPipelineManager.buildComputeCompileMacros(mobile, false);
        assertEquals("256", mobileMacros.get("CUTOUT_COMPACT_CAP"));
        assertFalse(mobileMacros.containsKey("USE_SHARED_INT64_ATOMICS"));
    }

    @Test
    void recordsFrameIntervalAndPublishesTelemetryEvenInOffModeWithPauseClamp() {
        List<FrameTelemetryRecord> recorded = new ArrayList<>();
        DiagnosticsSpi.registerProvider(recordingProvider(recorded));

        ConfigTable config = ConfigTable.defaults();
        config.setViewMode(DebugViewMode.OFF, ConfigKey.LAYER_SESSION);
        VoxelCControlController controller = new VoxelCControlController(config, NOOP_HOOKS);
        AtomicLong clockNanos = new AtomicLong(1_000_000_000L);

        try (ClientFramePipeline renderer =
                new ClientFramePipeline(
                        controller,
                        TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                        new TerrainCoordinator(),
                        StubShaderCompilerBackend::new,
                        clockNanos::get)) {

            // Frame 1: first sample initializes baseline (interval = 0.0).
            renderer.onLevelRenderFrame(1920, 1080);
            assertEquals(0.0, renderer.lastFrameIntervalMs(), 1e-6);

            // Frame 2: +16.5 ms normal interval.
            clockNanos.addAndGet(16_500_000L);
            renderer.onLevelRenderFrame(1920, 1080);
            assertEquals(16.5, renderer.lastFrameIntervalMs(), 1e-3);

            // Frame 3: +3500 ms pause (> 2s) must clamp to 0.0 (Spec 5.3).
            clockNanos.addAndGet(3_500_000_000L);
            renderer.onLevelRenderFrame(1920, 1080);
            assertEquals(0.0, renderer.lastFrameIntervalMs(), 1e-6);

            assertEquals(3, recorded.size());
            assertEquals(DebugViewMode.OFF, recorded.get(1).viewMode());
            assertEquals(16.5, recorded.get(1).frameIntervalMs(), 1e-3);
            assertEquals(
                    ShaderPipelineManager.PipelineState.UNINITIALIZED, renderer.pipelineState());
        }
    }

    @Test
    void shaderCompilationFailureMarksInitFailedAndRestoresVanillaMode() throws Exception {
        ConfigTable config = ConfigTable.defaults();
        config.setViewMode(DebugViewMode.SHADED, ConfigKey.LAYER_SESSION);
        VoxelCControlController controller = new VoxelCControlController(config, NOOP_HOOKS);

        try (ClientFramePipeline renderer =
                new ClientFramePipeline(
                        controller,
                        TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                        new TerrainCoordinator(),
                        () -> {
                            throw new IllegalStateException(
                                    "Synthetic Slang native library load failure");
                        },
                        System::nanoTime)) {

            renderer.triggerAsyncShaderCompile().get(15, TimeUnit.SECONDS);
            renderer.onLevelRenderFrame(1280, 720);
            assertEquals(
                    ShaderPipelineManager.PipelineState.FALLBACK_ERROR, renderer.pipelineState());
            assertEquals(CapabilityEvaluator.BackendStatus.INIT_FAILED, controller.backendStatus());
            assertEquals(DebugViewMode.OFF, controller.viewMode());
            assertTrue(
                    controller
                            .failureReason()
                            .contains("Synthetic Slang native library load failure"));
        }
    }

    @Test
    void unsupportedBackendSetsExplicitStatusAndNeverSilentlyStaysActive() {
        ConfigTable config = ConfigTable.defaults();
        config.setViewMode(DebugViewMode.SHADED, ConfigKey.LAYER_SESSION);
        VoxelCControlController controller = new VoxelCControlController(config, NOOP_HOOKS);

        try (ClientFramePipeline renderer =
                new ClientFramePipeline(
                        controller,
                        TestHostPorts.fakeGraphicsPort(false, false, 0L, 0L),
                        new TerrainCoordinator(),
                        StubShaderCompilerBackend::new,
                        System::nanoTime)) {

            renderer.onLevelRenderFrame(1280, 720);
            assertEquals(
                    CapabilityEvaluator.BackendStatus.UNSUPPORTED_BACKEND,
                    controller.backendStatus());
            assertFalse(controller.failureReason().isBlank());
            assertEquals(
                    ShaderPipelineManager.PipelineState.UNINITIALIZED, renderer.pipelineState());
            assertFalse(renderer.isTerrainReadyForTakeover());
        }
    }

    @Test
    void takeoverReadinessWaitsForUploadedSectionsAndTracksPendingBacklog() {
        ConfigTable config = ConfigTable.defaults();
        config.setViewMode(DebugViewMode.OFF, ConfigKey.LAYER_SESSION);
        VoxelCControlController controller = new VoxelCControlController(config, NOOP_HOOKS);
        TerrainCoordinator coordinator = new TerrainCoordinator();

        try (ClientFramePipeline renderer =
                new ClientFramePipeline(
                        controller,
                        TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                        coordinator,
                        StubShaderCompilerBackend::new,
                        System::nanoTime)) {

            assertFalse(renderer.hasPendingSections());
            assertFalse(renderer.isTerrainReadyForTakeover());

            coordinator.enqueueSection(0, 4, 0, () -> null);
            // World unload via epoch advance + GPU reset clears backlog and keeps takeover
            // disabled.
            coordinator.onWorldSwitch();
            renderer.resetGpuAndVisibility(true);
            assertEquals(0, coordinator.queuedCount());
            assertEquals(0, coordinator.pendingUploadCount());
            assertFalse(renderer.hasPendingSections());
            assertFalse(renderer.isHorizonNearPending());
            assertFalse(renderer.isTerrainReadyForTakeover());
        }
    }

    @Test
    void horizonNearPendingRespectsAdmissionDiffCompareAndNearSeamCap() {
        assertTrue(ClientFramePipeline.isHorizonNearPending(false, false, false, 0.50, 0, 0, true));
        assertFalse(
                ClientFramePipeline.isHorizonNearPending(false, false, false, 0.50, 0, 0, false));
        assertFalse(ClientFramePipeline.isHorizonNearPending(true, false, false, 0.50, 0, 0, true));
        assertFalse(ClientFramePipeline.isHorizonNearPending(false, true, false, 0.50, 0, 0, true));
        assertFalse(ClientFramePipeline.isHorizonNearPending(false, false, true, 0.50, 0, 0, true));
        assertFalse(
                ClientFramePipeline.isHorizonNearPending(false, false, false, 0.82, 0, 0, true));
        assertFalse(
                ClientFramePipeline.isHorizonNearPending(false, false, false, 0.50, 513, 0, true));
        assertFalse(
                ClientFramePipeline.isHorizonNearPending(false, false, false, 0.50, 0, 1, true));
    }

    @Test
    void resourceReloadClearsStaleSectionsAdvancesEpochAndTriggersSectionRebuild() {
        ConfigTable config = ConfigTable.defaults();
        config.setViewMode(DebugViewMode.SHADED, ConfigKey.LAYER_SESSION);
        AtomicInteger rebuildCalls = new AtomicInteger();
        VoxelCControlController.ClientRuntimeHooks hooks =
                new VoxelCControlController.ClientRuntimeHooks() {
                    @Override
                    public boolean rebuildSections() {
                        return false;
                    }

                    @Override
                    public boolean forceRebuildSections() {
                        rebuildCalls.incrementAndGet();
                        return true;
                    }

                    @Override
                    public boolean queueShaderReloadNextFrame() {
                        return false;
                    }
                };
        VoxelCControlController controller = new VoxelCControlController(config, hooks);
        TerrainCoordinator coordinator = new TerrainCoordinator();

        try (ClientFramePipeline renderer =
                new ClientFramePipeline(
                        controller,
                        TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                        coordinator,
                        StubShaderCompilerBackend::new,
                        System::nanoTime)) {

            long epochBefore = coordinator.worldEpoch();
            coordinator.enqueueSection(2, 3, 4, () -> null);
            coordinator.onWorldSwitch();
            renderer.resetGpuAndVisibility(false);

            assertTrue(
                    coordinator.worldEpoch() > epochBefore,
                    "Resource/mipmap reload must advance worldEpoch so pre-reload mesher jobs are dropped");
            assertEquals(0, coordinator.queuedCount());
            assertEquals(0, coordinator.pendingUploadCount());
            assertEquals(0, renderer.residentSections());
            assertEquals(
                    1,
                    rebuildCalls.get(),
                    "Resource/mipmap reload must request a full section rebuild against the new atlas");
        }
    }

    private static DiagnosticsProvider recordingProvider(List<FrameTelemetryRecord> sink) {
        return new DiagnosticsProvider() {
            @Override
            public String providerId() {
                return "test-agent";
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
                    public void recordSpan(String spanName, long durationNanos) {}

                    @Override
                    public void recordCounter(String counterName, long delta) {}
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
