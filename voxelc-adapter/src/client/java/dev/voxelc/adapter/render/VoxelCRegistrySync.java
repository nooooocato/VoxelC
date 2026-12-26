package dev.voxelc.adapter.render;

import dev.voxelc.adapter.dynamic.DynamicCaptureRegistry;
import dev.voxelc.adapter.dynamic.DynamicCollectionController;
import dev.voxelc.adapter.dynamic.DynamicTextureResolver;
import dev.voxelc.core.arena.ArenaPoolBackend;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.arena.DynamicQuadRingBuffer;
import dev.voxelc.core.layout.DynamicAnimFrameLayout;
import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import dev.voxelc.core.material.BindlessTextureRegistry;
import dev.voxelc.core.material.DynamicAnimRegistry;
import dev.voxelc.core.material.MacroMaskRegistry;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;

/**
 * Coordinates Phase 3 auxiliary GPU registries and Stream 2 dynamic collection for {@link
 * GpuRenderSession}:
 *
 * <ul>
 *   <li>{@link MacroMaskRegistry} incremental 16B header + 4B word uploads to {@link
 *       ArenaPoolId#MACRO_MASK_HEADER} and {@link ArenaPoolId#MACRO_MASK_WORD}
 *   <li>{@link DynamicAnimRegistry} 32B per-frame animated sprite UV packing
 *   <li>{@link DynamicCollectionController}, {@link DynamicQuadRingBuffer}, and {@link
 *       BindlessTextureRegistry} 3D-only Stream 2 lifecycle
 * </ul>
 */
public final class VoxelCRegistrySync implements DynamicCaptureRegistry {

    /**
     * Per-slot Stream 2 dynamic quad capacity (65,536 quads = 5 MiB/slot, 15 MiB triple-buffered).
     */
    public static final int DEFAULT_DYNAMIC_CAPACITY_QUADS = 65_536;

    private final MacroMaskRegistry macroMaskRegistry = new MacroMaskRegistry();
    private final DynamicAnimRegistry dynamicAnimRegistry = new DynamicAnimRegistry();
    private volatile DynamicQuadRingBuffer.DynamicQuadRingBackend liveDynamicBackend;
    private volatile BindlessTextureRegistry.BindlessBackend liveBindlessBackend;
    private final DynamicQuadRingBuffer.DynamicQuadRingBackend dynamicRingBackendProxy;
    private final DynamicQuadRingBuffer dynamicQuadRing;
    private final DynamicCollectionController dynamicCollectionController;
    private final BindlessTextureRegistry bindlessTextureRegistry;
    private final DynamicTextureResolver dynamicTextureResolver;

    private int uploadedMacroMaskHeaderCount;
    private int uploadedMacroMaskWordCount;
    private ByteBuffer animScratchBuf;
    private long lastUploadedAnimVersion = -1L;
    private int lastDynamicUploadBytes;
    private int lastDynamicQuadCount;
    private long lastUploadedFrameIndex = -1L;
    private long bindlessGeneration;
    private long pinnedAtlasView;
    private long pinnedAtlasSampler;

    /** Creates a registry sync helper with an in-memory Stream 2 ring upload sink. */
    public VoxelCRegistrySync() {
        this((ringSlot, src, byteLength) -> {});
    }

