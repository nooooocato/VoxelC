package dev.voxelc.core.rendergraph;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.testutil.RecordingRenderGraphCommandSink;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests verifying {@link RenderGraphExecutor} dispatches passes strictly from
 * {@link FramePassActivation} bitmasks via slimmed {@link RenderGraphExecutor.ExecutionParams}.
 */
class RenderGraphExecutorTest {

    @Test
    void executeWorldAndHandRespectActivePassMaskAndPhase2StageBit() {
        RenderGraphExecutor executor = new RenderGraphExecutor(1280, 720, false);
        ComputeOutputTarget target = ComputeOutputTarget.externalDirect(
                1001L, 1002L, 1003L, 1004L,
                VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        RecordingRenderGraphCommandSink sink = new RecordingRenderGraphCommandSink();

        long fullWorldMask = FramePassActivation.worldMask(DebugViewMode.SHADED, true, 8, true, true, true);
        executor.executeWorld(
                new RenderGraphExecutor.ExecutionParams(DebugViewMode.SHADED, 16, 8, 0, fullWorldMask, false, target),
                sink);
        assertTrue(sink.executedPasses().contains("phase1_quad_setup_general"));
        assertTrue(sink.executedPasses().contains("phase2_transfer"));
        assertTrue(sink.executedPasses().contains("phase2_quad_setup_general"));
        assertTrue(sink.executedPasses().contains("seed_vanilla_solid"));
        assertTrue(sink.executedPasses().contains("env_sky_clouds"));
        assertFalse(sink.executedPasses().contains("debug_blit"));

        sink.reset();
        long noPhase2NoSkyMask = FramePassActivation.worldMask(DebugViewMode.SHADED, false, 0, false, false, false);
        executor.executeWorld(
                new RenderGraphExecutor.ExecutionParams(DebugViewMode.SHADED, 16, 0, 0, noPhase2NoSkyMask, true, target),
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
                new RenderGraphExecutor.ExecutionParams(DebugViewMode.SHADED, 0, 4, 0, handMask, true, target),
                sink);
        assertTrue(sink.executedPasses().contains("hand_clear"));
        assertTrue(sink.executedPasses().contains("hand_quad_setup_dynamic"));
        assertTrue(sink.executedPasses().contains("hand_blit_general"));
        assertTrue(sink.executedPasses().contains("hand_raster_translucent"));
        assertFalse(sink.executedPasses().contains("hand_debug_blit"));
    }
}
