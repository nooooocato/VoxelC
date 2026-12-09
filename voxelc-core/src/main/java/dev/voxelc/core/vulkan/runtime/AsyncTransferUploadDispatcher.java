package dev.voxelc.core.vulkan.runtime;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkBufferMemoryBarrier2;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreTypeCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreWaitInfo;
import org.lwjgl.vulkan.VkSubmitInfo;
import org.lwjgl.vulkan.VkTimelineSemaphoreSubmitInfo;

/**
 * Asynchronous PCIe upload dispatcher driving Renderpearl's idle {@code transferQueue()} with:
 * <ol>
 *   <li><b>Single-queue handle-aliasing guard</b>: detects {@code transferQueue == graphicsQueue}
 *       and falls back cleanly to main-thread {@link RingStagingBelt} with zero redundant QFOT.</li>
 *   <li><b>Cross-dimension portal safety</b>: tags every upload job with {@code worldEpoch};
 *       {@link #fenceForWorldReset()} advances {@code worldEpoch}, drops stale jobs, and waits
 *       the Vulkan 1.2 {@code VK_SEMAPHORE_TYPE_TIMELINE} before Arena V3 slab recycling.</li>
 *   <li><b>{@link VulkanSync2} QFOT Release/Acquire barriers</b> when transfer and graphics
 *       queues belong to distinct Vulkan queue families.</li>
 * </ol>
 */
public final class AsyncTransferUploadDispatcher implements AutoCloseable {

    /** Native Vulkan transfer queue &amp; timeline semaphore port decoupled for headless unit testing. */
    interface TransferOps extends AutoCloseable {
        void submitTransferCopy(
                long dstBuffer, long dstOffset, ByteBuffer src,
                long signalTimelineValue, boolean emitQfotRelease,
                int transferFamily, int graphicsFamily);

        void recordGraphicsAcquireBarrier(
                Object graphicsCmd, long dstBuffer, long dstOffset, long byteSize,
                int transferFamily, int graphicsFamily);

        void waitTimelineValue(long value);

        @Override
        void close();
    }

    private record QueuedJob(long worldEpoch, long dstBuffer, long dstOffset, ByteBuffer payload) { }

    private record PendingAcquire(long worldEpoch, long dstBuffer, long dstOffset, long byteSize) { }

    private final long transferQueueHandle;
    private final int transferQueueFamily;
    private final long graphicsQueueHandle;
    private final int graphicsQueueFamily;
    private final boolean asyncTransferActive;
    private final boolean requiresQfot;
    private final TransferOps ops;
    private final AtomicLong worldEpoch = new AtomicLong(1L);
    private final Deque<QueuedJob> pendingJobs = new ArrayDeque<>();
    private final Deque<PendingAcquire> pendingAcquires = new ArrayDeque<>();

    private long nextTimelineValue;
    private long lastSubmittedTimelineValue;
    private long droppedStaleEpochJobs;
    private boolean closed;

    /** Creates a live Vulkan dispatcher backed by {@code runtime}'s device and explicit queue handles. */
    public AsyncTransferUploadDispatcher(
            VmaVulkanRuntime runtime,
            VkQueue transferQueue,
            int transferQueueFamily,
            VkQueue graphicsQueue,
            int graphicsQueueFamily) {
        this(
                transferQueue != null ? transferQueue.address() : 0L,
                transferQueueFamily,
                graphicsQueue != null ? graphicsQueue.address() : 0L,
                graphicsQueueFamily,
                createLiveOpsIfDedicated(runtime, transferQueue, transferQueueFamily, graphicsQueue));
    }

    private static TransferOps createLiveOpsIfDedicated(
            VmaVulkanRuntime runtime, VkQueue transferQueue, int transferFamily, VkQueue graphicsQueue) {
        Objects.requireNonNull(runtime, "runtime");
        if (transferQueue == null || graphicsQueue == null
                || transferQueue.address() == graphicsQueue.address()) {
            return NoOpTransferOps.INSTANCE;
        }
        return new LiveTransferOps(runtime, transferQueue, transferFamily);
    }

    AsyncTransferUploadDispatcher(
            long transferQueueHandle,
            int transferQueueFamily,
            long graphicsQueueHandle,
            int graphicsQueueFamily,
            TransferOps ops) {
        this.transferQueueHandle = transferQueueHandle;
        this.transferQueueFamily = transferQueueFamily;
        this.graphicsQueueHandle = graphicsQueueHandle;
        this.graphicsQueueFamily = graphicsQueueFamily;
        this.asyncTransferActive = transferQueueHandle != 0L
                && graphicsQueueHandle != 0L
                && transferQueueHandle != graphicsQueueHandle;
        this.requiresQfot = this.asyncTransferActive && transferQueueFamily != graphicsQueueFamily;
        this.ops = Objects.requireNonNull(ops, "ops");
    }

