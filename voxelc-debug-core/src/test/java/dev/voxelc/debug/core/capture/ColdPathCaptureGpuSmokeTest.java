package dev.voxelc.debug.core.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.vulkan.runtime.BackendStrategyBundle;
import dev.voxelc.core.vulkan.runtime.FrameDispatchRequest;
import dev.voxelc.core.vulkan.runtime.HandSubFrameRequest;
import dev.voxelc.core.vulkan.runtime.ViewportResourceSet;
import dev.voxelc.core.vulkan.runtime.VulkanFrameExecutor;
import dev.voxelc.debug.core.repro.HeadlessVulkanContext;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lwjgl.vulkan.VK10;

/**
 * L3 real-GPU headless Vulkan smoke test for {@code voxelc-debug-core}: executes World + Hand
 * frames with cold-path {@code STAGE_STRIP} capture, N+3 readback, {@link PassArtifactDecoder}, and
 * verifies 0 {@code VK_LAYER_KHRONOS_validation} errors and 0 VMA staging leaks.
 */
@Tag("gpu")
final class ColdPathCaptureGpuSmokeTest {

    @TempDir Path tempDir;

    @Test
    void coldPathStageStripWorldAndHandCapturePassesVvlAndVmaZeroLeak() throws Exception {
        try (HeadlessVulkanContext ctx =
                HeadlessVulkanContext.create(
                        "VoxelC-DebugCore-CaptureSmoke",
                        32,
                        32,
                        SharedTestShaderCompiler.backend())) {
            ViewportResourceSet vr = ctx.viewportResources();
            BackendStrategyBundle strategies =
                    BackendStrategyBundle.assemble(BackendProfile.IMR_SSBO_MINMAX);
            FrameDispatchRequest.ExternalTextures emptyExt =
                    new FrameDispatchRequest.ExternalTextures(
                            0L, 0L, 0L, 0L, ctx.bindless().descriptorSet());

            // Frame 0: prime persistent viewport images
            ctx.beginCommands();
            VK10.vkCmdFillBuffer(ctx.commandBuffer(), ctx.dummyDynBuf().buffer(), 0L, 256L, 0);
            ctx.emitTransferToComputeBarrier();
            ctx.runtime().beginFrameSlots(0L);
            VulkanFrameExecutor.recordFrame(
                    FrameDispatchRequest.builder()
                            .cmd(ctx.commandBuffer())
                            .pipelines(ctx.pipelines())
                            .runtime(ctx.runtime())
                            .mode(DebugViewMode.SHADED)
                            .activeSectionSlots(0)
                            .uniforms(
                                    HeadlessVulkanContext.defaultFrameUniforms(
                                            vr.sizing().hiZMipCount(), 0),
                                    HeadlessVulkanContext.defaultShadingUniforms(),
                                    HeadlessVulkanContext.defaultSkyCloudUniforms())
                            .externalTextures(emptyExt)
                            .dynamicStream(
                                    new FrameDispatchRequest.DynamicStreamInput(
                                            ctx.dummyDynBuf().buffer(), 0, 0, false))
                            .outputTarget(
                                    vr.toComputeOutputTarget(
                                            false, ComputeOutputTarget.ColorPrecision.LDR_RGBA8))
                            .strategies(strategies)
                            .build());
            ctx.submitAndWait();

            int allocsBeforeCapture = ctx.vmaAllocationCount();

            // Frame 1: armed STAGE_STRIP World + Hand capture
            try (FrameCaptureCoordinator coordinator =
                    FrameCaptureCoordinator.forVmaAllocator(ctx.runtime().allocatorHandle())) {
                var future =
                        coordinator.armCapture(CaptureRequest.stageStrip("debug-core-smoke", true));
                ComputeOutputTarget steady =
                        vr.toComputeOutputTarget(
                                true, ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
                ByteBuffer frame1 =
                        HeadlessVulkanContext.defaultFrameUniforms(vr.sizing().hiZMipCount(), 1);
                ByteBuffer handFrame =
                        HeadlessVulkanContext.defaultFrameUniforms(vr.sizing().hiZMipCount(), 0);

                ctx.beginCommands();
                ctx.runtime().beginFrameSlots(1L);
                coordinator.beginWorldFrame(
                        1L, ctx.commandBuffer(), ctx.runtime(), vr.sizing(), steady);
                VulkanFrameExecutor.recordFrame(
                        FrameDispatchRequest.builder()
                                .cmd(ctx.commandBuffer())
                                .pipelines(ctx.pipelines())
                                .runtime(ctx.runtime())
                                .mode(DebugViewMode.SHADED)
                                .activeSectionSlots(0)
                                .uniforms(
                                        frame1,
                                        HeadlessVulkanContext.defaultShadingUniforms(),
                                        HeadlessVulkanContext.defaultSkyCloudUniforms())
                                .externalTextures(emptyExt)
                                .dynamicStream(
                                        new FrameDispatchRequest.DynamicStreamInput(
                                                ctx.dummyDynBuf().buffer(), 0, 0, false))
                                .outputTarget(steady)
                                .strategies(strategies)
                                .build());
                coordinator.endWorldFrame(1L, ctx.runtime());

                coordinator.beginHandSubFrame(
                        1L, ctx.commandBuffer(), ctx.runtime(), vr.sizing(), steady);
                VulkanFrameExecutor.recordHandSubFrame(
                        HandSubFrameRequest.builder()
                                .cmd(ctx.commandBuffer())
                                .pipelines(ctx.pipelines())
                                .runtime(ctx.runtime())
                                .mode(DebugViewMode.SHADED)
                                .uniforms(handFrame, HeadlessVulkanContext.defaultShadingUniforms())
                                .externalTextures(emptyExt)
                                .dynamicStream(ctx.dummyDynBuf().buffer(), 0, 1)
                                .outputTarget(steady)
                                .strategies(strategies)
                                .build());
                coordinator.endHandSubFrame(1L, ctx.runtime());
                ctx.submitAndWait();

                assertFalse(future.isDone());
                coordinator.pollCompleted(4L);
                assertTrue(future.isDone());
                CaptureSnapshot snap = future.join();
                assertNotNull(snap.stageColor(CaptureStage.AFTER_TRANSLUCENT));
                assertNotNull(snap.stageColor(CaptureStage.AFTER_HAND));
                assertNotNull(snap.visBufferBytes());
                assertNotNull(snap.hiZMipBytes());
                assertTrue(snap.phase1Buffers().containsKey(EngineGraphResource.SETUP_COUNT_BUF));
                assertTrue(
                        snap.handBuffers().containsKey(EngineGraphResource.SETUP_COUNT_BUF),
                        "Hand sub-frame counters must be captured in handBuffers");
                assertTrue(
                        snap.handBuffers().containsKey(EngineGraphResource.TILE_TOTAL_COUNTS),
                        "Hand sub-frame tile counts must be captured in handBuffers");
                assertTrue(
                        snap.worldSubPassTimingsMs().containsKey("world_clear"),
                        "World sub-pass GPU timestamps must include world_clear: "
                                + snap.worldSubPassTimingsMs());
                assertTrue(
                        snap.worldSubPassTimingsMs().containsKey("phase1_raster_larrabee"),
                        "World sub-pass GPU timestamps must split phase1_raster_larrabee: "
                                + snap.worldSubPassTimingsMs());
                assertTrue(
                        snap.worldSubPassTimingsMs().containsKey("phase1_raster_larrabee_cutout"),
                        "World sub-pass GPU timestamps must split phase1_raster_larrabee_cutout: "
                                + snap.worldSubPassTimingsMs());
                assertTrue(
                        snap.handSubPassTimingsMs().containsKey("hand_clear"),
                        "Hand sub-pass GPU timestamps must include hand_clear: "
                                + snap.handSubPassTimingsMs());
                assertTrue(
                        snap.handSubPassTimingsMs().containsKey("hand_quad_setup_dynamic"),
                        "Hand sub-pass GPU timestamps must include hand_quad_setup_dynamic: "
                                + snap.handSubPassTimingsMs());
                assertTrue(
                        snap.handSubPassTimingsMs().containsKey("hand_blit_general"),
                        "Hand sub-pass GPU timestamps must include hand_blit_general: "
                                + snap.handSubPassTimingsMs());

                CaptureDirectoryManager dirMgr = new CaptureDirectoryManager(tempDir, 5);
                PassArtifactDecoder.ArtifactManifest manifest =
                        FrameCaptureCoordinator.writeArtifactsToDirectory(snap, dirMgr);
                assertTrue(Files.isRegularFile(manifest.outputDir().resolve("vis_prim.png")));
                assertTrue(Files.isRegularFile(manifest.outputDir().resolve("vis_stream.png")));
                assertTrue(Files.isRegularFile(manifest.outputDir().resolve("hiz_mips.png")));
                assertTrue(Files.isRegularFile(manifest.outputDir().resolve("counters.json")));
                String countersJson =
                        Files.readString(manifest.outputDir().resolve("counters.json"));
                assertTrue(countersJson.contains("\"worldSubPassTimingsMs\""), countersJson);
                assertTrue(countersJson.contains("\"hand\""), countersJson);
                assertTrue(countersJson.contains("\"handSubPassTimingsMs\""), countersJson);
                coordinator.pollCompleted(7L);
            }

            assertEquals(
                    allocsBeforeCapture,
                    ctx.vmaAllocationCount(),
                    "Capture staging pool must leak 0 VMA allocations after coordinator close");
            assertEquals(
                    List.of(),
                    ctx.vvlErrors(),
                    "Cold-path World+Hand capture must produce 0 VK_LAYER_KHRONOS_validation errors");
        }
    }
}
