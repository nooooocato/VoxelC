package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.material.TierATextureArrayPoolManager;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Headless unit tests for {@link VulkanTierAArrayBackend} verifying sampler ownership across
 * multi-step growth, deferred copy recording without dangling command buffers, delayed old-pool
 * retirement until copy execution, and coalesced batched staging uploads.
 */
final class VulkanTierAArrayBackendTest {

    private static final TierATextureArrayPoolManager.PoolKey KEY_16 =
            new TierATextureArrayPoolManager.PoolKey(
                    TierATextureArrayPoolManager.PoolKind.COLOR, 16, 16, VK10.VK_FORMAT_R8G8B8A8_SRGB);

    @Test
    void samplerOwnershipTransfersAcrossMultipleGrowthStepsAndDestroysExactlyOnce() {
        FakeVulkanOps ops = new FakeVulkanOps();
        VulkanTierAArrayBackend backend = new VulkanTierAArrayBackend(ops);

        var p1 = backend.createPool(KEY_16, 5, 4);
        assertEquals(1, ops.createdSamplers.size());
        long sampler = p1.samplerHandle();

        // Grow twice inside active frames: p1 -> p2 -> p3.
        backend.beginFrameInternal("cmd-1", 1L);
        var p2 = backend.growAndCopyPool(KEY_16, p1, 8, 4, 1L);
        assertEquals(sampler, p2.samplerHandle());
        backend.endFrame();

        backend.beginFrameInternal("cmd-2", 2L);
        var p3 = backend.growAndCopyPool(KEY_16, p2, 16, 8, 2L);
        assertEquals(sampler, p3.samplerHandle());
        backend.endFrame();

        // Drain far past retirement of p1 and p2: their images must be destroyed, sampler MUST remain alive.
        backend.flushPendingOperationsInternal("cmd-10", 10L);
        assertTrue(ops.destroyedImages.contains(p1.imageHandle()));
        assertTrue(ops.destroyedImages.contains(p2.imageHandle()));
        assertTrue(ops.destroyedSamplers.isEmpty(), "Sampler must not be destroyed while active pool p3 uses it");

        // Retiring final active pool p3 destroys the sampler exactly once after 3 frames.
        backend.retirePool(p3, 10L);
        backend.flushPendingOperationsInternal("cmd-12", 12L);
        assertTrue(ops.destroyedSamplers.isEmpty());
        backend.flushPendingOperationsInternal("cmd-13", 13L);
        assertEquals(List.of(sampler), ops.destroyedSamplers);

        // Close must NOT double-destroy the sampler.
        backend.close();
        assertEquals(List.of(sampler), ops.destroyedSamplers);
    }

    @Test
    void deferredGrowthNeverReusesEndedCommandBufferAndDefersOldPoolRetirementUntilCopyExecutes() {
        FakeVulkanOps ops = new FakeVulkanOps();
        VulkanTierAArrayBackend backend = new VulkanTierAArrayBackend(ops);

        backend.beginFrameInternal("cmd-frame-1", 1L);
        var p1 = backend.createPool(KEY_16, 5, 4);
        backend.endFrame();

        // Grow OUTSIDE any active command buffer (simulating async texture load between frames).
        var p2 = backend.growAndCopyPool(KEY_16, p1, 8, 4, 1L);
        var p3 = backend.growAndCopyPool(KEY_16, p2, 16, 8, 1L);

        assertEquals(0, ops.copyRecords.size(), "Must NOT record onto ended cmd-frame-1");
        assertEquals(2, backend.pendingCopyCount());
        assertFalse(ops.destroyedImages.contains(p1.imageHandle()));
        assertFalse(ops.destroyedImages.contains(p2.imageHandle()));

        // Flush much later on frame 20 with a fresh command buffer: copies execute in FIFO order (p1->p2, p2->p3)
        // and p1/p2 are retired against execution frame 20 (NOT frame 1!).
        backend.flushPendingOperationsInternal("cmd-frame-20", 20L);
        assertEquals(0, backend.pendingCopyCount());
        assertEquals(2, ops.copyRecords.size());
        assertEquals(new CopyRecord("cmd-frame-20", p1.imageHandle(), p2.imageHandle(), 4), ops.copyRecords.get(0));
        assertEquals(new CopyRecord("cmd-frame-20", p2.imageHandle(), p3.imageHandle(), 8), ops.copyRecords.get(1));

        // At frame 22 (< 20 + 3), p1 and p2 MUST still be alive for in-flight GPU execution.
        backend.flushPendingOperationsInternal("cmd-frame-22", 22L);
        assertFalse(ops.destroyedImages.contains(p1.imageHandle()));
        assertFalse(ops.destroyedImages.contains(p2.imageHandle()));

        // At frame 23 (>= 20 + 3), p1 and p2 are destroyed cleanly while p3 + sampler stay alive.
        backend.flushPendingOperationsInternal("cmd-frame-23", 23L);
        assertTrue(ops.destroyedImages.contains(p1.imageHandle()));
        assertTrue(ops.destroyedImages.contains(p2.imageHandle()));
        assertTrue(ops.destroyedSamplers.isEmpty());

        backend.close();
        assertTrue(ops.destroyedImages.contains(p3.imageHandle()));
        assertEquals(List.of(p1.samplerHandle()), ops.destroyedSamplers);
    }

