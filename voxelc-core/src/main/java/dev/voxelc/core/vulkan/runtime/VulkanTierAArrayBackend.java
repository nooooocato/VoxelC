package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.material.TierATextureArrayPoolManager;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkSamplerCreateInfo;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Native Vulkan 1.2+ / VMA {@link TierATextureArrayPoolManager.TierAArrayBackend} owning
 * {@code VK_IMAGE_TYPE_2D} mipmapped texture array pools, coalesced batched staging uploads,
 * deferred GPU-to-GPU array growth copies (never retaining submitted {@link VkCommandBuffer}
 * handles across frames), sampler ownership transfer, and 3-frame deferred pool retirement.
 */
public final class VulkanTierAArrayBackend implements TierATextureArrayPoolManager.TierAArrayBackend, AutoCloseable {

    private static final int STAGING_OFFSET_ALIGNMENT = 16;

    /**
     * Immutable mip payload upload request for coalesced single-staging-buffer + merged-barrier uploads.
     *
     * @param poolImageHandle target {@code VkImage} handle
     * @param layerIndex      destination array layer
     * @param mipLevel        destination mip level
     * @param mipWidth        mip width in texels
     * @param mipHeight       mip height in texels
     * @param mipBytes        payload bytes (read from position to limit)
     */
    public record MipUploadRequest(
            long poolImageHandle,
            int layerIndex,
            int mipLevel,
            int mipWidth,
            int mipHeight,
            ByteBuffer mipBytes
    ) {
        public MipUploadRequest {
            Objects.requireNonNull(mipBytes, "mipBytes");
            if (layerIndex < 0 || mipLevel < 0 || mipWidth <= 0 || mipHeight <= 0) {
                throw new IllegalArgumentException(
                        "Invalid mip upload target: layer=" + layerIndex + ", mip=" + mipLevel
                                + ", extent=" + mipWidth + "x" + mipHeight);
            }
        }
    }

    record StagedUploadRegion(
            long poolImageHandle,
            int layerIndex,
            int mipLevel,
            int mipWidth,
            int mipHeight,
            long stagingByteOffset,
            ByteBuffer payload
    ) {
    }

    record StagingAllocation(long bufferHandle, AutoCloseable releaser) {
    }

    record ImageAndView(long image, long allocation, long imageView) {
    }

    /** Internal Vulkan/VMA operations seam enabling deterministic headless unit testing. */
    interface VulkanOps {
        ImageAndView createArrayImageAndView(TierATextureArrayPoolManager.PoolKey key, int mipLevels, int layerCapacity);

        long createArraySampler(int mipLevels);

        void destroyImageAndView(long image, long allocation, long imageView);

        void destroySampler(long sampler);

        StagingAllocation stageCoalescedBytes(List<StagedUploadRegion> regions, int totalBytes);

        void recordCopyArrayLayers(
                Object cmdToken,
                long srcImage,
                long dstImage,
                int baseWidth,
                int baseHeight,
                int mipLevels,
                int layerCount);

        void recordSingleSubresourceUpload(
                Object cmdToken,
                long poolImageHandle,
                int layerIndex,
                int mipLevel,
                int mipWidth,
                int mipHeight,
                long stagingBufferHandle,
                long stagingByteOffset);

        void recordBatchedUploads(
                Object cmdToken,
                long stagingBufferHandle,
                List<StagedUploadRegion> regions);
    }

    private record AllocatedArray(
            long image,
            long allocation,
            long imageView,
            long sampler,
            int width,
            int height,
            int mipLevels,
            int layerCapacity,
            boolean ownsSampler
    ) {
        AllocatedArray withoutSamplerOwnership() {
            return new AllocatedArray(image, allocation, imageView, 0L, width, height, mipLevels, layerCapacity, false);
        }

        void destroy(VulkanOps ops) {
            if (ownsSampler && sampler != 0L) {
                ops.destroySampler(sampler);
            }
            ops.destroyImageAndView(image, allocation, imageView);
        }
    }

