package dev.voxelc.core.rendergraph;

import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceAccessMode;
import dev.voxelc.core.rendergraph.resource.ResourceKind;
import java.util.Arrays;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;

/**
 * Zero-allocation flat ordinal-indexed GPU resource state tracker driving runtime Synchronization2
 * barriers and image layout transitions in {@link RenderGraphExecutor}.
 *
 * <p>Unlike static {@link BarrierPlanner}, this tracker records only passes that actually execute,
 * preventing RAR-elision races and {@code VUID-VkImageMemoryBarrier2-oldLayout-01197} errors when
 * passes are conditionally skipped at runtime.
 */
public final class RuntimeResourceStateTracker {

    /** Zero-allocation handle lookup table keyed by {@link EngineGraphResource#ordinal()}. */
    public interface ResourceHandleTable {
        long handle(int resourceOrdinal);

        int mipLevels(int resourceOrdinal);

        int aspectMask(int resourceOrdinal);
    }

    private static final int CAP = EngineGraphResource.COUNT;
    private static final EngineGraphResource[] RESOURCES = EngineGraphResource.values();

    private final long[] stageMask = new long[CAP];
    private final long[] accessMask = new long[CAP];
    private final int[] imageLayout = new int[CAP];
    private final boolean[] wasWrite = new boolean[CAP];
    private final boolean[] known = new boolean[CAP];
    private final ResourceAccessMode[] concurrentMode = new ResourceAccessMode[CAP];

    // Pre-allocated barrier scratch arrays (zero per-frame heap allocation)
    private final long[] bufHandles = new long[CAP];
    private final long[] bufSrcStage = new long[CAP];
    private final long[] bufSrcAccess = new long[CAP];
    private final long[] bufDstStage = new long[CAP];
    private final long[] bufDstAccess = new long[CAP];

    private final long[] imgHandles = new long[CAP];
    private final long[] imgSrcStage = new long[CAP];
    private final long[] imgSrcAccess = new long[CAP];
    private final long[] imgDstStage = new long[CAP];
    private final long[] imgDstAccess = new long[CAP];
    private final int[] imgOldLayout = new int[CAP];
    private final int[] imgNewLayout = new int[CAP];
    private final int[] imgMipLevels = new int[CAP];
    private final int[] imgAspectMasks = new int[CAP];

    /** Resets transient per-frame resource states while optionally preserving persistent {@code hiz_pyramid}. */
    public void beginFrame(boolean preservePersistentHiZ) {
        for (int i = 0; i < CAP; i++) {
            EngineGraphResource res = RESOURCES[i];
            if (preservePersistentHiZ && res == EngineGraphResource.HIZ_PYRAMID && known[i]) {
                continue;
            }
            stageMask[i] = 0L;
            accessMask[i] = 0L;
            imageLayout[i] = VK10.VK_IMAGE_LAYOUT_UNDEFINED;
            wasWrite[i] = false;
            known[i] = false;
            concurrentMode[i] = null;
        }
    }

    /** Clears all tracked state across every resource (e.g. after viewport reallocation). */
    public void resetAll() {
        Arrays.fill(stageMask, 0L);
        Arrays.fill(accessMask, 0L);
        Arrays.fill(imageLayout, VK10.VK_IMAGE_LAYOUT_UNDEFINED);
        Arrays.fill(wasWrite, false);
        Arrays.fill(known, false);
        Arrays.fill(concurrentMode, null);
    }

    /** Primes the current known GPU state of an external/imported or persistent image. */
    public void primeImage(
            EngineGraphResource res,
            long initialStage,
            long initialAccess,
            int initialLayout,
            boolean initialWasWrite
    ) {
        int ord = res.ordinal();
        stageMask[ord] = initialStage;
        accessMask[ord] = initialAccess;
        imageLayout[ord] = initialLayout;
        wasWrite[ord] = initialWasWrite;
        known[ord] = initialLayout != VK10.VK_IMAGE_LAYOUT_UNDEFINED;
        concurrentMode[ord] = null;
    }

    /** Returns the current tracked {@code VkImageLayout} of {@code res}. */
    public int currentImageLayout(EngineGraphResource res) {
        return imageLayout[res.ordinal()];
    }