    @Test
    void coalescesQueuedLayerMipUploadsIntoSingleStagingBufferAndSingleBatchedUploadCall() {
        FakeVulkanOps ops = new FakeVulkanOps();
        VulkanTierAArrayBackend backend = new VulkanTierAArrayBackend(ops);
        var pool = backend.createPool(KEY_16, 3, 4);

        // Enqueue 4 mip uploads (varying sizes, testing 16B alignment) and mutate caller buffer afterward.
        ByteBuffer mutable = ByteBuffer.wrap(new byte[] {1, 2, 3, 4, 5});
        backend.enqueueLayerMipUpload(pool.imageHandle(), 0, 0, 16, 16, mutable);
        mutable.put(0, (byte) 99);
        backend.enqueueLayerMipUpload(pool.imageHandle(), 0, 1, 8, 8, ByteBuffer.wrap(new byte[16]));
        backend.enqueueLayerMipUpload(pool.imageHandle(), 1, 0, 16, 16, ByteBuffer.wrap(new byte[32]));
        backend.enqueueLayerMipUpload(pool.imageHandle(), 1, 1, 8, 8, ByteBuffer.wrap(new byte[12]));
        assertEquals(4, backend.pendingUploadCount());

        backend.beginFrameInternal("cmd-upload", 5L);
        backend.endFrame();

        assertEquals(0, backend.pendingUploadCount());
        assertEquals(1, ops.stagingAllocationsCreated, "All 4 mip uploads must share 1 coalesced staging buffer");
        assertEquals(1, ops.batchedUploadCalls.size(), "All 4 mip uploads must emit 1 merged barrier/upload batch");
        BatchedUploadRecord rec = ops.batchedUploadCalls.getFirst();
        assertEquals("cmd-upload", rec.cmdToken());
        assertEquals(4, rec.regions().size());
        // Verify 16B alignment of staging offsets and defensive copy preservation.
        assertEquals(0L, rec.regions().get(0).stagingByteOffset());
        assertEquals((byte) 1, rec.regions().get(0).payload().get(0));
        assertEquals(16L, rec.regions().get(1).stagingByteOffset());
        assertEquals(32L, rec.regions().get(2).stagingByteOffset());
        assertEquals(64L, rec.regions().get(3).stagingByteOffset());

        // Staging buffer retires after 3 frames (frame 5 + 3 = 8).
        backend.flushPendingOperationsInternal("cmd-7", 7L);
        assertEquals(0, ops.stagingAllocationsDestroyed);
        backend.flushPendingOperationsInternal("cmd-8", 8L);
        assertEquals(1, ops.stagingAllocationsDestroyed);

        backend.close();
    }

    @Test
    void deferredUploadsAndGrowthCopiesPreserveStrictFifoOrderingAcrossBothOfflineAndInFrameCalls() {
        FakeVulkanOps ops = new FakeVulkanOps();
        VulkanTierAArrayBackend backend = new VulkanTierAArrayBackend(ops);

        // Offline: upload to p1 -> grow p1->p2 -> upload to p2 -> flush
        var p1 = backend.createPool(KEY_16, 3, 4);
        backend.enqueueLayerMipUpload(p1.imageHandle(), 0, 0, 16, 16, ByteBuffer.wrap(new byte[16]));
        var p2 = backend.growAndCopyPool(KEY_16, p1, 8, 4, 1L);
        backend.enqueueLayerMipUpload(p2.imageHandle(), 4, 0, 16, 16, ByteBuffer.wrap(new byte[16]));

        assertEquals(1, backend.pendingCopyCount());
        assertEquals(2, backend.pendingUploadCount());

        backend.flushPendingOperationsInternal("cmd-fifo", 5L);
        assertEquals(0, backend.pendingCopyCount());
        assertEquals(0, backend.pendingUploadCount());
        assertEquals(
                List.of(
                        "upload:" + p1.imageHandle() + ":0",
                        "copy:" + p1.imageHandle() + "->" + p2.imageHandle(),
                        "upload:" + p2.imageHandle() + ":4"),
                ops.eventTimeline,
                "Uploads queued before growth MUST execute before copy, and uploads queued after growth after copy");

        // In-frame: enqueue upload to p2, then immediately grow p2->p3 inside active frame
        ops.eventTimeline.clear();
        backend.beginFrameInternal("cmd-inframe", 6L);
        backend.enqueueLayerMipUpload(p2.imageHandle(), 5, 0, 16, 16, ByteBuffer.wrap(new byte[16]));
        var p3 = backend.growAndCopyPool(KEY_16, p2, 16, 8, 6L);
        backend.endFrame();

        assertEquals(
                List.of(
                        "upload:" + p2.imageHandle() + ":5",
                        "copy:" + p2.imageHandle() + "->" + p3.imageHandle()),
                ops.eventTimeline,
                "In-frame growth MUST flush queued uploads onto oldPool before copying oldPool->newPool");

        backend.close();
    }

