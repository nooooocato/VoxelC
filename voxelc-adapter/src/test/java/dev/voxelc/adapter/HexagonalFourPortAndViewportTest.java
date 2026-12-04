package dev.voxelc.adapter;

import dev.voxelc.adapter.backend.vulkan.RenderpearlResolveBridge;
import dev.voxelc.adapter.backend.vulkan.RenderpearlVulkanBackendPort;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.dynamic.DynamicCollectionController;
import dev.voxelc.adapter.render.VoxelCLiveRenderer;
import dev.voxelc.adapter.world.MinecraftHostWorldPort;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.adapter.dynamic.MinecraftHostModelPort;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.host.HostClientPort;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.api.host.HostModelPort;
import dev.voxelc.api.host.HostWorldPort;
import dev.voxelc.core.arena.DynamicQuadRingBuffer;
import dev.voxelc.core.config.TerrainConfig;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import dev.voxelc.core.vulkan.runtime.VulkanHostGraphicsPort;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red/Green TDD tests for Phase 1 Task 1:
 * 4-Port implementations ({@link HostWorldPort}, {@link HostModelPort},
 * {@link VulkanHostGraphicsPort}, {@link HostClientPort}), {@code 0x0} minimized-window guard,
 * and Renderpearl package confinement in {@code dev.voxelc.adapter.backend.vulkan}.
 */
final class HexagonalFourPortAndViewportTest {

    @Test
    void hostClientPortUsesAuthoritativeMainTargetAndShortCircuitsIconifiedOrZeroViewport() {
        AtomicBoolean iconified = new AtomicBoolean(false);
        AtomicInteger targetWidth = new AtomicInteger(1920);
        AtomicInteger targetHeight = new AtomicInteger(1080);

        MinecraftHostClientPort clientPort = new MinecraftHostClientPort(
                iconified::get,
                targetWidth::get,
                targetHeight::get,
                Optional::empty,
                _ -> { },
                List::of
        );

        assertInstanceOf(HostClientPort.class, clientPort);
        assertEquals(1920, clientPort.viewportWidth());
        assertEquals(1080, clientPort.viewportHeight());
        assertTrue(clientPort.hasValidViewport());

        // Minimized / iconified window must report 0x0 and invalid viewport without clamping to 1x1.
        iconified.set(true);
        assertEquals(0, clientPort.viewportWidth());
        assertEquals(0, clientPort.viewportHeight());
        assertTrue(clientPort.isWindowIconified());
        assertFalse(clientPort.hasValidViewport());

        // Non-iconified 0x0 render target must also report invalid viewport.
        iconified.set(false);
        targetWidth.set(0);
        targetHeight.set(1080);
        assertFalse(clientPort.hasValidViewport());

        targetWidth.set(1280);
        targetHeight.set(0);
        assertFalse(clientPort.hasValidViewport());
    }

