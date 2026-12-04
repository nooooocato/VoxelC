package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.arena.ArenaPoolBackend;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceProber;
import dev.voxelc.core.rendergraph.RenderGraph;
import dev.voxelc.core.rendergraph.RenderGraphExecutor;
import dev.voxelc.core.rendergraph.RenderResourceRegistry;
import dev.voxelc.core.telemetry.TransferStatsLedger;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.util.vma.VmaAllocationInfo;
import org.lwjgl.util.vma.VmaAllocatorCreateInfo;
import org.lwjgl.util.vma.VmaVulkanFunctions;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkSamplerReductionModeCreateInfo;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

/**
 * Real LWJGL Vulkan 1.2 + VMA GPU resource runtime implementing {@link ArenaPoolBackend}
 * and managing per-viewport SSBOs, Hi-Z pyramid, and overlay color/depth images.
 */
public final class VmaVulkanRuntime implements ArenaPoolBackend, AutoCloseable {

    private static final int STORAGE_SSBO_FLAGS =
            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT;

    /** Triple-buffered slot count for persistently mapped ReBAR per-frame buffers. */
    public static final int BAR_RING_SLOTS = 3;

    /** Allocated VMA buffer handle + allocation pair (with optional persistent mapped pointer). */
    public record GpuBuffer(long buffer, long allocation, long byteSize, long mappedPtr) {
        /** Convenience constructor for non-mapped device-local buffers. */
        public GpuBuffer(long buffer, long allocation, long byteSize) {
            this(buffer, allocation, byteSize, 0L);
        }

        /** @return {@code true} when backed by persistently mapped host-visible memory (e.g. ReBAR). */
        public boolean isPersistentlyMapped() {
            return mappedPtr != 0L;
        }
    }

    /** Allocated VMA image + view(s) + sampler bundle. */
    public record GpuImage(
            long image,
            long allocation,
            long fullView,
            long[] mipViews,
            long sampler,
            int format,
            int width,
            int height,
            int mipLevels
    ) {
    }

    private final VkDevice device;
    private final long allocator;
    private final boolean samplerFilterMinmax;
    private final boolean hostVisibleDeviceLocalBar;
    private final Map<ArenaPoolId, GpuBuffer> arenaPools = new EnumMap<>(ArenaPoolId.class);
    private final TransferStatsLedger transferStats = new TransferStatsLedger();
    private final ViewportResizePolicy resizePolicy = new ViewportResizePolicy();
    private final Phase2SkipPolicy phase2SkipPolicy = new Phase2SkipPolicy();
    private final DeferredCloseQueue<AutoCloseable> retiredViewportResources = new DeferredCloseQueue<>(3);
    private RenderResourceRegistry customTargetRegistry;
    private RingStagingBelt stagingBelt;
    private VkCommandBuffer activeFlushCmd;
    private long stagingFlushFrameCounter;
    private ViewportResourceSet viewportResources;
    private RenderGraphExecutor renderGraphExecutor;
    private boolean renderGraphUsesStorageImage;
    private final VulkanRenderGraphCommandSink commandSink = new VulkanRenderGraphCommandSink();
    private long activeFrameIndex;
    private int activeUniformSlot;
    private int activeSectionOrderSlot;
    private boolean activeHiZSamplerMinmax;
    private boolean viewportImagesInitialized;
    private boolean closed;