    /**
     * Creates a registry sync helper backed by {@code dynamicBackend}.
     *
     * @param dynamicBackend Stream 2 ring buffer GPU upload callback
     */
    public VoxelCRegistrySync(DynamicQuadRingBuffer.DynamicQuadRingBackend dynamicBackend) {
        Objects.requireNonNull(dynamicBackend, "dynamicBackend");
        this.liveDynamicBackend = dynamicBackend;
        this.dynamicRingBackendProxy =
                new DynamicQuadRingBuffer.DynamicQuadRingBackend() {
                    @Override
                    public void beginFrame(long frameIndex) {
                        DynamicQuadRingBuffer.DynamicQuadRingBackend active =
                                VoxelCRegistrySync.this.liveDynamicBackend;
                        if (active != null) {
                            active.beginFrame(frameIndex);
                        }
                    }

                    @Override
                    public ByteBuffer mapSlot(int ringSlot, int capacityBytes) {
                        DynamicQuadRingBuffer.DynamicQuadRingBackend active =
                                VoxelCRegistrySync.this.liveDynamicBackend;
                        return active != null ? active.mapSlot(ringSlot, capacityBytes) : null;
                    }

                    @Override
                    public void uploadSlot(int slot, ByteBuffer src, int len) {
                        DynamicQuadRingBuffer.DynamicQuadRingBackend active =
                                VoxelCRegistrySync.this.liveDynamicBackend;
                        if (active != null) {
                            active.uploadSlot(slot, src, len);
                        }
                    }

                    @Override
                    public void uploadSlotRange(int slot, ByteBuffer src, int byteOffset, int len) {
                        DynamicQuadRingBuffer.DynamicQuadRingBackend active =
                                VoxelCRegistrySync.this.liveDynamicBackend;
                        if (active != null) {
                            active.uploadSlotRange(slot, src, byteOffset, len);
                        }
                    }
                };
        this.dynamicQuadRing =
                new DynamicQuadRingBuffer(
                        this.dynamicRingBackendProxy, DEFAULT_DYNAMIC_CAPACITY_QUADS);
        this.dynamicCollectionController =
                new DynamicCollectionController(dynamicQuadRing, (_, delegate) -> delegate);
        this.bindlessTextureRegistry =
                new BindlessTextureRegistry(
                        new BindlessTextureRegistry.BindlessBackend() {
                            @Override
                            public void updateDescriptorSlot(int slot, long view, long sampler) {
                                BindlessTextureRegistry.BindlessBackend active =
                                        VoxelCRegistrySync.this.liveBindlessBackend;
                                if (active != null) {
                                    active.updateDescriptorSlot(slot, view, sampler);
                                }
                            }

                            @Override
                            public void updateColorArrayPool(int poolId, long view, long sampler) {
                                BindlessTextureRegistry.BindlessBackend active =
                                        VoxelCRegistrySync.this.liveBindlessBackend;
                                if (active != null) {
                                    active.updateColorArrayPool(poolId, view, sampler);
                                }
                            }

                            @Override
                            public void updateAlphaArrayPool(int poolId, long view, long sampler) {
                                BindlessTextureRegistry.BindlessBackend active =
                                        VoxelCRegistrySync.this.liveBindlessBackend;
                                if (active != null) {
                                    active.updateAlphaArrayPool(poolId, view, sampler);
                                }
                            }
                        });
        this.dynamicTextureResolver = new DynamicTextureResolver(this.bindlessTextureRegistry);
    }

    /**
     * Attaches the live Vulkan Stream 2 ring backend once GPU resources are initialized and invokes
     * {@link DynamicQuadRingBuffer#rebindBackend()} so {@code mapSlot(int, int)} activates ReBAR
     * zero-copy mapped slots without allocating 5 MiB heap fallback buffers.
     */
    public void attachDynamicBackend(DynamicQuadRingBuffer.DynamicQuadRingBackend backend) {
        this.liveDynamicBackend = Objects.requireNonNull(backend, "backend");
        this.dynamicQuadRing.rebindBackend();
    }

    /** Attaches (or detaches when {@code null}) the live Vulkan bindless descriptor backend. */
    public void attachBindlessBackend(BindlessTextureRegistry.BindlessBackend backend) {
        this.liveBindlessBackend = backend;
        this.bindlessGeneration++;
        this.pinnedAtlasView = 0L;
        this.pinnedAtlasSampler = 0L;
    }

    /**
     * Returns a monotonic generation incremented whenever bindless slots are reset or reattached.
     */
    @Override
    public long bindlessGeneration() {
        return bindlessGeneration;
    }

    /**
     * @return {@code true} if a live Vulkan bindless descriptor backend is attached.
     */
    @Override
    public boolean isBindlessBackendAttached() {
        return this.liveBindlessBackend != null;
    }

    /**
     * @return Stream 2 triple-buffered dynamic quad ring.
     */
    @Override
    public DynamicQuadRingBuffer dynamicQuadRing() {
        return dynamicQuadRing;
    }

    /**
     * @return bindless texture slot registry.
     */
    @Override
    public BindlessTextureRegistry bindlessTextureRegistry() {
        return bindlessTextureRegistry;
    }

