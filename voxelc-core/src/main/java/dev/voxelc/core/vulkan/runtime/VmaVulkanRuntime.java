package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.arena.ArenaPoolBackend;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceProber;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.rendergraph.DeferredCloseQueue;
import dev.voxelc.core.rendergraph.PassBoundaryCaptureHook;
import dev.voxelc.core.rendergraph.RenderGraph;
import dev.voxelc.core.rendergraph.RenderGraphExecutor;
import dev.voxelc.core.rendergraph.RenderResourceRegistry;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.core.telemetry.TransferStatsLedger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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

/**
 * Real LWJGL Vulkan 1.2 + VMA GPU resource runtime implementing {@link ArenaPoolBackend} and
 * managing per-viewport resources, RenderGraph execution state, and custom target retirement.
 */
public final class VmaVulkanRuntime
        implements ArenaPoolBackend, FrameResourceTableFiller.SlotSource, AutoCloseable {

    /** Triple-buffered slot count for persistently mapped ReBAR per-frame buffers. */
    public static final int BAR_RING_SLOTS = 3;

    /**
     * Fixed byte size of the {@code uSectionVisibleBits} GPU Hi-Z visibility bitset SSBO ({@code
     * 262,144} bits = {@code 32 KiB}).
     */
    public static final int SECTION_VISIBLE_BITS_BYTES =
            (PrimId.ABI_MAX_OWNER_SLOTS >>> 5) * Integer.BYTES;

    /** Allocated VMA buffer handle + allocation pair (with optional persistent mapped pointer). */
    public record GpuBuffer(long buffer, long allocation, long byteSize, long mappedPtr) {
        /** Convenience constructor for non-mapped device-local buffers. */
        public GpuBuffer(long buffer, long allocation, long byteSize) {
            this(buffer, allocation, byteSize, 0L);
        }

        /**
         * @return {@code true} when backed by persistently mapped host-visible memory (e.g. ReBAR).
         */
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
            int mipLevels) {}

    /**
     * Allocated VMA 3D image + single shared {@code VK_IMAGE_VIEW_TYPE_3D} view + dual {@code
     * LINEAR}/{@code MAX} samplers.
     */
    public record GpuImage3D(
            long image,
            long allocation,
            long imageView,
            long linearSampler,
            long maxSampler,
            int width,
            int height,
            int depth) {}

    private final VkDevice device;
    private final long allocator;
    private final boolean samplerFilterMinmax;
    private final boolean hostVisibleDeviceLocalBar;
    private final Map<ArenaPoolId, GpuBuffer> arenaPools = new EnumMap<>(ArenaPoolId.class);
    private final TransferStatsLedger transferStats = new TransferStatsLedger();
    private final ViewportResizePolicy resizePolicy = new ViewportResizePolicy();
    private final Phase2SkipPolicy phase2SkipPolicy = new Phase2SkipPolicy();
    private final DeferredCloseQueue<AutoCloseable> retiredViewportResources =
            new DeferredCloseQueue<>(3);
    private final VulkanRenderGraphCommandSink commandSink = new VulkanRenderGraphCommandSink();
    private final VulkanFrameExecutor.FrameRecordContext reusableRecordContext =
            new VulkanFrameExecutor.FrameRecordContext(
                    new FrameResourceTable(EngineGraphResource.COUNT));
    private final EngineGlobalDescriptorSet globalDescriptorSet;

    private RingStagingBelt stagingBelt;
    private VkCommandBuffer activeFlushCmd;
    private long stagingFlushFrameCounter;
    private long activeFrameIndex;
    private int worldFrame16;
    private int activeUniformSlot;
    private int activeSectionOrderSlot;
    private RenderResourceRegistry customTargetRegistry;
    private ViewportResourceSet viewportResources;
    private RenderGraphExecutor renderGraphExecutor;
    private PassBoundaryCaptureHook passBoundaryCaptureHook;
    private boolean renderGraphUsesStorageImage;
    private boolean activeHiZSamplerMinmax;
    private boolean viewportImagesInitialized;
    private GpuImage fallbackSampledImage;
    private boolean fallbackSampledImageInitialized;
    private GpuImage3D clipmapVolume3D;
    private boolean clipmapVolume3DInitialized;
    private GpuBuffer fallbackStorageBuffer;
    private GpuBuffer sectionVisibleBitsBuffer;
    private GpuBuffer[] sectionVisibleReadbackRing;
    private ByteBuffer[] sectionVisibleReadbackViews;
    private boolean closed;

    /** Creates a {@link VmaVulkanRuntime} backed by the given LWJGL {@link VkDevice}. */
    public VmaVulkanRuntime(VkDevice device) {
        this.device = Objects.requireNonNull(device, "device");
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VmaVulkanFunctions funcs =
                    VmaVulkanFunctions.calloc(stack)
                            .set(device.getPhysicalDevice().getInstance(), device);
            VmaAllocatorCreateInfo info =
                    VmaAllocatorCreateInfo.calloc(stack)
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
        this.samplerFilterMinmax =
                VulkanPhysicalDeviceProber.probeSamplerFilterMinmax(device.getPhysicalDevice());
        this.activeHiZSamplerMinmax = this.samplerFilterMinmax;
        this.hostVisibleDeviceLocalBar =
                VulkanPhysicalDeviceProber.hasHostVisibleDeviceLocalBar(device.getPhysicalDevice());
        try {
            this.globalDescriptorSet = new EngineGlobalDescriptorSet(device);
        } catch (RuntimeException ex) {
            Vma.vmaDestroyAllocator(this.allocator);
            throw ex;
        }
    }

    /**
     * @return whether a {@code DEVICE_LOCAL | HOST_VISIBLE} (BAR) memory type is available.
     */
    public boolean hasHostVisibleDeviceLocalBar() {
        return hostVisibleDeviceLocalBar;
    }

    /**
     * Allocates a buffer preferring {@code DEVICE_LOCAL | HOST_VISIBLE} BAR memory when available.
     */
    public GpuBuffer createBarPreferredBuffer(long byteSize, int usageFlags) {
        if (!hostVisibleDeviceLocalBar) {
            return createDeviceBuffer(byteSize, usageFlags);
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferCreateInfo bufInfo =
                    VkBufferCreateInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                            .size(Math.max(4L, byteSize))
                            .usage(usageFlags)
                            .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            VmaAllocationCreateInfo allocInfo =
                    VmaAllocationCreateInfo.calloc(stack)
                            .usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE)
                            .flags(
                                    Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT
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
     * Advances the per-frame uniform ring slot, monotonic {@code worldFrame16}, and {@code
     * frameIndex}.
     */
    public void beginFrameSlots(long frameIndex) {
        this.activeFrameIndex = frameIndex;
        this.worldFrame16 = (this.worldFrame16 + 1) & 0xFFFF;
        this.activeUniformSlot = Math.floorMod(frameIndex, BAR_RING_SLOTS);
    }

    /**
     * @return monotonic 16-bit world frame counter seeded into {@code SectionMeta.+28
     *     packedModifyStamps}.
     */
    public int worldFrame16() {
        return worldFrame16;
    }

    @Override
    public int currentWorldFrame16() {
        return worldFrame16;
    }

    /**
     * @return monotonic frame index set by the most recent {@link #beginFrameSlots(long)} call.
     */
    public long activeFrameIndex() {
        return activeFrameIndex;
    }

    /**
     * @return active triple-buffered uniform ring slot index in {@code [0, BAR_RING_SLOTS)}.
     */
    int activeUniformSlot() {
        return activeUniformSlot;
    }

    /**
     * @return persistent read-only global descriptor set ({@code set=0}) owned by this runtime.
     */
    public EngineGlobalDescriptorSet globalDescriptorSet() {
        ensureOpen();
        return globalDescriptorSet;
    }

    RenderGraphExecutor renderGraphExecutor(int width, int height, boolean usesStorageImage) {
        if (renderGraphExecutor == null
                || renderGraphExecutor.width() != width
                || renderGraphExecutor.height() != height
                || renderGraphUsesStorageImage != usesStorageImage) {
            renderGraphExecutor = new RenderGraphExecutor(width, height, usesStorageImage);
            renderGraphUsesStorageImage = usesStorageImage;
            renderGraphExecutor.setCaptureHook(passBoundaryCaptureHook);
        }
        return renderGraphExecutor;
    }

    /** Installs or clears the cold-path pass-boundary capture hook on the runtime's executor. */
    public void setPassBoundaryCaptureHook(PassBoundaryCaptureHook hook) {
        this.passBoundaryCaptureHook = hook;
        if (renderGraphExecutor != null) {
            renderGraphExecutor.setCaptureHook(hook);
        }
    }

    VulkanRenderGraphCommandSink commandSink() {
        return commandSink;
    }

    VulkanFrameExecutor.FrameRecordContext reusableRecordContext() {
        return reusableRecordContext;
    }

    /**
     * Returns the active {@link EngineGraphResource.StorageClass#FRAME_RING} buffer for {@code res}
     * in either the World frame ({@code isHand == false}) or First-Person Hand sub-frame ({@code
     * isHand == true}), or {@code null} if {@code res} has no ring for that sub-frame.
     */
    public GpuBuffer activeRingBuffer(EngineGraphResource res, boolean isHand) {
        Objects.requireNonNull(res, "res");
        int slot =
                res == EngineGraphResource.SECTION_ORDER
                        ? activeSectionOrderSlot
                        : activeUniformSlot;
        return viewportResources != null ? viewportResources.ringBuffer(res, slot, isHand) : null;
    }

    @Override
    public long ringBufferHandle(EngineGraphResource res, boolean isHand) {
        GpuBuffer buf = activeRingBuffer(res, isHand);
        return buf != null ? buf.buffer() : 0L;
    }

    @Override
    public long fallbackStorageBufferHandle() {
        return fallbackStorageBuffer().buffer();
    }

    @Override
    public long sectionVisibleBitsBufferHandle() {
        return sectionVisibleBitsBuffer().buffer();
    }

    /**
     * Lazily allocates the device-local {@code 32 KiB} {@code uSectionVisibleBits} SSBO (Set 0
     * binding 7).
     */
    public GpuBuffer sectionVisibleBitsBuffer() {
        ensureOpen();
        if (sectionVisibleBitsBuffer == null) {
            sectionVisibleBitsBuffer =
                    createDeviceBuffer(
                            SECTION_VISIBLE_BITS_BYTES,
                            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
                                    | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT
                                    | VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT);
            VulkanDebugUtils.nameBuffer(
                    device, sectionVisibleBitsBuffer.buffer(), "uSectionVisibleBits");
        }
        return sectionVisibleBitsBuffer;
    }

    /**
     * Lazily allocates the triple-buffered host-visible readback ring for {@code
     * uSectionVisibleBits}.
     */
    public GpuBuffer sectionVisibleReadbackBuffer(int ringSlot) {
        ensureOpen();
        if (sectionVisibleReadbackRing == null) {
            sectionVisibleReadbackRing = new GpuBuffer[BAR_RING_SLOTS];
            sectionVisibleReadbackViews = new ByteBuffer[BAR_RING_SLOTS];
            for (int i = 0; i < BAR_RING_SLOTS; i++) {
                sectionVisibleReadbackRing[i] =
                        createHostReadbackBuffer(SECTION_VISIBLE_BITS_BYTES);
                VulkanDebugUtils.nameBuffer(
                        device,
                        sectionVisibleReadbackRing[i].buffer(),
                        "sectionVisibleReadback[" + i + "]");
                if (sectionVisibleReadbackRing[i].mappedPtr() != 0L) {
                    sectionVisibleReadbackViews[i] =
                            MemoryUtil.memByteBuffer(
                                            sectionVisibleReadbackRing[i].mappedPtr(),
                                            SECTION_VISIBLE_BITS_BYTES)
                                    .order(ByteOrder.LITTLE_ENDIAN);
                }
            }
        }
        return sectionVisibleReadbackRing[Math.floorMod(ringSlot, BAR_RING_SLOTS)];
    }

    /**
     * Invalidates host caches and returns a cached little-endian direct {@link ByteBuffer} view
     * over the host-visible readback ring slot for {@code uSectionVisibleBits} (zero per-frame heap
     * allocation).
     */
    public ByteBuffer mapSectionVisibleReadback(int ringSlot) {
        if (closed || sectionVisibleReadbackRing == null) {
            return null;
        }
        int idx = Math.floorMod(ringSlot, BAR_RING_SLOTS);
        GpuBuffer buf = sectionVisibleReadbackRing[idx];
        ByteBuffer view =
                sectionVisibleReadbackViews != null ? sectionVisibleReadbackViews[idx] : null;
        if (buf == null || view == null) {
            return null;
        }
        Vma.vmaInvalidateAllocation(allocator, buf.allocation(), 0L, buf.byteSize());
        view.position(0).limit((int) buf.byteSize());
        return view;
    }

    /**
     * @return active {@code sectionOrder} buffer.
     */
    public GpuBuffer activeSectionOrder() {
        return activeRingBuffer(EngineGraphResource.SECTION_ORDER, false);
    }

    /** Advances to the next {@code sectionOrder} ring slot before writing a new upload. */
    public GpuBuffer advanceSectionOrderSlot() {
        this.activeSectionOrderSlot = (this.activeSectionOrderSlot + 1) % BAR_RING_SLOTS;
        return activeRingBuffer(EngineGraphResource.SECTION_ORDER, false);
    }

    /**
     * Writes {@code src} into {@code dst} via ReBAR direct-write or {@code vkCmdUpdateBuffer}
     * fallback.
     */
    public void writeBufferOrUpdate(
            VkCommandBuffer cmd, GpuBuffer dst, long dstOffset, ByteBuffer src) {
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

    /**
     * Unconditionally allocates a triple-buffered ring ({@link #BAR_RING_SLOTS} = 3) for
     * frames-in-flight isolation even on non-ReBAR GPUs.
     */
    GpuBuffer[] createBarPreferredRing(long byteSize, int usageFlags) {
        GpuBuffer[] ring = new GpuBuffer[BAR_RING_SLOTS];
        for (int i = 0; i < BAR_RING_SLOTS; i++) {
            ring[i] = createBarPreferredBuffer(byteSize, usageFlags);
        }
        return ring;
    }

    /**
     * @return underlying LWJGL {@link VkDevice}.
     */
    public VkDevice device() {
        return device;
    }

    /**
     * @return native {@code VmaAllocator} handle.
     */
    public long allocatorHandle() {
        return allocator;
    }

    /**
     * Returns the native {@code VkBuffer} handle for an allocated arena pool, or {@code 0L} if
     * absent.
     */
    @Override
    public long poolBufferHandle(ArenaPoolId pool) {
        GpuBuffer buf = arenaPools.get(pool);
        return buf != null ? buf.buffer() : 0L;
    }

    /**
     * @return active {@link ViewportResourceSet}, or {@code null} if not yet allocated.
     */
    public ViewportResourceSet viewportResources() {
        return viewportResources;
    }

    /**
     * @return {@code true} once viewport image layouts have been transitioned from {@code
     *     UNDEFINED}.
     */
    public boolean viewportImagesInitialized() {
        return viewportImagesInitialized;
    }

    /** Marks viewport image layouts as initialized to {@code GENERAL}. */
    public void markViewportImagesInitialized() {
        this.viewportImagesInitialized = true;
    }

    /**
     * Lazily allocates a 64-byte zero-cost fallback SSBO for reserved Set 0 slot 9 until P4 Phase
     * 4.
     */
    GpuBuffer fallbackStorageBuffer() {
        ensureOpen();
        if (fallbackStorageBuffer == null) {
            fallbackStorageBuffer =
                    createDeviceBuffer(
                            64L,
                            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
                                    | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT);
            VulkanDebugUtils.nameBuffer(
                    device, fallbackStorageBuffer.buffer(), "fallbackStorageBuffer");
        }
        return fallbackStorageBuffer;
    }

    /**
     * Lazily allocates a 1x1 {@code VK_FORMAT_R8G8B8A8_UNORM} fallback sampled image for missing
     * external textures.
     */
    @Override
    public GpuImage fallbackSampledImage() {
        ensureOpen();
        if (fallbackSampledImage == null) {
            fallbackSampledImage =
                    createImageWithViews(VK10.VK_FORMAT_R8G8B8A8_UNORM, 1, 1, 1, false);
            VulkanDebugUtils.nameImage(
                    device, fallbackSampledImage.image(), "fallbackSampledImage");
            fallbackSampledImageInitialized = false;
        }
        return fallbackSampledImage;
    }

    /**
     * Returns the {@code 1x1x1} dummy {@link GpuImage3D} backing Set 0 bindings 18 ({@code
     * uClipmapVolume3D}, {@code LINEAR}) and 19 ({@code uClipmapVolume3DMax}, {@code MAX} sharing
     * the same view) until Stage 2/3 shader packs declare {@code usesClipmapConeTrace}.
     */
    @Override
    public GpuImage3D clipmapVolume3D() {
        ensureOpen();
        if (clipmapVolume3D == null) {
            clipmapVolume3D = createClipmapImage3D(1, 1, 1);
            clipmapVolume3DInitialized = false;
        }
        return clipmapVolume3D;
    }

    /**
     * Returns the 3D volume image handle once if allocated and awaiting initial layout transition.
     */
    long consumeClipmapVolume3DNeedsInit() {
        if (clipmapVolume3D != null && !clipmapVolume3DInitialized) {
            clipmapVolume3DInitialized = true;
            return clipmapVolume3D.image();
        }
        return 0L;
    }

    long consumeFallbackImageNeedsInit() {
        if (fallbackSampledImage != null && !fallbackSampledImageInitialized) {
            fallbackSampledImageInitialized = true;
            return fallbackSampledImage.image();
        }
        return 0L;
    }

    @Override
    public void allocatePool(ArenaPoolId pool, long byteSize, int usageFlags) {
        ensureOpen();
        GpuBuffer old = arenaPools.remove(pool);
        if (old != null) {
            Vma.vmaDestroyBuffer(allocator, old.buffer(), old.allocation());
        }
        GpuBuffer allocated = createDeviceBuffer(byteSize, usageFlags);
        VulkanDebugUtils.nameBuffer(device, allocated.buffer(), "pool/" + pool.shaderBindingName());
        arenaPools.put(pool, allocated);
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

    /** Records queued {@link #writePool} staging copies onto {@code cmd}. */
    public boolean flushPendingUploads(VkCommandBuffer cmd) {
        return flushPendingUploads(cmd, stagingFlushFrameCounter++);
    }

    /** Records queued {@link #writePool} staging copies onto {@code cmd} for {@code frameIndex}. */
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
            stagingBelt =
                    new RingStagingBelt(
                            RingStagingBelt.DEFAULT_SLAB_BYTES,
                            new VmaStagingSlabOps(device, allocator, () -> activeFlushCmd));
        }
        return stagingBelt;
    }

    /** Returns the per-frame PCIe transfer ledger owned by this runtime. */
    public TransferStatsLedger transferStats() {
        return transferStats;
    }

    /**
     * Allocates (or reallocates on resize) all per-viewport SSBOs and images per Spec Section 2.8.
     */
    public ViewportResourceSet allocateViewportResources(
            int width, int height, int maxSetupQuads, int maxIndicesPerBin) {
        return allocateViewportResources(width, height, maxSetupQuads, maxIndicesPerBin, 0L);
    }

    /**
     * Ensures per-viewport SSBOs and Hi-Z pyramid match {@code width x height} with deferred
     * retirement.
     */
    public ViewportResourceSet allocateViewportResources(
            int width, int height, int maxSetupQuads, int maxIndicesPerBin, long frameIndex) {
        return allocateViewportResources(
                width, height, maxSetupQuads, maxIndicesPerBin, frameIndex, samplerFilterMinmax);
    }

    /**
     * Ensures per-viewport SSBOs and Hi-Z pyramid match {@code width x height} and {@code
     * useSamplerFilterMinmax}.
     */
    public ViewportResourceSet allocateViewportResources(
            int width,
            int height,
            int maxSetupQuads,
            int maxIndicesPerBin,
            long frameIndex,
            boolean useSamplerFilterMinmax) {
        return allocateViewportResources(
                width,
                height,
                maxSetupQuads,
                maxIndicesPerBin,
                frameIndex,
                useSamplerFilterMinmax,
                PrimId.MAX_RESIDENT_SECTIONS);
    }

    /**
     * Ensures per-viewport SSBOs and Hi-Z pyramid match {@code width x height}, {@code
     * useSamplerFilterMinmax}, and {@code maxResidentSections}.
     */
    public ViewportResourceSet allocateViewportResources(
            int width,
            int height,
            int maxSetupQuads,
            int maxIndicesPerBin,
            long frameIndex,
            boolean useSamplerFilterMinmax,
            int maxResidentSections) {
        ensureOpen();
        retiredViewportResources.drainExpired(frameIndex);

        int effectiveMaxSections = Math.clamp(maxResidentSections, 1, PrimId.ABI_MAX_OWNER_SLOTS);
        boolean effectiveMinmax = this.samplerFilterMinmax && useSamplerFilterMinmax;
        ViewportResourceSet current = viewportResources;
        if (current != null
                && current.sizing().width() == width
                && current.sizing().height() == height
                && activeHiZSamplerMinmax == effectiveMinmax
                && resizePolicy.isStableReuse(
                        width, height, maxSetupQuads, maxIndicesPerBin, effectiveMaxSections)) {
            return current;
        }
        ViewportResizePolicy.Decision decision =
                resizePolicy.evaluate(
                        width, height, maxSetupQuads, maxIndicesPerBin, effectiveMaxSections);
        ViewportSizing viewSizing =
                ViewportSizing.compute(
                        width, height, maxSetupQuads, maxIndicesPerBin, effectiveMaxSections);

        if (current != null && decision.action() == ViewportResizePolicy.Action.REUSE_SSBOS) {
            if (current.sizing().width() == width
                    && current.sizing().height() == height
                    && activeHiZSamplerMinmax == effectiveMinmax) {
                return current;
            }
            List<GpuImage> oldImages = current.snapshotAllocatedImages();
            retiredViewportResources.retire(
                    () -> {
                        for (GpuImage img : oldImages) {
                            destroyImage(img);
                        }
                    },
                    frameIndex);
            activeHiZSamplerMinmax = effectiveMinmax;
            viewportResources =
                    current.withResizedViewportImages(
                            this, viewSizing, width, height, effectiveMinmax);
            viewportImagesInitialized = false;
            if (renderGraphExecutor != null) {
                renderGraphExecutor.resetTracker();
            }
            return viewportResources;
        }

        if (current != null) {
            retiredViewportResources.retire(
                    () -> ViewportResourceSet.destroy(this, current), frameIndex);
        }

        ViewportSizing ssboSizing =
                ViewportSizing.compute(
                        decision.ssboWidth(),
                        decision.ssboHeight(),
                        maxSetupQuads,
                        maxIndicesPerBin,
                        effectiveMaxSections);
        viewportResources =
                ViewportResourceSet.allocate(
                        this, viewSizing, ssboSizing, width, height, effectiveMinmax);
        activeHiZSamplerMinmax = effectiveMinmax;
        this.activeSectionOrderSlot = 0;
        viewportImagesInitialized = false;
        if (renderGraphExecutor != null) {
            renderGraphExecutor.resetTracker();
        }
        return viewportResources;
    }

    /**
     * Lazily allocates internal {@code overlayColor} and {@code overlayDepth} images when needed.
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
        GpuImage color =
                createImageWithViews(EngineGraphResource.OUT_COLOR.defaultFormat(), w, h, 1, false);
        GpuImage depth =
                createImageWithViews(EngineGraphResource.OUT_DEPTH.defaultFormat(), w, h, 1, false);
        VulkanDebugUtils.nameImage(device, color.image(), "uOutColor");
        VulkanDebugUtils.nameImage(device, depth.image(), "uOutDepth");
        viewportResources = vr.withOverlayImages(color, depth);
        viewportImagesInitialized = false;
        return viewportResources;
    }

    /**
     * Unwired Shader Pack custom-target reservation slot synchronizing custom RenderGraph targets
     * (e.g. {@code custom_colortex0..7}) with 3-frame deferred retirement.
     *
     * <p>Engine-default World/Hand resources are owned directly by {@link ViewportResourceSet};
     * this entry point is intentionally preserved until Shader Pack custom targets are activated
     * (see {@code conductor/architecture-paradigms.md} Section 5).
     */
    public RenderResourceRegistry customTargetRegistry(
            RenderGraph.CompiledRenderGraph graph, int width, int height, long frameIndex) {
        ensureOpen();
        if (customTargetRegistry == null) {
            customTargetRegistry =
                    new RenderResourceRegistry(new VmaGraphResourceAllocator(this), BAR_RING_SLOTS);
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
            VkBufferCreateInfo bufInfo =
                    VkBufferCreateInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                            .size(Math.max(4L, byteSize))
                            .usage(usageFlags)
                            .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            VmaAllocationCreateInfo allocInfo =
                    VmaAllocationCreateInfo.calloc(stack).usage(Vma.VMA_MEMORY_USAGE_GPU_ONLY);
            LongBuffer pBuf = stack.mallocLong(1);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            int err = Vma.vmaCreateBuffer(allocator, bufInfo, allocInfo, pBuf, pAlloc, null);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vmaCreateBuffer failed with VkResult " + err);
            }
            return new GpuBuffer(pBuf.get(0), pAlloc.get(0), byteSize);
        }
    }

    GpuImage createImageWithViews(
            int format, int width, int height, int mipLevels, boolean minReduction) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageCreateInfo imgInfo =
                    VkImageCreateInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                            .imageType(VK10.VK_IMAGE_TYPE_2D)
                            .format(format)
                            .extent(e -> e.width(width).height(height).depth(1))
                            .mipLevels(mipLevels)
                            .arrayLayers(1)
                            .samples(VK10.VK_SAMPLE_COUNT_1_BIT)
                            .tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
                            .usage(
                                    VK10.VK_IMAGE_USAGE_STORAGE_BIT
                                            | VK10.VK_IMAGE_USAGE_SAMPLED_BIT
                                            | VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                                            | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT)
                            .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
                            .initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
            VmaAllocationCreateInfo allocInfo =
                    VmaAllocationCreateInfo.calloc(stack).usage(Vma.VMA_MEMORY_USAGE_GPU_ONLY);
            LongBuffer pImg = stack.mallocLong(1);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            int err = Vma.vmaCreateImage(allocator, imgInfo, allocInfo, pImg, pAlloc, null);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vmaCreateImage failed with VkResult " + err);
            }
            long image = pImg.get(0);
            long allocation = pAlloc.get(0);
            long fullView = 0L;
            long[] mipViews = new long[mipLevels];
            try {
                fullView = createImageView(stack, image, format, 0, mipLevels);
                for (int m = 0; m < mipLevels; m++) {
                    mipViews[m] =
                            mipLevels == 1 ? fullView : createImageView(stack, image, format, m, 1);
                }
                long sampler = createHiZOrNearestClampSampler(stack, minReduction);
                return new GpuImage(
                        image,
                        allocation,
                        fullView,
                        mipViews,
                        sampler,
                        format,
                        width,
                        height,
                        mipLevels);
            } catch (RuntimeException ex) {
                if (mipLevels > 1) {
                    for (long mv : mipViews) {
                        if (mv != 0L) {
                            VK10.vkDestroyImageView(device, mv, null);
                        }
                    }
                }
                if (fullView != 0L) {
                    VK10.vkDestroyImageView(device, fullView, null);
                }
                Vma.vmaDestroyImage(allocator, image, allocation);
                throw ex;
            }
        }
    }

    /**
     * @return {@code true} if any staged slab or overflow writes are queued for flush.
     */
    public boolean hasPendingUploads() {
        return stagingBelt != null && stagingBelt.hasPendingWrites();
    }

    /**
     * @return bytes staged in the active frame's ring staging slab so far.
     */
    public long stagingSlabUsedBytes() {
        return stagingBelt != null ? stagingBelt.usedSlabBytes() : 0L;
    }

    /**
     * @return per-frame ring staging slab capacity in bytes.
     */
    public long stagingSlabCapacityBytes() {
        return stagingBelt != null
                ? stagingBelt.slabCapacityBytes()
                : RingStagingBelt.DEFAULT_SLAB_BYTES;
    }

    /**
     * @return number of elastic overflow staging buffers flushed on the most recent upload flush.
     */
    public int lastStagingOverflowCount() {
        return stagingBelt != null ? stagingBelt.lastFlushedOverflowCount() : 0;
    }

    void destroyBuffer(GpuBuffer buf) {
        if (buf != null) {
            Vma.vmaDestroyBuffer(allocator, buf.buffer(), buf.allocation());
        }
    }

    GpuBuffer createHostReadbackBuffer(long byteSize) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferCreateInfo bufInfo =
                    VkBufferCreateInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                            .size(Math.max(4L, byteSize))
                            .usage(VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT)
                            .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            VmaAllocationCreateInfo allocInfo =
                    VmaAllocationCreateInfo.calloc(stack)
                            .usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_HOST)
                            .flags(
                                    Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_RANDOM_BIT
                                            | Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT);
            VmaAllocationInfo outInfo = VmaAllocationInfo.calloc(stack);
            LongBuffer pBuf = stack.mallocLong(1);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            int err = Vma.vmaCreateBuffer(allocator, bufInfo, allocInfo, pBuf, pAlloc, outInfo);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException(
                        "vmaCreateBuffer (host readback) failed with VkResult " + err);
            }
            return new GpuBuffer(pBuf.get(0), pAlloc.get(0), byteSize, outInfo.pMappedData());
        }
    }

    GpuBuffer createHostStagingBuffer(long byteSize) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferCreateInfo bufInfo =
                    VkBufferCreateInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                            .size(Math.max(4L, byteSize))
                            .usage(VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT)
                            .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            VmaAllocationCreateInfo allocInfo =
                    VmaAllocationCreateInfo.calloc(stack)
                            .usage(Vma.VMA_MEMORY_USAGE_CPU_ONLY)
                            .flags(Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT);
            VmaAllocationInfo outInfo = VmaAllocationInfo.calloc(stack);
            LongBuffer pBuf = stack.mallocLong(1);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            int err = Vma.vmaCreateBuffer(allocator, bufInfo, allocInfo, pBuf, pAlloc, outInfo);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException(
                        "vmaCreateBuffer (host staging) failed with VkResult " + err);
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
        dst.put(data.slice());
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

    private long createImageView(
            MemoryStack stack, long image, int format, int baseMip, int levelCount) {
        VkImageViewCreateInfo viewInfo =
                VkImageViewCreateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                        .image(image)
                        .viewType(VK10.VK_IMAGE_VIEW_TYPE_2D)
                        .format(format)
                        .subresourceRange(r ->
                                r.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                                        .baseMipLevel(baseMip)
                                        .levelCount(levelCount)
                                        .baseArrayLayer(0)
                                        .layerCount(1));
        LongBuffer pView = stack.mallocLong(1);
        int err = VK10.vkCreateImageView(device, viewInfo, null, pView);
        if (err != VK10.VK_SUCCESS) {
            throw new IllegalStateException("vkCreateImageView failed with VkResult " + err);
        }
        return pView.get(0);
    }

    private long createHiZOrNearestClampSampler(MemoryStack stack, boolean minReduction) {
        int filter = minReduction ? VK10.VK_FILTER_LINEAR : VK10.VK_FILTER_NEAREST;
        VkSamplerCreateInfo samplerInfo =
                VkSamplerCreateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO)
                        .magFilter(filter)
                        .minFilter(filter)
                        .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
                        .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                        .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                        .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                        .minLod(0.0f)
                        .maxLod(16.0f);
        if (minReduction) {
            VkSamplerReductionModeCreateInfo reduction =
                    VkSamplerReductionModeCreateInfo.calloc(stack)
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

    private GpuImage3D createClipmapImage3D(int width, int height, int depth) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageCreateInfo imgInfo =
                    VkImageCreateInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                            .imageType(VK10.VK_IMAGE_TYPE_3D)
                            .format(VK10.VK_FORMAT_R8G8B8A8_UNORM)
                            .extent(e -> e.width(width).height(height).depth(depth))
                            .mipLevels(1)
                            .arrayLayers(1)
                            .samples(VK10.VK_SAMPLE_COUNT_1_BIT)
                            .tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
                            .usage(
                                    VK10.VK_IMAGE_USAGE_SAMPLED_BIT
                                            | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT)
                            .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
                            .initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
            VmaAllocationCreateInfo allocInfo =
                    VmaAllocationCreateInfo.calloc(stack).usage(Vma.VMA_MEMORY_USAGE_GPU_ONLY);
            LongBuffer pImg = stack.mallocLong(1);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            int err = Vma.vmaCreateImage(allocator, imgInfo, allocInfo, pImg, pAlloc, null);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException(
                        "vmaCreateImage (3D clipmap) failed with VkResult " + err);
            }
            long image = pImg.get(0);
            long allocation = pAlloc.get(0);
            VulkanDebugUtils.nameImage(device, image, "uClipmapVolume3D");
            long view = 0L;
            long linearSampler = 0L;
            long maxSampler = 0L;
            try {
                VkImageViewCreateInfo viewInfo =
                        VkImageViewCreateInfo.calloc(stack)
                                .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                                .image(image)
                                .viewType(VK10.VK_IMAGE_VIEW_TYPE_3D)
                                .format(VK10.VK_FORMAT_R8G8B8A8_UNORM)
                                .subresourceRange(r ->
                                        r.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                                                .baseMipLevel(0)
                                                .levelCount(1)
                                                .baseArrayLayer(0)
                                                .layerCount(1));
                LongBuffer pView = stack.mallocLong(1);
                err = VK10.vkCreateImageView(device, viewInfo, null, pView);
                if (err != VK10.VK_SUCCESS) {
                    throw new IllegalStateException(
                            "vkCreateImageView (3D) failed with VkResult " + err);
                }
                view = pView.get(0);
                linearSampler = createVolume3DSampler(stack, false);
                maxSampler = createVolume3DSampler(stack, samplerFilterMinmax);
                return new GpuImage3D(
                        image, allocation, view, linearSampler, maxSampler, width, height, depth);
            } catch (RuntimeException ex) {
                if (maxSampler != 0L) VK10.vkDestroySampler(device, maxSampler, null);
                if (linearSampler != 0L) VK10.vkDestroySampler(device, linearSampler, null);
                if (view != 0L) VK10.vkDestroyImageView(device, view, null);
                Vma.vmaDestroyImage(allocator, image, allocation);
                throw ex;
            }
        }
    }

    private long createVolume3DSampler(MemoryStack stack, boolean maxReduction) {
        int filter = VK10.VK_FILTER_LINEAR;
        VkSamplerCreateInfo samplerInfo =
                VkSamplerCreateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO)
                        .magFilter(filter)
                        .minFilter(filter)
                        .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
                        .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                        .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                        .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                        .minLod(0.0f)
                        .maxLod(0.0f);
        if (maxReduction) {
            VkSamplerReductionModeCreateInfo reduction =
                    VkSamplerReductionModeCreateInfo.calloc(stack)
                            .sType(VK12.VK_STRUCTURE_TYPE_SAMPLER_REDUCTION_MODE_CREATE_INFO)
                            .reductionMode(VK12.VK_SAMPLER_REDUCTION_MODE_MAX);
            samplerInfo.pNext(reduction.address());
        }
        LongBuffer pSampler = stack.mallocLong(1);
        int err = VK10.vkCreateSampler(device, samplerInfo, null, pSampler);
        if (err != VK10.VK_SUCCESS) {
            throw new IllegalStateException(
                    "vkCreateSampler (3D volume) failed with VkResult " + err);
        }
        return pSampler.get(0);
    }

    private void destroyImage3D(GpuImage3D img) {
        if (img == null) {
            return;
        }
        VK10.vkDestroySampler(device, img.maxSampler(), null);
        VK10.vkDestroySampler(device, img.linearSampler(), null);
        VK10.vkDestroyImageView(device, img.imageView(), null);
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
        if (fallbackSampledImage != null) {
            destroyImage(fallbackSampledImage);
            fallbackSampledImage = null;
            fallbackSampledImageInitialized = false;
        }
        if (clipmapVolume3D != null) {
            destroyImage3D(clipmapVolume3D);
            clipmapVolume3D = null;
            clipmapVolume3DInitialized = false;
        }
        if (fallbackStorageBuffer != null) {
            destroyBuffer(fallbackStorageBuffer);
            fallbackStorageBuffer = null;
        }
        if (sectionVisibleBitsBuffer != null) {
            destroyBuffer(sectionVisibleBitsBuffer);
            sectionVisibleBitsBuffer = null;
        }
        if (sectionVisibleReadbackRing != null) {
            for (GpuBuffer rb : sectionVisibleReadbackRing) {
                destroyBuffer(rb);
            }
            sectionVisibleReadbackRing = null;
            sectionVisibleReadbackViews = null;
        }
    }

    /**
     * Waits for all queues on the logical {@code VkDevice} to become idle before resource teardown.
     */
    public void waitDeviceIdle() {
        if (!closed && device != null) {
            VK10.vkDeviceWaitIdle(device);
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        if (device != null) {
            VK10.vkDeviceWaitIdle(device);
        }
        closed = true;
        destroyAll();
        globalDescriptorSet.close();
        Vma.vmaDestroyAllocator(allocator);
    }
}
