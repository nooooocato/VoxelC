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
import dev.voxelc.core.hardware.CapabilityEvaluator;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Headless unit tests for {@link VoxelCLiveRenderer} covering lazy initialization, real Slang
 * shader compilation, compile-error fail-safe surfacing, {@code OFF}-mode frame interval sampling,
 * telemetry publishing to {@link DiagnosticsSpi}, and clean reload/close lifecycle.
 */
final class VoxelCLiveRendererTest {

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
    void resetSpi() {
        DiagnosticsSpi.reset();
    }

    @Test
    void buildComputeCompileMacrosForwardsAllAdaptiveParameters() {
        dev.voxelc.api.HardwareSnapshot hw = new dev.voxelc.api.HardwareSnapshot(
                "NVIDIA GeForce GTX 1070", 0x10DE, "IMR_DESKTOP", "1.3.0",
                15, 32, 49152, 8L << 30, true, false, true, true,
                24, 12, 512, 12, 8);
        java.util.Map<String, String> macros = ShaderPipelineManager.buildComputeCompileMacros(hw, false, true);
        assertEquals("12", macros.get("RASTER_BATCH_SIZE"));
        assertEquals("8", macros.get("TRANSLUCENT_BATCH_SIZE"));
        assertEquals("512", macros.get("CUTOUT_COMPACT_CAP"));
        assertEquals("0", macros.get("USE_SHARED_INT64_ATOMICS"));

        // FR-1 & FR-2: micro thresholds (Tier C) and specialization constants (Tier B) must NOT
        // be compile macros, otherwise changing them would invalidate the SPIR-V compile cache.
        assertFalse(macros.containsKey("MICRO_MAX_PIXELS"),
                "MICRO_MAX_PIXELS must not be a compile macro");
        assertFalse(macros.containsKey("MICRO_CUTOUT_MAX_PIXELS"),
                "MICRO_CUTOUT_MAX_PIXELS must not be a compile macro");
        assertFalse(macros.containsKey("HEAVY_TILE_CHUNK_QUADS"),
                "HEAVY_TILE_CHUNK_QUADS must travel via Tier B SpecializationConstants");
        assertFalse(macros.containsKey("ENABLE_CUTOUT_ALPHA_MASK"),
                "ENABLE_CUTOUT_ALPHA_MASK must travel via Tier B SpecializationConstants");

        dev.voxelc.api.HardwareSnapshot mobile = new dev.voxelc.api.HardwareSnapshot(
                "Mali-G78", 0x13B5, "TBDR_MOBILE", "1.2.0",
                14, 16, 32768, 4L << 30, true, false, true, false,
                16, 8, 256, 8, 4);
        java.util.Map<String, String> mobileMacros = ShaderPipelineManager.buildComputeCompileMacros(mobile, true, false);
        assertEquals("256", mobileMacros.get("CUTOUT_COMPACT_CAP"));
        assertEquals("1", mobileMacros.get("USE_SHARED_INT64_ATOMICS"));
    }

    @Test
    void recordsFrameIntervalAndPublishesTelemetryEvenInOffModeWithPauseClamp() {
        List<FrameTelemetryRecord> recorded = new ArrayList<>();
        DiagnosticsSpi.registerProvider(recordingProvider(recorded));

        TerrainConfig config = new TerrainConfig();
        config.setViewMode(DebugViewMode.OFF);
        VoxelCControlController controller = new VoxelCControlController(config, NOOP_HOOKS);
        AtomicLong clockNanos = new AtomicLong(1_000_000_000L);

        try (VoxelCLiveRenderer renderer = new VoxelCLiveRenderer(
                controller,
                fakeBackendPort(true, true, 0x100L, 0x200L),
                new TerrainCoordinator(),
                RefuxSlangBackend::new,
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
            assertEquals(ShaderPipelineManager.PipelineState.UNINITIALIZED, renderer.pipelineState());
        }
    }

    @Test
    void lazyInitCompilesAll11PassesAndResolveShadersAndReachesReadyState() throws Exception {
        TerrainConfig config = new TerrainConfig();
        config.setViewMode(DebugViewMode.SHADED);
        VoxelCControlController controller = new VoxelCControlController(config, NOOP_HOOKS);
        AtomicLong clockNanos = new AtomicLong(1_000_000_000L);

        try (VoxelCLiveRenderer renderer = new VoxelCLiveRenderer(
                controller,
                fakeBackendPort(true, true, 0x100L, 0x200L),
                new TerrainCoordinator(),
                RefuxSlangBackend::new,
                clockNanos::get)) {

            // First active frame probes backend and triggers async compilation.
            renderer.onLevelRenderFrame(1280, 720);
            assertEquals(CapabilityEvaluator.BackendStatus.ACTIVE, controller.backendStatus());
            assertTrue(
                    renderer.pipelineState() == ShaderPipelineManager.PipelineState.COMPILING_SHADERS
                            || renderer.pipelineState() == ShaderPipelineManager.PipelineState.READY);

            // Poll frames until background Slang compilation finishes.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (renderer.pipelineState() != ShaderPipelineManager.PipelineState.READY
                    && System.nanoTime() < deadline) {
                Thread.sleep(20);
                clockNanos.addAndGet(16_000_000L);
                renderer.onLevelRenderFrame(1280, 720);
            }

            assertEquals(ShaderPipelineManager.PipelineState.READY, renderer.pipelineState(),
                    "All 11 compute passes + resolve.slang must compile cleanly to READY; lastError=" + renderer.lastError());
            assertEquals("", renderer.lastError());

            CompactF3HudFormatter.CompactHudSnapshot hud = renderer.buildCompactHudSnapshot();
            assertEquals(CapabilityEvaluator.BackendStatus.ACTIVE, hud.backendStatus());
            assertEquals(DebugViewMode.SHADED, hud.viewMode());
        }
    }