    /**
     * @return bindless Sampler0 texture resolver.
     */
    @Override
    public DynamicTextureResolver dynamicTextureResolver() {
        return dynamicTextureResolver;
    }

    /**
     * Pure descriptor sync pinning block atlas to bindless slot 0 whenever handles change. Tracks
     * atlas handles even in non-bindless mode so fallback {@code F3+T} reload detection works
     * uniformly without triggering {@link #clearOnResourceReload} inside the descriptor sync.
     *
     * @param frameIndex authoritative frame index
     * @param atlasView block atlas {@code VkImageView} handle
     * @param atlasSampler block atlas {@code VkSampler} handle
     * @return {@code true} if a previously observed non-zero atlas {@code VkImageView} changed
     */
    public boolean syncBlockAtlasPin(long frameIndex, long atlasView, long atlasSampler) {
        if (atlasView == 0L || atlasSampler == 0L) {
            return false;
        }
        boolean reloaded = pinnedAtlasView != 0L && atlasView != pinnedAtlasView;
        if (atlasView != pinnedAtlasView || atlasSampler != pinnedAtlasSampler) {
            pinnedAtlasView = atlasView;
            pinnedAtlasSampler = atlasSampler;
            if (liveBindlessBackend != null) {
                bindlessTextureRegistry.pinBlockAtlas(atlasView, atlasSampler);
            }
        }
        return reloaded;
    }

    /** Reclaims retired bindless slots whose 3-frame fence window has elapsed. */
    public void reclaimRetiredBindlessSlots(long frameIndex) {
        bindlessTextureRegistry.reclaimRetiredSlots(frameIndex);
    }

    /**
     * @return global dynamic 2-bit macro-block cutout mask registry (Set 0 slots 9 &amp; 14).
     */
    public MacroMaskRegistry macroMaskRegistry() {
        return macroMaskRegistry;
    }

    /**
     * @return global animated sprite frame registry.
     */
    public DynamicAnimRegistry dynamicAnimRegistry() {
        return dynamicAnimRegistry;
    }

    /**
     * @return Stream 2 3D-only dynamic collection controller.
     */
    @Override
    public DynamicCollectionController dynamicCollectionController() {
        return dynamicCollectionController;
    }

    /**
     * Incrementally uploads any newly registered {@link MacroMaskHeaderLayout.MacroMaskHeader}
     * headers to {@link ArenaPoolId#MACRO_MASK_HEADER} (Set 0 slot 14) and packed {@code uint32}
     * state words to {@link ArenaPoolId#MACRO_MASK_WORD} (Set 0 slot 9), then marks clean.
     *
     * @param backend target VMA arena pool backend
     * @return number of newly uploaded macro masks ({@code 0} if already clean)
     */
    public synchronized int syncMacroMasks(ArenaPoolBackend backend) {
        Objects.requireNonNull(backend, "backend");
        final ByteBuffer headerStaging;
        final ByteBuffer wordStaging;
        final int writtenHeaders;
        final int writtenWords;
        final long headerDstOffset;
        final long wordDstOffset;
        synchronized (macroMaskRegistry) {
            int dirtyHeaders = macroMaskRegistry.dirtyHeaderCount();
            int dirtyWords = macroMaskRegistry.dirtyWordCount();
            if (dirtyHeaders <= 0) {
                return 0;
            }
            headerStaging =
                    ByteBuffer.allocate(dirtyHeaders * MacroMaskHeaderLayout.BYTE_SIZE)
                            .order(ByteOrder.LITTLE_ENDIAN);
            writtenHeaders = macroMaskRegistry.writeDirtyHeadersTo(headerStaging, 0);
            if (writtenHeaders <= 0) {
                return 0;
            }
            if (dirtyWords > 0) {
                wordStaging =
                        ByteBuffer.allocate(dirtyWords * Integer.BYTES)
                                .order(ByteOrder.LITTLE_ENDIAN);
                writtenWords = macroMaskRegistry.writeDirtyWordsTo(wordStaging, 0);
            } else {
                wordStaging = null;
                writtenWords = 0;
            }
            macroMaskRegistry.markClean();
            headerDstOffset = (long) uploadedMacroMaskHeaderCount * MacroMaskHeaderLayout.BYTE_SIZE;
            wordDstOffset = (long) uploadedMacroMaskWordCount * Integer.BYTES;
            uploadedMacroMaskHeaderCount += writtenHeaders;
            uploadedMacroMaskWordCount += writtenWords;
        }
        if (wordStaging != null && writtenWords > 0) {
            wordStaging.position(0).limit(writtenWords * Integer.BYTES);
            backend.writePool(ArenaPoolId.MACRO_MASK_WORD, wordDstOffset, wordStaging);
        }
        headerStaging.position(0).limit(writtenHeaders * MacroMaskHeaderLayout.BYTE_SIZE);
        backend.writePool(ArenaPoolId.MACRO_MASK_HEADER, headerDstOffset, headerStaging);
        return writtenHeaders;
    }