    private record PendingArrayCopy(
            long srcImage,
            long dstImage,
            int baseWidth,
            int baseHeight,
            int mipLevels,
            int layerCount
    ) {
    }

    private final VulkanOps ops;
    private final Map<Long, AllocatedArray> liveByImage = new HashMap<>();
    private final Map<Long, AllocatedArray> pendingCopySources = new HashMap<>();
    private final Deque<PendingArrayCopy> pendingCopies = new ArrayDeque<>();
    private final Deque<MipUploadRequest> pendingUploads = new ArrayDeque<>();
    private final DeferredCloseQueue<AutoCloseable> retiredResources = new DeferredCloseQueue<>(3);
    private Object activeCmd;
    private long activeFrameIndex;
    private boolean closed;

    /** Creates a Vulkan Tier A array backend bound to {@code runtime}. */
    public VulkanTierAArrayBackend(VmaVulkanRuntime runtime) {
        this(new LiveVulkanOps(Objects.requireNonNull(runtime, "runtime")));
    }

    VulkanTierAArrayBackend(VulkanOps ops) {
        this.ops = Objects.requireNonNull(ops, "ops");
    }

    /**
     * Enters the active command recording window for {@code frameIndex}, drains expired retired
     * resources, and flushes any queued array growth copies or mip uploads onto {@code cmd}.
     */
    public synchronized void beginFrame(VkCommandBuffer cmd, long frameIndex) {
        beginFrameInternal(Objects.requireNonNull(cmd, "cmd"), frameIndex);
    }

    synchronized void beginFrameInternal(Object cmdToken, long frameIndex) {
        ensureOpen();
        this.activeCmd = Objects.requireNonNull(cmdToken, "cmd");
        this.activeFrameIndex = frameIndex;
        flushPendingOperationsInternal(cmdToken, frameIndex);
    }

    /**
     * Leaves the active command recording window, clearing any {@link VkCommandBuffer} reference
     * so submitted command buffers are never retained or reused across frames.
     */
    public synchronized void endFrame() {
        this.activeCmd = null;
    }

    /**
     * Explicitly drains expired retirements and flushes all queued deferred array copies and
     * mip uploads onto {@code cmd}, retiring copied old pools against {@code frameIndex}.
     */
    public synchronized void flushPendingOperations(VkCommandBuffer cmd, long frameIndex) {
        flushPendingOperationsInternal(Objects.requireNonNull(cmd, "cmd"), frameIndex);
    }

    synchronized void flushPendingOperationsInternal(Object cmdToken, long frameIndex) {
        ensureOpen();
        Objects.requireNonNull(cmdToken, "cmd");
        retiredResources.drainExpired(frameIndex);

        while (!pendingCopies.isEmpty()) {
            PendingArrayCopy copy = pendingCopies.pollFirst();
            ops.recordCopyArrayLayers(
                    cmdToken, copy.srcImage(), copy.dstImage(),
                    copy.baseWidth(), copy.baseHeight(), copy.mipLevels(), copy.layerCount());
            AllocatedArray src = pendingCopySources.remove(copy.srcImage());
            if (src != null) {
                retireAllocatedArray(src.withoutSamplerOwnership(), frameIndex);
            }
        }

        if (!pendingUploads.isEmpty()) {
            List<MipUploadRequest> batch = new ArrayList<>(pendingUploads.size());
            while (!pendingUploads.isEmpty()) {
                batch.add(pendingUploads.pollFirst());
            }
            uploadLayerMipBatchInternal(cmdToken, batch, frameIndex);
        }
    }

    /** @return number of deferred array growth copies awaiting {@link #flushPendingOperations}. */
    public synchronized int pendingCopyCount() {
        return pendingCopies.size();
    }

    /** @return number of deferred mip upload requests awaiting {@link #flushPendingOperations}. */
    public synchronized int pendingUploadCount() {
        return pendingUploads.size();
    }