    @Test
    void shaderCompilationFailureMarksInitFailedAndRestoresVanillaMode() {
        TerrainConfig config = new TerrainConfig();
        config.setViewMode(DebugViewMode.SHADED);
        VoxelCControlController controller = new VoxelCControlController(config, NOOP_HOOKS);

        try (VoxelCLiveRenderer renderer = new VoxelCLiveRenderer(
                controller,
                fakeBackendPort(true, true, 0x100L, 0x200L),
                new TerrainCoordinator(),
                () -> {
                    throw new IllegalStateException("Synthetic Slang native library load failure");
                },
                System::nanoTime)) {

            boolean ok = renderer.reloadShadersImmediate();
            assertFalse(ok);
            assertEquals(ShaderPipelineManager.PipelineState.FALLBACK_ERROR, renderer.pipelineState());
            assertEquals(CapabilityEvaluator.BackendStatus.INIT_FAILED, controller.backendStatus());
            assertEquals(DebugViewMode.OFF, controller.viewMode());
            assertTrue(controller.failureReason().contains("Synthetic Slang native library load failure"));
        }
    }

    @Test
    void unsupportedBackendSetsExplicitStatusAndNeverSilentlyStaysActive() {
        TerrainConfig config = new TerrainConfig();
        config.setViewMode(DebugViewMode.SHADED);
        VoxelCControlController controller = new VoxelCControlController(config, NOOP_HOOKS);

        try (VoxelCLiveRenderer renderer = new VoxelCLiveRenderer(
                controller,
                fakeBackendPort(false, false, 0L, 0L),
                new TerrainCoordinator(),
                RefuxSlangBackend::new,
                System::nanoTime)) {

            renderer.onLevelRenderFrame(1280, 720);
            assertEquals(CapabilityEvaluator.BackendStatus.UNSUPPORTED_BACKEND, controller.backendStatus());
            assertFalse(controller.failureReason().isBlank());
            assertEquals(ShaderPipelineManager.PipelineState.UNINITIALIZED, renderer.pipelineState());
            assertFalse(renderer.isTerrainReadyForTakeover());
        }
    }

    @Test
    void takeoverReadinessWaitsForUploadedSectionsAndTracksPendingBacklog() {
        TerrainConfig config = new TerrainConfig();
        config.setViewMode(DebugViewMode.OFF);
        VoxelCControlController controller = new VoxelCControlController(config, NOOP_HOOKS);
        TerrainCoordinator coordinator = new TerrainCoordinator();

        try (VoxelCLiveRenderer renderer = new VoxelCLiveRenderer(
                controller,
                fakeBackendPort(true, true, 0x100L, 0x200L),
                coordinator,
                RefuxSlangBackend::new,
                System::nanoTime)) {

            assertFalse(renderer.hasPendingSections());
            assertFalse(renderer.isTerrainReadyForTakeover());

            coordinator.enqueueSection(0, 4, 0, () -> null);
            // World unload must clear backlog and keep takeover disabled.
            renderer.onWorldUnload();
            assertFalse(renderer.hasPendingSections());
            assertFalse(renderer.isTerrainReadyForTakeover());
        }
    }

    @Test
    void resourceReloadClearsStaleSectionsAdvancesEpochAndTriggersSectionRebuild() {
        TerrainConfig config = new TerrainConfig();
        config.setViewMode(DebugViewMode.SHADED);
        java.util.concurrent.atomic.AtomicInteger rebuildCalls = new java.util.concurrent.atomic.AtomicInteger();
        VoxelCControlController.ClientRuntimeHooks hooks = new VoxelCControlController.ClientRuntimeHooks() {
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
            public boolean reloadShadersImmediate() {
                return false;
            }

            @Override
            public boolean queueShaderReloadNextFrame() {
                return false;
            }
        };
        VoxelCControlController controller = new VoxelCControlController(config, hooks);
        TerrainCoordinator coordinator = new TerrainCoordinator();

        try (VoxelCLiveRenderer renderer = new VoxelCLiveRenderer(
                controller,
                fakeBackendPort(true, true, 0x100L, 0x200L),
                coordinator,
                RefuxSlangBackend::new,
                System::nanoTime)) {

            long epochBefore = coordinator.worldEpoch();
            coordinator.enqueueSection(2, 3, 4, () -> null);
            renderer.onResourceReload();

            assertTrue(coordinator.worldEpoch() > epochBefore,
                    "Resource/mipmap reload must advance worldEpoch so pre-reload mesher jobs are dropped");
            assertFalse(renderer.hasPendingSections());
            assertEquals(0, renderer.residentSections());
            assertEquals(1, rebuildCalls.get(),
                    "Resource/mipmap reload must request a full section rebuild against the new atlas");
        }
    }

