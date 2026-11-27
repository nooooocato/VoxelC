package dev.voxelc.adapter.render;

import dev.voxelc.adapter.dynamic.DynamicCollectionController;
import dev.voxelc.adapter.registry.VoxelCRenderWiring;
import dev.voxelc.core.arena.ArenaPoolBackend;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.arena.DynamicQuadRingBuffer;
import dev.voxelc.core.layout.CutoutAlphaMaskLayout;
import dev.voxelc.core.layout.DynamicAnimFrameLayout;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.material.CutoutAlphaMaskRegistry;
import dev.voxelc.core.material.DynamicAnimRegistry;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;

/**
 * Coordinates Phase 3 auxiliary GPU registries and Stream 2 dynamic collection for
 * {@link VoxelCGpuBridge}:
 * <ul>
 *   <li>{@link CutoutAlphaMaskRegistry} incremental 64B uploads to {@link ArenaPoolId#CUTOUT_ALPHA_MASK}</li>
 *   <li>{@link DynamicAnimRegistry} 32B per-frame animated sprite UV packing</li>
 *   <li>{@link DynamicCollectionController} &amp; {@link DynamicQuadRingBuffer} 3D-only Stream 2 lifecycle</li>
 * </ul>
 */
public final class VoxelCRegistrySync {

    private static final int DEFAULT_DYNAMIC_CAPACITY_QUADS = 16_384;

    private final CutoutAlphaMaskRegistry cutoutAlphaMaskRegistry = new CutoutAlphaMaskRegistry();
    private final DynamicAnimRegistry dynamicAnimRegistry = new DynamicAnimRegistry();
    private final DynamicQuadRingBuffer dynamicQuadRing;
    private final DynamicCollectionController dynamicCollectionController;

    private int uploadedCutoutMaskCount;
    private int lastDynamicUploadBytes;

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
        this.dynamicQuadRing = new DynamicQuadRingBuffer(dynamicBackend, DEFAULT_DYNAMIC_CAPACITY_QUADS);
        this.dynamicCollectionController = new DynamicCollectionController(
                dynamicQuadRing, (_, delegate) -> delegate);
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
        int total = cutoutAlphaMaskRegistry.size();
        int dirtyCount = total - uploadedCutoutMaskCount;
        if (dirtyCount <= 0) {
            return 0;
        }
        int bytes = dirtyCount * CutoutAlphaMaskLayout.BYTE_SIZE;
        ByteBuffer staging = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int written = cutoutAlphaMaskRegistry.writeDirtyTo(staging, 0);
        if (written <= 0) {
            return 0;
        }
        staging.position(0).limit(written * CutoutAlphaMaskLayout.BYTE_SIZE);
        long dstOffset = (long) uploadedCutoutMaskCount * CutoutAlphaMaskLayout.BYTE_SIZE;
        backend.writePool(ArenaPoolId.CUTOUT_ALPHA_MASK, dstOffset, staging);
        cutoutAlphaMaskRegistry.markClean();
        uploadedCutoutMaskCount += written;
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
        int bytes = dynamicCollectionController.endWorld3DAndUpload();
        this.lastDynamicUploadBytes = bytes;
        return bytes;
    }

    /** @return byte count uploaded during the most recent {@link #endDynamicFrameAndUpload()}. */
    public int lastDynamicUploadBytes() {
        return lastDynamicUploadBytes;
    }

    /** Clears mask, animation, and flat block-profile caches on resource-pack reload. */
    public synchronized void clearOnResourceReload() {
        cutoutAlphaMaskRegistry.clear();
        dynamicAnimRegistry.clear();
        VoxelCRenderWiring.shared().blockProfiles().clearCache();
        uploadedCutoutMaskCount = 0;
    }
}
