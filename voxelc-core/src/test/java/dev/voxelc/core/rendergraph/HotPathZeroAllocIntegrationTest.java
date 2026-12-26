package dev.voxelc.core.rendergraph;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.GpuPassId;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceAccessMode;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.testutil.AllocationAssertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

/**
 * Integration audit verifying that steady-state World and Hand {@link RenderGraphExecutor} frame
 * dispatches and {@link RuntimeResourceStateTracker} barrier planning allocate 0 heap bytes.
 */
@Tag("integration")
final class HotPathZeroAllocIntegrationTest {

    @Test
    void executeWorldAndHandAllocateZeroHeapBytesInSteadyState() {
        RenderGraphExecutor executor = new RenderGraphExecutor(1920, 1080, false);
        ComputeOutputTarget target =
                ComputeOutputTarget.internalFallback(
                        100L,
                        101L,
                        102L,
                        103L,
                        true,
                        ComputeOutputTarget.ColorPrecision.HDR_RGBA16F);
        long worldMask =
                FramePassActivation.worldMask(DebugViewMode.SHADED, true, 32, true, true, false);
        long handMask = FramePassActivation.handMask(DebugViewMode.SHADED, 16);
        RenderGraphExecutor.ExecutionParams worldParams =
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED, 64, 32, 0, worldMask, true, target);
        RenderGraphExecutor.ExecutionParams handParams =
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED, 0, 16, 0, handMask, true, target);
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
    void runtimeResourceStateTrackerAllocatesZeroHeapBytes() {
        RuntimeResourceStateTracker tracker = new RuntimeResourceStateTracker();
        NoOpCommandSink sink = new NoOpCommandSink();
        RuntimeResourceStateTracker.ResourceHandleTable table = sink.handleTable();
        int[] ordinals =
                new int[] {
                    EngineGraphResource.VIS_BUFFER.ordinal(),
                    EngineGraphResource.HIZ_PYRAMID.ordinal(),
                    EngineGraphResource.OUT_COLOR.ordinal()
                };
        ResourceAccessMode[] writeModes =
                new ResourceAccessMode[] {
                    ResourceAccessMode.WRITE_STORAGE,
                    ResourceAccessMode.WRITE_STORAGE,
                    ResourceAccessMode.DISJOINT_STORAGE_WRITE
                };
        ResourceAccessMode[] readModes =
                new ResourceAccessMode[] {
                    ResourceAccessMode.READ_STORAGE,
                    ResourceAccessMode.READ_SAMPLED,
                    ResourceAccessMode.READ_SAMPLED
                };

        AllocationAssertions.assertZeroAllocations(
                500,
                1_000,
                () -> {
                    sink.setVisHandle(0xB000L);
                    tracker.beginFrame(true);
                    tracker.selectVisBufferHandle(0xB000L);
                    tracker.primeImage(
                            EngineGraphResource.OUT_COLOR,
                            0L,
                            0L,
                            VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                            true);
                    tracker.prepareAndEmit(sink, table, ordinals, writeModes, ordinals.length);
                    tracker.prepareAndEmit(sink, table, ordinals, readModes, ordinals.length);

                    // Skipped-Hand frame switching to B1 then back to B0 exercises
                    // parkActiveVisSlot & 2-slot reload
                    sink.setVisHandle(0xB100L);
                    tracker.beginFrame(true);
                    tracker.selectVisBufferHandle(0xB100L);
                    tracker.primeImage(
                            EngineGraphResource.OUT_COLOR,
                            0L,
                            0L,
                            VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                            true);
                    tracker.prepareAndEmit(sink, table, ordinals, writeModes, ordinals.length);
                    tracker.prepareAndEmit(sink, table, ordinals, readModes, ordinals.length);
                },
                "RuntimeResourceStateTracker.frameCycleWithVisRingPingPong");
    }

    private static final class NoOpCommandSink implements RenderGraphCommandSink {

        private static final int VIS_ORD = EngineGraphResource.VIS_BUFFER.ordinal();
        private long visHandle = 10_000L + VIS_ORD;

        void setVisHandle(long handle) {
            this.visHandle = handle;
        }

        private final RuntimeResourceStateTracker.ResourceHandleTable handles =
                new RuntimeResourceStateTracker.ResourceHandleTable() {
                    @Override
                    public long handle(int resourceOrdinal) {
                        return resourceOrdinal == VIS_ORD ? visHandle : 10_000L + resourceOrdinal;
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
                int bufCount,
                long[] bufHandles,
                long[] bufSrcStage,
                long[] bufSrcAccess,
                long[] bufDstStage,
                long[] bufDstAccess,
                int imgCount,
                long[] imgHandles,
                long[] imgSrcStage,
                long[] imgSrcAccess,
                long[] imgDstStage,
                long[] imgDstAccess,
                int[] imgOldLayout,
                int[] imgNewLayout,
                int[] imgMipLevels,
                int[] imgAspectMasks) {}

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
