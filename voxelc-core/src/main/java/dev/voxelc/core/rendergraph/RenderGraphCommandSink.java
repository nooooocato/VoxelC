package dev.voxelc.core.rendergraph;

import dev.voxelc.api.GpuPassId;
import dev.voxelc.core.vulkan.compute.ComputePassId;

/**
 * Low-level GPU command recording sink used by {@link RenderGraphExecutor} so production Vulkan
 * execution and headless {@code testFixtures} verification share the exact same execution codepath
 * without requiring {@code org.lwjgl.vulkan} types in {@code testFixtures}.
 */
public interface RenderGraphCommandSink {

    /** Returns the flat {@link dev.voxelc.core.rendergraph.resource.EngineGraphResource} ordinal handle table. */
    RuntimeResourceStateTracker.ResourceHandleTable handleTable();

    /** Emits a Synchronization2 dependency barrier from flat pre-allocated primitive arrays. */
    void emitSync2Barriers(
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
            int[] imgAspectMasks
    );

    /** Notifies the sink when a RenderGraph pass begins or ends (no-op in production Vulkan). */
    default void onPassBoundary(String passId, boolean begin) {
    }

    /** Records a GPU pass timestamp start/end marker. */
    void timestamp(GpuPassId pass, boolean isStart);

    /** Executes pre-barrier transfer work (e.g. staging belt flush, uniform updates, occludedList fill). */
    void performPreFrameTransfers(boolean isHand);

    /** Executes pre-barrier transfer work and compact metadata buffer fills for the 2-pass Hand fast-path. */
    default void performHandFastPreTransfers(int dynamicQuadCount) {
        performPreFrameTransfers(true);
    }

    /** Executes mid-frame Phase-2 transfer patches (watermark copy, Bin 0 clear, hiZParams=2, 5 indirect resets). */
    void performPhase2Transfers();

    /** Records {@code vkCmdClearColorImage(0,0,0,0)} on {@code uOutColor} and {@code uOutDepth}. */
    void fastClearColorAndDepth(long colorImage, long depthImage);

    /** Records {@code vkCmdClearColorImage(0,0,0,0)} on {@code uOutColor} only (skipping unused hand depth clear). */
    default void fastClearColorOnly(long colorImage) {
        fastClearColorAndDepth(colorImage, 0L);
    }

    /** Binds pipeline and pushes per-pass descriptors (with per-sampler layout &amp; Hi-Z stage). */
    void pushDescriptors(ComputePassId passId, int hiZStage, int hiZSamplerLayout);

    /** Pushes 2-int push constants (e.g. {@code QUAD_SETUP_DYNAMIC}). */
    void pushConstants2i(ComputePassId passId, int p0, int p1);

    /** Pushes 6-int push constants (two-stage merged SPD {@code HIZ_BUILD}). */
    void pushConstants6i(ComputePassId passId, int p0, int p1, int p2, int p3, int p4, int p5);

    /** Records {@code vkCmdDispatch(x, y, z)}. */
    void dispatch(int x, int y, int z);

    /** Records {@code vkCmdDispatchIndirect(indirectBuffer, byteOffset)}. */
    void dispatchIndirect(long indirectBuffer, long byteOffset);
}