    /**
     * Uploads active {@link DynamicAnimFrameLayout.DynamicAnimFrame} records to {@link
     * ArenaPoolId#DYNAMIC_ANIM_FRAME} strictly when {@link DynamicAnimRegistry#version()} changed,
     * reusing a grow-only scratch buffer ({@code 0 B} steady-state).
     *
     * @param backend target VMA arena pool backend
     * @return {@code true} if an upload occurred
     */
    public synchronized boolean syncDynamicAnimFrames(ArenaPoolBackend backend) {
        Objects.requireNonNull(backend, "backend");
        int count;
        long ver;
        int bytes;
        synchronized (dynamicAnimRegistry) {
            count = dynamicAnimRegistry.activeCount();
            ver = dynamicAnimRegistry.version();
            if (count == 0 || ver == lastUploadedAnimVersion) {
                return false;
            }
            int required = count * DynamicAnimFrameLayout.BYTE_SIZE;
            if (animScratchBuf == null || animScratchBuf.capacity() < required) {
                animScratchBuf =
                        ByteBuffer.allocate(Math.max(required, 4096))
                                .order(ByteOrder.LITTLE_ENDIAN);
            }
            animScratchBuf.clear();
            bytes = dynamicAnimRegistry.writeAllTo(animScratchBuf, 0);
            animScratchBuf.position(0).limit(bytes);
            lastUploadedAnimVersion = ver;
        }
        if (bytes > 0) {
            backend.writePool(ArenaPoolId.DYNAMIC_ANIM_FRAME, 0L, animScratchBuf);
            return true;
        }
        return false;
    }

    /**
     * Packs all registered {@link DynamicAnimFrameLayout.DynamicAnimFrame} records contiguously
     * into a ready-to-read little-endian {@link ByteBuffer}.
     *
     * @return packed animation frames buffer (empty if no animated sprites are registered)
     */
    public synchronized ByteBuffer packDynamicAnimFrames() {
        int count = dynamicAnimRegistry.activeCount();
        if (count == 0) {
            return ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN);
        }
        ByteBuffer buf =
                ByteBuffer.allocate(count * DynamicAnimFrameLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        int bytes = dynamicAnimRegistry.writeAllTo(buf, 0);
        buf.position(0).limit(bytes);
        return buf;
    }

    /** Opens the 3D world Stream 2 dynamic collection window for {@code frameIndex}. */
    @Override
    public void beginDynamicFrame(long frameIndex) {
        this.lastUploadedFrameIndex = -1L;
        dynamicCollectionController.beginWorld3D(frameIndex);
    }

    /**
     * Appends a single Stream 2 {@link GeneralQuadLayout.GeneralQuad} during the active 3D window.
     */
    public boolean recordDynamicQuad(GeneralQuadLayout.GeneralQuad quad) {
        return dynamicQuadRing.appendQuad(quad) >= 0;
    }

    /**
     * Closes the 3D world Stream 2 collection window and flushes recorded quads to the ring
     * backend.
     */
    @Override
    public int endDynamicFrameAndUpload() {
        int count = dynamicQuadRing.quadCount();
        int bytes = dynamicCollectionController.endWorld3DAndUpload();
        this.lastDynamicQuadCount = count;
        this.lastDynamicUploadBytes = bytes;
        this.lastUploadedFrameIndex = dynamicCollectionController.activeFrameIndex();
        return bytes;
    }

