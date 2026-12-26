package dev.voxelc.adapter.render;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.TestHostPorts;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.hud.CompactF3HudFormatter;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderTarget;
import dev.voxelc.core.hardware.BackendConfigGenerator;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Headless L2 integration tests for {@link VoxelCLiveRenderer} verifying real Slang shader
 * compilation across all compute passes and resolve variants.
 */
@Tag("integration")
final class VoxelCLiveRendererTest {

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
    void lazyInitCompilesAll11PassesAndResolveShadersAndReachesReadyState() throws Exception {
        ConfigTable config = ConfigTable.defaults();
        config.setViewMode(DebugViewMode.SHADED, ConfigKey.LAYER_SESSION);
        VoxelCControlController controller = new VoxelCControlController(config, NOOP_HOOKS);
        AtomicLong clockNanos = new AtomicLong(1_000_000_000L);

        try (ClientFramePipeline renderer =
                new ClientFramePipeline(
                        controller,
                        TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                        new TerrainCoordinator(),
                        SharedTestShaderCompiler::backend,
                        clockNanos::get)) {

            // First active frame probes backend and triggers async compilation.
            renderer.onLevelRenderFrame(1280, 720);
            assertEquals(CapabilityEvaluator.BackendStatus.ACTIVE, controller.backendStatus());
            assertTrue(
                    renderer.pipelineState()
                                    == ShaderPipelineManager.PipelineState.COMPILING_SHADERS
                            || renderer.pipelineState()
                                    == ShaderPipelineManager.PipelineState.READY);

            // Poll frames until background Slang compilation finishes.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (renderer.pipelineState() != ShaderPipelineManager.PipelineState.READY
                    && System.nanoTime() < deadline) {
                Thread.sleep(2);
                clockNanos.addAndGet(16_000_000L);
                renderer.onLevelRenderFrame(1280, 720);
            }

            assertEquals(
                    ShaderPipelineManager.PipelineState.READY,
                    renderer.pipelineState(),
                    "All 11 compute passes + resolve.slang must compile cleanly to READY; lastError="
                            + renderer.lastError());
            assertEquals("", renderer.lastError());

            CompactF3HudFormatter.CompactHudSnapshot hud = renderer.buildCompactHudSnapshot();
            assertEquals(CapabilityEvaluator.BackendStatus.ACTIVE, hud.backendStatus());
            assertEquals(DebugViewMode.SHADED, hud.viewMode());
        }
    }

    @Test
    void prewarmShadersAsyncCompilesInBackgroundBeforeFirstRenderFrame() throws Exception {
        ConfigTable config = ConfigTable.defaults();
        assertEquals(DebugViewMode.SHADED, config.getViewMode());
        VoxelCControlController controller = new VoxelCControlController(config, NOOP_HOOKS);
        AtomicLong clockNanos = new AtomicLong(1_000_000_000L);

        try (ClientFramePipeline renderer =
                new ClientFramePipeline(
                        controller,
                        TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                        new TerrainCoordinator(),
                        SharedTestShaderCompiler::backend,
                        clockNanos::get)) {

            renderer.triggerAsyncShaderCompile().get(15, TimeUnit.SECONDS);
            // First rendered frame picks up the pre-compiled bundle immediately without stalling.
            renderer.onLevelRenderFrame(1280, 720);
            assertEquals(
                    ShaderPipelineManager.PipelineState.READY,
                    renderer.pipelineState(),
                    "Pre-warmed shaders must already be READY on first render frame; lastError="
                            + renderer.lastError());
            assertEquals("", renderer.lastError());
        }
    }

    @Test
    void compileAllShadersAttachesBackendProfileOverlayAndSpecializationConstants() {
        HardwareSnapshot snapshot =
                new HardwareSnapshot(
                        "Mali-G715",
                        0x13B5,
                        "TBDR",
                        "1.3.0",
                        16,
                        16,
                        32768,
                        0L,
                        true,
                        false,
                        true,
                        false,
                        32,
                        32,
                        384,
                        128,
                        128);
        List<CompileRequest> capturedRequests = new ArrayList<>();
        ShaderCompilerBackend recordingBackend =
                new ShaderCompilerBackend() {
                    private final ShaderCompilerBackend delegate =
                            SharedTestShaderCompiler.backend();

                    @Override
                    public String backendId() {
                        return delegate.backendId();
                    }

                    @Override
                    public String compilerVersionTag() {
                        return delegate.compilerVersionTag();
                    }

                    @Override
                    public CompiledArtifact compile(CompileRequest request) {
                        capturedRequests.add(request);
                        return delegate.compile(request);
                    }

                    @Override
                    public void close() {
                        delegate.close();
                    }
                };

        CompiledPipelineBundle bundle =
                ShaderPipelineManager.compileAllShaders(
                        () -> recordingBackend, System::nanoTime, snapshot, true, true, true);

        assertEquals(BackendProfile.IMR_SSBO_MODERN_FP16, bundle.backendProfile());
        assertEquals(384, bundle.specializationConstants().heavyTileChunkQuads());
        assertTrue(
                capturedRequests.stream()
                        .filter(r -> r.options().target() == ShaderTarget.SPIRV)
                        .allMatch(r ->
                                r.options()
                                        .overlay()
                                        .files()
                                        .containsKey(BackendConfigGenerator.BACKEND_CONFIG_PATH)));
    }
}