    /** @return {@code true} when a dedicated non-aliased {@code transferQueue} is active. */
    public boolean isAsyncTransferActive() { return asyncTransferActive; }

    /** @return {@code true} when Release/Acquire QFOT barriers are required between queue families. */
    public boolean requiresQueueFamilyOwnershipTransfer() { return requiresQfot; }

    /** @return current authoritative {@code worldEpoch} counter. */
    public long currentWorldEpoch() { return worldEpoch.get(); }

    /** @return highest {@code timelineSemaphore} value submitted to {@code transferQueue}. */
    public long lastSubmittedTimelineValue() { return lastSubmittedTimelineValue; }

    /** @return total stale-epoch upload jobs safely dropped across dimension/world transitions. */
    public long droppedStaleEpochJobs() { return droppedStaleEpochJobs; }

    /** Enqueues a {@code worldEpoch}-tagged buffer upload job (drops stale epochs immediately). */
    public synchronized boolean enqueue(long jobWorldEpoch, long dstBuffer, long dstOffset, ByteBuffer src) {
        if (closed || !asyncTransferActive || src == null || src.remaining() <= 0 || dstBuffer == 0L) {
            return false;
        }
        if (jobWorldEpoch != worldEpoch.get()) {
            droppedStaleEpochJobs++;
            return false;
        }
        ByteBuffer copy = ByteBuffer.allocate(src.remaining());
        copy.put(src.slice());
        copy.flip();
        pendingJobs.addLast(new QueuedJob(jobWorldEpoch, dstBuffer, dstOffset, copy));
        return true;
    }

    /** Submits queued current-epoch jobs on {@code transferQueue}, dropping any stale-epoch entries. */
    public synchronized int flushTransferQueue() {
        if (closed || !asyncTransferActive || pendingJobs.isEmpty()) {
            return 0;
        }
        long activeEpoch = worldEpoch.get();
        int submitted = 0;
        while (!pendingJobs.isEmpty()) {
            QueuedJob job = pendingJobs.pollFirst();
            if (job.worldEpoch() != activeEpoch) {
                droppedStaleEpochJobs++;
                continue;
            }
            long signalVal = ++nextTimelineValue;
            ops.submitTransferCopy(
                    job.dstBuffer(), job.dstOffset(), job.payload(),
                    signalVal, requiresQfot, transferQueueFamily, graphicsQueueFamily);
            lastSubmittedTimelineValue = signalVal;
            if (requiresQfot) {
                pendingAcquires.addLast(new PendingAcquire(
                        activeEpoch, job.dstBuffer(), job.dstOffset(), job.payload().remaining()));
            }
            submitted++;
        }
        return submitted;
    }

    /** Records {@link VulkanSync2} Acquire QFOT barriers on {@code graphicsCmd} for all previously released copies. */
    public synchronized int recordPendingGraphicsAcquires(Object graphicsCmd) {
        if (closed || !requiresQfot || pendingAcquires.isEmpty()) {
            return 0;
        }
        if (lastSubmittedTimelineValue > 0L) {
            ops.waitTimelineValue(lastSubmittedTimelineValue);
        }
        int acquired = 0;
        while (!pendingAcquires.isEmpty()) {
            PendingAcquire acq = pendingAcquires.pollFirst();
            ops.recordGraphicsAcquireBarrier(
                    graphicsCmd, acq.dstBuffer(), acq.dstOffset(), acq.byteSize(),
                    transferQueueFamily, graphicsQueueFamily);
            acquired++;
        }
        return acquired;
    }

    /**
     * Advances {@code worldEpoch}, purges all queued unsubmitted stale jobs, and waits the
     * {@code timelineSemaphore} for any in-flight DMA transfers before {@code resetWorld()}
     * recycles Arena V3 slabs. Already-released QFOT ranges remain in {@code pendingAcquires} so
     * the next graphics command buffer completes their matching Acquire barriers with 0 VVL errors.
     *
     * @return the newly active {@code worldEpoch}
     */
    public synchronized long fenceForWorldReset() {
        long nextEpoch = worldEpoch.incrementAndGet();
        droppedStaleEpochJobs += pendingJobs.size();
        pendingJobs.clear();
        if (asyncTransferActive && lastSubmittedTimelineValue > 0L) {
            ops.waitTimelineValue(lastSubmittedTimelineValue);
        }
        return nextEpoch;
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        if (asyncTransferActive && lastSubmittedTimelineValue > 0L) {
            ops.waitTimelineValue(lastSubmittedTimelineValue);
        }
        closed = true;
        pendingJobs.clear();
        pendingAcquires.clear();
        ops.close();
    }

