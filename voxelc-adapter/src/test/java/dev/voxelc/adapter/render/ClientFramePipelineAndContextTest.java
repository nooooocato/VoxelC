package dev.voxelc.adapter.render;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import dev.voxelc.adapter.TestHostPorts;
import dev.voxelc.adapter.VoxelCClientRuntime;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.backend.SkyAndCloudExtractor;
import dev.voxelc.adapter.backend.vulkan.RenderpearlResolveBridge;
import dev.voxelc.adapter.backend.vulkan.RenderpearlVulkanBackendPort;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.dynamic.DynamicFrameCaptureSession;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceInfo;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.material.BindlessTextureRegistry;
import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.core.streaming.WorldStreamingScheduler;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.testutil.StubShaderCompilerBackend;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

/**
 * Focused unit tests for P1 flattened pipeline contracts:
 *
 * <ul>
 *   <li>{@link FrameContext} zero-alloc reuse of {@link Matrix4f} projections &amp; current-frame
 *       frustum planes
 *   <li>Stage 0 frame-boundary atlas diff detection running strictly before Stage 1 capture
 *   <li>Single-drain tracking ({@code sectionsDrainedThisFrame}) &amp; Stage 2 Frame-0 fallback
 *       flag
 *   <li>{@link GpuRenderSession#onConfigChanged(ConfigTable)} replacing shadow-field diff
 * </ul>
 */
final class ClientFramePipelineAndContextTest {

    @Test
    void frameContextReusesMatricesAndFrustumPlaneBufferAndComputesCurrentFramePlanes() {
        FrameContext ctx = new FrameContext();
        float[] planesRef = ctx.frustumPlanes();

        Matrix4f proj1 =
                new Matrix4f()
                        .perspective((float) Math.toRadians(70.0), 16f / 9f, 0.05f, 256f, true);
        Matrix4f proj2 =
                new Matrix4f()
                        .perspective((float) Math.toRadians(90.0), 16f / 9f, 0.05f, 512f, true);
        Matrix4f hud1 =
                new Matrix4f()
                        .perspective((float) Math.toRadians(60.0), 16f / 9f, 0.05f, 32f, true);
        Matrix4f hud2 =
                new Matrix4f()
                        .perspective((float) Math.toRadians(75.0), 16f / 9f, 0.05f, 64f, true);

        ctx.captureLevelProjection(proj1);
        Matrix4f levelRef = ctx.levelProjectionOrNull();
        ctx.captureLevelProjection(proj2);
        assertSame(
                levelRef,
                ctx.levelProjectionOrNull(),
                "captureLevelProjection must mutate reusable Matrix4f in place");
        assertEquals(proj2, ctx.levelProjectionOrNull());

        ctx.captureHudProjectionMatrix(hud1);
        Matrix4f hudRef = ctx.hudProjectionOrNull();
        ctx.captureHudProjectionMatrix(hud2);
        assertSame(
                hudRef,
                ctx.hudProjectionOrNull(),
                "captureHudProjectionMatrix must mutate reusable Matrix4f in place");
        assertEquals(hud2, ctx.hudProjectionOrNull());

        Matrix4f rev1 = RenderpearlCameraExtractor.ensureReversedZProjection(proj1);
        Matrix4f rev2 = RenderpearlCameraExtractor.ensureReversedZProjection(proj2);
        var frame1 =
                new RenderpearlCameraExtractor.CapturedCameraFrame(
                        rev1, 0, 64, 0, 1280, 720, 0.5f, 0.6f, 0.7f, 1.0f, 10, 100, 10, 100, 100,
                        200, 256);
        var frame2 =
                new RenderpearlCameraExtractor.CapturedCameraFrame(
                        rev2, 16, 64, -32, 1280, 720, 0.5f, 0.6f, 0.7f, 1.0f, 10, 100, 10, 100, 100,
                        200, 512);

        ctx.setCameraFrame(frame1);
        assertTrue(ctx.hasFrustumPlanes());
        assertSame(planesRef, ctx.frustumPlanes());
        float[] expected1 = RenderpearlCameraExtractor.extractReversedZFrustumPlanes(rev1);
        assertArrayEquals(expected1, ctx.frustumPlanes(), 1e-6f);

        ctx.setCameraFrame(frame2);
        assertSame(
                planesRef, ctx.frustumPlanes(), "frustumPlanes array must be reused across frames");
        float[] expected2 = RenderpearlCameraExtractor.extractReversedZFrustumPlanes(rev2);
        assertArrayEquals(expected2, ctx.frustumPlanes(), 1e-6f);
        assertNotEquals(
                expected1[0],
                expected2[0],
                1e-5f,
                "Frustum planes must immediately reflect current-frame camera projection (not 1-frame stale)");

        // Verify Stage 1 -> Stage 2 -> Stage 4 drain flag lifecycle
        ctx.beginFrame(1L, 1280, 720, false, DebugViewMode.SHADED, false, 1.0f);
        assertFalse(ctx.sectionsDrainedThisFrame());
        ctx.markSectionsDrained();
        assertTrue(ctx.sectionsDrainedThisFrame());
        ctx.updateExecutionMetadata(1280, 720, DebugViewMode.SHADED, false, 1.01f);
        assertTrue(
                ctx.sectionsDrainedThisFrame(),
                "Stage 2 metadata refresh must preserve Stage 1 sectionsDrainedThisFrame to avoid double drain");
        ctx.endFrame();
        assertFalse(
                ctx.sectionsDrainedThisFrame(),
                "Stage 4 endFrame must reset sectionsDrainedThisFrame for next frame");
    }

