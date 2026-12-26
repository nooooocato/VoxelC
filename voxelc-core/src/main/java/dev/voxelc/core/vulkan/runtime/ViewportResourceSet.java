package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Per-viewport Vulkan buffer and image set indexed generically by {@link
 * EngineGraphResource#ordinal()}.
 *
 * <p>Adding a new {@link EngineGraphResource.StorageClass#VIEWPORT_BUFFER}, {@link
 * EngineGraphResource.StorageClass#VIEWPORT_IMAGE}, or {@link
 * EngineGraphResource.StorageClass#FRAME_RING} automatically participates in allocation, partial
 * viewport resize, ring lookup, and teardown with zero changes to this class.
 */
public final class ViewportResourceSet {

    /** Dual-slot ping-pong visibility buffer ring ({@code Curr} = World, {@code Prev} = Hand). */
    public static final int VIS_BUFFER_RING_SLOTS = 2;

    private final ViewportSizing sizing;
    private final VmaVulkanRuntime.GpuBuffer[] buffers;
    private final VmaVulkanRuntime.GpuBuffer[] visBufferRing;
    private final VmaVulkanRuntime.GpuImage[] images;
    private final VmaVulkanRuntime.GpuBuffer[][] worldRings;
    private final VmaVulkanRuntime.GpuBuffer[][] handRings;

    private ViewportResourceSet(
            ViewportSizing sizing,
            VmaVulkanRuntime.GpuBuffer[] buffers,
            VmaVulkanRuntime.GpuBuffer[] visBufferRing,
            VmaVulkanRuntime.GpuImage[] images,
            VmaVulkanRuntime.GpuBuffer[][] worldRings,
            VmaVulkanRuntime.GpuBuffer[][] handRings) {
        this.sizing = Objects.requireNonNull(sizing, "sizing");
        this.buffers = Objects.requireNonNull(buffers, "buffers");
        this.visBufferRing = Objects.requireNonNull(visBufferRing, "visBufferRing");
        this.images = Objects.requireNonNull(images, "images");
        this.worldRings = Objects.requireNonNull(worldRings, "worldRings");
        this.handRings = Objects.requireNonNull(handRings, "handRings");
    }

    /** Creates an empty {@link ViewportResourceSet} for headless unit tests. */
    public static ViewportResourceSet empty(ViewportSizing sizing) {
        return new ViewportResourceSet(
                sizing,
                new VmaVulkanRuntime.GpuBuffer[EngineGraphResource.COUNT],
                new VmaVulkanRuntime.GpuBuffer[VIS_BUFFER_RING_SLOTS],
                new VmaVulkanRuntime.GpuImage[EngineGraphResource.COUNT],
                new VmaVulkanRuntime.GpuBuffer[EngineGraphResource.COUNT][],
                new VmaVulkanRuntime.GpuBuffer[EngineGraphResource.COUNT][]);
    }

    /**
     * @return per-viewport resolution, tile, and buffer byte-size specification.
     */
    public ViewportSizing sizing() {
        return sizing;
    }

    /**
     * Returns the allocated viewport buffer for {@code res}, or {@code null} if not a viewport
     * buffer.
     */
    public VmaVulkanRuntime.GpuBuffer buffer(EngineGraphResource res) {
        return buffers[res.ordinal()];
    }

    /**
     * Returns the allocated viewport or internal-overlay image for {@code res}, or {@code null} if
     * absent.
     */
    public VmaVulkanRuntime.GpuImage image(EngineGraphResource res) {
        return images[res.ordinal()];
    }

    /**
     * @return default (slot 0) 64-bit visibility buffer.
     */
    public VmaVulkanRuntime.GpuBuffer visBuffer() {
        return buffers[EngineGraphResource.VIS_BUFFER.ordinal()];
    }

    /** Returns the 64-bit visibility buffer for ping-pong ring slot {@code 0} or {@code 1}. */
    public VmaVulkanRuntime.GpuBuffer visBuffer(int slot) {
        return visBufferRing[Math.floorMod(slot, visBufferRing.length)];
    }

    /**
     * Returns the {@code Curr} visibility buffer slot for the World frame at {@code frameIndex}.
     */
    public VmaVulkanRuntime.GpuBuffer worldVisBuffer(long frameIndex) {
        return visBufferRing[(int) (frameIndex & 1L)];
    }

    /**
     * Returns the disjoint {@code Prev} visibility buffer slot for the First-Person Hand sub-frame
     * at {@code frameIndex}, decoupling Hand from World's {@code Curr} slot with zero barrier.
     */
    public VmaVulkanRuntime.GpuBuffer handVisBuffer(long frameIndex) {
        return visBufferRing[(int) ((frameIndex + 1L) & 1L)];
    }

    /**
     * @return 80-byte GPU diagnostic counters buffer.
     */
    public VmaVulkanRuntime.GpuBuffer diagCounters() {
        return buffers[EngineGraphResource.DIAG_COUNTERS.ordinal()];
    }

    /**
     * @return persistent mipmapped {@code R32_SFLOAT} Hi-Z depth pyramid.
     */
    public VmaVulkanRuntime.GpuImage hizPyramid() {
        return images[EngineGraphResource.HIZ_PYRAMID.ordinal()];
    }

    /**
     * @return per-pixel cloud layer image.
     */
    public VmaVulkanRuntime.GpuImage cloudLayer() {
        return images[EngineGraphResource.CLOUD_LAYER.ordinal()];
    }

    /**
     * @return optional internal fallback {@code RGBA8_UNORM} color image.
     */
    public VmaVulkanRuntime.GpuImage overlayColor() {
        return images[EngineGraphResource.OUT_COLOR.ordinal()];
    }

    /**
     * @return optional internal fallback {@code R32_SFLOAT} depth image.
     */
    public VmaVulkanRuntime.GpuImage overlayDepth() {
        return images[EngineGraphResource.OUT_DEPTH.ordinal()];
    }

    /**
     * Returns the {@link EngineGraphResource.StorageClass#FRAME_RING} buffer for {@code res} at
     * {@code slot} for either the World frame ({@code isHand == false}) or First-Person Hand
     * sub-frame ({@code isHand == true}), or {@code null} if {@code res} has no matching ring.
     */
    public VmaVulkanRuntime.GpuBuffer ringBuffer(
            EngineGraphResource res, int slot, boolean isHand) {
        Objects.requireNonNull(res, "res");
        if (res.storageClass() != EngineGraphResource.StorageClass.FRAME_RING) {
            return null;
        }
        int ord = res.ordinal();
        VmaVulkanRuntime.GpuBuffer[] ring = isHand ? handRings[ord] : worldRings[ord];
        if (ring == null || ring.length == 0) {
            return null;
        }
        return ring[Math.floorMod(slot, ring.length)];
    }

    ViewportResourceSet withFrameRingsForTest(
            VmaVulkanRuntime.GpuBuffer[][] newWorldRings,
            VmaVulkanRuntime.GpuBuffer[][] newHandRings) {
        Objects.requireNonNull(newWorldRings, "newWorldRings");
        Objects.requireNonNull(newHandRings, "newHandRings");
        return new ViewportResourceSet(
                sizing,
                buffers,
                visBufferRing,
                images,
                newWorldRings.clone(),
                newHandRings.clone());
    }

    ViewportResourceSet withViewportHandlesForTest(
            VmaVulkanRuntime.GpuBuffer[] newBuffers, VmaVulkanRuntime.GpuImage[] newImages) {
        Objects.requireNonNull(newBuffers, "newBuffers");
        Objects.requireNonNull(newImages, "newImages");
        return new ViewportResourceSet(
                sizing,
                newBuffers.clone(),
                visBufferRing,
                newImages.clone(),
                worldRings,
                handRings);
    }

    /** Returns whether both lazy internal overlay images have been allocated. */
    public boolean hasInternalOverlayImages() {
        return overlayColor() != null && overlayDepth() != null;
    }

    /** Returns a copy with updated internal overlay images. */
    public ViewportResourceSet withOverlayImages(
            VmaVulkanRuntime.GpuImage newOverlayColor, VmaVulkanRuntime.GpuImage newOverlayDepth) {
        VmaVulkanRuntime.GpuImage[] nextImages = images.clone();
        nextImages[EngineGraphResource.OUT_COLOR.ordinal()] = newOverlayColor;
        nextImages[EngineGraphResource.OUT_DEPTH.ordinal()] = newOverlayDepth;
        return new ViewportResourceSet(
                sizing, buffers, visBufferRing, nextImages, worldRings, handRings);
    }

    /**
     * Returns a snapshot list of all currently allocated non-null images (for deferred retirement).
     */
    List<VmaVulkanRuntime.GpuImage> snapshotAllocatedImages() {
        List<VmaVulkanRuntime.GpuImage> out = new ArrayList<>(4);
        for (VmaVulkanRuntime.GpuImage img : images) {
            if (img != null) {
                out.add(img);
            }
        }
        return out;
    }

    /**
     * Reallocates all {@link EngineGraphResource.StorageClass#VIEWPORT_IMAGE} entries while reusing
     * SSBOs.
     */
    ViewportResourceSet withResizedViewportImages(
            VmaVulkanRuntime runtime,
            ViewportSizing newSizing,
            int width,
            int height,
            boolean effectiveMinmax) {
        VmaVulkanRuntime.GpuImage[] nextImages =
                new VmaVulkanRuntime.GpuImage[EngineGraphResource.COUNT];
        allocateViewportImages(runtime, newSizing, width, height, effectiveMinmax, nextImages);
        return new ViewportResourceSet(
                newSizing, buffers, visBufferRing, nextImages, worldRings, handRings);
    }

    static ViewportResourceSet allocate(
            VmaVulkanRuntime runtime,
            ViewportSizing viewSizing,
            ViewportSizing ssboSizing,
            int width,
            int height,
            boolean effectiveMinmax) {
        VmaVulkanRuntime.GpuBuffer[] bufs =
                new VmaVulkanRuntime.GpuBuffer[EngineGraphResource.COUNT];
        VmaVulkanRuntime.GpuBuffer[] visRing =
                new VmaVulkanRuntime.GpuBuffer[VIS_BUFFER_RING_SLOTS];
        VmaVulkanRuntime.GpuImage[] imgs = new VmaVulkanRuntime.GpuImage[EngineGraphResource.COUNT];
        VmaVulkanRuntime.GpuBuffer[][] wRings =
                new VmaVulkanRuntime.GpuBuffer[EngineGraphResource.COUNT][];
        VmaVulkanRuntime.GpuBuffer[][] hRings =
                new VmaVulkanRuntime.GpuBuffer[EngineGraphResource.COUNT][];
        for (EngineGraphResource res : EngineGraphResource.values()) {
            int ord = res.ordinal();
            switch (res.storageClass()) {
                case VIEWPORT_BUFFER -> {
                    VmaVulkanRuntime.GpuBuffer primary =
                            runtime.createDeviceBuffer(
                                    res.computeByteSize(ssboSizing), res.vkBufferUsageFlags());
                    bufs[ord] = primary;
                    if (res == EngineGraphResource.VIS_BUFFER) {
                        visRing[0] = primary;
                        visRing[1] =
                                runtime.createDeviceBuffer(
                                        res.computeByteSize(ssboSizing), res.vkBufferUsageFlags());
                        VulkanDebugUtils.nameBuffer(
                                runtime.device(), visRing[0].buffer(), "vis_buffer[0]");
                        VulkanDebugUtils.nameBuffer(
                                runtime.device(), visRing[1].buffer(), "vis_buffer[1]");
                    } else {
                        VulkanDebugUtils.nameBuffer(
                                runtime.device(), primary.buffer(), res.resourceName());
                    }
                }
                case FRAME_RING -> {
                    long byteSize = res.computeByteSize(ssboSizing);
                    int usage = res.vkBufferUsageFlags();
                    wRings[ord] = runtime.createBarPreferredRing(byteSize, usage);
                    nameRing(runtime, wRings[ord], res.resourceName() + "_world");
                    if (res.hasHandRing()) {
                        hRings[ord] = runtime.createBarPreferredRing(byteSize, usage);
                        nameRing(runtime, hRings[ord], res.resourceName() + "_hand");
                    }
                }
                default -> {}
            }
        }
        allocateViewportImages(runtime, viewSizing, width, height, effectiveMinmax, imgs);
        return new ViewportResourceSet(viewSizing, bufs, visRing, imgs, wRings, hRings);
    }

    private static void allocateViewportImages(
            VmaVulkanRuntime runtime,
            ViewportSizing viewSizing,
            int width,
            int height,
            boolean effectiveMinmax,
            VmaVulkanRuntime.GpuImage[] dstImages) {
        for (EngineGraphResource res : EngineGraphResource.values()) {
            if (res.storageClass() == EngineGraphResource.StorageClass.VIEWPORT_IMAGE) {
                VmaVulkanRuntime.GpuImage img =
                        runtime.createImageWithViews(
                                res.defaultFormat(),
                                width,
                                height,
                                res.computeMipCount(viewSizing),
                                res.supportsMinmax() && effectiveMinmax);
                VulkanDebugUtils.nameImage(runtime.device(), img.image(), res.resourceName());
                dstImages[res.ordinal()] = img;
            }
        }
    }

    /**
     * Creates an internal VMA fallback {@link ComputeOutputTarget} from this viewport resource set.
     */
    public ComputeOutputTarget toComputeOutputTarget(
            boolean imagesInitialized, ComputeOutputTarget.ColorPrecision colorPrecision) {
        return ComputeOutputTarget.internalFallback(
                overlayColor().image(),
                overlayColor().fullView(),
                overlayDepth().image(),
                overlayDepth().fullView(),
                imagesInitialized,
                colorPrecision);
    }

    static void destroy(VmaVulkanRuntime runtime, ViewportResourceSet vr) {
        if (vr == null) {
            return;
        }
        for (VmaVulkanRuntime.GpuImage img : vr.images) {
            runtime.destroyImage(img);
        }
        for (VmaVulkanRuntime.GpuBuffer buf : vr.buffers) {
            runtime.destroyBuffer(buf);
        }
        if (vr.visBufferRing.length > 1
                && vr.visBufferRing[1] != null
                && vr.visBufferRing[1] != vr.buffers[EngineGraphResource.VIS_BUFFER.ordinal()]) {
            runtime.destroyBuffer(vr.visBufferRing[1]);
        }
        for (VmaVulkanRuntime.GpuBuffer[] ring : vr.worldRings) {
            destroyBufferRing(runtime, ring);
        }
        for (VmaVulkanRuntime.GpuBuffer[] ring : vr.handRings) {
            destroyBufferRing(runtime, ring);
        }
    }

    private static void destroyBufferRing(
            VmaVulkanRuntime runtime, VmaVulkanRuntime.GpuBuffer[] ring) {
        if (ring == null) {
            return;
        }
        for (VmaVulkanRuntime.GpuBuffer buf : ring) {
            runtime.destroyBuffer(buf);
        }
    }

    private static void nameRing(
            VmaVulkanRuntime runtime, VmaVulkanRuntime.GpuBuffer[] ring, String prefix) {
        if (ring == null) {
            return;
        }
        for (int i = 0; i < ring.length; i++) {
            if (ring[i] != null) {
                VulkanDebugUtils.nameBuffer(
                        runtime.device(), ring[i].buffer(), prefix + "[" + i + "]");
            }
        }
    }
}