    private enum NoOpTransferOps implements TransferOps {
        INSTANCE;

        @Override public void submitTransferCopy(long b, long o, ByteBuffer s, long v, boolean q, int tf, int gf) { }
        @Override public void recordGraphicsAcquireBarrier(Object cmd, long b, long o, long len, int tf, int gf) { }
        @Override public void waitTimelineValue(long value) { }
        @Override public void close() { }
    }

    /** Live Vulkan 1.2 timeline-semaphore + {@link VulkanSync2} QFOT transfer implementation. */
    private static final class LiveTransferOps implements TransferOps {
        private final VmaVulkanRuntime runtime;
        private final VkDevice device;
        private final VkQueue transferQueue;
        private final long commandPool;
        private final VkCommandBuffer transferCmd;
        private final long timelineSemaphore;
        private boolean destroyed;

        LiveTransferOps(VmaVulkanRuntime runtime, VkQueue transferQueue, int transferFamily) {
            this.runtime = runtime;
            this.device = runtime.device();
            this.transferQueue = transferQueue;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkCommandPoolCreateInfo poolInfo = VkCommandPoolCreateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                        .flags(VK10.VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT
                                | VK10.VK_COMMAND_POOL_CREATE_TRANSIENT_BIT)
                        .queueFamilyIndex(transferFamily);
                LongBuffer pPool = stack.mallocLong(1);
                int err = VK10.vkCreateCommandPool(device, poolInfo, null, pPool);
                if (err != VK10.VK_SUCCESS) {
                    throw new IllegalStateException("vkCreateCommandPool (transfer) failed: " + err);
                }
                this.commandPool = pPool.get(0);

                VkCommandBufferAllocateInfo allocInfo = VkCommandBufferAllocateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                        .commandPool(commandPool)
                        .level(VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                        .commandBufferCount(1);
                PointerBuffer pCmd = stack.mallocPointer(1);
                err = VK10.vkAllocateCommandBuffers(device, allocInfo, pCmd);
                if (err != VK10.VK_SUCCESS) {
                    VK10.vkDestroyCommandPool(device, commandPool, null);
                    throw new IllegalStateException("vkAllocateCommandBuffers (transfer) failed: " + err);
                }
                this.transferCmd = new VkCommandBuffer(pCmd.get(0), device);

                VkSemaphoreTypeCreateInfo typeInfo = VkSemaphoreTypeCreateInfo.calloc(stack)
                        .sType(VK12.VK_STRUCTURE_TYPE_SEMAPHORE_TYPE_CREATE_INFO)
                        .semaphoreType(VK12.VK_SEMAPHORE_TYPE_TIMELINE)
                        .initialValue(0L);
                VkSemaphoreCreateInfo semInfo = VkSemaphoreCreateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO)
                        .pNext(typeInfo.address());
                LongBuffer pSem = stack.mallocLong(1);
                err = VK10.vkCreateSemaphore(device, semInfo, null, pSem);
                if (err != VK10.VK_SUCCESS) {
                    VK10.vkDestroyCommandPool(device, commandPool, null);
                    throw new IllegalStateException("vkCreateSemaphore (timeline) failed: " + err);
                }
                this.timelineSemaphore = pSem.get(0);
            }
        }