    /**
     * Evaluates barriers required before a pass with flat pre-coalesced usages and emits them via
     * {@code sink} using zero heap allocations.
     */
    public boolean prepareAndEmit(
            RenderGraphCommandSink sink,
            ResourceHandleTable handles,
            int[] resOrdinals,
            ResourceAccessMode[] modes,
            int usageCount
    ) {
        int bufCount = 0;
        int imgCount = 0;

        for (int i = 0; i < usageCount; i++) {
            int ord = resOrdinals[i];
            ResourceAccessMode mode = modes[i];
            EngineGraphResource res = RESOURCES[ord];
            long handle = handles.handle(ord);

            if (res.kind() == ResourceKind.BUFFER) {
                if (known[ord] && handle != 0L) {
                    boolean rar = !wasWrite[ord] && !mode.isWrite();
                    boolean sameConcurrent = concurrentMode[ord] != null && concurrentMode[ord] == mode;
                    if (!rar && !sameConcurrent) {
                        bufHandles[bufCount] = handle;
                        bufSrcStage[bufCount] = stageMask[ord];
                        bufSrcAccess[bufCount] = wasWrite[ord] ? accessMask[ord] : 0L;
                        bufDstStage[bufCount] = mode.stageMask();
                        bufDstAccess[bufCount] = mode.accessMask();
                        bufCount++;
                    }
                }
                updateBufferState(ord, mode);
            } else {
                int targetLayout = mode.imageLayout();
                int prevLayout = known[ord] ? imageLayout[ord] : VK10.VK_IMAGE_LAYOUT_UNDEFINED;
                boolean layoutChanged = prevLayout != targetLayout;
                boolean rar = known[ord] && !layoutChanged && !wasWrite[ord] && !mode.isWrite();
                boolean sameConcurrent = known[ord] && !layoutChanged
                        && concurrentMode[ord] != null && concurrentMode[ord] == mode;

                if ((!known[ord] || layoutChanged || (!rar && !sameConcurrent)) && handle != 0L) {
                    imgHandles[imgCount] = handle;
                    imgSrcStage[imgCount] = known[ord] ? stageMask[ord] : VK13.VK_PIPELINE_STAGE_2_TOP_OF_PIPE_BIT;
                    imgSrcAccess[imgCount] = (known[ord] && wasWrite[ord]) ? accessMask[ord] : 0L;
                    imgDstStage[imgCount] = mode.stageMask();
                    imgDstAccess[imgCount] = mode.accessMask();
                    imgOldLayout[imgCount] = prevLayout;
                    imgNewLayout[imgCount] = targetLayout;
                    imgMipLevels[imgCount] = handles.mipLevels(ord);
                    imgAspectMasks[imgCount] = handles.aspectMask(ord);
                    imgCount++;
                }
                updateImageState(ord, mode, targetLayout);
            }
        }

        if (bufCount == 0 && imgCount == 0) {
            return false;
        }
        sink.emitSync2Barriers(
                bufCount, bufHandles, bufSrcStage, bufSrcAccess, bufDstStage, bufDstAccess,
                imgCount, imgHandles, imgSrcStage, imgSrcAccess, imgDstStage, imgDstAccess,
                imgOldLayout, imgNewLayout, imgMipLevels, imgAspectMasks
        );
        return true;
    }

    /** Records a host/transfer buffer write for consolidated {@link #publishTransferBuffersToCompute} sync. */
    public void recordTransferBufferWrite(int ord) {
        if (RESOURCES[ord].kind() == ResourceKind.BUFFER) {
            stageMask[ord] = VK13.VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT;
            accessMask[ord] = VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT;
            wasWrite[ord] = true;
            known[ord] = true;
            concurrentMode[ord] = null;
        }
    }

    /**
     * Emits a single consolidated {@code TRANSFER -> COMPUTE} barrier for all buffers written during
     * a pre-frame {@code TRANSFER} pass so downstream concurrent setup passes need zero transfer barriers.
     */
    public boolean publishTransferBuffersToCompute(
            RenderGraphCommandSink sink,
            ResourceHandleTable handles
    ) {
        int bufCount = 0;
        for (int ord = 0; ord < CAP; ord++) {
            if (RESOURCES[ord].kind() == ResourceKind.BUFFER
                    && known[ord]
                    && wasWrite[ord]
                    && (stageMask[ord] & VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT) != 0L) {
                boolean isIndirect = RESOURCES[ord] == EngineGraphResource.INDIRECT_ARGS;
                long dstStage = isIndirect
                        ? VK13.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT | VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT
                        : VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT;
                long dstAccess = isIndirect
                        ? VK13.VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT
                                | VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT
                                | VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT
                        : VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT
                                | VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT;
                long handle = handles.handle(ord);
                if (handle != 0L) {
                    bufHandles[bufCount] = handle;
                    bufSrcStage[bufCount] = stageMask[ord];
                    bufSrcAccess[bufCount] = accessMask[ord];
                    bufDstStage[bufCount] = dstStage;
                    bufDstAccess[bufCount] = dstAccess;
                    bufCount++;
                }
                stageMask[ord] = dstStage;
                accessMask[ord] = isIndirect
                        ? VK13.VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT | VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT
                        : VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT;
                wasWrite[ord] = false;
                concurrentMode[ord] = null;
            }
        }
        if (bufCount == 0) {
            return false;
        }
        sink.emitSync2Barriers(
                bufCount, bufHandles, bufSrcStage, bufSrcAccess, bufDstStage, bufDstAccess,
                0, imgHandles, imgSrcStage, imgSrcAccess, imgDstStage, imgDstAccess,
                imgOldLayout, imgNewLayout, imgMipLevels, imgAspectMasks
        );
        return true;
    }