    @Override
    public synchronized TierATextureArrayPoolManager.PoolGpuHandle createPool(
            TierATextureArrayPoolManager.PoolKey key, int mipLevels, int layerCapacity) {
        ensureOpen();
        return allocateArray(key, mipLevels, layerCapacity, 0L);
    }

    @Override
    public synchronized TierATextureArrayPoolManager.PoolGpuHandle growAndCopyPool(
            TierATextureArrayPoolManager.PoolKey key,
            TierATextureArrayPoolManager.PoolGpuHandle oldPool,
            int newLayerCapacity,
            int copyLayerCount,
            long currentFrame) {
        ensureOpen();
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(oldPool, "oldPool");

        // Sampler ownership always transfers to the newly grown active pool.
        TierATextureArrayPoolManager.PoolGpuHandle grown =
                allocateArray(key, oldPool.mipLevels(), newLayerCapacity, oldPool.samplerHandle());

        AllocatedArray oldEntry = liveByImage.remove(oldPool.imageHandle());
        AllocatedArray disownedOld = oldEntry != null ? oldEntry.withoutSamplerOwnership() : null;

        if (copyLayerCount > 0 && oldPool.imageHandle() != 0L) {
            if (activeCmd != null) {
                ops.recordCopyArrayLayers(
                        activeCmd, oldPool.imageHandle(), grown.imageHandle(),
                        key.width(), key.height(), oldPool.mipLevels(), copyLayerCount);
                if (disownedOld != null) {
                    retireAllocatedArray(disownedOld, activeFrameIndex);
                }
            } else {
                // Keep oldPool alive until flushPendingOperations actually records the copy on a live cmd.
                if (disownedOld != null) {
                    pendingCopySources.put(disownedOld.image(), disownedOld);
                }
                pendingCopies.addLast(new PendingArrayCopy(
                        oldPool.imageHandle(), grown.imageHandle(),
                        key.width(), key.height(), oldPool.mipLevels(), copyLayerCount));
            }
        } else if (disownedOld != null) {
            retireAllocatedArray(disownedOld, currentFrame);
        }
        return grown;
    }

    @Override
    public synchronized void retirePool(TierATextureArrayPoolManager.PoolGpuHandle pool, long currentFrame) {
        if (pool == null) {
            return;
        }
        long imageHandle = pool.imageHandle();
        cancelPendingCopiesTargeting(imageHandle, currentFrame);
        AllocatedArray removed = liveByImage.remove(imageHandle);
        if (removed != null) {
            retireAllocatedArray(removed, currentFrame);
        }
    }

    /**
     * Queues a mip upload defensively copying {@code mipBytes} for coalesced flush on the next
     * {@link #beginFrame} / {@link #flushPendingOperations} call.
     */
    public synchronized void enqueueLayerMipUpload(
            long poolImageHandle,
            int layerIndex,
            int mipLevel,
            int mipWidth,
            int mipHeight,
            ByteBuffer mipBytes) {
        ensureOpen();
        Objects.requireNonNull(mipBytes, "mipBytes");
        int len = mipBytes.remaining();
        if (len <= 0) {
            return;
        }
        byte[] copy = new byte[len];
        mipBytes.slice().get(copy);
        pendingUploads.addLast(new MipUploadRequest(
                poolImageHandle, layerIndex, mipLevel, mipWidth, mipHeight, ByteBuffer.wrap(copy)));
    }

    /**
     * Records a staging-buffer-to-image upload for one mip level of one layer inside a Tier A pool
     * and transitions the subresource to {@code VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL}.
     */
    public synchronized void uploadLayerMip(
            VkCommandBuffer cmd,
            long poolImageHandle,
            int layerIndex,
            int mipLevel,
            int mipWidth,
            int mipHeight,
            long stagingBufferHandle,
            long stagingByteOffset) {
        ensureOpen();
        Objects.requireNonNull(cmd, "cmd");
        ops.recordSingleSubresourceUpload(
                cmd, poolImageHandle, layerIndex, mipLevel, mipWidth, mipHeight,
                stagingBufferHandle, stagingByteOffset);
    }