    @Test
    void prewarmShadersAsyncCompilesInBackgroundBeforeFirstRenderFrame() throws Exception {
        TerrainConfig config = new TerrainConfig();
        assertEquals(DebugViewMode.SHADED, config.viewMode());
        VoxelCControlController controller = new VoxelCControlController(config, NOOP_HOOKS);
        AtomicLong clockNanos = new AtomicLong(1_000_000_000L);

        try (VoxelCLiveRenderer renderer = new VoxelCLiveRenderer(
                controller,
                fakeBackendPort(true, true, 0x100L, 0x200L),
                new TerrainCoordinator(),
                RefuxSlangBackend::new,
                clockNanos::get)) {

            renderer.prewarmShadersAsync().get(15, TimeUnit.SECONDS);
            // First rendered frame picks up the pre-compiled bundle immediately without stalling.
            renderer.onLevelRenderFrame(1280, 720);
            assertEquals(ShaderPipelineManager.PipelineState.READY, renderer.pipelineState(),
                    "Pre-warmed shaders must already be READY on first render frame; lastError=" + renderer.lastError());
            assertEquals("", renderer.lastError());
        }
    }

    private static VulkanBackendPort fakeBackendPort(
            boolean vulkanActive,
            boolean int64Atomics,
            long deviceHandle,
            long commandBufferHandle) {
        return new VulkanBackendPort() {
            @Override
            public boolean isVulkanBackendActive() {
                return vulkanActive;
            }

            @Override
            public long physicalDeviceHandle() {
                return deviceHandle != 0L ? deviceHandle + 1L : 0L;
            }

            @Override
            public long deviceHandle() {
                return deviceHandle;
            }

            @Override
            public long currentCommandBufferHandle() {
                return commandBufferHandle;
            }

            @Override
            public Set<String> enabledFeatures() {
                return int64Atomics ? Set.of("INT64_ATOMICS") : Set.of();
            }

            @Override
            public boolean isBufferInt64AtomicsEnabled() {
                return int64Atomics;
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

    @Test
    void compileAllShadersAttachesBackendProfileOverlayAndSpecializationConstants() {
        dev.voxelc.api.HardwareSnapshot snapshot = new dev.voxelc.api.HardwareSnapshot(
                "Mali-G715", 0x13B5, "TBDR", "1.3.0",
                16, 16, 32768, 0L,
                true, false, true, false,
                32, 32, 384, 128, 128);
        List<dev.voxelc.compiler.api.CompileRequest> capturedRequests = new ArrayList<>();
        dev.voxelc.compiler.api.ShaderCompilerBackend recordingBackend =
                new dev.voxelc.compiler.api.ShaderCompilerBackend() {
                    private final RefuxSlangBackend delegate = new RefuxSlangBackend();

                    @Override
                    public String backendId() {
                        return delegate.backendId();
                    }

                    @Override
                    public String compilerVersionTag() {
                        return delegate.compilerVersionTag();
                    }

                    @Override
                    public dev.voxelc.compiler.api.CompiledArtifact compile(
                            dev.voxelc.compiler.api.CompileRequest request) {
                        capturedRequests.add(request);
                        return delegate.compile(request);
                    }

                    @Override
                    public void close() {
                        delegate.close();
                    }
                };

        CompiledPipelineBundle bundle = ShaderPipelineManager.compileAllShaders(
                () -> recordingBackend,
                System::nanoTime,
                snapshot,
                false,
                true,
                false,
                true);

        assertEquals(dev.voxelc.core.hardware.BackendProfile.TBDR_LOW_BANDWIDTH, bundle.backendProfile());
        assertEquals(384, bundle.specializationConstants().heavyTileChunkQuads());
        assertTrue(bundle.specializationConstants().enableCutoutAlphaMask());
        assertTrue(capturedRequests.stream()
                .filter(r -> r.options().target() == dev.voxelc.compiler.api.ShaderTarget.SPIRV)
                .allMatch(r -> r.options().overlay().files().containsKey(
                        dev.voxelc.core.hardware.BackendConfigGenerator.BACKEND_CONFIG_PATH)));
    }
}