    @Test
    void retiringGrownPoolBeforeFlushCancelsObsoletePendingCopiesAndUploadsCleanly() {
        FakeVulkanOps ops = new FakeVulkanOps();
        VulkanTierAArrayBackend backend = new VulkanTierAArrayBackend(ops);

        var p1 = backend.createPool(KEY_16, 5, 4);
        backend.enqueueLayerMipUpload(p1.imageHandle(), 0, 0, 16, 16, ByteBuffer.wrap(new byte[16]));
        var p2 = backend.growAndCopyPool(KEY_16, p1, 8, 4, 1L);
        backend.enqueueLayerMipUpload(p2.imageHandle(), 4, 0, 16, 16, ByteBuffer.wrap(new byte[16]));
        assertEquals(1, backend.pendingCopyCount());
        assertEquals(2, backend.pendingUploadCount());

        // Resource reload retires p2 before p1->p2 or uploads ever flushed.
        backend.retirePool(p2, 2L);
        assertEquals(0, backend.pendingCopyCount());
        assertEquals(0, backend.pendingUploadCount(), "Uploads targeting retired pool and cancelled source must be pruned");

        backend.flushPendingOperationsInternal("cmd-5", 5L);
        assertEquals(0, ops.copyRecords.size(), "Obsolete copy into retired pool must be cancelled");
        assertEquals(0, ops.batchedUploadCalls.size(), "Obsolete uploads into retired pools must not execute");
        assertTrue(ops.destroyedImages.contains(p1.imageHandle()));
        assertTrue(ops.destroyedImages.contains(p2.imageHandle()));
        assertEquals(List.of(p1.samplerHandle()), ops.destroyedSamplers);

        backend.close();
    }

    private record CopyRecord(Object cmdToken, long srcImage, long dstImage, int layerCount) {
    }

    private record BatchedUploadRecord(
            Object cmdToken, long stagingBuffer, List<VulkanTierAArrayBackend.StagedUploadRegion> regions) {
    }

    private static final class FakeVulkanOps implements VulkanTierAArrayBackend.VulkanOps {
        private final AtomicLong nextHandle = new AtomicLong(0x1000L);
        final List<Long> createdSamplers = new ArrayList<>();
        final List<Long> destroyedSamplers = new ArrayList<>();
        final List<Long> destroyedImages = new ArrayList<>();
        final List<CopyRecord> copyRecords = new ArrayList<>();
        final List<BatchedUploadRecord> batchedUploadCalls = new ArrayList<>();
        final List<String> eventTimeline = new ArrayList<>();
        int stagingAllocationsCreated;
        int stagingAllocationsDestroyed;

        @Override
        public VulkanTierAArrayBackend.ImageAndView createArrayImageAndView(
                TierATextureArrayPoolManager.PoolKey key, int mipLevels, int layerCapacity) {
            return new VulkanTierAArrayBackend.ImageAndView(
                    nextHandle.getAndIncrement(),
                    nextHandle.getAndIncrement(),
                    nextHandle.getAndIncrement());
        }

        @Override
        public long createArraySampler(int mipLevels) {
            long h = nextHandle.getAndIncrement();
            createdSamplers.add(h);
            return h;
        }

        @Override
        public void destroyImageAndView(long image, long allocation, long imageView) {
            destroyedImages.add(image);
        }

        @Override
        public void destroySampler(long sampler) {
            destroyedSamplers.add(sampler);
        }

        @Override
        public VulkanTierAArrayBackend.StagingAllocation stageCoalescedBytes(
                List<VulkanTierAArrayBackend.StagedUploadRegion> regions, int totalBytes) {
            stagingAllocationsCreated++;
            long buf = nextHandle.getAndIncrement();
            return new VulkanTierAArrayBackend.StagingAllocation(buf, () -> stagingAllocationsDestroyed++);
        }

        @Override
        public void recordCopyArrayLayers(
                Object cmdToken, long srcImage, long dstImage,
                int baseWidth, int baseHeight, int mipLevels, int layerCount) {
            copyRecords.add(new CopyRecord(cmdToken, srcImage, dstImage, layerCount));
            eventTimeline.add("copy:" + srcImage + "->" + dstImage);
        }

        @Override
        public void recordSingleSubresourceUpload(
                Object cmdToken, long poolImageHandle, int layerIndex, int mipLevel,
                int mipWidth, int mipHeight, long stagingBufferHandle, long stagingByteOffset) {
            // Covered via recordBatchedUploads in batch tests.
        }

        @Override
        public void recordBatchedUploads(
                Object cmdToken, long stagingBufferHandle,
                List<VulkanTierAArrayBackend.StagedUploadRegion> regions) {
            batchedUploadCalls.add(new BatchedUploadRecord(cmdToken, stagingBufferHandle, List.copyOf(regions)));
            for (VulkanTierAArrayBackend.StagedUploadRegion r : regions) {
                eventTimeline.add("upload:" + r.poolImageHandle() + ":" + r.layerIndex());
            }
        }
    }
}
