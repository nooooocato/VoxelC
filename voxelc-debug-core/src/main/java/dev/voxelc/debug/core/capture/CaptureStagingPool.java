package dev.voxelc.debug.core.capture;

import dev.voxelc.core.rendergraph.DeferredCloseQueue;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.Objects;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.util.vma.VmaAllocationInfo;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferCreateInfo;

/**
 * Cold-path host-cached staging buffer pool with deferred {@link DeferredCloseQueue} reclamation so
 * readback staging buffers are never destroyed while still referenced by in-flight GPU frames.
 */
public final class CaptureStagingPool implements AutoCloseable {

    /** Allocated host-visible readback staging buffer descriptor. */
    public record StagingBuffer(
            long bufferHandle, long allocationHandle, long byteSize, long mappedPtr) {}

    /**
     * Pluggable VMA/test backend for allocating, invalidating, reading, and destroying staging
     * buffers.
     */
    public interface StagingOps {
        StagingBuffer allocate(long byteSize);

        void invalidate(StagingBuffer buffer);

        byte[] readBytes(StagingBuffer buffer, int byteLength);

        void destroy(StagingBuffer buffer);
    }

    /** Production VMA host-cached random-access staging backend. */
    public static final class VmaStagingOps implements StagingOps {
        private final long allocator;

        public VmaStagingOps(long allocator) {
            if (allocator == 0L) {
                throw new IllegalArgumentException("allocator must be non-zero");
            }
            this.allocator = allocator;
        }

        @Override
        public StagingBuffer allocate(long byteSize) {
            long actualSize = Math.max(4L, byteSize);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkBufferCreateInfo bufInfo =
                        VkBufferCreateInfo.calloc(stack)
                                .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                                .size(actualSize)
                                .usage(VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT)
                                .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
                VmaAllocationCreateInfo allocInfo =
                        VmaAllocationCreateInfo.calloc(stack)
                                .usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_HOST)
                                .flags(
                                        Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_RANDOM_BIT
                                                | Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT);
                LongBuffer pBuf = stack.mallocLong(1);
                PointerBuffer pAlloc = stack.mallocPointer(1);
                VmaAllocationInfo outInfo = VmaAllocationInfo.calloc(stack);
                int err = Vma.vmaCreateBuffer(allocator, bufInfo, allocInfo, pBuf, pAlloc, outInfo);
                if (err != VK10.VK_SUCCESS || outInfo.pMappedData() == 0L) {
                    if (err == VK10.VK_SUCCESS) {
                        Vma.vmaDestroyBuffer(allocator, pBuf.get(0), pAlloc.get(0));
                    }
                    throw new IllegalStateException(
                            "vmaCreateBuffer (capture staging) failed with VkResult " + err);
                }
                return new StagingBuffer(
                        pBuf.get(0), pAlloc.get(0), actualSize, outInfo.pMappedData());
            }
        }

        @Override
        public void invalidate(StagingBuffer buffer) {
            if (buffer != null && buffer.allocationHandle() != 0L) {
                Vma.vmaInvalidateAllocation(
                        allocator, buffer.allocationHandle(), 0L, buffer.byteSize());
            }
        }

        @Override
        public byte[] readBytes(StagingBuffer buffer, int byteLength) {
            int len = Math.max(0, Math.min(byteLength, Math.toIntExact(buffer.byteSize())));
            byte[] out = new byte[len];
            if (len > 0 && buffer.mappedPtr() != 0L) {
                ByteBuffer mapped = MemoryUtil.memByteBuffer(buffer.mappedPtr(), len);
                mapped.get(out);
            }
            return out;
        }

        @Override
        public void destroy(StagingBuffer buffer) {
            if (buffer != null && buffer.bufferHandle() != 0L) {
                Vma.vmaDestroyBuffer(allocator, buffer.bufferHandle(), buffer.allocationHandle());
            }
        }
    }

    private final StagingOps ops;
    private final DeferredCloseQueue<AutoCloseable> retiredQueue;
    private boolean closed;

    public CaptureStagingPool(StagingOps ops, int retireDelayFrames) {
        this.ops = Objects.requireNonNull(ops, "ops");
        this.retiredQueue = new DeferredCloseQueue<>(Math.max(1, retireDelayFrames));
    }

    /** Allocates a host-cached staging buffer of at least {@code byteSize} bytes. */
    public StagingBuffer allocate(long byteSize) {
        if (closed) {
            throw new IllegalStateException("CaptureStagingPool is closed");
        }
        return ops.allocate(Math.max(4L, byteSize));
    }

    /** Invalidates host cache and copies {@code byteLength} bytes out of {@code buffer}. */
    public byte[] invalidateAndRead(StagingBuffer buffer, int byteLength) {
        Objects.requireNonNull(buffer, "buffer");
        ops.invalidate(buffer);
        return ops.readBytes(buffer, byteLength);
    }

    /** Retires {@code buffer} for deferred destruction after {@code retireDelayFrames} frames. */
    public void retire(StagingBuffer buffer, long currentFrameIndex) {
        if (buffer == null) {
            return;
        }
        if (closed) {
            ops.destroy(buffer);
            return;
        }
        retiredQueue.retire(() -> ops.destroy(buffer), currentFrameIndex);
    }

    /**
     * Retires an auxiliary GPU resource (e.g. cold-path {@code VkQueryPool}) via the same deferred
     * frame queue.
     */
    public void retireResource(AutoCloseable resource, long currentFrameIndex) {
        if (resource == null) {
            return;
        }
        if (closed) {
            try {
                resource.close();
            } catch (Exception _) {
                // Best-effort cleanup during shutdown.
            }
            return;
        }
        retiredQueue.retire(resource, currentFrameIndex);
    }

    /** Destroys any retired staging buffers whose frame-in-flight delay has elapsed. */
    public int drainExpired(long currentFrameIndex) {
        int before = retiredQueue.pendingCount();
        if (before == 0) {
            return 0;
        }
        retiredQueue.drainExpired(currentFrameIndex);
        return Math.max(0, before - retiredQueue.pendingCount());
    }

    /**
     * @return number of staging buffers awaiting deferred destruction.
     */
    public int pendingRetiredCount() {
        return retiredQueue.pendingCount();
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            retiredQueue.close();
        }
    }
}
