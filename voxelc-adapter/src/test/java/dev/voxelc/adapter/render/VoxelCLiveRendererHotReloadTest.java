package dev.voxelc.adapter.render;

import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.port.VulkanBackendPort;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.config.TerrainConfig;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red-phase tests verifying FR-1 seamless hot reload:
 * <ul>
 *   <li>Once {@link ShaderPipelineManager.PipelineState#READY} is reached, queued F9 reloads keep
 *       {@code READY} throughout background compilation (never flashing vanilla).</li>
 *   <li>If a hot-reload fails, {@code READY} is preserved and the previous working bundle stays active.</li>
 * </ul>
 */
final class VoxelCLiveRendererHotReloadTest {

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

    @Test
    void hotReloadKeepsReadyStateDuringInFlightCompileAndOnFailure() throws Exception {
        TerrainConfig config = new TerrainConfig();
        config.setViewMode(DebugViewMode.SHADED);
        VoxelCControlController controller = new VoxelCControlController(config, NOOP_HOOKS);
        AtomicLong clock = new AtomicLong(1_000_000_000L);

        AtomicInteger factoryCalls = new AtomicInteger();
        CountDownLatch reloadStarted = new CountDownLatch(1);
        CountDownLatch allowReloadFinish = new CountDownLatch(1);

        try (VoxelCLiveRenderer renderer = new VoxelCLiveRenderer(
                controller,
                activeBackendPort(),
                new TerrainCoordinator(),
                () -> {
                    if (factoryCalls.getAndIncrement() >= 1) {
                        reloadStarted.countDown();
                        try {
                            allowReloadFinish.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        throw new IllegalStateException("Simulated F9 syntax error");
                    }
                    return new RefuxSlangBackend();
                },
                clock::get)) {

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (renderer.pipelineState() != ShaderPipelineManager.PipelineState.READY
                    && System.nanoTime() < deadline) {
                clock.addAndGet(16_000_000L);
                renderer.onLevelRenderFrame(1920, 1080);
                Thread.sleep(10L);
            }
            assertEquals(ShaderPipelineManager.PipelineState.READY, renderer.pipelineState());

            // Queue F9 reload that will block in background and then fail.
            assertTrue(renderer.queueShaderReload());
            clock.addAndGet(16_000_000L);
            renderer.onLevelRenderFrame(1920, 1080);

            assertTrue(reloadStarted.await(5, TimeUnit.SECONDS), "reload should start on background thread");
            // While background compile is in-flight, pipelineState MUST stay READY.
            assertEquals(ShaderPipelineManager.PipelineState.READY, renderer.pipelineState(),
                    "pipelineState must remain READY during background hot-reload");

            allowReloadFinish.countDown();
            // Pump frames until reload finishes and pollCompletedShaderSwap runs.
            long reloadDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (renderer.lastError().isEmpty() && System.nanoTime() < reloadDeadline) {
                clock.addAndGet(16_000_000L);
                renderer.onLevelRenderFrame(1920, 1080);
                Thread.sleep(10L);
            }

            assertEquals(ShaderPipelineManager.PipelineState.READY, renderer.pipelineState(),
                    "pipelineState must stay READY when a hot-reload fails with a working pipeline");
            assertTrue(renderer.lastError().contains("Simulated F9 syntax error"),
                    "lastError should surface the hot-reload failure reason");
        }
    }

    private static VulkanBackendPort activeBackendPort() {
        return new VulkanBackendPort() {
            @Override
            public boolean isVulkanBackendActive() {
                return true;
            }

            @Override
            public long physicalDeviceHandle() {
                return 0L;
            }

            @Override
            public long deviceHandle() {
                return 0L;
            }

            @Override
            public long currentCommandBufferHandle() {
                return 0L;
            }

            @Override
            public Set<String> enabledFeatures() {
                return Set.of("shaderInt64", "shaderBufferInt64Atomics");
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
}