    /**
     * Creates a {@link VmaVulkanRuntime} backed by the given LWJGL {@link VkDevice}.
     *
     * @param device active Vulkan 1.2+ logical device
     */
    public VmaVulkanRuntime(VkDevice device) {
        this.device = Objects.requireNonNull(device, "device");
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VmaVulkanFunctions funcs = VmaVulkanFunctions.calloc(stack)
                    .set(device.getPhysicalDevice().getInstance(), device);
            VmaAllocatorCreateInfo info = VmaAllocatorCreateInfo.calloc(stack)
                    .physicalDevice(device.getPhysicalDevice())
                    .device(device)
                    .instance(device.getPhysicalDevice().getInstance())
                    .pVulkanFunctions(funcs)
                    .vulkanApiVersion(VK12.VK_API_VERSION_1_2);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            int err = Vma.vmaCreateAllocator(info, pAlloc);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vmaCreateAllocator failed with VkResult " + err);
            }
            this.allocator = pAlloc.get(0);
        }
        this.samplerFilterMinmax = VulkanPhysicalDeviceProber.probeSamplerFilterMinmax(device.getPhysicalDevice());
        this.activeHiZSamplerMinmax = this.samplerFilterMinmax;
        this.hostVisibleDeviceLocalBar =
                VulkanPhysicalDeviceProber.hasHostVisibleDeviceLocalBar(device.getPhysicalDevice());
    }

    /** @return whether a {@code DEVICE_LOCAL | HOST_VISIBLE} (BAR) memory type is available. */
    public boolean hasHostVisibleDeviceLocalBar() {
        return hostVisibleDeviceLocalBar;
    }

    /**
     * Allocates a buffer preferring {@code DEVICE_LOCAL | HOST_VISIBLE} BAR memory when available,
     * falling back to {@code VMA_MEMORY_USAGE_GPU_ONLY} on non-BAR / UMA devices.
     *
     * @param byteSize   requested size in bytes
     * @param usageFlags Vulkan buffer usage flags
     * @return allocated {@link GpuBuffer}
     */
    public GpuBuffer createBarPreferredBuffer(long byteSize, int usageFlags) {
        if (!hostVisibleDeviceLocalBar) {
            return createDeviceBuffer(byteSize, usageFlags);
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferCreateInfo bufInfo = VkBufferCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                    .size(Math.max(4L, byteSize))
                    .usage(usageFlags)
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            VmaAllocationCreateInfo allocInfo = VmaAllocationCreateInfo.calloc(stack)
                    .usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE)
                    .flags(Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT
                            | Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT);
            LongBuffer pBuf = stack.mallocLong(1);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            VmaAllocationInfo outInfo = VmaAllocationInfo.calloc(stack);
            int err = Vma.vmaCreateBuffer(allocator, bufInfo, allocInfo, pBuf, pAlloc, outInfo);
            if (err != VK10.VK_SUCCESS) {
                return createDeviceBuffer(byteSize, usageFlags);
            }
            return new GpuBuffer(pBuf.get(0), pAlloc.get(0), byteSize, outInfo.pMappedData());
        }
    }

    /**
     * Advances the per-frame uniform ring slot for ReBAR zero-copy writes without cross-frame races.
     *
     * @param frameIndex monotonically increasing frame index
     */
    public void beginFrameSlots(long frameIndex) {
        this.activeFrameIndex = frameIndex;
        this.activeUniformSlot = Math.floorMod(frameIndex, BAR_RING_SLOTS);
    }

    /** @return monotonic frame index set by the most recent {@link #beginFrameSlots(long)} call. */
    public long activeFrameIndex() {
        return activeFrameIndex;
    }

    RenderGraphExecutor renderGraphExecutor(int width, int height, boolean usesStorageImage) {
        if (renderGraphExecutor == null
                || renderGraphExecutor.width() != width
                || renderGraphExecutor.height() != height
                || renderGraphUsesStorageImage != usesStorageImage) {
            renderGraphExecutor = new RenderGraphExecutor(width, height, usesStorageImage);
            renderGraphUsesStorageImage = usesStorageImage;
        }
        return renderGraphExecutor;
    }

    VulkanRenderGraphCommandSink commandSink() {
        return commandSink;
    }

    /** @return active frame's {@code frameUniforms} buffer (triple-buffered on ReBAR). */
    public GpuBuffer activeFrameUniforms() {
        return viewportResources.frameUniforms(activeUniformSlot);
    }

    /** @return active frame's {@code shadingUniforms} buffer (triple-buffered on ReBAR). */
    public GpuBuffer activeShadingUniforms() {
        return viewportResources.shadingUniforms(activeUniformSlot);
    }

    /** @return active frame's {@code skyCloudUniforms} buffer (triple-buffered on ReBAR). */
    public GpuBuffer activeSkyCloudUniforms() {
        return viewportResources.skyCloudUniforms(activeUniformSlot);
    }

    /** @return active frame's isolated {@code handFrameUniforms} buffer for First-Person Hand sub-frame. */
    public GpuBuffer activeHandFrameUniforms() {
        return viewportResources.handFrameUniforms(activeUniformSlot);
    }

    /** @return active frame's isolated {@code handShadingUniforms} buffer for First-Person Hand sub-frame. */
    public GpuBuffer activeHandShadingUniforms() {
        return viewportResources.handShadingUniforms(activeUniformSlot);
    }

    /** @return active {@code sectionOrder} buffer (triple-buffered on ReBAR, retaining last written slot on clean frames). */
    public GpuBuffer activeSectionOrder() {
        return viewportResources.sectionOrder(activeSectionOrderSlot);
    }

    /** Advances to the next {@code sectionOrder} ring slot before writing a new upload. */
    public GpuBuffer advanceSectionOrderSlot() {
        this.activeSectionOrderSlot = (this.activeSectionOrderSlot + 1) % BAR_RING_SLOTS;
        return activeSectionOrder();
    }

    /**
     * Writes {@code src} into {@code dst} at {@code dstOffset} using persistent ReBAR direct-write
     * ({@code memcpy + vmaFlushAllocation}, zero {@code vkCmdUpdateBuffer} commands) when available,
     * falling back to {@code vkCmdUpdateBuffer} on non-BAR GPUs.
     *
     * @param cmd       active command buffer (used only on non-BAR fallback)
     * @param dst       destination GPU buffer
     * @param dstOffset destination byte offset
     * @param src       source bytes (position..limit)
     */
    public void writeBufferOrUpdate(VkCommandBuffer cmd, GpuBuffer dst, long dstOffset, ByteBuffer src) {
        int len = src.remaining();
        if (len <= 0) {
            return;
        }
        if (dst.isPersistentlyMapped() && dstOffset >= 0L && dstOffset + len <= dst.byteSize()) {
            long dstAddr = dst.mappedPtr() + dstOffset;
            if (src.isDirect()) {
                MemoryUtil.memCopy(MemoryUtil.memAddress(src), dstAddr, len);
            } else {
                ByteBuffer dstView = MemoryUtil.memByteBuffer(dstAddr, len);
                dstView.put(src.slice());
            }
            Vma.vmaFlushAllocation(allocator, dst.allocation(), dstOffset, len);
            transferStats.recordUpload(len, 0);
            return;
        }
        VK10.vkCmdUpdateBuffer(cmd, dst.buffer(), dstOffset, src.slice());
        transferStats.recordUpload(len, 1);
    }

    GpuBuffer[] createBarPreferredRing(long byteSize, int usageFlags) {
        int count = hostVisibleDeviceLocalBar ? BAR_RING_SLOTS : 1;
        GpuBuffer[] ring = new GpuBuffer[count];
        for (int i = 0; i < count; i++) {
            ring[i] = createBarPreferredBuffer(byteSize, usageFlags);
        }
        return ring;
    }

    /** @return underlying LWJGL {@link VkDevice}. */
    public VkDevice device() {
        return device;
    }

    /** @return native {@code VmaAllocator} handle. */
    public long allocatorHandle() {
        return allocator;
    }

    /**
     * Returns the native {@code VkBuffer} handle for an allocated arena pool, or {@code 0L} if not allocated.
     *
     * @param pool arena pool ID
     * @return {@code VkBuffer} handle
     */
    public long poolBufferHandle(ArenaPoolId pool) {
        GpuBuffer buf = arenaPools.get(pool);
        return buf != null ? buf.buffer() : 0L;
    }

    /** @return active {@link ViewportResourceSet}, or {@code null} if not yet allocated. */
    public ViewportResourceSet viewportResources() {
        return viewportResources;
    }

    /** @return {@code true} once viewport image layouts have been transitioned from {@code UNDEFINED}. */
    public boolean viewportImagesInitialized() {
        return viewportImagesInitialized;
    }

    /** Marks viewport image layouts as initialized to {@code GENERAL}. */
    public void markViewportImagesInitialized() {
        this.viewportImagesInitialized = true;
    }

    @Override
    public void allocatePool(ArenaPoolId pool, long byteSize, int usageFlags) {
        ensureOpen();
        GpuBuffer old = arenaPools.remove(pool);
        if (old != null) {
            Vma.vmaDestroyBuffer(allocator, old.buffer(), old.allocation());
        }
        arenaPools.put(pool, createDeviceBuffer(byteSize, usageFlags));
    }

    @Override
    public void writePool(ArenaPoolId pool, long dstByteOffset, ByteBuffer src) {
        ensureOpen();
        GpuBuffer target = arenaPools.get(pool);
        if (target == null) {
            throw new IllegalStateException("Arena pool not allocated: " + pool);
        }
        if (src.remaining() == 0) {
            return;
        }
        ensureStagingBelt().stage(target.buffer(), dstByteOffset, src);
    }

    /**
     * Records any queued {@link #writePool} staging copies onto {@code cmd} via the 3-frame
     * {@link RingStagingBelt}.
     *
     * @param cmd active Vulkan command buffer
     * @return {@code true} if one or more copy commands were recorded
     */
    public boolean flushPendingUploads(VkCommandBuffer cmd) {
        return flushPendingUploads(cmd, stagingFlushFrameCounter++);
    }

    /**
     * Records any queued {@link #writePool} staging copies onto {@code cmd} for {@code frameIndex}
     * via the 3-frame {@link RingStagingBelt}, batching regions per destination buffer.
     *
     * @param cmd        active Vulkan command buffer
     * @param frameIndex monotonic render frame index
     * @return {@code true} if one or more copy commands were recorded
     */
    public boolean flushPendingUploads(VkCommandBuffer cmd, long frameIndex) {
        ensureOpen();
        if (stagingBelt == null) {
            return false;
        }
        activeFlushCmd = Objects.requireNonNull(cmd, "cmd");
        try {
            int copyCommands = stagingBelt.flush(frameIndex);
            long flushedBytes = stagingBelt.lastFlushedBytes();
            if (flushedBytes > 0L || copyCommands > 0) {
                transferStats.recordUpload(flushedBytes, copyCommands);
            }
            return copyCommands > 0;
        } finally {
            activeFlushCmd = null;
        }
    }

    private RingStagingBelt ensureStagingBelt() {
        if (stagingBelt == null) {
            stagingBelt = new RingStagingBelt(
                    RingStagingBelt.DEFAULT_SLAB_BYTES,
                    new VmaStagingSlabOps(allocator, () -> activeFlushCmd));
        }
        return stagingBelt;
    }

    /**
     * Returns the per-frame PCIe transfer ledger owned by this runtime.
     *
     * <p>Upload bytes and copy counts are accumulated by {@link #writePool}/
     * {@link #flushPendingUploads}; readback bytes are reported by the telemetry owner.
     *
     * @return transfer statistics ledger
     */
    public TransferStatsLedger transferStats() {
        return transferStats;
    }

    /** Allocates (or reallocates on resize) all per-viewport SSBOs and images per Spec Section 2.8. */
    public ViewportResourceSet allocateViewportResources(
            int width, int height, int maxSetupQuads, int maxIndicesPerBin) {
        return allocateViewportResources(width, height, maxSetupQuads, maxIndicesPerBin, 0L);
    }

    /** Ensures per-viewport SSBOs and Hi-Z pyramid match {@code width x height} with deferred retirement. */
    public ViewportResourceSet allocateViewportResources(
            int width, int height, int maxSetupQuads, int maxIndicesPerBin, long frameIndex) {
        return allocateViewportResources(
                width, height, maxSetupQuads, maxIndicesPerBin, frameIndex, samplerFilterMinmax);
    }

    /** Ensures per-viewport SSBOs and Hi-Z pyramid match {@code width x height} and {@code useSamplerFilterMinmax}. */
    public ViewportResourceSet allocateViewportResources(
            int width, int height, int maxSetupQuads, int maxIndicesPerBin,
            long frameIndex, boolean useSamplerFilterMinmax) {
        ensureOpen();
        retiredViewportResources.drainExpired(frameIndex);

        boolean effectiveMinmax = this.samplerFilterMinmax && useSamplerFilterMinmax;
        ViewportResourceSet current = viewportResources;
        ViewportResizePolicy.Decision decision = resizePolicy.evaluate(
                width, height, maxSetupQuads, maxIndicesPerBin);
        ViewportSizing viewSizing = ViewportSizing.compute(width, height, maxSetupQuads, maxIndicesPerBin);

        if (current != null && decision.action() == ViewportResizePolicy.Action.REUSE_SSBOS) {
            if (current.sizing().width() == width
                    && current.sizing().height() == height
                    && activeHiZSamplerMinmax == effectiveMinmax) {
                return current;
            }
            GpuImage oldHiz = current.hizPyramid();
            GpuImage oldColor = current.overlayColor();
            GpuImage oldDepth = current.overlayDepth();
            retiredViewportResources.retire(() -> {
                destroyImage(oldHiz);
                destroyImage(oldColor);
                destroyImage(oldDepth);
            }, frameIndex);
            GpuImage newHiz = createImageWithViews(
                    VK10.VK_FORMAT_R32_SFLOAT, width, height, viewSizing.hiZMipCount(), effectiveMinmax);
            activeHiZSamplerMinmax = effectiveMinmax;
            viewportResources = current.withResizedView(viewSizing, newHiz);
            viewportImagesInitialized = false;
            if (renderGraphExecutor != null) {
                renderGraphExecutor.resetTracker();
            }
            return viewportResources;
        }

        if (current != null) {
            retiredViewportResources.retire(() -> ViewportResourceSet.destroy(this, current), frameIndex);
        }

        ViewportSizing ssboSizing = ViewportSizing.compute(
                decision.ssboWidth(), decision.ssboHeight(), maxSetupQuads, maxIndicesPerBin);
        viewportResources = ViewportResourceSet.allocate(
                this, viewSizing, ssboSizing, width, height, effectiveMinmax, STORAGE_SSBO_FLAGS);
        activeHiZSamplerMinmax = effectiveMinmax;
        activeSectionOrderSlot = 0;
        viewportImagesInitialized = false;
        if (renderGraphExecutor != null) {
            renderGraphExecutor.resetTracker();
        }
        return viewportResources;
    }

    /**
     * Lazily allocates internal {@code overlayColor} and {@code overlayDepth} images when
     * non-direct fallback mode (e.g. HDR) requires them (FR-2).
     */
    public ViewportResourceSet ensureInternalOverlayTargets() {
        ensureOpen();
        ViewportResourceSet vr = viewportResources;
        if (vr == null) {
            throw new IllegalStateException("ViewportResourceSet not allocated");
        }
        if (vr.hasInternalOverlayImages()) {
            return vr;
        }
        int w = vr.sizing().width();
        int h = vr.sizing().height();
        GpuImage color = createImageWithViews(VK10.VK_FORMAT_R8G8B8A8_UNORM, w, h, 1, false);
        GpuImage depth = createImageWithViews(VK10.VK_FORMAT_R32_SFLOAT, w, h, 1, false);
        viewportResources = vr.withOverlayImages(color, depth);
        viewportImagesInitialized = false;
        return viewportResources;
    }

    /** Synchronizes custom Shader Pack RenderGraph targets with 3-frame deferred retirement. */
    public RenderResourceRegistry customTargetRegistry(
            RenderGraph.CompiledRenderGraph graph, int width, int height, long frameIndex) {
        ensureOpen();
        if (customTargetRegistry == null) {
            customTargetRegistry = new RenderResourceRegistry(new VmaGraphResourceAllocator(this), BAR_RING_SLOTS);
        }
        customTargetRegistry.sync(graph, width, height, frameIndex);
        return customTargetRegistry;
    }

    /** Returns the per-runtime {@link Phase2SkipPolicy} instance. */
    public Phase2SkipPolicy phase2SkipPolicy() {
        return phase2SkipPolicy;
    }

    /** Destroys active viewport resources if allocated. */
    public void destroyViewportResources() {
        ViewportResourceSet vr = viewportResources;
        resizePolicy.reset();
        phase2SkipPolicy.reset();
        if (vr == null) {
            return;
        }
        viewportResources = null;
        viewportImagesInitialized = false;
        ViewportResourceSet.destroy(this, vr);
    }

    GpuBuffer createDeviceBuffer(long byteSize, int usageFlags) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferCreateInfo bufInfo = VkBufferCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                    .size(Math.max(4L, byteSize))
                    .usage(usageFlags)
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            VmaAllocationCreateInfo allocInfo = VmaAllocationCreateInfo.calloc(stack)
                    .usage(Vma.VMA_MEMORY_USAGE_GPU_ONLY);
            LongBuffer pBuf = stack.mallocLong(1);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            int err = Vma.vmaCreateBuffer(allocator, bufInfo, allocInfo, pBuf, pAlloc, null);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vmaCreateBuffer failed with VkResult " + err);
            }
            return new GpuBuffer(pBuf.get(0), pAlloc.get(0), byteSize);
        }
    }

    GpuImage createImageWithViews(int format, int width, int height, int mipLevels, boolean minReduction) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageCreateInfo imgInfo = VkImageCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                    .imageType(VK10.VK_IMAGE_TYPE_2D).format(format)
                    .extent(e -> e.width(width).height(height).depth(1))
                    .mipLevels(mipLevels).arrayLayers(1).samples(VK10.VK_SAMPLE_COUNT_1_BIT)
                    .tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
                    .usage(VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT
                            | VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT)
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE).initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
            VmaAllocationCreateInfo allocInfo = VmaAllocationCreateInfo.calloc(stack).usage(Vma.VMA_MEMORY_USAGE_GPU_ONLY);
            LongBuffer pImg = stack.mallocLong(1);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            int err = Vma.vmaCreateImage(allocator, imgInfo, allocInfo, pImg, pAlloc, null);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vmaCreateImage failed with VkResult " + err);
            }
            long image = pImg.get(0);
            long fullView = createImageView(stack, image, format, 0, mipLevels);
            long[] mipViews = new long[mipLevels];
            for (int m = 0; m < mipLevels; m++) {
                mipViews[m] = mipLevels == 1 ? fullView : createImageView(stack, image, format, m, 1);
            }
            long sampler = createHiZOrNearestClampSampler(stack, minReduction);
            return new GpuImage(image, pAlloc.get(0), fullView, mipViews, sampler, format, width, height, mipLevels);
        }
    }

    private long createImageView(MemoryStack stack, long image, int format, int baseMip, int levelCount) {
        VkImageViewCreateInfo viewInfo = VkImageViewCreateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                .image(image).viewType(VK10.VK_IMAGE_VIEW_TYPE_2D).format(format)
                .subresourceRange(r -> r.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                        .baseMipLevel(baseMip).levelCount(levelCount).baseArrayLayer(0).layerCount(1));
        LongBuffer pView = stack.mallocLong(1);
        int err = VK10.vkCreateImageView(device, viewInfo, null, pView);
        if (err != VK10.VK_SUCCESS) {
            throw new IllegalStateException("vkCreateImageView failed with VkResult " + err);
        }
        return pView.get(0);
    }

    private long createHiZOrNearestClampSampler(MemoryStack stack, boolean minReduction) {
        int filter = minReduction ? VK10.VK_FILTER_LINEAR : VK10.VK_FILTER_NEAREST;
        VkSamplerCreateInfo samplerInfo = VkSamplerCreateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO)
                .magFilter(filter).minFilter(filter).mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
                .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .minLod(0.0f).maxLod(16.0f);
        if (minReduction) {
            VkSamplerReductionModeCreateInfo reduction = VkSamplerReductionModeCreateInfo.calloc(stack)
                    .sType(VK12.VK_STRUCTURE_TYPE_SAMPLER_REDUCTION_MODE_CREATE_INFO)
                    .reductionMode(VK12.VK_SAMPLER_REDUCTION_MODE_MIN);
            samplerInfo.pNext(reduction.address());
        }
        LongBuffer pSampler = stack.mallocLong(1);
        int err = VK10.vkCreateSampler(device, samplerInfo, null, pSampler);
        if (err != VK10.VK_SUCCESS) {
            throw new IllegalStateException("vkCreateSampler failed with VkResult " + err);
        }
        return pSampler.get(0);
    }

    /** @return bytes staged in the active frame's ring staging slab so far. */
    public long stagingSlabUsedBytes() {
        return stagingBelt != null ? stagingBelt.usedSlabBytes() : 0L;
    }

    /** @return per-frame ring staging slab capacity in bytes. */
    public long stagingSlabCapacityBytes() {
        return stagingBelt != null ? stagingBelt.slabCapacityBytes() : RingStagingBelt.DEFAULT_SLAB_BYTES;
    }

    void destroyBuffer(GpuBuffer buf) {
        if (buf != null) {
            Vma.vmaDestroyBuffer(allocator, buf.buffer(), buf.allocation());
        }
    }

    VkDevice vkDevice() {
        return device;
    }

    long vmaAllocator() {
        return allocator;
    }

    GpuBuffer createHostStagingBuffer(long byteSize) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferCreateInfo bufInfo = VkBufferCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                    .size(Math.max(4L, byteSize))
                    .usage(VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT)
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            VmaAllocationCreateInfo allocInfo = VmaAllocationCreateInfo.calloc(stack)
                    .usage(Vma.VMA_MEMORY_USAGE_CPU_ONLY)
                    .flags(Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT);
            VmaAllocationInfo outInfo = VmaAllocationInfo.calloc(stack);
            LongBuffer pBuf = stack.mallocLong(1);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            int err = Vma.vmaCreateBuffer(allocator, bufInfo, allocInfo, pBuf, pAlloc, outInfo);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vmaCreateBuffer (host staging) failed with VkResult " + err);
            }
            return new GpuBuffer(pBuf.get(0), pAlloc.get(0), byteSize, outInfo.pMappedData());
        }
    }

    void copyToMappedBuffer(GpuBuffer staging, ByteBuffer data) {
        int len = data.remaining();
        if (len <= 0 || staging.mappedPtr() == 0L) {
            return;
        }
        ByteBuffer dst = MemoryUtil.memByteBuffer(staging.mappedPtr(), len);
        ByteBuffer slice = data.slice();
        dst.put(slice);
        Vma.vmaFlushAllocation(allocator, staging.allocation(), 0L, len);
    }

    void destroyImage(GpuImage img) {
        if (img == null) {
            return;
        }
        VK10.vkDestroySampler(device, img.sampler(), null);
        if (img.mipLevels() > 1) {
            for (long mv : img.mipViews()) {
                VK10.vkDestroyImageView(device, mv, null);
            }
        }
        VK10.vkDestroyImageView(device, img.fullView(), null);
        Vma.vmaDestroyImage(allocator, img.image(), img.allocation());
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("VmaVulkanRuntime is closed");
        }
    }

    @Override
    public void destroyAll() {
        destroyViewportResources();
        if (customTargetRegistry != null) {
            customTargetRegistry.close();
            customTargetRegistry = null;
        }
        retiredViewportResources.close();
        for (GpuBuffer buf : arenaPools.values()) {
            destroyBuffer(buf);
        }
        arenaPools.clear();
        if (stagingBelt != null) {
            stagingBelt.close();
            stagingBelt = null;
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        destroyAll();
        Vma.vmaDestroyAllocator(allocator);
    }
}