    @Test
    void liveRendererShortCircuitsZeroOrIconifiedViewportWithoutAllocatingOneByOneResources() {
        TerrainConfig config = new TerrainConfig();
        config.setViewMode(DebugViewMode.SHADED);
        VoxelCControlController controller = new VoxelCControlController(config,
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
                });
        RenderpearlVulkanBackendPort graphicsPort = new RenderpearlVulkanBackendPort(
                new RenderpearlVulkanBackendPort.BackendProbeSource() {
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
                        return Set.of("shaderInt64", "shaderBufferInt64Atomics");
                    }

                    @Override
                    public Optional<dev.voxelc.core.hardware.VulkanPhysicalDeviceInfo> probeVulkanPhysicalDevice(
                            boolean shaderInt64, boolean shaderBufferInt64Atomics,
                            boolean shaderSharedInt64Atomics, boolean bindlessTextures,
                            boolean subgroupSizeControl) {
                        return Optional.empty();
                    }
                });

        assertInstanceOf(VulkanHostGraphicsPort.class, graphicsPort);
        assertInstanceOf(HostGraphicsPort.class, graphicsPort);

        try (VoxelCLiveRenderer renderer = new VoxelCLiveRenderer(
                controller,
                graphicsPort,
                new TerrainCoordinator(),
                RefuxSlangBackend::new,
                System::nanoTime)) {
            renderer.onLevelRenderFrame(0, 0);
            assertEquals(CapabilityEvaluator.BackendStatus.ACTIVE, controller.backendStatus());
            assertEquals(ShaderPipelineManagerStateHelper.uninitialized(), renderer.pipelineState());
            assertFalse(renderer.isTerrainReadyForTakeover());
        }
    }

    @Test
    void hostWorldAndModelPortsDelegateToAdapterSubsystems() {
        AtomicInteger unloads = new AtomicInteger();
        AtomicInteger switches = new AtomicInteger();
        AtomicInteger rebuilds = new AtomicInteger();
        MinecraftHostWorldPort worldPort = new MinecraftHostWorldPort(
                (_, _, _, _) -> { },
                (_, _, _) -> { },
                (_, _) -> unloads.incrementAndGet(),
                switches::incrementAndGet,
                () -> "world-1",
                () -> "minecraft:overworld",
                () -> true,
                rebuilds::incrementAndGet
        );

        assertInstanceOf(HostWorldPort.class, worldPort);
        worldPort.onChunkUnload(3, -5);
        worldPort.onWorldSwitch();
        worldPort.requestAllSectionsRebuild();
        assertEquals(1, unloads.get());
        assertEquals(1, switches.get());
        assertEquals(1, rebuilds.get());
        assertTrue(worldPort.isVanillaSuppressionEffective());
        assertEquals("world-1", worldPort.activeWorldId());
        assertEquals("minecraft:overworld", worldPort.activeDimensionId());

        DynamicQuadRingBuffer ring = new DynamicQuadRingBuffer((_, _, _) -> { }, 16);
        Object markerDelegate = new Object();
        Object wrappedMarker = new Object();
        DynamicCollectionController dcc = new DynamicCollectionController(
                ring, (cat, d) -> cat == HostModelPort.DynamicCategory.ENTITY ? wrappedMarker : d);
        AtomicInteger reloadCalls = new AtomicInteger();
        MinecraftHostModelPort modelPort = new MinecraftHostModelPort(
                dcc, () -> 7, reloadCalls::incrementAndGet);

        assertInstanceOf(HostModelPort.class, modelPort);
        assertFalse(modelPort.shouldInterceptDynamic(HostModelPort.DynamicCategory.ENTITY));
        assertSame(markerDelegate, modelPort.interceptDynamicCollector(HostModelPort.DynamicCategory.ENTITY, markerDelegate));

        dcc.beginWorld3D(1L);
        assertTrue(modelPort.shouldInterceptDynamic(HostModelPort.DynamicCategory.ENTITY));
        assertSame(wrappedMarker, modelPort.interceptDynamicCollector(HostModelPort.DynamicCategory.ENTITY, markerDelegate));
        dcc.endWorld3DAndUpload();

        assertEquals(7, modelPort.materialTableVersion());
        modelPort.onResourceReload();
        assertEquals(1, reloadCalls.get());
    }

    @Test
    void renderpearlResolveBridgeLivesInBackendVulkanPackage() {
        assertEquals("dev.voxelc.adapter.backend.vulkan", RenderpearlResolveBridge.class.getPackageName());
        assertEquals("dev.voxelc.adapter.backend.vulkan", RenderpearlVulkanBackendPort.class.getPackageName());
    }

    private static final class ShaderPipelineManagerStateHelper {
        static dev.voxelc.adapter.render.ShaderPipelineManager.PipelineState uninitialized() {
            return dev.voxelc.adapter.render.ShaderPipelineManager.PipelineState.UNINITIALIZED;
        }
    }
}
