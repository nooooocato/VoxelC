package dev.voxelc.adapter.render;

import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.hud.CompactF3HudFormatter;
import dev.voxelc.adapter.port.VulkanBackendPort;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.config.TerrainConfig;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * FR-1 regression: resizing the window must never trigger a shader recompile.
 *
 * <p>Before this change {@code VoxelCLiveRenderer} compared the viewport-solved micro thresholds
 * against the values baked into the compiled shader and issued a full 12-pass recompile whenever
 * they differed. Moving the thresholds into {@code FrameUniforms.flags} removes that trigger, so
 * the pre-warmed pipeline stays READY across arbitrary resizes.
 */
final class ResizeDoesNotRecompileShadersTest {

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
    void repeatedViewportChangesKeepThePipelineReadyWithoutRecompiling() throws Exception {
        AtomicInteger compilerCreations = new AtomicInteger();
        TerrainConfig config = new TerrainConfig();
        config.setViewMode(DebugViewMode.SHADED);
        VoxelCControlController controller = new VoxelCControlController(config, NOOP_HOOKS);

        try (VoxelCLiveRenderer renderer = new VoxelCLiveRenderer(
                controller,
                fakeBackendPort(),
                new TerrainCoordinator(),
                () -> {
                    compilerCreations.incrementAndGet();
                    return new RefuxSlangBackend();
                },
                System::nanoTime)) {

            renderer.prewarmShadersAsync().get(30, TimeUnit.SECONDS);
            renderer.onLevelRenderFrame(1280, 720);
            assertEquals(ShaderPipelineManager.PipelineState.READY, renderer.pipelineState());
            assertEquals(0, renderer.shaderRecompileCount(),
                    "pre-warm must not count as a resize-driven recompile");

            // Sweep across resolutions that all solve different micro thresholds.
            int[][] sizes = {{1920, 1009}, {1280, 720}, {2560, 1440}, {800, 600}, {1920, 1009}};
            for (int[] size : sizes) {
                renderer.onLevelRenderFrame(size[0], size[1]);
                assertEquals(ShaderPipelineManager.PipelineState.READY, renderer.pipelineState(),
                        "pipeline must stay READY at " + size[0] + "x" + size[1]);
                Thread.sleep(30);
                renderer.onLevelRenderFrame(size[0], size[1]);
            }
            Thread.sleep(300);
            renderer.onLevelRenderFrame(1920, 1009);

            assertEquals(0, renderer.shaderRecompileCount(),
                    "viewport changes must not trigger any shader recompile (FR-1), got "
                            + renderer.shaderRecompileCount());
            assertEquals(1, compilerCreations.get(),
                    "exactly one ShaderCompilerBackend instance should ever be created");
            assertEquals(ShaderPipelineManager.PipelineState.READY, renderer.pipelineState());
        }
    }

    private static VulkanBackendPort fakeBackendPort() {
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
}