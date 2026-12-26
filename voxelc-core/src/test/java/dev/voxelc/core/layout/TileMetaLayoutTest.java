package dev.voxelc.core.layout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.FramePassActivation;
import dev.voxelc.core.rendergraph.RenderGraphExecutor;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.testutil.RecordingRenderGraphCommandSink;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

/**
 * Pure-Java unit tests for Stage 1 Phase 3 Task 1: {@link TileMetaLayout} 16-byte {@code std430}
 * binary contract ({@code payloadLo32} in word3, {@code payloadHi8} in word0[31:24]), {@code
 * swizzleQuad8x4(0..63)} bijection + 2x2 quad / 8x4 subblock invariants, and {@code tile_classify
 * -> blit_voxel / blit_general} RenderGraph indirect dispatch wiring.
 */
final class TileMetaLayoutTest {

    @Test
    void tileMetaLayoutIsExact16BytesWithPayloadHi8InWord0AndPayloadLo32InWord3() {
        assertEquals(16, TileMetaLayout.BYTE_SIZE);
        assertEquals(16, TileMetaLayout.ALIGNMENT);
        assertEquals(0, TileMetaLayout.OFFSET_WORD0);
        assertEquals(4, TileMetaLayout.OFFSET_WORD1);
        assertEquals(8, TileMetaLayout.OFFSET_MIN_REV_Z_BITS);
        assertEquals(12, TileMetaLayout.OFFSET_UNIFORM_PAYLOAD_LO32);

        int flags = TileMetaLayout.FLAG_HAS_VOXEL | TileMetaLayout.FLAG_UNIFORM_VOXEL_PRIM;
        int payloadHi8 = 0xB7;
        int payloadLo32 = 0xDEADBEEF;
        int minRevZBits = Float.floatToRawIntBits(0.25f);
        TileMetaLayout.TileMeta meta =
                TileMetaLayout.TileMeta.of(319, 179, flags, payloadHi8, minRevZBits, payloadLo32);

        assertEquals(319, meta.tile8x8X());
        assertEquals(179, meta.tile8x8Y());
        assertEquals(flags, meta.flags());
        assertEquals(payloadHi8, meta.uniformPayloadHi8());
        assertEquals(minRevZBits, meta.minRevZBits());
        assertEquals(payloadLo32, meta.uniformPayloadLo32());
        assertTrue(meta.isUniformVoxelPrim());
        assertFalse(meta.isUniformGeneralPrim());

        ByteBuffer buf =
                ByteBuffer.allocate(TileMetaLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        TileMetaLayout.writeTo(meta, buf, 0);
        assertEquals(payloadHi8, (buf.getInt(0) >>> 24) & 0xFF);
        assertEquals(flags, buf.getInt(0) & 0xFF);
        assertEquals(319, buf.getInt(4) & 0xFFFF);
        assertEquals(179, (buf.getInt(4) >>> 16) & 0xFFFF);
        assertEquals(minRevZBits, buf.getInt(8));
        assertEquals(payloadLo32, buf.getInt(12));
        assertEquals(meta, TileMetaLayout.readFrom(buf, 0));
    }

    @Test
    void swizzleQuad8x4IsBijectionWith2x2QuadsAnd8x4WaveSubblocks() {
        boolean[][] visited = new boolean[8][8];
        for (int gtid = 0; gtid < 64; gtid++) {
            int lx = TileMetaLayout.swizzleQuad8x4X(gtid);
            int ly = TileMetaLayout.swizzleQuad8x4Y(gtid);
            assertTrue(lx >= 0 && lx < 8 && ly >= 0 && ly < 8);
            assertFalse(visited[ly][lx], "Duplicate pixel for gtid=" + gtid);
            visited[ly][lx] = true;

            // Wave 0 (0..31) strictly inside top 8x4 subblock; Wave 1 (32..63) strictly inside
            // bottom 8x4
            if (gtid < 32) {
                assertTrue(ly < 4, "Warp 0 gtid=" + gtid + " must map to y in [0..3], got " + ly);
            } else {
                assertTrue(ly >= 4, "Warp 1 gtid=" + gtid + " must map to y in [4..7], got " + ly);
            }
        }
        // Every contiguous 4-lane quad (4k..4k+3) forms a 2x2 pixel block
        for (int q = 0; q < 16; q++) {
            int base = q * 4;
            int x0 = TileMetaLayout.swizzleQuad8x4X(base);
            int y0 = TileMetaLayout.swizzleQuad8x4Y(base);
            assertEquals(x0 + 1, TileMetaLayout.swizzleQuad8x4X(base + 1));
            assertEquals(y0, TileMetaLayout.swizzleQuad8x4Y(base + 1));
            assertEquals(x0, TileMetaLayout.swizzleQuad8x4X(base + 2));
            assertEquals(y0 + 1, TileMetaLayout.swizzleQuad8x4Y(base + 2));
            assertEquals(x0 + 1, TileMetaLayout.swizzleQuad8x4X(base + 3));
            assertEquals(y0 + 1, TileMetaLayout.swizzleQuad8x4Y(base + 3));
        }
    }

    @Test
    void worldGraphRunsTileClassifyAndDispatchesBlitVoxelAndBlitGeneralIndirectlyConcurrently() {
        ViewportSizing sizing = ViewportSizing.compute(1920, 1080, 4096, 4096);
        assertEquals(2L * 240L * 135L * TileMetaLayout.BYTE_SIZE, sizing.tileMetaBytes());
        assertEquals((9L + sizing.hiZMipCount()) * 16L, sizing.indirectDispatchArgsBytes());
        assertEquals(4, ComputePassId.TILE_CLASSIFY.descriptorPlan().totalBindings());

        RenderGraphExecutor executor = new RenderGraphExecutor(1920, 1080, false);
        RecordingRenderGraphCommandSink sink = new RecordingRenderGraphCommandSink();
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

        executor.executeWorld(
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED,
                        32,
                        8,
                        0,
                        FramePassActivation.worldMask(
                                DebugViewMode.SHADED, true, 8, false, true, false),
                        false,
                        target),
                sink);

        int classifyIdx = sink.executedPasses().indexOf("tile_classify");
        int voxelIdx = sink.executedPasses().indexOf("blit_voxel");
        int generalIdx = sink.executedPasses().indexOf("blit_general");
        assertTrue(
                classifyIdx >= 0 && classifyIdx < voxelIdx && voxelIdx < generalIdx,
                "Expected tile_classify -> blit_voxel -> blit_general order: "
                        + sink.executedPasses());

        assertTrue(
                sink.barrierCountBefore("blit_voxel") > 0,
                "blit_voxel must wait on tile_classify TILE_META and INDIRECT_ARGS writes");
        assertEquals(
                0,
                sink.barrierCountBefore("blit_general"),
                "blit_voxel and blit_general must stay barrier-free concurrent");

        // Verify indirect dispatch offsets for blit_voxel (6 + hiZMips) and blit_general (7 +
        // hiZMips)
        long expectedVoxelOff = (6L + sizing.hiZMipCount()) * 16L;
        long expectedGeneralOff = (7L + sizing.hiZMipCount()) * 16L;
        assertTrue(
                sink.commands().stream()
                        .anyMatch(c ->
                                "DISPATCH_INDIRECT".equals(c.type())
                                        && "blit_voxel".equals(c.passId())
                                        && c.arg1() == expectedVoxelOff));
        assertTrue(
                sink.commands().stream()
                        .anyMatch(c ->
                                "DISPATCH_INDIRECT".equals(c.type())
                                        && "blit_general".equals(c.passId())
                                        && c.arg1() == expectedGeneralOff));
        assertTrue(EngineGraphResource.TILE_META.isViewportBuffer());
    }
}
