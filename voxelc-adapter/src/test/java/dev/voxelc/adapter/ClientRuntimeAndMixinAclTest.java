package dev.voxelc.adapter;

import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.backend.SkyAndCloudExtractor;
import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.core.config.TerrainConfig;
import dev.voxelc.testutil.StubShaderCompilerBackend;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import net.minecraft.core.SectionPos;
import org.joml.Matrix4f;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red/Green TDD tests for Phase 1 Task 2:
 * {@link VoxelCClientRuntime} instantiated root container, {@link ClientFrameLifecycleBridge}
 * thin Mixin ACL, {@code LevelRendererMixin} LVT parameter fixes, atomic {@code minTrackedSecY}/
 * {@code maxTrackedSecY}, and dead-code removal.
 */
final class ClientRuntimeAndMixinAclTest {

    @AfterEach
    void unbindBridge() {
        ClientFrameLifecycleBridge.bind(null);
    }

    @Test
    void clientRuntimeOwnsIsolatedStateAndBindsThroughLifecycleBridge() {
        try (VoxelCClientRuntime rtA = VoxelCClientRuntime.createForTesting(
                new TerrainConfig(),
                TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                StubShaderCompilerBackend::new,
                System::nanoTime);
             VoxelCClientRuntime rtB = VoxelCClientRuntime.createForTesting(
                     new TerrainConfig(),
                     TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                     StubShaderCompilerBackend::new,
                     System::nanoTime)) {

            assertNotSame(rtA.cameraExtractor(), rtB.cameraExtractor());
            assertNotSame(rtA.skyAndCloudExtractor(), rtB.skyAndCloudExtractor());
            assertNotSame(rtA.controller(), rtB.controller());
            assertNotSame(rtA.liveRenderer(), rtB.liveRenderer());
            assertNotSame(rtA.hostWorldPort(), rtB.hostWorldPort());
            assertNotSame(rtA.hostModelPort(), rtB.hostModelPort());
            assertNotSame(rtA.hostClientPort(), rtB.hostClientPort());

            Matrix4f projA = new Matrix4f().perspective((float) Math.toRadians(70.0), 16f / 9f, 0.05f, 256f, true);
            rtA.cameraExtractor().captureProjectionMatrix(projA);
            assertEquals(projA, rtA.cameraExtractor().capturedProjection());
            assertNull(rtB.cameraExtractor().capturedProjection(),
                    "Camera state must be instance-scoped inside VoxelCClientRuntime, never shared static");

            ClientFrameLifecycleBridge.bind(rtA);
            assertSame(rtA, ClientFrameLifecycleBridge.activeRuntime());
            ClientFrameLifecycleBridge.onEndWorldRender();
            ClientFrameLifecycleBridge.onWorldUnload();

            String cloudMixin = Files.readString(Path.of(
                    "src/client/java/dev/voxelc/adapter/mixin/CloudRendererMixin.java"));
            assertTrue(cloudMixin.contains("ClientFrameLifecycleBridge.isVanillaCloudsSuppressed()"));
            assertFalse(rtA.isVanillaCloudsSuppressed());
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    @Test
    void sectionCompileHooksUpdatesTrackedYBoundsAtomicallyAcrossConcurrentWorkers() throws Exception {
        SectionCompileHooks hooks = new SectionCompileHooks();
        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int y = -20; y <= 40; y++) {
                        hooks.markSectionNonEmpty(SectionPos.asLong(tid, y, tid), true);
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
            assertFalse(hooks.isSectionKnownNonEmpty(SectionPos.asLong(0, -20, 0)));
            assertFalse(hooks.isSectionKnownNonEmpty(SectionPos.asLong(0, 40, 0)));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void mixinsForwardOneLineToLifecycleBridgeAndHaveCorrectedLvtNamesAndZeroPerFrameMatrixAlloc() throws Exception {
        String levelMixin = Files.readString(Path.of(
                "src/client/java/dev/voxelc/adapter/mixin/LevelRendererMixin.java"));
        assertTrue(levelMixin.contains("boolean useImprovedTransparency"));
        assertTrue(levelMixin.contains("boolean hasAlwaysOnTopGizmos"));
        assertTrue(levelMixin.contains("boolean consistentDepthRequired"));
        assertTrue(levelMixin.contains("boolean hasPostEffects"));
        assertTrue(levelMixin.contains("ClientFrameLifecycleBridge."));
        assertFalse(levelMixin.contains("RenderpearlCameraExtractor."));
        assertFalse(levelMixin.contains("SkyAndCloudExtractor."));

        String gameMixin = Files.readString(Path.of(
                "src/client/java/dev/voxelc/adapter/mixin/GameRendererMixin.java"));
        assertFalse(gameMixin.contains("new Matrix4f()"),
                "GameRendererMixin must reuse runtime scratch Matrix4f instead of allocating per frame");
        assertTrue(gameMixin.contains("ClientFrameLifecycleBridge."));
        assertTrue(gameMixin.contains("resetData"),
                "GameRendererMixin must hook resetData for synchronous singleplayer quit teardown");
    }

    @Test
    void deadFieldsAndMethodsAreRemovedAndMutableStaticFieldsPurged() {
        assertThrows(NoSuchFieldException.class, () -> VoxelCClientMod.class.getDeclaredField("inWorldRender"));
        assertThrows(NoSuchMethodException.class, () -> VoxelCClientMod.class.getDeclaredMethod("isInWorldRender"));
        assertThrows(NoSuchFieldException.class,
                () -> dev.voxelc.adapter.render.VoxelCLiveRenderer.class.getDeclaredField("initialCatchUpFrames"));
        assertThrows(NoSuchFieldException.class,
                () -> dev.voxelc.adapter.render.VoxelCLiveRenderer.class.getDeclaredField("consecutiveDrainedFrames"));
        assertThrows(NoSuchMethodException.class,
                () -> dev.voxelc.adapter.render.VoxelCLiveRenderer.class.getDeclaredMethod("prewarmShadersAsync"));
        assertThrows(NoSuchMethodException.class,
                () -> dev.voxelc.adapter.render.VoxelCLiveRenderer.class.getDeclaredMethod("reloadShadersImmediate"));
        assertThrows(NoSuchMethodException.class,
                () -> Class.forName("dev.voxelc.adapter.render.VoxelCGpuBridge").getDeclaredMethod(
                        "isSectionResident", int.class, int.class, int.class));

        for (Class<?> cls : List.of(
                VoxelCClientMod.class,
                RenderpearlCameraExtractor.class,
                SkyAndCloudExtractor.class,
                SectionCompileHooks.class)) {
            for (Field f : cls.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) {
                    assertTrue(Modifier.isFinal(f.getModifiers()),
                            cls.getSimpleName() + "." + f.getName() + " must not be mutable static");
                }
            }
        }
    }
}
