package dev.voxelc.adapter.render;

import dev.voxelc.adapter.dynamic.DynamicCollectionController;
import dev.voxelc.adapter.dynamic.DynamicTextureResolver;
import dev.voxelc.adapter.registry.VoxelCRenderWiring;
import dev.voxelc.adapter.world.MinecraftSubchunkSource;
import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.adapter.world.SubchunkExtractor;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.arena.ArenaPoolBackend;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.arena.DynamicQuadRingBuffer;
import dev.voxelc.core.layout.CutoutAlphaMaskLayout;
import dev.voxelc.core.layout.DynamicAnimFrameLayout;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.material.BindlessTextureRegistry;
import dev.voxelc.core.material.CutoutAlphaMaskRegistry;
import dev.voxelc.core.material.DynamicAnimRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockModelLighter;
import org.slf4j.LoggerFactory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;

/**
 * Coordinates Phase 3 auxiliary GPU registries and Stream 2 dynamic collection for
 * {@link VoxelCGpuBridge}:
 * <ul>
 *   <li>{@link CutoutAlphaMaskRegistry} incremental 64B uploads to {@link ArenaPoolId#CUTOUT_ALPHA_MASK}</li>
 *   <li>{@link DynamicAnimRegistry} 32B per-frame animated sprite UV packing</li>
 *   <li>{@link DynamicCollectionController}, {@link DynamicQuadRingBuffer}, and
 *       {@link BindlessTextureRegistry} 3D-only Stream 2 lifecycle</li>
 * </ul>
 */
public final class VoxelCRegistrySync {

    /** Per-slot Stream 2 dynamic quad capacity (65,536 quads = 5 MiB/slot, 15 MiB triple-buffered). */
    public static final int DEFAULT_DYNAMIC_CAPACITY_QUADS = 65_536;

    private final CutoutAlphaMaskRegistry cutoutAlphaMaskRegistry = new CutoutAlphaMaskRegistry();
    private final DynamicAnimRegistry dynamicAnimRegistry = new DynamicAnimRegistry();
    private volatile DynamicQuadRingBuffer.DynamicQuadRingBackend liveDynamicBackend;
    private volatile BindlessTextureRegistry.BindlessBackend liveBindlessBackend;
    private final DynamicQuadRingBuffer.DynamicQuadRingBackend dynamicRingBackendProxy;
    private volatile DynamicQuadRingBuffer dynamicQuadRing;
    private final DynamicCollectionController dynamicCollectionController;
    private final BindlessTextureRegistry bindlessTextureRegistry;
    private final DynamicTextureResolver dynamicTextureResolver;

    private int uploadedCutoutMaskCount;
    private int lastDynamicUploadBytes;
    private int lastDynamicQuadCount;
    private long bindlessGeneration;
    private long pinnedAtlasView;
    private long pinnedAtlasSampler;

    /** Creates a registry sync helper with an in-memory Stream 2 ring upload sink. */
    public VoxelCRegistrySync() {
        this((ringSlot, src, byteLength) -> { });
    }