    @Test
    void stage0AtlasDiffFiresStrictlyAtFrameBoundaryBeforeStage1FramePreparation() {
        AtomicReference<HostGraphicsPort.SamplerImageHandles> atlasRef =
                new AtomicReference<>(new HostGraphicsPort.SamplerImageHandles(0x1000L, 0x2000L));
        List<String> events = new ArrayList<>();
        AtomicInteger reloadCount = new AtomicInteger();

        ConfigTable config = ConfigTable.defaults();
        config.setViewMode(DebugViewMode.SHADED, ConfigKey.LAYER_SESSION);
        VoxelCControlController controller =
                new VoxelCControlController(config, TestHostPorts.noopHooks());
        ResourcePackAssetContext assets = ResourcePackAssetContext.createDefault();
        SectionCompileHooks hooks = new SectionCompileHooks();
        SkyAndCloudExtractor skyExtractor = new SkyAndCloudExtractor();
        ShaderPipelineManager shaderMgr =
                new ShaderPipelineManager(StubShaderCompilerBackend::new, System::nanoTime, null);
        GpuRenderSession gpuSession =
                new GpuRenderSession(hooks, skyExtractor, assets, new RenderpearlResolveBridge());

        try (ClientFramePipeline pipeline =
                new ClientFramePipeline(
                        controller,
                        TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                        new TerrainCoordinator(),
                        new RenderpearlCameraExtractor(),
                        skyExtractor,
                        hooks,
                        new DynamicFrameCaptureSession(),
                        assets,
                        shaderMgr,
                        gpuSession,
                        System::nanoTime,
                        atlasRef::get)) {

            pipeline.setFallbackReloadHandler(() -> {
                reloadCount.incrementAndGet();
                // Must fire strictly BEFORE Stage 1 marks frame prepared or increments frameIndex
                // for the new frame!
                assertFalse(
                        pipeline.frameContext().isStage1Prepared(),
                        "Stage 0 atlas diff reload must fire BEFORE Stage 1 frame preparation");
                events.add("stage0_reload@frame=" + pipeline.frameIndex());
            });

            LevelRenderState lrs = new LevelRenderState();
            CameraRenderState crs = new CameraRenderState();
            Vector4f fog = new Vector4f(0.5f, 0.6f, 0.7f, 1.0f);

            // Frame 1 seeds atlas pin without triggering reload.
            pipeline.onBeforeLevelRender(lrs, crs, fog, true, 1280, 720, false, false);
            assertEquals(0, reloadCount.get());
            assertTrue(pipeline.frameContext().isStage1Prepared());
            assertFalse(
                    pipeline.frameContext().sectionsDrainedThisFrame(),
                    "Frame 0 without live GPU arena leaves sectionsDrainedThisFrame=false so Stage 2 can catch up");
            pipeline.onEndWorldRender();

            // Atlas VkImageView changes (F3+T) -> next frame's Stage 0 catches it BEFORE Stage 1
            // starts.
            atlasRef.set(new HostGraphicsPort.SamplerImageHandles(0x9999L, 0x2000L));
            pipeline.onBeforeLevelRender(lrs, crs, fog, true, 1280, 720, false, false);
            assertEquals(1, reloadCount.get());
            assertEquals(List.of("stage0_reload@frame=1"), events);
            assertTrue(pipeline.frameContext().isStage1Prepared());
            assertEquals(2L, pipeline.frameIndex());
            pipeline.onEndWorldRender();
        }
    }

    @Test
    void gpuRenderSessionConfigChangedResetsHiZPrimeOnlyOnFalseToTrueTransition() {
        try (GpuRenderSession session = new GpuRenderSession()) {
            ConfigTable config = ConfigTable.defaults();
            config.setBool(ConfigKey.TWO_PHASE_HIZ_ENABLED, true, ConfigKey.LAYER_SESSION);
            session.onConfigChanged(config);
            session.setHiZPyramidPrimedForTest(true);

            // Turning OFF -> ON resets hiZPyramidPrimed cleanly without per-frame shadow diff
            // fields.
            config.setBool(ConfigKey.TWO_PHASE_HIZ_ENABLED, false, ConfigKey.LAYER_SESSION);
            session.onConfigChanged(config);
            assertTrue(
                    session.isHiZPyramidPrimedForTest(),
                    "Turning twoPhaseHiZ off should not require priming reset yet");

            config.setBool(ConfigKey.TWO_PHASE_HIZ_ENABLED, true, ConfigKey.LAYER_SESSION);
            session.onConfigChanged(config);
            assertFalse(
                    session.isHiZPyramidPrimedForTest(),
                    "Enabling twoPhaseHiZ (false -> true) must reset hiZPyramidPrimed for a clean Phase-1 prime frame");
        }
    }

    @Test
    void frameContextVanillaSolidPrepassedFlagConsumesOnceAndResetsOnFrameBoundaries() {
        FrameContext ctx = new FrameContext();
        assertFalse(ctx.isVanillaSolidPrepassed());
        assertFalse(ctx.consumeVanillaSolidPrepassed());

        ctx.markVanillaSolidPrepassed();
        assertTrue(ctx.isVanillaSolidPrepassed());
        assertTrue(ctx.consumeVanillaSolidPrepassed());
        assertFalse(ctx.isVanillaSolidPrepassed());
        assertFalse(ctx.consumeVanillaSolidPrepassed());

        ctx.markVanillaSolidPrepassed();
        ctx.endFrame();
        assertFalse(ctx.isVanillaSolidPrepassed());

        ctx.markVanillaSolidPrepassed();
        ctx.beginFrame(2L, 1280, 720, false, DebugViewMode.SHADED, false, 1.0f);
        assertFalse(ctx.isVanillaSolidPrepassed());
    }