    /**
     * Uploads multiple layer/mip payloads using ONE coalesced host staging buffer and TWO merged
     * Synchronization2 barrier batches (one pre-copy, one post-copy) instead of per-mip staging/barriers.
     */
    public synchronized void uploadLayerMipBatch(
            VkCommandBuffer cmd,
            List<MipUploadRequest> requests,
            long currentFrame) {
        uploadLayerMipBatchInternal(Objects.requireNonNull(cmd, "cmd"), requests, currentFrame);
    }

    synchronized void uploadLayerMipBatchInternal(
            Object cmdToken,
            List<MipUploadRequest> requests,
            long currentFrame) {
        ensureOpen();
        Objects.requireNonNull(cmdToken, "cmd");
        Objects.requireNonNull(requests, "requests");
        if (requests.isEmpty()) {
            return;
        }

        List<StagedUploadRegion> staged = new ArrayList<>(requests.size());
        long offset = 0L;
        for (MipUploadRequest req : requests) {
            if (req == null) {
                continue;
            }
            ByteBuffer slice = req.mipBytes().slice();
            int len = slice.remaining();
            if (len <= 0) {
                continue;
            }
            offset = alignUp(offset, STAGING_OFFSET_ALIGNMENT);
            staged.add(new StagedUploadRegion(
                    req.poolImageHandle(), req.layerIndex(), req.mipLevel(),
                    req.mipWidth(), req.mipHeight(), offset, slice));
            offset += len;
        }
        if (staged.isEmpty()) {
            return;
        }

        int totalBytes = Math.toIntExact(offset);
        StagingAllocation staging = ops.stageCoalescedBytes(staged, totalBytes);
        ops.recordBatchedUploads(cmdToken, staging.bufferHandle(), staged);
        retiredResources.retire(staging.releaser(), currentFrame);
    }

    /** Convenience overload staging one {@code mipBytes} slice through {@link #uploadLayerMipBatch}. */
    public synchronized void uploadLayerMipFromBytes(
            VkCommandBuffer cmd,
            long poolImageHandle,
            int layerIndex,
            int mipLevel,
            int mipWidth,
            int mipHeight,
            ByteBuffer mipBytes,
            long currentFrame) {
        ensureOpen();
        Objects.requireNonNull(mipBytes, "mipBytes");
        if (!mipBytes.hasRemaining()) {
            return;
        }
        uploadLayerMipBatch(
                cmd,
                List.of(new MipUploadRequest(poolImageHandle, layerIndex, mipLevel, mipWidth, mipHeight, mipBytes)),
                currentFrame);
    }

    private TierATextureArrayPoolManager.PoolGpuHandle allocateArray(
            TierATextureArrayPoolManager.PoolKey key,
            int mipLevels,
            int layerCapacity,
            long reusedSampler) {
        ImageAndView allocated = ops.createArrayImageAndView(key, mipLevels, layerCapacity);
        long sampler = reusedSampler != 0L ? reusedSampler : ops.createArraySampler(mipLevels);
        // Active pools ALWAYS own their sampler; growth transfers ownership from oldPool to grown.
        AllocatedArray entry = new AllocatedArray(
                allocated.image(), allocated.allocation(), allocated.imageView(), sampler,
                key.width(), key.height(), mipLevels, layerCapacity, true);
        liveByImage.put(allocated.image(), entry);
        return new TierATextureArrayPoolManager.PoolGpuHandle(
                allocated.image(), allocated.imageView(), sampler, layerCapacity, mipLevels);
    }

    private void cancelPendingCopiesTargeting(long dstImage, long currentFrame) {
        Deque<Long> targetsToCancel = new ArrayDeque<>();
        targetsToCancel.add(dstImage);
        while (!targetsToCancel.isEmpty()) {
            long target = targetsToCancel.pollFirst();
            Iterator<PendingArrayCopy> it = pendingCopies.iterator();
            while (it.hasNext()) {
                PendingArrayCopy copy = it.next();
                if (copy.dstImage() == target) {
                    it.remove();
                    AllocatedArray src = pendingCopySources.remove(copy.srcImage());
                    if (src != null) {
                        retireAllocatedArray(src.withoutSamplerOwnership(), currentFrame);
                    }
                    targetsToCancel.add(copy.srcImage());
                }
            }
        }
    }