    /**
     * Explicitly transitions an image resource from its currently tracked layout to {@code dstLayout}.
     */
    public boolean transitionImage(
            RenderGraphCommandSink sink,
            ResourceHandleTable handles,
            EngineGraphResource res,
            long dstStage,
            long dstAccess,
            int dstLayout,
            boolean dstWrites
    ) {
        int imgCount = appendImageTransition(handles, res, dstStage, dstAccess, dstLayout, dstWrites, 0);
        if (imgCount == 0) {
            return false;
        }
        sink.emitSync2Barriers(
                0, bufHandles, bufSrcStage, bufSrcAccess, bufDstStage, bufDstAccess,
                imgCount, imgHandles, imgSrcStage, imgSrcAccess, imgDstStage, imgDstAccess,
                imgOldLayout, imgNewLayout, imgMipLevels, imgAspectMasks
        );
        return true;
    }

    /**
     * Explicitly transitions two image resources in a single batched {@code vkCmdPipelineBarrier2} call.
     */
    public boolean transitionImages2(
            RenderGraphCommandSink sink,
            ResourceHandleTable handles,
            EngineGraphResource resA,
            int dstLayoutA,
            EngineGraphResource resB,
            int dstLayoutB,
            long dstStage,
            long dstAccess,
            boolean dstWrites
    ) {
        int imgCount = appendImageTransition(handles, resA, dstStage, dstAccess, dstLayoutA, dstWrites, 0);
        imgCount = appendImageTransition(handles, resB, dstStage, dstAccess, dstLayoutB, dstWrites, imgCount);
        if (imgCount == 0) {
            return false;
        }
        sink.emitSync2Barriers(
                0, bufHandles, bufSrcStage, bufSrcAccess, bufDstStage, bufDstAccess,
                imgCount, imgHandles, imgSrcStage, imgSrcAccess, imgDstStage, imgDstAccess,
                imgOldLayout, imgNewLayout, imgMipLevels, imgAspectMasks
        );
        return true;
    }

    private int appendImageTransition(
            ResourceHandleTable handles,
            EngineGraphResource res,
            long dstStage,
            long dstAccess,
            int dstLayout,
            boolean dstWrites,
            int imgCount
    ) {
        int ord = res.ordinal();
        long handle = handles.handle(ord);
        int oldLayout = known[ord] ? imageLayout[ord] : VK10.VK_IMAGE_LAYOUT_UNDEFINED;
        if (known[ord] && oldLayout == dstLayout && !wasWrite[ord] && !dstWrites) {
            stageMask[ord] |= dstStage;
            accessMask[ord] |= dstAccess;
            return imgCount;
        }
        if (handle != 0L) {
            imgHandles[imgCount] = handle;
            imgSrcStage[imgCount] = known[ord] ? stageMask[ord] : VK13.VK_PIPELINE_STAGE_2_TOP_OF_PIPE_BIT;
            imgSrcAccess[imgCount] = (known[ord] && wasWrite[ord]) ? accessMask[ord] : 0L;
            imgDstStage[imgCount] = dstStage;
            imgDstAccess[imgCount] = dstAccess;
            imgOldLayout[imgCount] = oldLayout;
            imgNewLayout[imgCount] = dstLayout;
            imgMipLevels[imgCount] = handles.mipLevels(ord);
            imgAspectMasks[imgCount] = handles.aspectMask(ord);
            imgCount++;
        }
        stageMask[ord] = dstStage;
        accessMask[ord] = dstAccess;
        imageLayout[ord] = dstLayout;
        wasWrite[ord] = dstWrites;
        known[ord] = true;
        concurrentMode[ord] = null;
        return imgCount;
    }

    private void updateBufferState(int ord, ResourceAccessMode mode) {
        if (known[ord] && !wasWrite[ord] && !mode.isWrite()) {
            stageMask[ord] |= mode.stageMask();
            accessMask[ord] |= mode.accessMask();
            return;
        }
        if (known[ord] && concurrentMode[ord] != null && concurrentMode[ord] == mode) {
            stageMask[ord] |= mode.stageMask();
            accessMask[ord] |= mode.accessMask();
            wasWrite[ord] = true;
            return;
        }
        stageMask[ord] = mode.stageMask();
        accessMask[ord] = mode.accessMask();
        wasWrite[ord] = mode.isWrite();
        known[ord] = true;
        concurrentMode[ord] = mode.isConcurrentWrite() ? mode : null;
    }

    private void updateImageState(int ord, ResourceAccessMode mode, int targetLayout) {
        if (known[ord] && imageLayout[ord] == targetLayout && !wasWrite[ord] && !mode.isWrite()) {
            stageMask[ord] |= mode.stageMask();
            accessMask[ord] |= mode.accessMask();
            return;
        }
        if (known[ord] && imageLayout[ord] == targetLayout
                && concurrentMode[ord] != null && concurrentMode[ord] == mode) {
            stageMask[ord] |= mode.stageMask();
            accessMask[ord] |= mode.accessMask();
            wasWrite[ord] = true;
            return;
        }
        stageMask[ord] = mode.stageMask();
        accessMask[ord] = mode.accessMask();
        imageLayout[ord] = targetLayout;
        wasWrite[ord] = mode.isWrite();
        known[ord] = true;
        concurrentMode[ord] = mode.isConcurrentWrite() ? mode : null;
    }
}