    @Test
    void recordFailureClearsVanillaSolidPrepassedAndFallsBackToOff() {
        ConfigTable config = ConfigTable.defaults();
        config.setViewMode(DebugViewMode.SHADED, ConfigKey.LAYER_SESSION);
        VoxelCControlController controller =
                new VoxelCControlController(config, TestHostPorts.noopHooks());
        HostGraphicsPort throwingPort =
                new HostGraphicsPort() {
                    @Override
                    public boolean isVulkanBackendActive() {
                        throw new IllegalStateException("simulated mid-frame failure");
                    }

                    @Override
                    public long physicalDeviceHandle() {
                        return 0x100L;
                    }

                    @Override
                    public long deviceHandle() {
                        return 0x200L;
                    }

                    @Override
                    public long currentCommandBufferHandle() {
                        return 0x300L;
                    }

                    @Override
                    public Set<String> enabledFeatures() {
                        return Set.of();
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

        try (ClientFramePipeline pipeline =
                new ClientFramePipeline(
                        controller,
                        throwingPort,
                        new TerrainCoordinator(),
                        StubShaderCompilerBackend::new,
                        System::nanoTime)) {
            pipeline.onBeforeLevelRender(
                    new LevelRenderState(),
                    new CameraRenderState(),
                    new Vector4f(),
                    true,
                    1280,
                    720,
                    false,
                    false);
            // Simulate Vanilla solid prepass having run before an exception aborts Stage 2.
            pipeline.frameContext().markVanillaSolidPrepassed();
            assertTrue(pipeline.frameContext().isVanillaSolidPrepassed());

            pipeline.onLevelRenderFrame(1280, 720);

            assertEquals(
                    DebugViewMode.OFF,
                    controller.viewMode(),
                    "Mid-frame exception must fall back viewMode to OFF");
            assertFalse(
                    pipeline.frameContext().isVanillaSolidPrepassed(),
                    "recordFailure must clear vanillaSolidPrepassed so fallback frame never cancels Vanilla executeSolid");
            assertFalse(pipeline.consumeVanillaSolidPrepassed());
        }
    }

    @Test
    void onBeginWorldRenderRecoversWedgedDynamicCaptureSessionAcrossFrames() {
        ConfigTable config = ConfigTable.defaults();
        config.setViewMode(DebugViewMode.SHADED, ConfigKey.LAYER_SESSION);
        try (VoxelCClientRuntime runtime =
                VoxelCClientRuntime.createForTesting(
                        config,
                        TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                        StubShaderCompilerBackend::new,
                        System::nanoTime)) {
            DynamicFrameCaptureSession capture = runtime.dynamicCaptureSession();
            VoxelCRegistrySync sync = runtime.gpuSession().registrySync();
            sync.attachBindlessBackend(noopBindlessBackend());

            // Simulate frame N entering WORLD_3D and throwing uncaught before @At("RETURN")
            // onEndWorldRender().
            assertTrue(capture.beginWorld3D(sync, 1L, true, true, true, false));
            runtime.framePipeline().frameContext().markStage1Prepared();
            assertEquals(DynamicFrameCaptureSession.State.WORLD_3D, capture.state());

            // Mid-frame re-entrancy inside the same renderLevel still throws IllegalStateException.
            assertThrows(
                    IllegalStateException.class,
                    () -> capture.beginWorld3D(sync, 1L, true, true, true, false));

            // Next frame's GameRenderer.renderLevel HEAD hook recovers the wedged FSM and
            // FrameContext cleanly.
            runtime.onBeginWorldRender();
            assertEquals(
                    DynamicFrameCaptureSession.State.IDLE,
                    capture.state(),
                    "onBeginWorldRender must abort any stale unclosed DynamicFrameCaptureSession");
            assertFalse(
                    runtime.framePipeline().frameContext().isStage1Prepared(),
                    "onBeginWorldRender must reset stale FrameContext per-frame flags");

            // Frame N+1 can enter WORLD_3D normally without wedging.
            assertTrue(capture.beginWorld3D(sync, 2L, true, true, true, false));
            assertEquals(DynamicFrameCaptureSession.State.WORLD_3D, capture.state());

            // Also verify recovery from wedged FIRST_PERSON_HAND state.
            capture.finishWorld3DAndUpload();
            assertTrue(capture.beginFirstPersonHand(sync, 2L, true, true));
            assertEquals(DynamicFrameCaptureSession.State.FIRST_PERSON_HAND, capture.state());
            runtime.onBeginWorldRender();
            assertEquals(DynamicFrameCaptureSession.State.IDLE, capture.state());
        }
    }

    @Test
    void shouldRunVanillaSolidPrepassGatesOnModeTakeoverSuppressionFallbackAndPreparedFrame() {
        ConfigTable config = ConfigTable.defaults();
        config.setViewMode(DebugViewMode.SHADED, ConfigKey.LAYER_SESSION);
        VoxelCControlController controller =
                new VoxelCControlController(config, TestHostPorts.noopHooks());
        ResourcePackAssetContext assets = ResourcePackAssetContext.createDefault();
        SectionCompileHooks hooks = new SectionCompileHooks();
        SkyAndCloudExtractor skyExtractor = new SkyAndCloudExtractor();
        DynamicFrameCaptureSession capture = new DynamicFrameCaptureSession();
        ShaderPipelineManager shaderMgr =
                new ShaderPipelineManager(StubShaderCompilerBackend::new, System::nanoTime, null);
        GpuRenderSession gpuSession =
                new GpuRenderSession(hooks, skyExtractor, assets, new RenderpearlResolveBridge());
        gpuSession.registrySync().attachBindlessBackend(noopBindlessBackend());

        FeatureRenderDispatcher.PreparedFrame emptyPrepared = newPreparedFrame(true);
        FeatureRenderDispatcher.PreparedFrame nonEmptyPrepared = newPreparedFrame(false);
        RenderType waterMaskWriteNone =
                createTestRenderType(
                        "prepass_water_mask",
                        new ColorTargetState(
                                Optional.empty(),
                                GpuFormat.RGBA8_UNORM,
                                ColorTargetState.WRITE_NONE));
        RenderType solidNoUv0 =
                createTestRenderType(
                        "prepass_solid_no_uv0",
                        new ColorTargetState(
                                Optional.empty(),
                                GpuFormat.RGBA8_UNORM,
                                ColorTargetState.WRITE_ALL));

        try (ClientFramePipeline pipeline =
                new ClientFramePipeline(
                        controller,
                        TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                        new TerrainCoordinator(),
                        new RenderpearlCameraExtractor(),
                        skyExtractor,
                        hooks,
                        capture,
                        assets,
                        shaderMgr,
                        gpuSession,
                        System::nanoTime,
                        () -> new HostGraphicsPort.SamplerImageHandles(0L, 0L))) {

            // Not ready for takeover yet -> false
            assertFalse(
                    pipeline.shouldRunVanillaSolidPrepass(
                            DebugViewMode.SHADED, false, nonEmptyPrepared));

            shaderMgr.markReadyForTest();
            pipeline.setTakeoverReadyForTest(8, true);
            assertTrue(pipeline.isTerrainReadyForTakeover());

            // Preconditions: diffCompare, non-shaded, null preparedFrame, or suppression disabled
            // -> false
            assertFalse(
                    pipeline.shouldRunVanillaSolidPrepass(
                            DebugViewMode.SHADED, true, nonEmptyPrepared));
            assertFalse(
                    pipeline.shouldRunVanillaSolidPrepass(
                            DebugViewMode.WIREFRAME, false, nonEmptyPrepared));
            assertFalse(pipeline.shouldRunVanillaSolidPrepass(DebugViewMode.SHADED, false, null));

            // When WORLD_3D was NOT captured this frame, gate falls back to
            // !preparedFrame.isEmpty().
            assertFalse(capture.wasWorld3DCapturedThisFrame());
            assertFalse(
                    pipeline.shouldRunVanillaSolidPrepass(
                            DebugViewMode.SHADED, false, emptyPrepared));
            assertTrue(
                    pipeline.shouldRunVanillaSolidPrepass(
                            DebugViewMode.SHADED, false, nonEmptyPrepared));

            // When WORLD_3D WAS captured this frame, gate requires hasVanillaSolidFallback().
            assertTrue(
                    capture.beginWorld3D(gpuSession.registrySync(), 10L, true, true, true, false));
            capture.tryCaptureSuppressed(null, waterMaskWriteNone);
            capture.finishWorld3DAndUpload();
            assertTrue(capture.wasWorld3DCapturedThisFrame());
            assertFalse(
                    pipeline.shouldRunVanillaSolidPrepass(
                            DebugViewMode.SHADED, false, nonEmptyPrepared),
                    "WATER_MASK (WRITE_NONE) alone must not trigger Vanilla solid prepass");

            // Color-writing solid no-UV0 fallback -> true!
            capture.endFrameOrAbort();
            assertTrue(
                    capture.beginWorld3D(gpuSession.registrySync(), 11L, true, true, true, false));
            capture.tryCaptureSuppressed(null, solidNoUv0);
            capture.finishWorld3DAndUpload();
            assertTrue(
                    pipeline.shouldRunVanillaSolidPrepass(
                            DebugViewMode.SHADED, false, nonEmptyPrepared));

            // Vanilla suppression inactive (e.g. backend no longer ACTIVE) -> false
            controller.setBackendStatus(CapabilityEvaluator.BackendStatus.INIT_FAILED, "test");
            assertFalse(controller.isVanillaSuppressionEffective());
            assertFalse(
                    pipeline.shouldRunVanillaSolidPrepass(
                            DebugViewMode.SHADED, false, nonEmptyPrepared));
        }
    }

    @Test
    void endFirstPersonHandShortCircuitsWhenWindowIconified() {
        ConfigTable config = ConfigTable.defaults();
        config.setViewMode(DebugViewMode.SHADED, ConfigKey.LAYER_SESSION);
        VoxelCControlController controller =
                new VoxelCControlController(config, TestHostPorts.noopHooks());
        ResourcePackAssetContext assets = ResourcePackAssetContext.createDefault();
        SectionCompileHooks hooks = new SectionCompileHooks();
        SkyAndCloudExtractor skyExtractor = new SkyAndCloudExtractor();
        DynamicFrameCaptureSession capture = new DynamicFrameCaptureSession();
        ShaderPipelineManager shaderMgr =
                new ShaderPipelineManager(StubShaderCompilerBackend::new, System::nanoTime, null);
        GpuRenderSession gpuSession =
                new GpuRenderSession(hooks, skyExtractor, assets, new RenderpearlResolveBridge());
        gpuSession.registrySync().attachBindlessBackend(noopBindlessBackend());
        shaderMgr.markReadyForTest();

        try (ClientFramePipeline pipeline =
                new ClientFramePipeline(
                        controller,
                        TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                        new TerrainCoordinator(),
                        new RenderpearlCameraExtractor(),
                        skyExtractor,
                        hooks,
                        capture,
                        assets,
                        shaderMgr,
                        gpuSession,
                        System::nanoTime,
                        () -> new HostGraphicsPort.SamplerImageHandles(0L, 0L))) {
            pipeline.frameContext().beginFrame(1L, 0, 0, true, DebugViewMode.SHADED, false, 1.0f);
            assertTrue(pipeline.frameContext().windowIconified());
            assertTrue(
                    capture.beginWorld3D(gpuSession.registrySync(), 1L, true, true, true, false));
            capture.finishWorld3DAndUpload();
            assertTrue(capture.beginFirstPersonHand(gpuSession.registrySync(), 1L, true, true));
            gpuSession
                    .registrySync()
                    .dynamicQuadRing()
                    .appendQuadRaw(
                            1f, 0f, 0f, 0, 1f, 0f, 0f, -1, 0f, 1f, 0f, 0, 0f, 0f, 1f, 0f, 0f, 1f, 0,
                            0);

            pipeline.endFirstPersonHand();

            assertEquals(
                    DynamicFrameCaptureSession.State.IDLE,
                    capture.state(),
                    "endFirstPersonHand must still close FSM back to IDLE when iconified");
            assertEquals(
                    0,
                    pipeline.frameContext().handQuadCount(),
                    "Iconified window must short-circuit hand sub-frame dispatch cleanly");
        }
    }

    @Test
    void probeBackendCapabilitiesAppliesProbedMaxSamplerAnisotropyWithoutRawVk10Calls() {
        ConfigTable config = ConfigTable.defaults();
        config.setInt(ConfigKey.SAMPLER_MAX_ANISOTROPY, 16, ConfigKey.LAYER_USER);
        VoxelCControlController controller =
                new VoxelCControlController(config, TestHostPorts.noopHooks());
        ResourcePackAssetContext assets = ResourcePackAssetContext.createDefault();
        SectionCompileHooks hooks = new SectionCompileHooks();
        SkyAndCloudExtractor skyExtractor = new SkyAndCloudExtractor();
        DynamicFrameCaptureSession capture = new DynamicFrameCaptureSession();
        ShaderPipelineManager shaderMgr =
                new ShaderPipelineManager(StubShaderCompilerBackend::new, System::nanoTime, null);
        GpuRenderSession gpuSession =
                new GpuRenderSession(hooks, skyExtractor, assets, new RenderpearlResolveBridge());

        VulkanPhysicalDeviceInfo probedInfo =
                VulkanPhysicalDeviceInfo.builder()
                        .deviceName("Probed Test GPU")
                        .vendorId(0x10DE)
                        .deviceType(2)
                        .apiVersion((1 << 22) | (2 << 12))
                        .maxComputeSharedMemorySize(49_152)
                        .subgroupSize(32)
                        .minSubgroupSize(32)
                        .maxSubgroupSize(32)
                        .dedicatedVramBytes(8L << 30)
                        .shaderInt64(true)
                        .shaderBufferInt64Atomics(true)
                        .maxSamplerAnisotropy(8.0f)
                        .build();
        RenderpearlVulkanBackendPort backendPort =
                new RenderpearlVulkanBackendPort(
                        new RenderpearlVulkanBackendPort.BackendProbeSource() {
                            @Override
                            public boolean isVulkanBackendActive() {
                                return true;
                            }

                            @Override
                            public long physicalDeviceHandle() {
                                return 0x100L;
                            }

                            @Override
                            public long deviceHandle() {
                                return 0x200L;
                            }

                            @Override
                            public long currentCommandBufferHandle() {
                                return 0L;
                            }

                            @Override
                            public Set<String> enabledFeatures() {
                                return Set.of(
                                        "shaderInt64",
                                        "shaderBufferInt64Atomics",
                                        "samplerAnisotropy");
                            }

                            @Override
                            public Optional<VulkanPhysicalDeviceInfo> probeVulkanPhysicalDevice(
                                    boolean shaderInt64,
                                    boolean bufferAtomics,
                                    boolean sharedAtomics,
                                    boolean bindless,
                                    boolean subgroupControl) {
                                return Optional.of(probedInfo);
                            }
                        });

        try (ClientFramePipeline pipeline =
                new ClientFramePipeline(
                        controller,
                        backendPort,
                        new TerrainCoordinator(),
                        new RenderpearlCameraExtractor(),
                        skyExtractor,
                        hooks,
                        capture,
                        assets,
                        shaderMgr,
                        gpuSession,
                        System::nanoTime,
                        () -> new HostGraphicsPort.SamplerImageHandles(0L, 0L))) {
            CapabilityEvaluator.CapabilityDecision decision = pipeline.probeBackendCapabilities();
            assertTrue(decision.isActive());
            assertEquals(
                    8,
                    config.getInt(ConfigKey.SAMPLER_MAX_ANISOTROPY),
                    "ClientFramePipeline must clamp anisotropy using probed ProbeResult.maxSamplerAnisotropy");
        }
    }

    private static BindlessTextureRegistry.BindlessBackend noopBindlessBackend() {
        return new BindlessTextureRegistry.BindlessBackend() {
            @Override
            public void updateDescriptorSlot(int slot, long imageViewHandle, long samplerHandle) {}

            @Override
            public void updateColorArrayPool(
                    int poolId, long imageViewHandle, long samplerHandle) {}

            @Override
            public void updateAlphaArrayPool(
                    int poolId, long imageViewHandle, long samplerHandle) {}
        };
    }

    private static FeatureRenderDispatcher.PreparedFrame newPreparedFrame(boolean empty) {
        try {
            Field f = Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            Unsafe unsafe = (Unsafe) f.get(null);
            FeatureRenderDispatcher dispatcher =
                    (FeatureRenderDispatcher)
                            unsafe.allocateInstance(FeatureRenderDispatcher.class);
            return dispatcher.new PreparedFrame() {
                @Override
                public boolean isEmpty() {
                    return empty;
                }
            };
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Failed to allocate PreparedFrame stub", e);
        }
    }

    private static RenderType createTestRenderType(String name, ColorTargetState colorTargetState) {
        RenderPipeline pipeline =
                RenderPipeline.builder()
                        .withLocation("voxelc/test_" + name)
                        .withVertexShader("voxelc/test_vert")
                        .withFragmentShader("voxelc/test_frag")
                        .withVertexBinding(0, DefaultVertexFormat.POSITION)
                        .withPrimitiveTopology(PrimitiveTopology.QUADS)
                        .withColorTargetState(colorTargetState)
                        .build();
        RenderSetup setup = RenderSetup.builder(pipeline).createRenderSetup();
        try {
            Method create =
                    RenderType.class.getDeclaredMethod("create", String.class, RenderSetup.class);
            create.setAccessible(true);
            return (RenderType) create.invoke(null, name, setup);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Failed to create test RenderType " + name, e);
        }
    }

    @Test
    void pressureReadmissionThresholdsAndNearColumnChecksHold() {
        var sched = new WorldStreamingScheduler();
        sched.setMaxStreamingDistanceSections(6);
        sched.updateCamera(
                0.0, 64.0, 0.0, 0.016, new float[] {96f, 200f, 400f, 800f, 1024f, 1024f});
        for (int i = 0; i < 600; i++) {
            sched.onSectionDirty(20 + (i % 20), i / 20, 20, WorldSectionResidencyTable.DIRTY_GEO);
        }
        assertEquals(600, sched.residency().dirtyCount());
        assertEquals(0, sched.inRangeDirtyCount());
        long nearKey = PackedNodeKey.packLod0(10, 4, -10);
        long farKey = PackedNodeKey.packLod0(40, 4, 0);
        assertTrue(ClientFramePipeline.isNearLiveColumnKey(nearKey, 0, 0, 12));
        assertFalse(ClientFramePipeline.isNearLiveColumnKey(farKey, 0, 0, 32));
        assertTrue(ClientFramePipeline.allowGeneralPressureReadmission(0.74));
        assertFalse(ClientFramePipeline.allowGeneralPressureReadmission(0.78));
        assertTrue(
                ClientFramePipeline.allowNearPressureReadmission(0.845, 32),
                "Visible in-frustum live evicted columns must recover anywhere below PRESSURE_HIGH_WATER (0.85)");
        assertFalse(ClientFramePipeline.allowNearPressureReadmission(0.78, 200));
        assertFalse(ClientFramePipeline.allowNearPressureReadmission(0.855, 0));
    }

    @Test
    void readmitCooldownCapsAt15FramesResetsOnTurnAndExemptsInFrustumLod0() {
        for (int shift = 0; shift <= 5; shift++) {
            int cooldown = ClientFramePipeline.computeReadmitCooldownFrames(shift);
            assertTrue(
                    cooldown >= 1 && cooldown <= 15,
                    "readmitCooldownFrames must be capped <= 15, got " + cooldown);
        }
        assertEquals(
                0,
                ClientFramePipeline.decayReadmitCooldown(15, 35.0f),
                "Turning >= 30 deg/s must reset readmitCooldownFrames to 0 immediately");
        assertEquals(14, ClientFramePipeline.decayReadmitCooldown(15, 5.0f));
        assertTrue(
                ClientFramePipeline.allowInFrustumLod0Readmit(15, 0.80, 12),
                "In-frustum LOD 0 readmission must be exempted even during active readmitCooldownFrames");
        assertEquals(
                12,
                ClientFramePipeline.outOfFrustumGuardRadius(32),
                "Out-of-frustum readmission fallback at RD=32 must stay clamped to the 12-chunk near rotational guard");
        assertTrue(ClientFramePipeline.allowFarOutOfFrustumReadmit(0.60));
        assertFalse(ClientFramePipeline.allowFarOutOfFrustumReadmit(0.70));
    }

    @Test
    void stabilizeClipmapViewportHeightDebouncesDragResizeAndCommitsAfterSettle() {
        VoxelCControlController ctrl =
                new VoxelCControlController(ConfigTable.defaults(), TestHostPorts.noopHooks());
        try (ClientFramePipeline pipeline =
                new ClientFramePipeline(
                        ctrl,
                        TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                        new TerrainCoordinator(),
                        StubShaderCompilerBackend::new,
                        System::nanoTime)) {
            long t0 = 1_000_000_000L;
            // First positive height initializes immediately.
            assertEquals(480, pipeline.stabilizeClipmapViewportHeight(480, t0));
            // Continuous window-drag frames every 50 ms must hold steady at 480 (zero mid-drag ring
            // thrash).
            assertEquals(480, pipeline.stabilizeClipmapViewportHeight(600, t0 + 50_000_000L));
            assertEquals(480, pipeline.stabilizeClipmapViewportHeight(720, t0 + 100_000_000L));
            assertEquals(480, pipeline.stabilizeClipmapViewportHeight(1080, t0 + 150_000_000L));
            // Still within 300 ms debounce window at 1080 -> keeps 480.
            assertEquals(480, pipeline.stabilizeClipmapViewportHeight(1080, t0 + 400_000_000L));
            // Once settled at 1080 for >= 300 ms -> commits 1080 cleanly in one transition!
            assertEquals(1080, pipeline.stabilizeClipmapViewportHeight(1080, t0 + 460_000_000L));
        }
    }

    @Test
    void spyglassZoomDecouples360RingsTargetsFinalConeImmediatelyAndSuppressesZoomOutLerp() {
        float base70P11 = ClientFramePipeline.baselineRingAbsProjM11(70);
        assertEquals(FrameUniformsLayout.REFERENCE_FOCAL_P11, base70P11, 1e-4f);

        SpyglassZoomTracker tracker = new SpyglassZoomTracker();

        // 1) Normal play at static 50-deg narrow FOV (liveGain ~ 1.50) must NOT falsely activate
        // zoom!
        float base50P11 = ClientFramePipeline.baselineRingAbsProjM11(50);
        float base50Gain = FrameUniformsLayout.computeLodFocalGain(base50P11);
        tracker.update(false, base50P11, base50Gain, 1920, 1080);
        assertFalse(
                tracker.zoomAllowed(),
                "Static narrow user FOV must never falsely trigger Spyglass zoom");

        // 2) Tick 1 of holding Spyglass (scoping=true while FOV lerp is only at 2.0x): immediately
        // targets 10x narrow cone!
        tracker.update(true, base70P11, 2.0f, 1920, 1080);
        assertTrue(tracker.zoomAllowed());
        assertTrue(
                tracker.effectiveZoomGain() >= 10.0f,
                "Holding Spyglass must target final 10x gain immediately");
        assertTrue(tracker.targetAbsProjM11() >= base70P11 * 9.9f);
        assertTrue(
                tracker.stage1ConeCosThreshold() > 0.985,
                "16:9 10x Spyglass target cone must stay tightly focused around crosshair");

        // 3) Releasing Spyglass (scoping=false while zoom-out FOV lerp is still 7.0x -> 3.0x ->
        // 1.5x):
        //    MUST disable zoom IMMEDIATELY on frame 1 of release with zero wasted intermediate
        // refinement!
        tracker.update(false, base70P11, 7.0f, 1920, 1080);
        assertFalse(
                tracker.zoomAllowed(),
                "Releasing Spyglass must disable zoom immediately even at 7x lerp");
        tracker.update(false, base70P11, 3.0f, 1920, 1080);
        assertFalse(tracker.zoomAllowed(), "Zoom-out cooldown must ignore decaying 3x lerp");
        tracker.update(false, base70P11, 1.5f, 1920, 1080);
        assertFalse(tracker.zoomAllowed(), "Zoom-out cooldown must ignore decaying 1.5x lerp");
        tracker.update(false, base70P11, 1.0f, 1920, 1080);
        assertFalse(tracker.zoomAllowed());

        // 4) Third-party FOV zoom mod (scoping=false): activates on ramp-up, immediately
        // deactivates on zoom-out drop!
        tracker.update(false, base70P11, 3.0f, 1920, 1080);
        assertTrue(tracker.zoomAllowed());
        tracker.update(false, base70P11, 6.0f, 1920, 1080);
        assertTrue(tracker.zoomAllowed());
        tracker.update(false, base70P11, 4.5f, 1920, 1080);
        assertFalse(
                tracker.zoomAllowed(),
                "Third-party FOV zoom mod releasing must suppress zoom-out tail");
    }

    @Test
    void streamingFreezeDefersChunkUnloadsAndResetsCleanlyOnWorldUnload() {
        VoxelCControlController ctrl =
                new VoxelCControlController(ConfigTable.defaults(), TestHostPorts.noopHooks());
        try (ClientFramePipeline pipeline =
                new ClientFramePipeline(
                        ctrl,
                        TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                        new TerrainCoordinator(),
                        StubShaderCompilerBackend::new,
                        System::nanoTime)) {
            assertFalse(ctrl.streamingFreezeState().isFrozen());
            ctrl.streamingFreezeState().freeze(16.0, 80.0, -32.0, 10L);
            assertTrue(ctrl.streamingFreezeState().isFrozen());

            pipeline.onChunkColumnEvicted(5, -7);
            pipeline.onChunkColumnEvicted(5, -7);
            assertEquals(1, ctrl.streamingFreezeState().deferredUnloadCount());

            pipeline.frameContext().setStreamingFreeze(true, 16.0, 80.0, -32.0);
            assertTrue(pipeline.frameContext().streamingFrozen());
            assertEquals(16.0, pipeline.frameContext().freezeOriginX());
            pipeline.frameContext().endFrame();
            assertFalse(pipeline.frameContext().streamingFrozen());

            pipeline.resetGpuAndVisibility(true);
            assertFalse(ctrl.streamingFreezeState().isFrozen());
            assertEquals(0, ctrl.streamingFreezeState().deferredUnloadCount());
        }
    }

    @Test
    void frameContextTracksAndResetsStage1CpuNanosForFullFrameAccounting() {
        FrameContext ctx = new FrameContext();
        assertEquals(0L, ctx.stage1CpuNanos());
        ctx.setStage1CpuNanos(2_500_000L);
        assertEquals(2_500_000L, ctx.stage1CpuNanos());
        ctx.setStage1CpuNanos(-42L);
        assertEquals(0L, ctx.stage1CpuNanos(), "Negative Stage 1 nanos must clamp cleanly to 0");
        ctx.setStage1CpuNanos(3_750_000L);
        ctx.markStage2Executed(8.33, 4.25);
        assertEquals(4.25, ctx.cpuTotalMs(), 1e-9);
        ctx.beginFrame(2L, 1280, 720, false, DebugViewMode.SHADED, false, 1.0f);
        assertEquals(
                0L, ctx.stage1CpuNanos(), "beginFrame must clear prior frame Stage 1 CPU nanos");
        assertTrue(Double.isNaN(ctx.cpuTotalMs()), "beginFrame must reset cpuTotalMs to NaN");
    }

    @Test
    void renderOwnershipStateMachineAndFine1mDiskCapConfigWiringHold() {
        assertEquals(
                RenderOwnership.PAUSED,
                RenderOwnership.resolve(
                        DebugViewMode.SHADED, true, true, false, true, true, false));
        assertEquals(
                RenderOwnership.PAUSED,
                RenderOwnership.resolve(
                        DebugViewMode.SHADED, true, true, false, true, false, true));
        assertEquals(
                RenderOwnership.VANILLA,
                RenderOwnership.resolve(DebugViewMode.OFF, true, true, false, true, false, false));
        assertEquals(
                RenderOwnership.BOOTSTRAP,
                RenderOwnership.resolve(
                        DebugViewMode.SHADED, true, true, false, false, false, false));
        assertEquals(
                RenderOwnership.TAKEOVER,
                RenderOwnership.resolve(
                        DebugViewMode.SHADED, true, true, false, true, false, false));
        assertEquals(
                RenderOwnership.DIFF,
                RenderOwnership.resolve(
                        DebugViewMode.SHADED, true, true, true, true, false, false));
        assertTrue(RenderOwnership.TAKEOVER.shortCircuitsVanillaCompile());
        assertFalse(RenderOwnership.DIFF.shortCircuitsVanillaCompile());
        assertFalse(RenderOwnership.BOOTSTRAP.shortCircuitsVanillaCompile());

        ConfigTable cfg = ConfigTable.defaults();
        cfg.setInt(ConfigKey.LOD_FINE_1M_DISK_CAP_MIB, 512, ConfigKey.LAYER_SESSION);
        VoxelCControlController ctrl = new VoxelCControlController(cfg, TestHostPorts.noopHooks());
        try (ClientFramePipeline pipeline =
                new ClientFramePipeline(
                        ctrl,
                        TestHostPorts.fakeGraphicsPort(true, true, 0x100L, 0x200L),
                        new TerrainCoordinator(),
                        StubShaderCompilerBackend::new,
                        System::nanoTime)) {
            assertTrue(
                    pipeline.vclodDiskCache().isRequireMaterialPaletteAdapter(),
                    "ClientFramePipeline init must enable strict production palette-adapter gate on VclodRegionDiskCache");
            assertEquals(
                    512L * 1024L * 1024L,
                    pipeline.vclodDiskCache().fine1mBudgetBytes(),
                    "ClientFramePipeline init must wire ConfigKey.LOD_FINE_1M_DISK_CAP_MIB into VclodRegionDiskCache");
            cfg.setInt(ConfigKey.LOD_FINE_1M_DISK_CAP_MIB, 2048, ConfigKey.LAYER_SESSION);
            pipeline.onConfigChanged(cfg);
            assertEquals(
                    2048L * 1024L * 1024L,
                    pipeline.vclodDiskCache().fine1mBudgetBytes(),
                    "ClientFramePipeline.onConfigChanged must refresh VclodRegionDiskCache fine1m budget live");
        }
    }

    @Test
    void pipelineTelemetryStateTracksThreadCpuVsWallSplitWithoutAlteringWallAccounting() {
        long[] fakeThreadCpu = {10_000_000L};
        PipelineTelemetryState state = new PipelineTelemetryState(0L, () -> fakeThreadCpu[0]);
        FrameContext ctx = new FrameContext();

        for (int i = 0; i < 20; i++) {
            long baseWall = (i + 1) * 16_000_000L;
            ctx.beginFrame(i + 1L, 1280, 720, false, DebugViewMode.SHADED, false, i * 0.016f);
            state.beginStage1Timing(baseWall);
            // Simulate 400 us Stage 1 thread CPU inside 1.0 ms Stage 1 wall clock (600 us OS
            // preemption)
            fakeThreadCpu[0] += 400_000L;
            state.endStage1Timing(ctx, baseWall + 1_000_000L);
            assertEquals(
                    1_000_000L,
                    ctx.stage1CpuNanos(),
                    "Wall Stage 1 accounting must remain unchanged");

            long stage2Start = baseWall + 2_000_000L;
            state.beginStage2Timing(stage2Start, false);
            // Simulate 300 us Stage 2 thread CPU inside 0.8 ms Stage 2 wall clock
            fakeThreadCpu[0] += 300_000L;
            double wallTotalMs = state.endStage2Timing(ctx, stage2Start, stage2Start + 800_000L);
            assertEquals(
                    1.8, wallTotalMs, 1e-6, "cpuTotalMs must remain pure wall-clock Stage1+Stage2");
            state.recordStageSplit(ctx.stage1CpuNanos(), wallTotalMs);
        }

        String summary = state.buildStageSplitSummaryOrNull();
        assertNotNull(summary);
        assertTrue(summary.contains("stage1[p50=1.000ms, p99=1.000ms, max=1.000ms]"), summary);
        assertTrue(summary.contains("stage2[p50=0.800ms, p99=0.800ms, max=0.800ms]"), summary);
        assertTrue(summary.contains("threadCpu[p50=0.700ms, p99=0.700ms, max=0.700ms]"), summary);
        assertTrue(summary.contains("vs wall[p50=1.800ms, p99=1.800ms, max=1.800ms]"), summary);

        state.resetWorldResidency();
        assertNull(
                state.buildStageSplitSummaryOrNull(),
                "resetWorldResidency must clear diagnostic ring");

        PipelineTelemetryState unsupported = new PipelineTelemetryState(0L, null);
        for (int i = 0; i < 16; i++) {
            unsupported.recordStageSplit(500_000L, 1.0);
        }
        String unsupportedSummary = unsupported.buildStageSplitSummaryOrNull();
        assertNotNull(unsupportedSummary);
        assertTrue(unsupportedSummary.contains("threadCpu[unsupported]"), unsupportedSummary);
        assertTrue(
                unsupportedSummary.contains("vs wall[p50=1.000ms, p99=1.000ms, max=1.000ms]"),
                unsupportedSummary);
    }
}