    /**
     * Returns whether Stream 2 world capture already flushed and uploaded quads for {@code
     * frameIndex}.
     *
     * @param frameIndex authoritative monotonic frame index
     * @return {@code true} if {@link #endDynamicFrameAndUpload()} already completed for {@code
     *     frameIndex}
     */
    public boolean hasUploadedDynamicFrame(long frameIndex) {
        return frameIndex >= 0L && this.lastUploadedFrameIndex == frameIndex;
    }

    /**
     * Resets buffered dynamic quads and upload counters so aborted/unloaded frames never leak stale
     * quads.
     */
    @Override
    public void resetDynamicQuadRing() {
        dynamicCollectionController.abortActiveWindow();
        dynamicQuadRing.reset();
        this.lastDynamicQuadCount = 0;
        this.lastDynamicUploadBytes = 0;
        this.lastUploadedFrameIndex = -1L;
    }

    /** Opens the first-person hand Stream 2 sub-window and returns its starting quad offset. */
    @Override
    public int beginFirstPersonHand() {
        return dynamicCollectionController.beginFirstPersonHand();
    }

    /** Closes the hand sub-window and uploads only the newly appended hand quads. */
    @Override
    public int endFirstPersonHandAndUpload(int startQuadIndex) {
        return dynamicCollectionController.endFirstPersonHandAndUpload(startQuadIndex);
    }

    /**
     * @return quad count uploaded during the most recent {@link #endDynamicFrameAndUpload()}.
     */
    public int lastDynamicQuadCount() {
        return lastDynamicQuadCount;
    }

    /**
     * @return byte count uploaded during the most recent {@link #endDynamicFrameAndUpload()}.
     */
    public int lastDynamicUploadBytes() {
        return lastDynamicUploadBytes;
    }

    /** Clears GPU mask, animation, and bindless descriptor caches on resource reload. */
    public synchronized void clearOnResourceReload() {
        clearOnResourceReload(dynamicCollectionController.activeFrameIndex() + 1L);
    }

    /**
     * Clears GPU mask, animation, and bindless descriptor caches (with 3-frame deferred reclaim).
     */
    public synchronized void clearOnResourceReload(long currentFrame) {
        clearOnResourceReload(currentFrame, 0L, 0L);
    }

    /**
     * Clears GPU mask, animation, and bindless descriptor caches on resource-pack reload and
     * overwrites retired slots with the safe atlas handle. Resource-pack lookup tables live in
     * {@code ResourcePackAssetContext} and are reloaded by their own lifecycle bus participant.
     */
    public synchronized void clearOnResourceReload(
            long currentFrame, long fallbackAtlasView, long fallbackAtlasSampler) {
        resetDynamicQuadRing();
        macroMaskRegistry.clear();
        dynamicAnimRegistry.clear();
        lastUploadedAnimVersion = -1L;
        bindlessTextureRegistry.beginResourceReload(
                Math.max(0L, currentFrame), fallbackAtlasView, fallbackAtlasSampler);
        bindlessGeneration++;
        uploadedMacroMaskHeaderCount = 0;
        uploadedMacroMaskWordCount = 0;
        pinnedAtlasView = 0L;
        pinnedAtlasSampler = 0L;
    }

    /**
     * Tears down world-scoped Stream 2 dynamic quads and dynamic bindless slots on dimension switch
     * or world disconnect without discarding resource-pack-scoped material, cutout-mask, animation,
     * Micro-LOD, or vanilla model prototype caches.
     */
    public synchronized void clearOnWorldUnload(
            long currentFrame, long fallbackAtlasView, long fallbackAtlasSampler) {
        resetDynamicQuadRing();
        bindlessTextureRegistry.beginWorldUnload(
                Math.max(0L, currentFrame), fallbackAtlasView, fallbackAtlasSampler);
        bindlessGeneration++;
        pinnedAtlasView = 0L;
        pinnedAtlasSampler = 0L;
    }

    /** Clears world-scoped dynamic quads and bindless slots on world unload / disconnect. */
    public synchronized void clearOnWorldUnload(long currentFrame) {
        clearOnWorldUnload(currentFrame, 0L, 0L);
    }
}
