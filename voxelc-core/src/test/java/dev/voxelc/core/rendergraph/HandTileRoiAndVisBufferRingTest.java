package dev.voxelc.core.rendergraph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.GpuPassId;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.testutil.RecordingRenderGraphCommandSink;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

/**
 * Pure-Java unit tests for Stage 1 Phase 2 Task 3: {@link HandTileRoi} AABB projection + near-plane
 * clipping, ROI-scoped dispatches for {@code hand_clear}, {@code hand_blit_general}, {@code
 * hand_debug_blit} (F8 ghosting guard), and {@code hand_raster_translucent}, dual-slot {@code
 * visBufferRing} barrier decoupling, and retirement of {@code HAND_FAST_*}.
 */
final class HandTileRoiAndVisBufferRingTest {

    private static final ComputeOutputTarget TARGET =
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

    @Test
    void fromAabbComputesTightBottomRightTileRoiWithOneTilePad() {
        // Identity projection: x,y in [-1, 1] maps linearly to [0, width] x [0, height], w = 1.
        float[] identity = {
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        };
        // Bottom-right hand AABB in NDC: x in [0.5, 0.9], y in [0.5, 0.9] -> at 2560x1440 (80x45
        // tiles):
        // px in [1920, 2432] -> tiles [60, 76], py in [1080, 1368] -> tiles [33, 42] (+1 pad ->
        // [59..77] x [32..43]).
        HandTileRoi roi =
                HandTileRoi.fromAabb(
                        0.5f, 0.5f, 0.2f, 0.9f, 0.9f, 0.8f, identity, 2560, 1440, 0.02f);

        assertEquals(59, roi.minTileX());
        assertEquals(32, roi.minTileY());
        assertEquals(77, roi.maxTileX());
        assertEquals(43, roi.maxTileY());
        assertTrue(
                roi.tileCount() < 3600 / 8,
                "Tight hand ROI must cover < 12.5% of 1440p tiles, got " + roi.tileCount());
        assertEquals((roi.minTileY() << 16) | roi.minTileX(), roi.packedMin());
        assertEquals((roi.maxTileY() << 16) | roi.maxTileX(), roi.packedMax());

        // ByteBuffer overload matches float[] overload and rejects BIG_ENDIAN or out-of-bounds
        // offsets
        ByteBuffer leBuf = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < identity.length; i++) {
            leBuf.putFloat(i * 4, identity[i]);
        }
        assertEquals(
                roi,
                HandTileRoi.fromAabb(
                        0.5f, 0.5f, 0.2f, 0.9f, 0.9f, 0.8f, leBuf, 0, 2560, 1440, 0.02f));
        ByteBuffer beBuf = ByteBuffer.allocate(64).order(ByteOrder.BIG_ENDIAN);
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        HandTileRoi.fromAabb(
                                0.5f, 0.5f, 0.2f, 0.9f, 0.9f, 0.8f, beBuf, 0, 2560, 1440, 0.02f));
        assertThrows(
                IndexOutOfBoundsException.class,
                () ->
                        HandTileRoi.fromAabb(
                                0.5f, 0.5f, 0.2f, 0.9f, 0.9f, 0.8f, leBuf, 4, 2560, 1440, 0.02f));
    }

    @Test
    void fromAabbHandlesNearPlaneCrossingConservatively() {
        // Simple perspective-like column-major matrix: clip = (x, y, 0.5, -z)
        float[] persp = {
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 0f, -1f,
            0f, 0f, 0.5f, 0f
        };
        // Box crossing w = -z = 0.02 (from z = +0.5 behind camera to z = -1.0 in front)
        HandTileRoi roi =
                HandTileRoi.fromAabb(0.2f, 0.2f, -1.0f, 0.5f, 0.5f, 0.5f, persp, 1280, 720, 0.02f);
        assertTrue(roi.minTileX() >= 0 && roi.maxTileX() < 40);
        assertTrue(roi.minTileY() >= 0 && roi.maxTileY() < 23);
        assertTrue(roi.maxTileX() >= roi.minTileX() && roi.maxTileY() >= roi.minTileY());
    }

    @Test
    void handSubGraphDispatchesRoiScopedClearBlitAndDebugBlitWithoutWorldVisBufferBarrier() {
        assertFalse(
                Arrays.stream(ComputePassId.values())
                        .anyMatch(p -> p.name().startsWith("HAND_FAST")),
                "HAND_FAST_* ComputePassIds must be retired");

        RenderGraphExecutor executor = new RenderGraphExecutor(2560, 1440, false);
        RecordingRenderGraphCommandSink sink = new RecordingRenderGraphCommandSink();

        // World frame populates VIS_BUFFER (Curr slot) and shared scratch buffers
        executor.executeWorld(
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED,
                        64,
                        16,
                        0,
                        FramePassActivation.worldMask(
                                DebugViewMode.SHADED, true, 16, true, true, false),
                        false,
                        TARGET),
                sink);

        // Tight 10x10 tile HandTileRoi (~2.8% of 1440p)
        HandTileRoi tightRoi = new HandTileRoi(62, 30, 71, 39);

        // 1. Shaded mode: routes through unified ROI hand subgraph (never retired hand_fast_*)
        sink.reset();
        sink.setVisBufferHandle(0x20001L);
        executor.executeHand(
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED,
                        0,
                        24,
                        0,
                        FramePassActivation.handMask(DebugViewMode.SHADED, 24),
                        true,
                        TARGET,
                        tightRoi),
                sink);

        assertEquals(
                List.of(
                        "hand_pre_transfer",
                        "hand_clear",
                        "hand_quad_setup_dynamic",
                        "hand_tile_prefix_sum",
                        "hand_tile_scatter",
                        "hand_raster_larrabee",
                        "hand_raster_larrabee_cutout",
                        "hand_blit_general",
                        "hand_raster_translucent"),
                sink.executedPasses());
        assertTrue(sink.recordedTimestampPasses().contains(GpuPassId.HAND_SUBFRAME));

        // Dual visBufferRing decoupling: zero World -> Hand VIS_BUFFER barrier before hand_clear!
        assertNull(
                sink.findBufferBarrierOrNull("hand_clear", EngineGraphResource.VIS_BUFFER),
                "hand_clear writes Prev visBufferRing slot and must NOT wait on World Curr VIS_BUFFER");
        // Shared scratch buffers still synchronize World -> Hand!
        assertTrue(
                sink.findBufferBarrierOrNull("hand_clear", EngineGraphResource.TILE_COUNTS) != null,
                "hand_clear must still synchronize shared TILE_COUNTS against prior World passes");

        // Verify ROI-scoped dispatch sizes for hand_clear and hand_blit_general
        RecordingRenderGraphCommandSink.RecordedCommand clearDispatch =
                sink.findDispatch("hand_clear");
        assertEquals(
                tightRoi.clearWorkgroups(80 * 45),
                clearDispatch.arg0(),
                "hand_clear must dispatch ROI-scoped workgroups instead of full-screen 57,600 groups");
        RecordingRenderGraphCommandSink.RecordedCommand blitDispatch =
                sink.findDispatch("hand_blit_general");
        assertEquals(tightRoi.blit8x8WorkgroupsX(), blitDispatch.arg0());
        assertEquals(tightRoi.blit8x8WorkgroupsY(), blitDispatch.arg1());

        // 2. F8 Debug mode (REVERSED_Z_DEPTH): hand_debug_blit must also be strictly ROI-scoped (0
        // ghosting!)
        sink.reset();
        executor.executeHand(
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.REVERSED_Z_DEPTH,
                        0,
                        24,
                        0,
                        FramePassActivation.handMask(DebugViewMode.REVERSED_Z_DEPTH, 24),
                        true,
                        TARGET,
                        tightRoi),
                sink);
        assertTrue(sink.executedPasses().contains("hand_debug_blit"));
        RecordingRenderGraphCommandSink.RecordedCommand debugDispatch =
                sink.findDispatch("hand_debug_blit");
        assertEquals(
                tightRoi.blit8x8WorkgroupsX(),
                debugDispatch.arg0(),
                "hand_debug_blit must dispatch strictly over HandTileRoi X to prevent F8 Prev-slot ghosting");
        assertEquals(
                tightRoi.blit8x8WorkgroupsY(),
                debugDispatch.arg1(),
                "hand_debug_blit must dispatch strictly over HandTileRoi Y to prevent F8 Prev-slot ghosting");
    }
}