    private void retireAllocatedArray(AllocatedArray entry, long retireFrame) {
        retiredResources.retire(() -> entry.destroy(ops), retireFrame);
    }

    private static long alignUp(long value, int alignment) {
        long mask = alignment - 1L;
        return (value + mask) & ~mask;
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("VulkanTierAArrayBackend is closed");
        }
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        activeCmd = null;
        pendingCopies.clear();
        pendingUploads.clear();
        retiredResources.close();
        for (AllocatedArray pendingSrc : pendingCopySources.values()) {
            pendingSrc.destroy(ops);
        }
        pendingCopySources.clear();
        for (AllocatedArray array : liveByImage.values()) {
            array.destroy(ops);
        }
        liveByImage.clear();
    }

    private static final class LiveVulkanOps implements VulkanOps {
        private final VmaVulkanRuntime runtime;
        private final VkDevice device;
        private final long allocator;

        LiveVulkanOps(VmaVulkanRuntime runtime) {
            this.runtime = runtime;
            this.device = runtime.vkDevice();
            this.allocator = runtime.vmaAllocator();
        }

        @Override
        public ImageAndView createArrayImageAndView(
                TierATextureArrayPoolManager.PoolKey key, int mipLevels, int layerCapacity) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkImageCreateInfo imgInfo = VkImageCreateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                        .imageType(VK10.VK_IMAGE_TYPE_2D)
                        .format(key.vkFormat())
                        .extent(e -> e.width(key.width()).height(key.height()).depth(1))
                        .mipLevels(mipLevels)
                        .arrayLayers(layerCapacity)
                        .samples(VK10.VK_SAMPLE_COUNT_1_BIT)
                        .tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
                        .usage(VK10.VK_IMAGE_USAGE_SAMPLED_BIT
                                | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT
                                | VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT)
                        .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
                        .initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
                VmaAllocationCreateInfo allocInfo = VmaAllocationCreateInfo.calloc(stack)
                        .usage(Vma.VMA_MEMORY_USAGE_GPU_ONLY);
                LongBuffer pImg = stack.mallocLong(1);
                PointerBuffer pAlloc = stack.mallocPointer(1);
                int err = Vma.vmaCreateImage(allocator, imgInfo, allocInfo, pImg, pAlloc, null);
                if (err != VK10.VK_SUCCESS) {
                    throw new IllegalStateException("Tier A vmaCreateImage failed with VkResult " + err);
                }
                long image = pImg.get(0);
                long alloc = pAlloc.get(0);

                VkImageViewCreateInfo viewInfo = VkImageViewCreateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                        .image(image)
                        .viewType(VK10.VK_IMAGE_VIEW_TYPE_2D_ARRAY)
                        .format(key.vkFormat())
                        .subresourceRange(r -> r
                                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                                .baseMipLevel(0)
                                .levelCount(mipLevels)
                                .baseArrayLayer(0)
                                .layerCount(layerCapacity));
                LongBuffer pView = stack.mallocLong(1);
                err = VK10.vkCreateImageView(device, viewInfo, null, pView);
                if (err != VK10.VK_SUCCESS) {
                    Vma.vmaDestroyImage(allocator, image, alloc);
                    throw new IllegalStateException("Tier A vkCreateImageView failed with VkResult " + err);
                }
                return new ImageAndView(image, alloc, pView.get(0));
            }
        }

        @Override
        public long createArraySampler(int mipLevels) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkSamplerCreateInfo info = VkSamplerCreateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO)
                        .magFilter(VK10.VK_FILTER_NEAREST)
                        .minFilter(VK10.VK_FILTER_NEAREST)
                        .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_LINEAR)
                        .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                        .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                        .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                        .minLod(0.0f)
                        .maxLod(Math.max(0.0f, mipLevels - 1.0f));
                LongBuffer pSampler = stack.mallocLong(1);
                int err = VK10.vkCreateSampler(device, info, null, pSampler);
                if (err != VK10.VK_SUCCESS) {
                    throw new IllegalStateException("Tier A vkCreateSampler failed with VkResult " + err);
                }
                return pSampler.get(0);
            }
        }

        @Override
        public void destroyImageAndView(long image, long allocation, long imageView) {
            if (imageView != 0L) {
                VK10.vkDestroyImageView(device, imageView, null);
            }
            if (image != 0L) {
                Vma.vmaDestroyImage(allocator, image, allocation);
            }
        }

        @Override
        public void destroySampler(long sampler) {
            if (sampler != 0L) {
                VK10.vkDestroySampler(device, sampler, null);
            }
        }

        @Override
        public StagingAllocation stageCoalescedBytes(List<StagedUploadRegion> regions, int totalBytes) {
            VmaVulkanRuntime.GpuBuffer staging = runtime.createHostStagingBuffer(totalBytes);
            if (staging.mappedPtr() != 0L) {
                ByteBuffer mapped = MemoryUtil.memByteBuffer(staging.mappedPtr(), totalBytes);
                for (StagedUploadRegion region : regions) {
                    mapped.position(Math.toIntExact(region.stagingByteOffset()));
                    mapped.put(region.payload().slice());
                }
                Vma.vmaFlushAllocation(allocator, staging.allocation(), 0L, totalBytes);
            }
            return new StagingAllocation(staging.buffer(), () -> runtime.destroyBuffer(staging));
        }

        @Override
        public void recordCopyArrayLayers(
                Object cmdToken,
                long srcImage,
                long dstImage,
                int baseWidth,
                int baseHeight,
                int mipLevels,
                int layerCount) {
            VkCommandBuffer cmd = (VkCommandBuffer) cmdToken;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkImageMemoryBarrier2.Buffer preBarriers = VkImageMemoryBarrier2.calloc(2, stack);
                fillBarrier(preBarriers.get(0), srcImage,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                        VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                        VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_READ_BIT,
                        0, mipLevels, 0, layerCount);
                fillBarrier(preBarriers.get(1), dstImage,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                        VK13.VK_PIPELINE_STAGE_2_NONE, 0L,
                        VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                        0, mipLevels, 0, layerCount);
                VulkanSync2.cmdPipelineBarrier2(cmd, VkDependencyInfo.calloc(stack)
                        .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                        .pImageMemoryBarriers(preBarriers));

                VkImageCopy.Buffer regions = VkImageCopy.calloc(mipLevels, stack);
                for (int m = 0; m < mipLevels; m++) {
                    int mw = Math.max(1, baseWidth >> m);
                    int mh = Math.max(1, baseHeight >> m);
                    int mip = m;
                    regions.get(m)
                            .srcSubresource(s -> s.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                                    .mipLevel(mip).baseArrayLayer(0).layerCount(layerCount))
                            .dstSubresource(s -> s.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                                    .mipLevel(mip).baseArrayLayer(0).layerCount(layerCount))
                            .extent(e -> e.set(mw, mh, 1));
                }
                VK10.vkCmdCopyImage(
                        cmd, srcImage, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                        dstImage, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, regions);

                VkImageMemoryBarrier2.Buffer postBarrier = VkImageMemoryBarrier2.calloc(1, stack);
                fillBarrier(postBarrier.get(0), dstImage,
                        VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                        VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                        0, mipLevels, 0, layerCount);
                VulkanSync2.cmdPipelineBarrier2(cmd, VkDependencyInfo.calloc(stack)
                        .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                        .pImageMemoryBarriers(postBarrier));
            }
        }

        @Override
        public void recordSingleSubresourceUpload(
                Object cmdToken,
                long poolImageHandle,
                int layerIndex,
                int mipLevel,
                int mipWidth,
                int mipHeight,
                long stagingBufferHandle,
                long stagingByteOffset) {
            recordBatchedUploads(
                    cmdToken,
                    stagingBufferHandle,
                    List.of(new StagedUploadRegion(
                            poolImageHandle, layerIndex, mipLevel, mipWidth, mipHeight,
                            stagingByteOffset, ByteBuffer.allocate(0))));
        }

        @Override
        public void recordBatchedUploads(
                Object cmdToken,
                long stagingBufferHandle,
                List<StagedUploadRegion> regions) {
            VkCommandBuffer cmd = (VkCommandBuffer) cmdToken;
            int count = regions.size();
            VkImageMemoryBarrier2.Buffer preBarriers = VkImageMemoryBarrier2.calloc(count);
            VkImageMemoryBarrier2.Buffer postBarriers = VkImageMemoryBarrier2.calloc(count);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                Map<Long, List<StagedUploadRegion>> byImage = new LinkedHashMap<>();
                for (int i = 0; i < count; i++) {
                    StagedUploadRegion r = regions.get(i);
                    fillBarrier(preBarriers.get(i), r.poolImageHandle(),
                            VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                            VK13.VK_PIPELINE_STAGE_2_NONE, 0L,
                            VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                            r.mipLevel(), 1, r.layerIndex(), 1);
                    fillBarrier(postBarriers.get(i), r.poolImageHandle(),
                            VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                            VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                            VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                            r.mipLevel(), 1, r.layerIndex(), 1);
                    byImage.computeIfAbsent(r.poolImageHandle(), _ -> new ArrayList<>()).add(r);
                }

                VulkanSync2.cmdPipelineBarrier2(cmd, VkDependencyInfo.calloc(stack)
                        .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                        .pImageMemoryBarriers(preBarriers));

                for (Map.Entry<Long, List<StagedUploadRegion>> entry : byImage.entrySet()) {
                    List<StagedUploadRegion> imgRegions = entry.getValue();
                    VkBufferImageCopy.Buffer copyRegions = VkBufferImageCopy.calloc(imgRegions.size());
                    try {
                        for (int i = 0; i < imgRegions.size(); i++) {
                            StagedUploadRegion r = imgRegions.get(i);
                            copyRegions.get(i)
                                    .bufferOffset(r.stagingByteOffset())
                                    .bufferRowLength(0)
                                    .bufferImageHeight(0)
                                    .imageSubresource(s -> s
                                            .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                                            .mipLevel(r.mipLevel())
                                            .baseArrayLayer(r.layerIndex())
                                            .layerCount(1))
                                    .imageOffset(o -> o.set(0, 0, 0))
                                    .imageExtent(e -> e.set(r.mipWidth(), r.mipHeight(), 1));
                        }
                        VK10.vkCmdCopyBufferToImage(
                                cmd, stagingBufferHandle, entry.getKey(),
                                VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copyRegions);
                    } finally {
                        copyRegions.free();
                    }
                }

                VulkanSync2.cmdPipelineBarrier2(cmd, VkDependencyInfo.calloc(stack)
                        .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                        .pImageMemoryBarriers(postBarriers));
            } finally {
                preBarriers.free();
                postBarriers.free();
            }
        }

        private static void fillBarrier(
                VkImageMemoryBarrier2 barrier,
                long image,
                int oldLayout,
                int newLayout,
                long srcStage,
                long srcAccess,
                long dstStage,
                long dstAccess,
                int baseMip,
                int mipCount,
                int baseLayer,
                int layerCount) {
            barrier.sType(VK13.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2)
                    .srcStageMask(srcStage)
                    .srcAccessMask(srcAccess)
                    .dstStageMask(dstStage)
                    .dstAccessMask(dstAccess)
                    .oldLayout(oldLayout)
                    .newLayout(newLayout)
                    .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .image(image)
                    .subresourceRange(r -> r
                            .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                            .baseMipLevel(baseMip)
                            .levelCount(mipCount)
                            .baseArrayLayer(baseLayer)
                            .layerCount(layerCount));
        }
    }
}
