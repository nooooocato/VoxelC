package dev.voxelc.adapter.render;

import dev.voxelc.adapter.TestHostPorts;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.backend.SkyAndCloudExtractor;
import dev.voxelc.adapter.backend.vulkan.RenderpearlResolveBridge;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.dynamic.DynamicFrameCaptureSession;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.core.config.TerrainConfig;
import dev.voxelc.testutil.StubShaderCompilerBackend;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Focused unit tests for P1 flattened pipeline contracts:
 * <ul>
 *   <li>{@link FrameContext} zero-alloc reuse of {@link Matrix4f} projections &amp; current-frame frustum planes</li>
 *   <li>Stage 0 frame-boundary atlas diff detection running strictly before Stage 1 capture</li>
 *   <li>Single-drain tracking ({@code sectionsDrainedThisFrame}) &amp; Stage 2 Frame-0 fallback flag</li>
 *   <li>{@link GpuRenderSession#onConfigChanged(TerrainConfig)} replacing shadow-field diff</li>
 * </ul>
 */
final class ClientFramePipelineAndContextTest {

    @Test
    void frameContextReusesMatricesAndFrustumPlaneBufferAndComputesCurrentFramePlanes() {
        FrameContext ctx = new FrameContext();
        float[] planesRef = ctx.frustumPlanes();

        Matrix4f proj1 = new Matrix4f().perspective((float) Math.toRadians(70.0), 16f / 9f, 0.05f, 256f, true);
        Matrix4f proj2 = new Matrix4f().perspective((float) Math.toRadians(90.0), 16f / 9f, 0.05f, 512f, true);
        Matrix4f hud1 = new Matrix4f().perspective((float) Math.toRadians(60.0), 16f / 9f, 0.05f, 32f, true);
        Matrix4f hud2 = new Matrix4f().perspective((float) Math.toRadians(75.0), 16f / 9f, 0.05f, 64f, true);

        ctx.captureLevelProjection(proj1);
        Matrix4f levelRef = ctx.levelProjectionOrNull();
        ctx.captureLevelProjection(proj2);
        assertSame(levelRef, ctx.levelProjectionOrNull(),
                "captureLevelProjection must mutate reusable Matrix4f in place");
        assertEquals(proj2, ctx.levelProjectionOrNull());

        ctx.captureHudProjectionMatrix(hud1);
        Matrix4f hudRef = ctx.hudProjectionOrNull();
        ctx.captureHudProjectionMatrix(hud2);
        assertSame(hudRef, ctx.hudProjectionOrNull(),
                "captureHudProjectionMatrix must mutate reusable Matrix4f in place");
        assertEquals(hud2, ctx.hudProjectionOrNull());

        Matrix4f rev1 = RenderpearlCameraExtractor.ensureReversedZProjection(proj1);
        Matrix4f rev2 = RenderpearlCameraExtractor.ensureReversedZProjection(proj2);
        var frame1 = new RenderpearlCameraExtractor.CapturedCameraFrame(
                rev1, 0, 64, 0, 1280, 720,
                0.5f, 0.6f, 0.7f, 1.0f, 10, 100, 10, 100, 100, 200, 256);
        var frame2 = new RenderpearlCameraExtractor.CapturedCameraFrame(
                rev2, 16, 64, -32, 1280, 720,
                0.5f, 0.6f, 0.7f, 1.0f, 10, 100, 10, 100, 100, 200, 512);

        ctx.setCameraFrame(frame1);
        assertTrue(ctx.hasFrustumPlanes());
        assertSame(planesRef, ctx.frustumPlanes());
        float[] expected1 = RenderpearlCameraExtractor.extractReversedZFrustumPlanes(rev1);
        assertArrayEquals(expected1, ctx.frustumPlanes(), 1e-6f);

        ctx.setCameraFrame(frame2);
        assertSame(planesRef, ctx.frustumPlanes(), "frustumPlanes array must be reused across frames");
        float[] expected2 = RenderpearlCameraExtractor.extractReversedZFrustumPlanes(rev2);
        assertArrayEquals(expected2, ctx.frustumPlanes(), 1e-6f);
        assertNotEquals(expected1[0], expected2[0], 1e-5f,
                "Frustum planes must immediately reflect current-frame camera projection (not 1-frame stale)");

        // Verify Stage 1 -> Stage 2 -> Stage 4 drain flag lifecycle
        ctx.beginFrame(1L, 1280, 720, false, DebugViewMode.SHADED, false, 1.0f);
        assertFalse(ctx.sectionsDrainedThisFrame());
        ctx.markSectionsDrained();
        assertTrue(ctx.sectionsDrainedThisFrame());
        ctx.updateExecutionMetadata(1280, 720, DebugViewMode.SHADED, false, 1.01f);
        assertTrue(ctx.sectionsDrainedThisFrame(),
                "Stage 2 metadata refresh must preserve Stage 1 sectionsDrainedThisFrame to avoid double drain");
        ctx.endFrame();
        assertFalse(ctx.sectionsDrainedThisFrame(),
                "Stage 4 endFrame must reset sectionsDrainedThisFrame for next frame");
    }

    @Test
    void stage0AtlasDiffFiresStrictlyAtFrameBoundaryBeforeStage1FramePreparation() {
        AtomicReference<HostGraphicsPort.SamplerImageHandles> atlasRef =
                new AtomicReference<>(new HostGraphicsPort.SamplerImageHandles(0x1000L, 0x2000L));
        List<String> events = new ArrayList<>();
        AtomicInteger reloadCount = new AtomicInteger();

        TerrainConfig config = new TerrainConfig();
        config.setViewMode(DebugViewMode.SHADED);
        VoxelCControlController controller = new VoxelCControlController(config, TestHostPorts.noopHooks());
        ResourcePackAssetContext assets = ResourcePackAssetContext.createDefault();
        SectionCompileHooks hooks = new SectionCompileHooks();
        SkyAndCloudExtractor skyExtractor = new SkyAndCloudExtractor();
        ShaderPipelineManager shaderMgr = new ShaderPipelineManager(
                StubShaderCompilerBackend::new, System::nanoTime, null, assets::activeLodTable);
        GpuRenderSession gpuSession = new GpuRenderSession(
                hooks, skyExtractor, assets, new RenderpearlResolveBridge());

        try (ClientFramePipeline pipeline = new ClientFramePipeline(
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
                // Must fire strictly BEFORE Stage 1 marks frame prepared or increments frameIndex for the new frame!
                assertFalse(pipeline.frameContext().isStage1Prepared(),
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
            assertFalse(pipeline.frameContext().sectionsDrainedThisFrame(),
                    "Frame 0 without live GPU arena leaves sectionsDrainedThisFrame=false so Stage 2 can catch up");
            pipeline.onEndWorldRender();

            // Atlas VkImageView changes (F3+T) -> next frame's Stage 0 catches it BEFORE Stage 1 starts.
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
            TerrainConfig config = new TerrainConfig();
            config.setTwoPhaseHiZEnabled(true);
            session.onConfigChanged(config);
            session.setHiZPyramidPrimedForTest(true);

            // Turning OFF -> ON resets hiZPyramidPrimed cleanly without per-frame shadow diff fields.
            config.setTwoPhaseHiZEnabled(false);
            session.onConfigChanged(config);
            assertTrue(session.isHiZPyramidPrimedForTest(),
                    "Turning twoPhaseHiZ off should not require priming reset yet");

            config.setTwoPhaseHiZEnabled(true);
            session.onConfigChanged(config);
            assertFalse(session.isHiZPyramidPrimedForTest(),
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
}