        @Override
        public void submitTransferCopy(
                long dstBuffer, long dstOffset, ByteBuffer src,
                long signalTimelineValue, boolean emitQfotRelease,
                int transferFamily, int graphicsFamily) {
            int len = src.remaining();
            VmaVulkanRuntime.GpuBuffer staging = runtime.createHostStagingBuffer(len);
            try {
                runtime.copyToMappedBuffer(staging, src);
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    VK10.vkResetCommandBuffer(transferCmd, 0);
                    VkCommandBufferBeginInfo beginInfo = VkCommandBufferBeginInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                            .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
                    VK10.vkBeginCommandBuffer(transferCmd, beginInfo);
                    boolean labeled = VulkanDebugUtils.beginLabel(transferCmd, "AsyncTransfer");
                    try {
                        VkBufferCopy.Buffer region = VkBufferCopy.calloc(1, stack);
                        region.get(0).srcOffset(0L).dstOffset(dstOffset).size(len);
                        VK10.vkCmdCopyBuffer(transferCmd, staging.buffer(), dstBuffer, region);

                        if (emitQfotRelease) {
                            VkBufferMemoryBarrier2.Buffer barrier = VkBufferMemoryBarrier2.calloc(1, stack);
                            barrier.get(0)
                                    .sType(VK13.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER_2)
                                    .srcStageMask(VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT)
                                    .srcAccessMask(VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT)
                                    .dstStageMask(VK13.VK_PIPELINE_STAGE_2_NONE)
                                    .dstAccessMask(VK13.VK_ACCESS_2_NONE)
                                    .srcQueueFamilyIndex(transferFamily)
                                    .dstQueueFamilyIndex(graphicsFamily)
                                    .buffer(dstBuffer).offset(dstOffset).size(len);
                            VkDependencyInfo dep = VkDependencyInfo.calloc(stack)
                                    .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                                    .pBufferMemoryBarriers(barrier);
                            VulkanSync2.cmdPipelineBarrier2(transferCmd, dep);
                        }
                    } finally {
                        VulkanDebugUtils.endLabel(transferCmd, labeled);
                    }
                    VK10.vkEndCommandBuffer(transferCmd);

                    VkTimelineSemaphoreSubmitInfo timelineInfo = VkTimelineSemaphoreSubmitInfo.calloc(stack)
                            .sType(VK12.VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO)
                            .pSignalSemaphoreValues(stack.longs(signalTimelineValue));
                    VkSubmitInfo submitInfo = VkSubmitInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_SUBMIT_INFO)
                            .pNext(timelineInfo.address())
                            .pCommandBuffers(stack.pointers(transferCmd))
                            .pSignalSemaphores(stack.longs(timelineSemaphore));
                    int err = VK10.vkQueueSubmit(transferQueue, submitInfo, VK10.VK_NULL_HANDLE);
                    if (err != VK10.VK_SUCCESS) {
                        throw new IllegalStateException("vkQueueSubmit (transfer) failed: " + err);
                    }
                }
                waitTimelineValue(signalTimelineValue);
            } finally {
                runtime.destroyBuffer(staging);
            }
        }

        @Override
        public void recordGraphicsAcquireBarrier(
                Object graphicsCmd, long dstBuffer, long dstOffset, long byteSize,
                int transferFamily, int graphicsFamily) {
            if (!(graphicsCmd instanceof VkCommandBuffer cmd)) {
                return;
            }
            boolean labeled = VulkanDebugUtils.beginLabel(cmd, "AsyncTransferAcquire");
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkBufferMemoryBarrier2.Buffer barrier = VkBufferMemoryBarrier2.calloc(1, stack);
                barrier.get(0)
                        .sType(VK13.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER_2)
                        .srcStageMask(VK13.VK_PIPELINE_STAGE_2_NONE)
                        .srcAccessMask(VK13.VK_ACCESS_2_NONE)
                        .dstStageMask(VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT)
                        .dstAccessMask(VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT)
                        .srcQueueFamilyIndex(transferFamily)
                        .dstQueueFamilyIndex(graphicsFamily)
                        .buffer(dstBuffer).offset(dstOffset).size(byteSize);
                VkDependencyInfo dep = VkDependencyInfo.calloc(stack)
                        .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                        .pBufferMemoryBarriers(barrier);
                VulkanSync2.cmdPipelineBarrier2(cmd, dep);
            } finally {
                VulkanDebugUtils.endLabel(cmd, labeled);
            }
        }

        @Override
        public void waitTimelineValue(long value) {
            if (destroyed || value <= 0L) {
                return;
            }
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkSemaphoreWaitInfo waitInfo = VkSemaphoreWaitInfo.calloc(stack)
                        .sType(VK12.VK_STRUCTURE_TYPE_SEMAPHORE_WAIT_INFO)
                        .semaphoreCount(1)
                        .pSemaphores(stack.longs(timelineSemaphore))
                        .pValues(stack.longs(value));
                int err = VK12.vkWaitSemaphores(device, waitInfo, 5_000_000_000L);
                if (err != VK10.VK_SUCCESS) {
                    throw new IllegalStateException("vkWaitSemaphores (timeline=" + value + ") failed: " + err);
                }
            }
        }

        @Override
        public void close() {
            if (destroyed) {
                return;
            }
            destroyed = true;
            VK10.vkQueueWaitIdle(transferQueue);
            VK10.vkDestroySemaphore(device, timelineSemaphore, null);
            VK10.vkDestroyCommandPool(device, commandPool, null);
        }
    }
}
