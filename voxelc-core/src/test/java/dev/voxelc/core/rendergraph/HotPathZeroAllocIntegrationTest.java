package dev.voxelc.core.rendergraph;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.GpuPassId;
import dev.voxelc.core.capture.CaptureStagingPool;
import dev.voxelc.core.capture.FrameCaptureCoordinator;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceAccessMode;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.testutil.AllocationAssertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

/**
 * Integration audit verifying that steady-state World and Hand {@link RenderGraphExecutor}
 * frame dispatches and {@link RuntimeResourceStateTracker} barrier planning allocate 0 heap bytes.
 */
@Tag("integration")
final class HotPathZeroAllocIntegrationTest {

    @Test
    void executeWorldAndHandAllocateZeroHeapBytesInSteadyState() {
        RenderGraphExecutor executor = new RenderGraphExecutor(1920, 1080, false);
        ComputeOutputTarget target = ComputeOutputTarget.internalFallback(
                100L, 101L, 102L, 103L, true, ComputeOutputTarget.ColorPrecision.HDR_RGBA16F);
        RenderGraphExecutor.ExecutionParams worldParams = new RenderGraphExecutor.ExecutionParams(
                DebugViewMode.SHADED, 64, 32, 0, true, true, true, true, target);
        RenderGraphExecutor.ExecutionParams handParams = new RenderGraphExecutor.ExecutionParams(
                DebugViewMode.SHADED, 0, 16, 0, false, false, false, true, target);
        NoOpCommandSink sink = new NoOpCommandSink();

        AllocationAssertions.assertZeroAllocations(
                500,
                500,
                () -> executor.executeWorld(worldParams, sink),
                "RenderGraphExecutor.executeWorld");

        AllocationAssertions.assertZeroAllocations(
                500,
                500,
                () -> executor.executeHand(handParams, sink),
                "RenderGraphExecutor.executeHand");
    }

    @Test
    void idleFrameCaptureCoordinatorAllocatesZeroHeapBytesOnNormalFrames() {
        RenderGraphExecutor executor = new RenderGraphExecutor(1920, 1080, false);
        ViewportSizing sizing = ViewportSizing.compute(1920, 1080, 4096, 4096);
        ComputeOutputTarget target = ComputeOutputTarget.internalFallback(
                100L, 101L, 102L, 103L, true, ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        RenderGraphExecutor.ExecutionParams worldParams = new RenderGraphExecutor.ExecutionParams(
                DebugViewMode.SHADED, 64, 32, 0, true, true, true, true, target);
        RenderGraphExecutor.ExecutionParams handParams = new RenderGraphExecutor.ExecutionParams(
                DebugViewMode.SHADED, 0, 16, 0, false, false, false, true, target);
        NoOpCommandSink sink = new NoOpCommandSink();
        CaptureStagingPool.StagingOps unusedOps = new CaptureStagingPool.StagingOps() {
            @Override
            public CaptureStagingPool.StagingBuffer allocate(long byteSize) {
                throw new AssertionError("Idle coordinator must never allocate staging buffers");
            }

            @Override
            public void invalidate(CaptureStagingPool.StagingBuffer buffer) {
            }

            @Override
            public byte[] readBytes(CaptureStagingPool.StagingBuffer buffer, int byteLength) {
                return new byte[0];
            }

            @Override
            public void destroy(CaptureStagingPool.StagingBuffer buffer) {
            }
        };

        try (FrameCaptureCoordinator coordinator = new FrameCaptureCoordinator(unusedOps, 3)) {
            final long[] frameCounter = {0L};
            AllocationAssertions.assertZeroAllocations(
                    500,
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

    @Test
    void runtimeResourceStateTrackerAllocatesZeroHeapBytes() {
        RuntimeResourceStateTracker tracker = new RuntimeResourceStateTracker();
        NoOpCommandSink sink = new NoOpCommandSink();
        RuntimeResourceStateTracker.ResourceHandleTable table = sink.handleTable();
        int[] ordinals = new int[]{
                EngineGraphResource.VIS_BUFFER.ordinal(),
                EngineGraphResource.HIZ_PYRAMID.ordinal(),
                EngineGraphResource.OUT_COLOR.ordinal()
        };
        ResourceAccessMode[] writeModes = new ResourceAccessMode[]{
                ResourceAccessMode.WRITE_STORAGE,
                ResourceAccessMode.WRITE_STORAGE,
                ResourceAccessMode.DISJOINT_STORAGE_WRITE
        };
        ResourceAccessMode[] readModes = new ResourceAccessMode[]{
                ResourceAccessMode.READ_STORAGE,
                ResourceAccessMode.READ_SAMPLED,
                ResourceAccessMode.READ_SAMPLED
        };

        AllocationAssertions.assertZeroAllocations(
                500,
                1_000,
                () -> {
                    tracker.beginFrame(true);
                    tracker.primeImage(EngineGraphResource.OUT_COLOR, 0L, 0L, VK10.VK_IMAGE_LAYOUT_UNDEFINED, true);
                    tracker.prepareAndEmit(sink, table, ordinals, writeModes, ordinals.length);
                    tracker.prepareAndEmit(sink, table, ordinals, readModes, ordinals.length);
                },
                "RuntimeResourceStateTracker.frameCycle");
    }

    private static final class NoOpCommandSink implements RenderGraphCommandSink {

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
                int bufCount, long[] bufHandles, long[] bufSrcStage, long[] bufSrcAccess,
                long[] bufDstStage, long[] bufDstAccess,
                int imgCount, long[] imgHandles, long[] imgSrcStage, long[] imgSrcAccess,
                long[] imgDstStage, long[] imgDstAccess,
                int[] imgOldLayout, int[] imgNewLayout, int[] imgMipLevels, int[] imgAspectMasks) {
        }

        @Override
        public void timestamp(GpuPassId pass, boolean isStart) {
        }

        @Override
        public void performPreFrameTransfers(boolean isHand) {
        }

        @Override
        public void performPhase2Transfers() {
        }

        @Override
        public void fastClearColorAndDepth(long colorImage, long depthImage) {
        }

        @Override
        public void pushDescriptors(ComputePassId passId, int hiZStage, int hiZSamplerLayout) {
        }

        @Override
        public void pushConstants2i(ComputePassId passId, int p0, int p1) {
        }

        @Override
        public void pushConstants6i(ComputePassId passId, int p0, int p1, int p2, int p3, int p4, int p5) {
        }

        @Override
        public void dispatch(int x, int y, int z) {
        }

        @Override
        public void dispatchIndirect(long indirectBuffer, long byteOffset) {
        }
    }
}
