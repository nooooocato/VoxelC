package dev.voxelc.core.rendergraph;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.RenderStageId;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.testutil.RecordingRenderGraphCommandSink;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

/**
 * Unit tests verifying {@link RenderGraphExecutor} dispatches passes strictly from {@link
 * FramePassActivation} bitmasks via slimmed {@link RenderGraphExecutor.ExecutionParams}.
 */
class RenderGraphExecutorTest {

    @Test
    void executeWorldAndHandRespectActivePassMaskAndPhase2StageBit() {
        RenderGraphExecutor executor = new RenderGraphExecutor(1280, 720, false);
        ComputeOutputTarget target =
                ComputeOutputTarget.externalDirect(
                        1001L,
                        1002L,
                        1003L,
                        1004L,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        RecordingRenderGraphCommandSink sink = new RecordingRenderGraphCommandSink();

        long fullWorldMask =
                FramePassActivation.worldMask(DebugViewMode.SHADED, true, 8, true, true, true);
        executor.executeWorld(
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED, 16, 8, 0, fullWorldMask, false, target),
                sink);
        assertTrue(sink.executedPasses().contains("phase1_quad_setup_general"));
        assertTrue(sink.executedPasses().contains("phase2_transfer"));
        assertTrue(sink.executedPasses().contains("phase2_quad_setup_general"));
        assertTrue(sink.executedPasses().contains("seed_vanilla_solid"));
        assertTrue(sink.executedPasses().contains("env_sky_clouds"));
        assertFalse(sink.executedPasses().contains("debug_blit"));

        sink.reset();
        long noPhase2NoSkyMask =
                FramePassActivation.worldMask(DebugViewMode.SHADED, false, 0, false, false, false);
        executor.executeWorld(
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED, 16, 0, 0, noPhase2NoSkyMask, true, target),
                sink);
        assertFalse(sink.executedPasses().contains("phase1_quad_setup_general"));
        assertFalse(sink.executedPasses().contains("phase2_transfer"));
        assertFalse(sink.executedPasses().contains("phase2_quad_setup"));
        assertFalse(sink.executedPasses().contains("blit_general"));
        assertFalse(sink.executedPasses().contains("env_sky_clouds"));
        assertTrue(sink.executedPasses().contains("blit_voxel"));

        sink.reset();
        long handMask = FramePassActivation.handMask(DebugViewMode.SHADED, 4);
        executor.executeHand(
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED, 0, 4, 0, handMask, true, target),
                sink);
        assertTrue(sink.executedPasses().contains("hand_clear"));
        assertTrue(sink.executedPasses().contains("hand_quad_setup_dynamic"));
        assertTrue(sink.executedPasses().contains("hand_blit_general"));
        assertTrue(sink.executedPasses().contains("hand_raster_translucent"));
        assertFalse(sink.executedPasses().contains("hand_debug_blit"));
    }

    @Test
    void shouldExecutePassHonorsCustomPassConditionAlongsideComputePassMask() {
        ComputeOutputTarget target =
                ComputeOutputTarget.externalDirect(
                        1001L,
                        1002L,
                        1003L,
                        1004L,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        RenderPassSpec gatedSpec =
                new RenderPassSpec(
                        "custom_gated_sky",
                        RenderStageId.DEFERRED_LIGHTING,
                        HookPoint.AFTER,
                        10,
                        false,
                        true,
                        DispatchRule.FullScreen8x8.INSTANCE,
                        List.of(),
                        RenderPassSpec.ExecutionKind.COMPUTE,
                        (p, _) -> p.activeSectionSlots() > 0,
                        RenderPassSpec.PushConstantBinding.NONE,
                        ComputePassId.ENV_SKY_CLOUDS,
                        null,
                        null);
        long skyActiveMask =
                FramePassActivation.worldMask(DebugViewMode.SHADED, false, 0, false, true, false);
        RenderGraphExecutor.ExecutionParams zeroSections =
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED, 0, 0, 0, skyActiveMask, true, target);
        RenderGraphExecutor.ExecutionParams withSections =
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED, 4, 0, 0, skyActiveMask, true, target);

        assertFalse(
                RenderGraphExecutor.shouldExecutePass(gatedSpec, zeroSections, false),
                "Custom PassCondition returning false must gate pass even when ComputePassId bit is active");
        assertTrue(RenderGraphExecutor.shouldExecutePass(gatedSpec, withSections, false));
    }
}
