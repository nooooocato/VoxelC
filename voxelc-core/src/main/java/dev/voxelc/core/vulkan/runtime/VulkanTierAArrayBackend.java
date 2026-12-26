package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.material.TierATextureArrayPoolManager;
import dev.voxelc.core.rendergraph.DeferredCloseQueue;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Native Vulkan 1.2+ / VMA {@link TierATextureArrayPoolManager.TierAArrayBackend} owning {@code
 * VK_IMAGE_TYPE_2D} mipmapped texture array pools, FIFO-ordered coalesced batched staging uploads
 * and deferred GPU-to-GPU array growth copies (never retaining submitted {@link VkCommandBuffer}
 * handles across frames), sampler ownership transfer, and 3-frame deferred pool retirement.
 */
public final class VulkanTierAArrayBackend
        implements TierATextureArrayPoolManager.TierAArrayBackend, AutoCloseable {

    private static final int STAGING_OFFSET_ALIGNMENT = 16;

    /**
     * Immutable mip payload upload request for coalesced single-staging-buffer + merged-barrier
     * uploads.
     *
     * @param poolImageHandle target {@code VkImage} handle
     * @param layerIndex destination array layer
     * @param mipLevel destination mip level
     * @param mipWidth mip width in texels
     * @param mipHeight mip height in texels
     * @param mipBytes payload bytes (read from position to limit)
     */
    public record MipUploadRequest(
            long poolImageHandle,
            int layerIndex,
            int mipLevel,
            int mipWidth,
            int mipHeight,
            ByteBuffer mipBytes) {
        public MipUploadRequest {
            Objects.requireNonNull(mipBytes, "mipBytes");
            if (layerIndex < 0 || mipLevel < 0 || mipWidth <= 0 || mipHeight <= 0) {
                throw new IllegalArgumentException(
                        "Invalid mip upload target: layer="
                                + layerIndex
                                + ", mip="
                                + mipLevel
                                + ", extent="
                                + mipWidth
                                + "x"
                                + mipHeight);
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
            ByteBuffer payload) {}

    record StagingAllocation(long bufferHandle, AutoCloseable releaser) {}

    record ImageAndView(long image, long allocation, long imageView) {}

    /** Internal Vulkan/VMA operations seam enabling deterministic headless unit testing. */
    interface VulkanOps {
        ImageAndView createArrayImageAndView(
                TierATextureArrayPoolManager.PoolKey key, int mipLevels, int layerCapacity);

        default long createArraySampler(int mipLevels) {
            return createArraySampler(mipLevels, 0.0f, 1);
        }

        default long createArraySampler(int mipLevels, float mipLodBias, int maxAnisotropy) {
            return createArraySampler(mipLevels);
        }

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
                Object cmdToken, long stagingBufferHandle, List<StagedUploadRegion> regions);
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
            boolean ownsSampler) {
        AllocatedArray withSampler(long newSampler) {
            return new AllocatedArray(
                    image,
                    allocation,
                    imageView,
                    newSampler,
                    width,
                    height,
                    mipLevels,
                    layerCapacity,
                    true);
        }

        AllocatedArray withoutSamplerOwnership() {
            return new AllocatedArray(
                    image,
                    allocation,
                    imageView,
                    0L,
                    width,
                    height,
                    mipLevels,
                    layerCapacity,
                    false);
        }

        void destroy(VulkanOps ops) {
            if (ownsSampler && sampler != 0L) {
                ops.destroySampler(sampler);
            }
            ops.destroyImageAndView(image, allocation, imageView);
        }
    }

    private sealed interface PendingOp permits PendingArrayCopy, PendingUploadOp {}

    private record PendingArrayCopy(
            long srcImage,
            long dstImage,
            int baseWidth,
            int baseHeight,
            int mipLevels,
            int layerCount)
            implements PendingOp {}

    private record PendingUploadOp(MipUploadRequest request) implements PendingOp {}

    private record PoolSlotKey(TierATextureArrayPoolManager.PoolKind kind, int poolId) {}

    private record PendingDescriptorPublish(long imageHandle, Runnable publishAction) {}

    private final VulkanOps ops;
    private final Map<Long, AllocatedArray> liveByImage = new HashMap<>();
    private final Map<Long, AllocatedArray> pendingCopySources = new HashMap<>();
    private final Deque<PendingOp> pendingOps = new ArrayDeque<>();
    private final Map<PoolSlotKey, PendingDescriptorPublish> pendingDescriptorPublishes =
            new LinkedHashMap<>();
    private final DeferredCloseQueue<AutoCloseable> retiredResources = new DeferredCloseQueue<>(3);
    private Object activeCmd;
    private long activeFrameIndex;
    private float samplerMipLodBias;
    private int samplerMaxAnisotropy = 1;
    private boolean closed;

    /** Creates a Vulkan Tier A array backend bound to {@code runtime}. */
    public VulkanTierAArrayBackend(VmaVulkanRuntime runtime) {
        this(runtime, false);
    }

    /**
     * Creates a Vulkan Tier A array backend with explicit device {@code samplerAnisotropy}
     * capability.
     */
    public VulkanTierAArrayBackend(VmaVulkanRuntime runtime, boolean samplerAnisotropyEnabled) {
        this(
                new LiveTierAVulkanOps(
                        Objects.requireNonNull(runtime, "runtime"), samplerAnisotropyEnabled));
    }

    VulkanTierAArrayBackend(VulkanOps ops) {
        this.ops = Objects.requireNonNull(ops, "ops");
    }

    /**
     * Updates active sampler LOD bias and anisotropy; returns {@code true} if parameters changed.
     */
    public synchronized boolean configureSampler(float mipLodBias, int maxAnisotropy) {
        float clampedBias = Float.isFinite(mipLodBias) ? Math.clamp(mipLodBias, -2.0f, 2.0f) : 0.0f;
        if (clampedBias == 0.0f) {
            clampedBias = 0.0f;
        }
        int clampedAniso = Math.clamp(maxAnisotropy, 1, 16);
        if (Float.floatToRawIntBits(clampedBias) == Float.floatToRawIntBits(this.samplerMipLodBias)
                && clampedAniso == this.samplerMaxAnisotropy) {
            return false;
        }
        this.samplerMipLodBias = clampedBias;
        this.samplerMaxAnisotropy = clampedAniso;
        return true;
    }

    @Override
    public synchronized long recreatePoolSampler(
            TierATextureArrayPoolManager.PoolGpuHandle pool, long currentFrame) {
        ensureOpen();
        if (pool == null || pool.imageHandle() == 0L) {
            return 0L;
        }
        AllocatedArray live = liveByImage.get(pool.imageHandle());
        if (live == null) {
            return pool.samplerHandle();
        }
        long newSampler =
                ops.createArraySampler(pool.mipLevels(), samplerMipLodBias, samplerMaxAnisotropy);
        long oldSampler = live.sampler();
        liveByImage.put(pool.imageHandle(), live.withSampler(newSampler));
        if (live.ownsSampler() && oldSampler != 0L) {
            retiredResources.retire(() -> ops.destroySampler(oldSampler), currentFrame);
        }
        return newSampler;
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
     * Leaves the active command recording window, clearing any {@link VkCommandBuffer} reference so
     * submitted command buffers are never retained or reused across frames.
     */
    public synchronized void endFrame() {
        this.activeCmd = null;
    }

    /**
     * Explicitly drains expired retirements and flushes all queued deferred array copies and mip
     * uploads onto {@code cmd} in exact FIFO submission order, coalescing contiguous upload runs
     * into single staging/barrier batches and retiring copied old pools against {@code frameIndex}.
     */
    public synchronized void flushPendingOperations(VkCommandBuffer cmd, long frameIndex) {
        flushPendingOperationsInternal(Objects.requireNonNull(cmd, "cmd"), frameIndex);
    }

    synchronized void flushPendingOperationsInternal(Object cmdToken, long frameIndex) {
        ensureOpen();
        Objects.requireNonNull(cmdToken, "cmd");
        retiredResources.drainExpired(frameIndex);

        while (!pendingOps.isEmpty()) {
            PendingOp head = pendingOps.peekFirst();
            switch (head) {
                case PendingUploadOp _ -> {
                    List<MipUploadRequest> batch = new ArrayList<>();
                    while (pendingOps.peekFirst() instanceof PendingUploadOp upload) {
                        pendingOps.pollFirst();
                        batch.add(upload.request());
                    }
                    uploadLayerMipBatchInternal(cmdToken, batch, frameIndex);
                }
                case PendingArrayCopy copy -> {
                    pendingOps.pollFirst();
                    ops.recordCopyArrayLayers(
                            cmdToken,
                            copy.srcImage(),
                            copy.dstImage(),
                            copy.baseWidth(),
                            copy.baseHeight(),
                            copy.mipLevels(),
                            copy.layerCount());
                    AllocatedArray src = pendingCopySources.remove(copy.srcImage());
                    if (src != null) {
                        retireAllocatedArray(src.withoutSamplerOwnership(), frameIndex);
                    }
                }
            }
        }

        if (!pendingDescriptorPublishes.isEmpty()) {
            List<PendingDescriptorPublish> toPublish =
                    List.copyOf(pendingDescriptorPublishes.values());
            pendingDescriptorPublishes.clear();
            for (PendingDescriptorPublish pending : toPublish) {
                pending.publishAction().run();
            }
        }
    }

    @Override
    public synchronized void scheduleDescriptorPublish(
            TierATextureArrayPoolManager.PoolKind kind,
            int poolId,
            TierATextureArrayPoolManager.PoolGpuHandle handle,
            Runnable publishAction) {
        ensureOpen();
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(handle, "handle");
        Objects.requireNonNull(publishAction, "publishAction");
        // Always defer Set 2 publication until flushPendingOperations has recorded the image's
        // UNDEFINED -> TRANSFER_DST -> SHADER_READ_ONLY_OPTIMAL copy/upload barriers onto cmd.
        pendingDescriptorPublishes.put(
                new PoolSlotKey(kind, poolId),
                new PendingDescriptorPublish(handle.imageHandle(), publishAction));
    }

    /**
     * @return number of deferred array growth copies awaiting {@link #flushPendingOperations}.
     */
    public synchronized int pendingCopyCount() {
        int count = 0;
        for (PendingOp op : pendingOps) {
            if (op instanceof PendingArrayCopy) {
                count++;
            }
        }
        return count;
    }

    /**
     * @return number of deferred mip upload requests awaiting {@link #flushPendingOperations}.
     */
    public synchronized int pendingUploadCount() {
        int count = 0;
        for (PendingOp op : pendingOps) {
            if (op instanceof PendingUploadOp) {
                count++;
            }
        }
        return count;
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
                // Flush any in-frame queued uploads before copying from oldPool so source layers
                // are populated.
                if (!pendingOps.isEmpty()) {
                    flushPendingOperationsInternal(activeCmd, activeFrameIndex);
                }
                ops.recordCopyArrayLayers(
                        activeCmd,
                        oldPool.imageHandle(),
                        grown.imageHandle(),
                        key.width(),
                        key.height(),
                        oldPool.mipLevels(),
                        copyLayerCount);
                if (disownedOld != null) {
                    retireAllocatedArray(disownedOld, activeFrameIndex);
                }
            } else {
                // Keep oldPool alive until flushPendingOperations actually records the copy on a
                // live cmd.
                if (disownedOld != null) {
                    pendingCopySources.put(disownedOld.image(), disownedOld);
                }
                pendingOps.addLast(
                        new PendingArrayCopy(
                                oldPool.imageHandle(),
                                grown.imageHandle(),
                                key.width(),
                                key.height(),
                                oldPool.mipLevels(),
                                copyLayerCount));
            }
        } else if (disownedOld != null) {
            retireAllocatedArray(disownedOld, currentFrame);
        }
        return grown;
    }

    @Override
    public synchronized void retirePool(
            TierATextureArrayPoolManager.PoolGpuHandle pool, long currentFrame) {
        if (pool == null) {
            return;
        }
        long imageHandle = pool.imageHandle();
        cancelPendingOpsTargeting(imageHandle, currentFrame);
        AllocatedArray removed = liveByImage.remove(imageHandle);
        if (removed != null) {
            retireAllocatedArray(removed, currentFrame);
        }
    }

    /**
     * Queues a mip upload defensively copying {@code mipBytes} for FIFO-ordered coalesced flush on
     * the next {@link #beginFrame} / {@link #flushPendingOperations} call.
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
        pendingOps.addLast(
                new PendingUploadOp(
                        new MipUploadRequest(
                                poolImageHandle,
                                layerIndex,
                                mipLevel,
                                mipWidth,
                                mipHeight,
                                ByteBuffer.wrap(copy))));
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
                cmd,
                poolImageHandle,
                layerIndex,
                mipLevel,
                mipWidth,
                mipHeight,
                stagingBufferHandle,
                stagingByteOffset);
    }

    /**
     * Uploads multiple layer/mip payloads using ONE coalesced host staging buffer and TWO merged
     * Synchronization2 barrier batches (one pre-copy, one post-copy) instead of per-mip
     * staging/barriers.
     */
    public synchronized void uploadLayerMipBatch(
            VkCommandBuffer cmd, List<MipUploadRequest> requests, long currentFrame) {
        uploadLayerMipBatchInternal(Objects.requireNonNull(cmd, "cmd"), requests, currentFrame);
    }

    synchronized void uploadLayerMipBatchInternal(
            Object cmdToken, List<MipUploadRequest> requests, long currentFrame) {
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
            staged.add(
                    new StagedUploadRegion(
                            req.poolImageHandle(),
                            req.layerIndex(),
                            req.mipLevel(),
                            req.mipWidth(),
                            req.mipHeight(),
                            offset,
                            slice));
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

    /**
     * Convenience overload staging one {@code mipBytes} slice through {@link #uploadLayerMipBatch}.
     */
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
                List.of(
                        new MipUploadRequest(
                                poolImageHandle,
                                layerIndex,
                                mipLevel,
                                mipWidth,
                                mipHeight,
                                mipBytes)),
                currentFrame);
    }

    private TierATextureArrayPoolManager.PoolGpuHandle allocateArray(
            TierATextureArrayPoolManager.PoolKey key,
            int mipLevels,
            int layerCapacity,
            long reusedSampler) {
        ImageAndView allocated = ops.createArrayImageAndView(key, mipLevels, layerCapacity);
        long sampler =
                reusedSampler != 0L
                        ? reusedSampler
                        : ops.createArraySampler(
                                mipLevels, samplerMipLodBias, samplerMaxAnisotropy);
        // Active pools ALWAYS own their sampler; growth transfers ownership from oldPool to grown.
        AllocatedArray entry =
                new AllocatedArray(
                        allocated.image(),
                        allocated.allocation(),
                        allocated.imageView(),
                        sampler,
                        key.width(),
                        key.height(),
                        mipLevels,
                        layerCapacity,
                        true);
        liveByImage.put(allocated.image(), entry);
        return new TierATextureArrayPoolManager.PoolGpuHandle(
                allocated.image(), allocated.imageView(), sampler, layerCapacity, mipLevels);
    }

    private void cancelPendingOpsTargeting(long dstImage, long currentFrame) {
        Set<Long> cancelledImages = new HashSet<>();
        Deque<Long> targetsToCancel = new ArrayDeque<>();
        cancelledImages.add(dstImage);
        targetsToCancel.add(dstImage);

        while (!targetsToCancel.isEmpty()) {
            long target = targetsToCancel.pollFirst();
            Iterator<PendingOp> it = pendingOps.iterator();
            while (it.hasNext()) {
                if (it.next() instanceof PendingArrayCopy copy && copy.dstImage() == target) {
                    it.remove();
                    AllocatedArray src = pendingCopySources.remove(copy.srcImage());
                    if (src != null) {
                        retireAllocatedArray(src.withoutSamplerOwnership(), currentFrame);
                    }
                    if (cancelledImages.add(copy.srcImage())) {
                        targetsToCancel.add(copy.srcImage());
                    }
                }
            }
        }

        // Prune queued mip uploads and deferred Set 2 descriptor updates targeting retired images.
        pendingOps.removeIf(op ->
                op instanceof PendingUploadOp upload
                        && cancelledImages.contains(upload.request().poolImageHandle()));
        pendingDescriptorPublishes
                .values()
                .removeIf(pending -> cancelledImages.contains(pending.imageHandle()));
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
        pendingOps.clear();
        pendingDescriptorPublishes.clear();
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
}