    /**
     * Creates a registry sync helper backed by {@code dynamicBackend}.
     *
     * @param dynamicBackend Stream 2 ring buffer GPU upload callback
     */
    public VoxelCRegistrySync(DynamicQuadRingBuffer.DynamicQuadRingBackend dynamicBackend) {
        Objects.requireNonNull(dynamicBackend, "dynamicBackend");
        this.liveDynamicBackend = dynamicBackend;
        this.dynamicRingBackendProxy = new DynamicQuadRingBuffer.DynamicQuadRingBackend() {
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
        this.dynamicQuadRing = new DynamicQuadRingBuffer(
                this.dynamicRingBackendProxy, DEFAULT_DYNAMIC_CAPACITY_QUADS);
        this.dynamicCollectionController = new DynamicCollectionController(
                dynamicQuadRing, (_, delegate) -> delegate);
        this.bindlessTextureRegistry = new BindlessTextureRegistry(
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
     * Attaches the live Vulkan Stream 2 ring backend once GPU resources are initialized and
     * reconstructs {@link DynamicQuadRingBuffer} so {@code mapSlot(int, int)} activates ReBAR
     * zero-copy mapped slots.
     */
    public void attachDynamicBackend(DynamicQuadRingBuffer.DynamicQuadRingBackend backend) {
        this.liveDynamicBackend = Objects.requireNonNull(backend, "backend");
        DynamicQuadRingBuffer rebound = new DynamicQuadRingBuffer(
                this.dynamicRingBackendProxy, DEFAULT_DYNAMIC_CAPACITY_QUADS);
        this.dynamicQuadRing = rebound;
        this.dynamicCollectionController.rebindRingBuffer(rebound);
    }

    /** Attaches (or detaches when {@code null}) the live Vulkan bindless descriptor backend. */
    public void attachBindlessBackend(BindlessTextureRegistry.BindlessBackend backend) {
        this.liveBindlessBackend = backend;
        this.bindlessGeneration++;
        this.pinnedAtlasView = 0L;
        this.pinnedAtlasSampler = 0L;
    }

    /** Returns a monotonic generation incremented whenever bindless slots are reset or reattached. */
    public long bindlessGeneration() {
        return bindlessGeneration;
    }

    /** @return {@code true} if a live Vulkan bindless descriptor backend is attached. */
    public boolean isBindlessBackendAttached() {
        return this.liveBindlessBackend != null;
    }

    /** @return Stream 2 triple-buffered dynamic quad ring. */
    public DynamicQuadRingBuffer dynamicQuadRing() {
        return dynamicQuadRing;
    }

    /** @return bindless texture slot registry. */
    public BindlessTextureRegistry bindlessTextureRegistry() {
        return bindlessTextureRegistry;
    }

    /** @return bindless Sampler0 texture resolver. */
    public DynamicTextureResolver dynamicTextureResolver() {
        return dynamicTextureResolver;
    }

    /**
     * Pure descriptor sync pinning block atlas to bindless slot 0 whenever handles change.
     * Tracks atlas handles even in non-bindless mode so fallback {@code F3+T} reload detection works
     * uniformly without triggering {@link #clearOnResourceReload} inside the descriptor sync.
     *
     * @param frameIndex   authoritative frame index
     * @param atlasView    block atlas {@code VkImageView} handle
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

    /** @return global 16x16 cutout alpha mask registry. */
    public CutoutAlphaMaskRegistry cutoutAlphaMaskRegistry() {
        return cutoutAlphaMaskRegistry;
    }

    /** @return global animated sprite frame registry. */
    public DynamicAnimRegistry dynamicAnimRegistry() {
        return dynamicAnimRegistry;
    }

    /** @return Stream 2 3D-only dynamic collection controller. */
    public DynamicCollectionController dynamicCollectionController() {
        return dynamicCollectionController;
    }

    /**
     * Incrementally uploads any newly registered {@link CutoutAlphaMaskLayout.CutoutAlphaMask}
     * entries to {@link ArenaPoolId#CUTOUT_ALPHA_MASK} and marks the registry clean.
     *
     * @param backend target VMA arena pool backend
     * @return number of newly uploaded masks ({@code 0} if already clean)
     */
    public synchronized int syncCutoutAlphaMasks(ArenaPoolBackend backend) {
        Objects.requireNonNull(backend, "backend");
        final ByteBuffer staging;
        final int written;
        final long dstOffset;
        synchronized (cutoutAlphaMaskRegistry) {
            int total = cutoutAlphaMaskRegistry.size();
            int dirtyCount = total - uploadedCutoutMaskCount;
            if (dirtyCount <= 0) {
                return 0;
            }
            int bytes = dirtyCount * CutoutAlphaMaskLayout.BYTE_SIZE;
            staging = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN);
            written = cutoutAlphaMaskRegistry.writeDirtyTo(staging, 0);
            if (written <= 0) {
                return 0;
            }
            cutoutAlphaMaskRegistry.markClean();
            dstOffset = (long) uploadedCutoutMaskCount * CutoutAlphaMaskLayout.BYTE_SIZE;
            uploadedCutoutMaskCount += written;
        }
        staging.position(0).limit(written * CutoutAlphaMaskLayout.BYTE_SIZE);
        backend.writePool(ArenaPoolId.CUTOUT_ALPHA_MASK, dstOffset, staging);
        return written;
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
        ByteBuffer buf = ByteBuffer.allocate(count * DynamicAnimFrameLayout.BYTE_SIZE)
                .order(ByteOrder.LITTLE_ENDIAN);
        int bytes = dynamicAnimRegistry.writeAllTo(buf, 0);
        buf.position(0).limit(bytes);
        return buf;
    }

    /** Opens the 3D world Stream 2 dynamic collection window for {@code frameIndex}. */
    public void beginDynamicFrame(long frameIndex) {
        dynamicCollectionController.beginWorld3D(frameIndex);
    }

    /** Appends a single Stream 2 {@link GeneralQuadLayout.GeneralQuad} during the active 3D window. */
    public boolean recordDynamicQuad(GeneralQuadLayout.GeneralQuad quad) {
        return dynamicQuadRing.appendQuad(quad) >= 0;
    }

    /** Closes the 3D world Stream 2 collection window and flushes recorded quads to the ring backend. */
    public int endDynamicFrameAndUpload() {
        int count = dynamicQuadRing.quadCount();
        int bytes = dynamicCollectionController.endWorld3DAndUpload();
        this.lastDynamicQuadCount = count;
        this.lastDynamicUploadBytes = bytes;
        return bytes;
    }

    /** Opens the first-person hand Stream 2 sub-window and returns its starting quad offset. */
    public int beginFirstPersonHand() {
        return dynamicCollectionController.beginFirstPersonHand();
    }

    /** Closes the hand sub-window and uploads only the newly appended hand quads. */
    public int endFirstPersonHandAndUpload(int startQuadIndex) {
        return dynamicCollectionController.endFirstPersonHandAndUpload(startQuadIndex);
    }

    /** @return quad count uploaded during the most recent {@link #endDynamicFrameAndUpload()}. */
    public int lastDynamicQuadCount() {
        return lastDynamicQuadCount;
    }

    /** @return byte count uploaded during the most recent {@link #endDynamicFrameAndUpload()}. */
    public int lastDynamicUploadBytes() {
        return lastDynamicUploadBytes;
    }

    /** Clears mask, animation, bindless, and flat block-profile caches on resource-pack reload. */
    public synchronized void clearOnResourceReload() {
        clearOnResourceReload(dynamicCollectionController.activeFrameIndex() + 1L);
    }

    /** Clears mask, animation, bindless (with 3-frame deferred reclaim), and profile caches. */
    public synchronized void clearOnResourceReload(long currentFrame) {
        clearOnResourceReload(currentFrame, 0L, 0L, true);
    }

    /** Clears caches on resource-pack reload and overwrites retired slots with the safe atlas handle. */
    public synchronized void clearOnResourceReload(long currentFrame, long fallbackAtlasView, long fallbackAtlasSampler) {
        clearOnResourceReload(currentFrame, fallbackAtlasView, fallbackAtlasSampler, true);
    }

    /** Clears caches on resource reload, skipping duplicate Micro-LOD parsing when coordinated upstream. */
    public synchronized void clearOnResourceReload(
            long currentFrame,
            long fallbackAtlasView,
            long fallbackAtlasSampler,
            boolean reloadMicroLod) {
        cutoutAlphaMaskRegistry.clear();
        dev.voxelc.adapter.world.CutoutSpriteMaskHelper.clearCache();
        dev.voxelc.adapter.world.MinecraftSubchunkSource.clearCache();
        dynamicAnimRegistry.clear();
        bindlessTextureRegistry.beginResourceReload(Math.max(0L, currentFrame), fallbackAtlasView, fallbackAtlasSampler);
        bindlessGeneration++;
        VoxelCRenderWiring.shared().blockProfiles().clearCache();
        dev.voxelc.adapter.world.BlockMaterialRegistry.shared().reset();
        if (reloadMicroLod) {
            dev.voxelc.adapter.config.MicroLodGsonLoader.shared().reloadFromClient();
        }
        dev.voxelc.adapter.world.VanillaModelPrototypeScanner.shared().reloadFromClient();
        uploadedCutoutMaskCount = 0;
        pinnedAtlasView = 0L;
        pinnedAtlasSampler = 0L;
    }

    void installSectionCompileHook(TerrainCoordinator terrainCoordinator, SectionCompileHooks compileHooks) {
        final boolean[] loggedFirst = { false };
        compileHooks.setCompileListener((sectionPos, region) -> {
            if (!loggedFirst[0]) {
                loggedFirst[0] = true;
                LoggerFactory.getLogger(VoxelCCore.modId())
                        .info("VoxelC received first section compile hook at ({}, {}, {}).",
                                sectionPos.x(), sectionPos.y(), sectionPos.z());
            }
            int sx = sectionPos.x();
            int sy = sectionPos.y();
            int sz = sectionPos.z();
            boolean onRenderThread = false;
            try {
                Minecraft mc = Minecraft.getInstance();
                onRenderThread = mc != null && mc.isSameThread();
            } catch (Throwable _) {
            }
            java.util.function.Supplier<SubchunkExtractor.ExtractedSection> extractor = () -> {
                BlockModelLighter.enableCaching();
                try {
                    MinecraftSubchunkSource source =
                            new MinecraftSubchunkSource(
                                    sectionPos, region, cutoutAlphaMaskRegistry());
                    return SubchunkExtractor.extract(source, source.biomePalette());
                } finally {
                    BlockModelLighter.clearCache();
                }
            };
            if (onRenderThread) {
                terrainCoordinator.enqueueSectionSync(sx, sy, sz, extractor);
            } else {
                boolean highPriority = terrainCoordinator.isWithinCameraRadius(sx, sy, sz, 2);
                terrainCoordinator.enqueueSection(sx, sy, sz, highPriority, extractor);
            }
        });
    }
}
