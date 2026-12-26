package dev.voxelc.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.backend.SkyAndCloudExtractor;
import dev.voxelc.adapter.backend.vulkan.RenderpearlResolveBridge;
import dev.voxelc.adapter.backend.vulkan.RenderpearlVulkanBackendPort;
import dev.voxelc.adapter.lod.CutoutSpriteMaskHelper;
import dev.voxelc.adapter.render.ClientFramePipeline;
import dev.voxelc.adapter.render.GpuRenderSession;
import dev.voxelc.adapter.world.BlockMaterialRegistry;
import dev.voxelc.adapter.world.MinecraftSubchunkSource;
import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceInfo;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.testutil.StubShaderCompilerBackend;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.joml.Matrix4f;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Red/Green TDD tests for Phase 1 Task 2: {@link VoxelCClientRuntime} instantiated root container,
 * {@link ClientFrameLifecycleBridge} thin Mixin ACL, {@code LevelRendererMixin} LVT parameter
 * fixes, atomic {@code minTrackedSecY}/ {@code maxTrackedSecY}, and dead-code removal.
 */
final class ClientRuntimeAndMixinAclTest {

    @AfterEach
    void unbindBridge() {
        ClientFrameLifecycleBridge.bind(null);
    }

    @Test
    void clientRuntimeOwnsIsolatedStateAndBindsThroughLifecycleBridge() {
        try (VoxelCClientRuntime rtA =
                        VoxelCClientRuntime.createForTesting(
                                ConfigTable.defaults(),
                                TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                                StubShaderCompilerBackend::new,
                                System::nanoTime);
                VoxelCClientRuntime rtB =
                        VoxelCClientRuntime.createForTesting(
                                ConfigTable.defaults(),
                                TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                                StubShaderCompilerBackend::new,
                                System::nanoTime)) {

            assertNotSame(rtA.cameraExtractor(), rtB.cameraExtractor());
            assertNotSame(rtA.skyAndCloudExtractor(), rtB.skyAndCloudExtractor());
            assertNotSame(rtA.controller(), rtB.controller());
            assertNotSame(rtA.framePipeline(), rtB.framePipeline());
            assertNotSame(rtA.gpuSession(), rtB.gpuSession());
            assertNotSame(rtA.resourcePackAssets(), rtB.resourcePackAssets());
            assertNotSame(
                    rtA.resourcePackAssets().blockProfiles(),
                    rtB.resourcePackAssets().blockProfiles());
            assertNotSame(
                    rtA.resourcePackAssets().blockMaterials(),
                    rtB.resourcePackAssets().blockMaterials());
            assertNotSame(
                    rtA.resourcePackAssets().blockStateLookups(),
                    rtB.resourcePackAssets().blockStateLookups());
            assertNotSame(rtA.hostClientPort(), rtB.hostClientPort());

            // Verify 100% isolated ResourcePackAssetContext mutations across two runtimes.
            int matCountB = rtB.resourcePackAssets().blockMaterials().entryCount();
            rtA.resourcePackAssets()
                    .blockMaterials()
                    .registerDirect(MaterialEntryLayout.TINT_GRASS, 0.0f, 0.0f, 0.5f, 0.5f);
            assertEquals(
                    matCountB,
                    rtB.resourcePackAssets().blockMaterials().entryCount(),
                    "BlockMaterialRegistry mutations on rtA must never leak into rtB");

            // Verify reusable zero-alloc levelProjection inside FrameContext is isolated per
            // runtime.
            Matrix4f projA =
                    new Matrix4f()
                            .perspective((float) Math.toRadians(70.0), 16f / 9f, 0.05f, 256f, true);
            rtA.captureLevelProjectionMatrix(projA);
            Matrix4f capturedRef1 = rtA.framePipeline().frameContext().levelProjectionOrNull();
            assertEquals(projA, capturedRef1);
            assertNull(
                    rtB.framePipeline().frameContext().levelProjectionOrNull(),
                    "FrameContext projection state must be instance-scoped inside VoxelCClientRuntime");

            Matrix4f projA2 =
                    new Matrix4f()
                            .perspective((float) Math.toRadians(90.0), 16f / 9f, 0.05f, 512f, true);
            rtA.captureLevelProjectionMatrix(projA2);
            assertSame(
                    capturedRef1,
                    rtA.framePipeline().frameContext().levelProjectionOrNull(),
                    "FrameContext must reuse its Matrix4f in-place with zero per-frame allocation");
            assertEquals(projA2, rtA.framePipeline().frameContext().levelProjectionOrNull());

            ClientFrameLifecycleBridge.bind(rtA);
            assertSame(rtA, ClientFrameLifecycleBridge.activeRuntime());
            ClientFrameLifecycleBridge.onEndWorldRender();
            ClientFrameLifecycleBridge.onWorldUnload();

            String cloudMixin =
                    Files.readString(
                            Path.of(
                                    "src/client/java/dev/voxelc/adapter/mixin/CloudRendererMixin.java"));
            assertTrue(
                    cloudMixin.contains("ClientFrameLifecycleBridge.isVanillaCloudsSuppressed()"));
            assertFalse(rtA.isVanillaCloudsSuppressed());

            String chunkMixin =
                    Files.readString(
                            Path.of(
                                    "src/client/java/dev/voxelc/adapter/mixin/ChunkSectionsToRenderMixin.java"));
            assertTrue(
                    chunkMixin.contains("@Inject(method = \"renderGroup\""),
                    "ChunkSectionsToRenderMixin must intercept vanilla renderGroup");
            assertTrue(
                    chunkMixin.contains("@Inject(method = \"renderOit\""),
                    "ChunkSectionsToRenderMixin must intercept vanilla renderOit");
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    @Test
    void sectionCompileHooksUpdatesTrackedYBoundsAtomicallyAcrossConcurrentWorkers()
            throws Exception {
        SectionCompileHooks hooks = new SectionCompileHooks();
        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                futures.add(
                        pool.submit(() -> {
                            start.await();
                            for (int y = -20; y <= 40; y++) {
                                hooks.recordTrackedSectionY(y);
                            }
                            return null;
                        }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(5, TimeUnit.SECONDS);
            }
            assertEquals(-20, hooks.minTrackedSecY());
            assertEquals(40, hooks.maxTrackedSecY());
            hooks.onChunkColumnUnload(0, 0);
            hooks.clearShortCircuitedSections();
            assertEquals(-4, hooks.minTrackedSecY());
            assertEquals(20, hooks.maxTrackedSecY());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void mixinsForwardOneLineToLifecycleBridgeAndHaveCorrectedLvtNamesAndZeroPerFrameMatrixAlloc()
            throws Exception {
        String levelMixin =
                Files.readString(
                        Path.of(
                                "src/client/java/dev/voxelc/adapter/mixin/LevelRendererMixin.java"));
        assertTrue(levelMixin.contains("boolean useImprovedTransparency"));
        assertTrue(levelMixin.contains("boolean hasAlwaysOnTopGizmos"));
        assertTrue(levelMixin.contains("boolean consistentDepthRequired"));
        assertTrue(levelMixin.contains("boolean hasPostEffects"));
        assertTrue(levelMixin.contains("ClientFrameLifecycleBridge."));
        assertFalse(levelMixin.contains("RenderpearlCameraExtractor."));
        assertFalse(levelMixin.contains("SkyAndCloudExtractor."));

        String gameMixin =
                Files.readString(
                        Path.of("src/client/java/dev/voxelc/adapter/mixin/GameRendererMixin.java"));
        assertFalse(
                gameMixin.contains("new Matrix4f()"),
                "GameRendererMixin must reuse runtime scratch Matrix4f instead of allocating per frame");
        assertTrue(gameMixin.contains("ClientFrameLifecycleBridge."));
        assertTrue(
                gameMixin.contains("resetData"),
                "GameRendererMixin must hook resetData for synchronous singleplayer quit teardown");
    }

    @Test
    void runtimeSharesSingleRenderpearlResolveBridgeBetweenPortAndGpuSession() {
        RenderpearlResolveBridge sharedBridge = new RenderpearlResolveBridge();
        RenderpearlVulkanBackendPort port =
                new RenderpearlVulkanBackendPort(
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
                            public Optional<VulkanPhysicalDeviceInfo> probeVulkanPhysicalDevice(
                                    boolean a, boolean b, boolean c, boolean d, boolean e) {
                                return Optional.empty();
                            }
                        },
                        () -> null,
                        sharedBridge);
        try (VoxelCClientRuntime rt =
                VoxelCClientRuntime.createForTesting(
                        ConfigTable.defaults(),
                        port,
                        StubShaderCompilerBackend::new,
                        System::nanoTime)) {
            assertSame(
                    sharedBridge,
                    port.resolveBridge(),
                    "RenderpearlVulkanBackendPort must reuse injected RenderpearlResolveBridge");
            assertSame(
                    sharedBridge,
                    rt.resolveBridge(),
                    "VoxelCClientRuntime must expose the single shared RenderpearlResolveBridge");
            assertSame(
                    sharedBridge,
                    rt.gpuSession().resolveBridge(),
                    "GpuRenderSession must share the exact same RenderpearlResolveBridge (zero duplicate instances)");
        }
    }

    @Test
    void deadFieldsAndMethodsAreRemovedAndMutableStaticFieldsPurged() {
        assertThrows(
                NoSuchFieldException.class,
                () -> VoxelCClientMod.class.getDeclaredField("inWorldRender"));
        assertThrows(
                NoSuchMethodException.class,
                () -> VoxelCClientMod.class.getDeclaredMethod("isInWorldRender"));
        assertThrows(
                ClassNotFoundException.class,
                () -> Class.forName("dev.voxelc.adapter.render.VoxelCLiveRenderer"));
        assertThrows(
                ClassNotFoundException.class,
                () -> Class.forName("dev.voxelc.adapter.render.LiveRendererCapabilitySession"));
        assertThrows(
                ClassNotFoundException.class,
                () -> Class.forName("dev.voxelc.adapter.render.VoxelCGpuBridge"));
        assertThrows(
                ClassNotFoundException.class,
                () -> Class.forName("dev.voxelc.adapter.render.GpuHandAndSkyPassExecutor"));
        assertThrows(
                ClassNotFoundException.class,
                () -> Class.forName("dev.voxelc.adapter.registry.VoxelCRenderWiring"));
        assertThrows(
                NoSuchMethodException.class,
                () -> BlockMaterialRegistry.class.getDeclaredMethod("shared"));
        assertThrows(
                ClassNotFoundException.class,
                () -> Class.forName("dev.voxelc.adapter.config.MicroLodGsonLoader"));
        assertThrows(
                ClassNotFoundException.class,
                () -> Class.forName("dev.voxelc.adapter.world.VanillaModelPrototypeScanner"));
        assertThrows(
                NoSuchFieldException.class,
                () -> GpuRenderSession.class.getDeclaredField("lastFrustumPlanes"));
        assertThrows(
                NoSuchFieldException.class,
                () -> GpuRenderSession.class.getDeclaredField("lastTwoPhaseHiZEnabled"));
        assertThrows(
                NoSuchFieldException.class,
                () -> ClientFramePipeline.class.getDeclaredField("lastObservedLevel"));

        for (Class<?> cls :
                List.of(
                        VoxelCClientMod.class,
                        RenderpearlCameraExtractor.class,
                        SkyAndCloudExtractor.class,
                        SectionCompileHooks.class,
                        CutoutSpriteMaskHelper.class,
                        MinecraftSubchunkSource.class,
                        BlockMaterialRegistry.class)) {
            for (Field f : cls.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) {
                    assertTrue(
                            Modifier.isFinal(f.getModifiers()),
                            cls.getSimpleName()
                                    + "."
                                    + f.getName()
                                    + " must not be mutable static");
                }
            }
        }
    }
}
