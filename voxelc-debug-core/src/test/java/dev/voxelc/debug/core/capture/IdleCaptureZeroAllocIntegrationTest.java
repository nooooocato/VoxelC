package dev.voxelc.debug.core.capture;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.GpuPassId;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.FramePassActivation;
import dev.voxelc.core.rendergraph.RenderGraphCommandSink;
import dev.voxelc.core.rendergraph.RenderGraphExecutor;
import dev.voxelc.core.rendergraph.RuntimeResourceStateTracker;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.testutil.AllocationAssertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

/**
 * Integration audit verifying that an idle {@link FrameCaptureCoordinator} wired to {@link
 * RenderGraphExecutor} allocates strictly 0 heap bytes on steady-state World + Hand frames.
 */
@Tag("integration")
final class IdleCaptureZeroAllocIntegrationTest {

    @Test
    void idleFrameCaptureCoordinatorAllocatesZeroHeapBytesOnNormalFrames() {
        RenderGraphExecutor executor = new RenderGraphExecutor(1920, 1080, false);
        ViewportSizing sizing = ViewportSizing.compute(1920, 1080, 4096, 4096);
        ComputeOutputTarget target =
                ComputeOutputTarget.internalFallback(
                        100L, 101L, 102L, 103L, true, ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        RenderGraphExecutor.ExecutionParams worldParams =
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED,
                        64,
                        32,
                        0,
                        FramePassActivation.worldMask(
                                DebugViewMode.SHADED, true, 32, true, true, false),
                        true,
                        target);
        RenderGraphExecutor.ExecutionParams handParams =
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED,
                        0,
                        16,
                        0,
                        FramePassActivation.handMask(DebugViewMode.SHADED, 16),
                        true,
                        target);
        RenderGraphCommandSink sink = new NoOpSink();
        CaptureStagingPool.StagingOps unusedOps =
                new CaptureStagingPool.StagingOps() {
                    @Override
                    public CaptureStagingPool.StagingBuffer allocate(long byteSize) {
                        throw new AssertionError(
                                "Idle coordinator must never allocate staging buffers");
                    }

                    @Override
                    public void invalidate(CaptureStagingPool.StagingBuffer buffer) {}

                    @Override
                    public byte[] readBytes(
                            CaptureStagingPool.StagingBuffer buffer, int byteLength) {
                        return new byte[0];
                    }

                    @Override
                    public void destroy(CaptureStagingPool.StagingBuffer buffer) {}
                };

        try (FrameCaptureCoordinator coordinator = new FrameCaptureCoordinator(unusedOps, 3)) {
            final long[] frameCounter = {0L};
            AllocationAssertions.assertZeroAllocations(
                    2_000,
                    500,
                    () -> {
                        long f = frameCounter[0]++;
                        coordinator.pollCompleted(f);
                        coordinator.beginWorldFrame(f, sizing, target, null, executor);
                        executor.executeWorld(worldParams, sink);
                        coordinator.endWorldFrame(f, executor);
                        coordinator.beginHandSubFrame(f, sizing, target, null, executor);
                        executor.executeHand(handParams, sink);
                        coordinator.endHandSubFrame(f, executor);
                    },
                    "IdleFrameCaptureCoordinator.worldAndHand");
        }
    }

    private static final class NoOpSink implements RenderGraphCommandSink {
        private final RuntimeResourceStateTracker.ResourceHandleTable handles =
                new RuntimeResourceStateTracker.ResourceHandleTable() {
                    @Override
                    public long handle(int resourceOrdinal) {
                        return 10_000L + resourceOrdinal;
                    }

                    @Override
                    public int mipLevels(int resourceOrdinal) {
                        return 1;
                    }

                    @Override
                    public int aspectMask(int resourceOrdinal) {
                        return VK10.VK_IMAGE_ASPECT_COLOR_BIT;
                    }
                };

        @Override
        public RuntimeResourceStateTracker.ResourceHandleTable handleTable() {
            return handles;
        }

        @Override
        public void emitSync2Barriers(
                int bc,
                long[] bh,
                long[] bs,
                long[] ba,
                long[] bds,
                long[] bda,
                int ic,
                long[] ih,
                long[] is,
                long[] ia,
                long[] ids,
                long[] ida,
                int[] iol,
                int[] inl,
                int[] im,
                int[] iam) {}

        @Override
        public void timestamp(GpuPassId pass, boolean isStart) {}

        @Override
        public void performPreFrameTransfers(boolean isHand) {}

        @Override
        public void performPhase2Transfers() {}

        @Override
        public void fastClearColorAndDepth(long colorImage, long depthImage) {}

        @Override
        public void pushDescriptors(ComputePassId passId, int hiZStage, int hiZSamplerLayout) {}

        @Override
        public void pushConstants2i(ComputePassId passId, int p0, int p1) {}

        @Override
        public void pushConstants6i(
                ComputePassId passId, int p0, int p1, int p2, int p3, int p4, int p5) {}

        @Override
        public void dispatch(int x, int y, int z) {}

        @Override
        public void dispatchIndirect(long indirectBuffer, long byteOffset) {}
    }
}
