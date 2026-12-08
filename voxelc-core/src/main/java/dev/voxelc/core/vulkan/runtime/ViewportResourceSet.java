package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.lwjgl.vulkan.VK10;

/**
 * Per-viewport Vulkan buffer and image set indexed generically by {@link EngineGraphResource#ordinal()}.
 *
 * <p>Adding a new {@link EngineGraphResource.StorageClass#VIEWPORT_BUFFER} or
 * {@link EngineGraphResource.StorageClass#VIEWPORT_IMAGE} automatically participates in allocation,
 * partial viewport resize, and teardown with zero changes to this class.
 */
public final class ViewportResourceSet {

    /** Triple-buffered world per-frame rings (section order, frame &amp; shading uniforms). */
    public record FrameRings(
            VmaVulkanRuntime.GpuBuffer[] sectionOrderRing,
            VmaVulkanRuntime.GpuBuffer[] frameUniformsRing,
            VmaVulkanRuntime.GpuBuffer[] shadingUniformsRing
    ) {
        public static final FrameRings EMPTY = new FrameRings(null, null, null);
    }

    /** Triple-buffered Sky/Clouds and isolated First-Person Hand uniform rings. */
    public record SkyAndHandRings(
            VmaVulkanRuntime.GpuBuffer[] skyCloudUniformsRing,
            VmaVulkanRuntime.GpuBuffer[] handFrameUniformsRing,
            VmaVulkanRuntime.GpuBuffer[] handShadingUniformsRing
    ) {
        public static final SkyAndHandRings EMPTY = new SkyAndHandRings(null, null, null);
    }

    /** Dual-slot ping-pong visibility buffer ring ({@code Curr} = World, {@code Prev} = Hand). */
    public static final int VIS_BUFFER_RING_SLOTS = 2;

    private final ViewportSizing sizing;
    private final VmaVulkanRuntime.GpuBuffer[] buffers;
    private final VmaVulkanRuntime.GpuBuffer[] visBufferRing;
    private final VmaVulkanRuntime.GpuImage[] images;
    private final FrameRings frameRings;
    private final SkyAndHandRings skyAndHandRings;

    private ViewportResourceSet(
            ViewportSizing sizing,
            VmaVulkanRuntime.GpuBuffer[] buffers,
            VmaVulkanRuntime.GpuBuffer[] visBufferRing,
            VmaVulkanRuntime.GpuImage[] images,
            FrameRings frameRings,
            SkyAndHandRings skyAndHandRings
    ) {
        this.sizing = Objects.requireNonNull(sizing, "sizing");
        this.buffers = Objects.requireNonNull(buffers, "buffers");
        this.visBufferRing = Objects.requireNonNull(visBufferRing, "visBufferRing");
        this.images = Objects.requireNonNull(images, "images");
        this.frameRings = Objects.requireNonNull(frameRings, "frameRings");
        this.skyAndHandRings = Objects.requireNonNull(skyAndHandRings, "skyAndHandRings");
    }

    /** Creates an empty {@link ViewportResourceSet} for headless unit tests. */
    public static ViewportResourceSet empty(ViewportSizing sizing) {
        return new ViewportResourceSet(
                sizing,
                new VmaVulkanRuntime.GpuBuffer[EngineGraphResource.COUNT],
                new VmaVulkanRuntime.GpuBuffer[VIS_BUFFER_RING_SLOTS],
                new VmaVulkanRuntime.GpuImage[EngineGraphResource.COUNT],
                FrameRings.EMPTY,
                SkyAndHandRings.EMPTY);
    }

    /** @return per-viewport resolution, tile, and buffer byte-size specification. */
    public ViewportSizing sizing() {
        return sizing;
    }

    /** Returns the allocated viewport buffer for {@code res}, or {@code null} if not a viewport buffer. */
    public VmaVulkanRuntime.GpuBuffer buffer(EngineGraphResource res) {
        return buffers[res.ordinal()];
    }

    /** Returns the allocated viewport or internal-overlay image for {@code res}, or {@code null} if absent. */
    public VmaVulkanRuntime.GpuImage image(EngineGraphResource res) {
        return images[res.ordinal()];
    }

    /** @return default (slot 0) 64-bit visibility buffer. */
    public VmaVulkanRuntime.GpuBuffer visBuffer() {
        return buffers[EngineGraphResource.VIS_BUFFER.ordinal()];
    }

    /** Returns the 64-bit visibility buffer for ping-pong ring slot {@code 0} or {@code 1}. */
    public VmaVulkanRuntime.GpuBuffer visBuffer(int slot) {
        return visBufferRing[Math.floorMod(slot, visBufferRing.length)];
    }

    /** Returns the {@code Curr} visibility buffer slot for the World frame at {@code frameIndex}. */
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

    /** @return 80-byte GPU diagnostic counters buffer. */
    public VmaVulkanRuntime.GpuBuffer diagCounters() {
        return buffers[EngineGraphResource.DIAG_COUNTERS.ordinal()];
    }

    /** @return persistent mipmapped {@code R32_SFLOAT} Hi-Z depth pyramid. */
    public VmaVulkanRuntime.GpuImage hizPyramid() {
        return images[EngineGraphResource.HIZ_PYRAMID.ordinal()];
    }

    /** @return per-pixel cloud layer image. */
    public VmaVulkanRuntime.GpuImage cloudLayer() {
        return images[EngineGraphResource.CLOUD_LAYER.ordinal()];
    }

    /** @return optional internal fallback {@code RGBA8_UNORM} color image. */
    public VmaVulkanRuntime.GpuImage overlayColor() {
        return images[EngineGraphResource.OUT_COLOR.ordinal()];
    }

    /** @return optional internal fallback {@code R32_SFLOAT} depth image. */
    public VmaVulkanRuntime.GpuImage overlayDepth() {
        return images[EngineGraphResource.OUT_DEPTH.ordinal()];
    }

    /** @return triple-buffered world per-frame rings. */
    public FrameRings frameRings() {
        return frameRings;
    }

    /** @return triple-buffered sky/cloud and first-person hand uniform rings. */
    public SkyAndHandRings skyAndHandRings() {
        return skyAndHandRings;
    }

    /** Returns the default (slot 0) {@code sectionOrder} buffer. */
    public VmaVulkanRuntime.GpuBuffer sectionOrder() {
        return frameRings.sectionOrderRing()[0];
    }

    /** Returns the {@code sectionOrder} buffer for the given frame ring slot. */
    public VmaVulkanRuntime.GpuBuffer sectionOrder(int slot) {
        var ring = frameRings.sectionOrderRing();
        return ring[Math.floorMod(slot, ring.length)];
    }

    /** Returns the default (slot 0) {@code frameUniforms} buffer. */
    public VmaVulkanRuntime.GpuBuffer frameUniforms() {
        return frameRings.frameUniformsRing()[0];
    }

    /** Returns the {@code frameUniforms} buffer for the given frame ring slot. */
    public VmaVulkanRuntime.GpuBuffer frameUniforms(int slot) {
        var ring = frameRings.frameUniformsRing();
        return ring[Math.floorMod(slot, ring.length)];
    }

    /** Returns the default (slot 0) {@code shadingUniforms} buffer. */
    public VmaVulkanRuntime.GpuBuffer shadingUniforms() {
        return frameRings.shadingUniformsRing()[0];
    }

    /** Returns the {@code shadingUniforms} buffer for the given frame ring slot. */
    public VmaVulkanRuntime.GpuBuffer shadingUniforms(int slot) {
        var ring = frameRings.shadingUniformsRing();
        return ring[Math.floorMod(slot, ring.length)];
    }

    /** Returns the {@code skyCloudUniforms} buffer for the given frame ring slot. */
    public VmaVulkanRuntime.GpuBuffer skyCloudUniforms(int slot) {
        var ring = skyAndHandRings.skyCloudUniformsRing();
        return ring[Math.floorMod(slot, ring.length)];
    }

    /** Returns the {@code handFrameUniforms} buffer for the given frame ring slot. */
    public VmaVulkanRuntime.GpuBuffer handFrameUniforms(int slot) {
        var ring = skyAndHandRings.handFrameUniformsRing();
        return ring[Math.floorMod(slot, ring.length)];
    }

    /** Returns the {@code handShadingUniforms} buffer for the given frame ring slot. */
    public VmaVulkanRuntime.GpuBuffer handShadingUniforms(int slot) {
        var ring = skyAndHandRings.handShadingUniformsRing();
        return ring[Math.floorMod(slot, ring.length)];
    }

    /** Returns whether both lazy internal overlay images have been allocated. */
    public boolean hasInternalOverlayImages() {
        return overlayColor() != null && overlayDepth() != null;
    }

    /** Returns a copy with updated internal overlay images. */
    public ViewportResourceSet withOverlayImages(
            VmaVulkanRuntime.GpuImage newOverlayColor,
            VmaVulkanRuntime.GpuImage newOverlayDepth) {
        VmaVulkanRuntime.GpuImage[] nextImages = images.clone();
        nextImages[EngineGraphResource.OUT_COLOR.ordinal()] = newOverlayColor;
        nextImages[EngineGraphResource.OUT_DEPTH.ordinal()] = newOverlayDepth;
        return new ViewportResourceSet(sizing, buffers, visBufferRing, nextImages, frameRings, skyAndHandRings);
    }

    /** Returns a snapshot list of all currently allocated non-null images (for deferred retirement). */
    List<VmaVulkanRuntime.GpuImage> snapshotAllocatedImages() {
        List<VmaVulkanRuntime.GpuImage> out = new ArrayList<>(4);
        for (VmaVulkanRuntime.GpuImage img : images) {
            if (img != null) {
                out.add(img);
            }
        }
        return out;
    }

    /** Reallocates all {@link EngineGraphResource.StorageClass#VIEWPORT_IMAGE} entries while reusing SSBOs. */
    ViewportResourceSet withResizedViewportImages(
            VmaVulkanRuntime runtime,
            ViewportSizing newSizing,
            int width,
            int height,
            boolean effectiveMinmax) {
        VmaVulkanRuntime.GpuImage[] nextImages = new VmaVulkanRuntime.GpuImage[EngineGraphResource.COUNT];
        allocateViewportImages(runtime, newSizing, width, height, effectiveMinmax, nextImages);
        return new ViewportResourceSet(newSizing, buffers, visBufferRing, nextImages, frameRings, skyAndHandRings);
    }

    static ViewportResourceSet allocate(
            VmaVulkanRuntime runtime,
            ViewportSizing viewSizing,
            ViewportSizing ssboSizing,
            int width,
            int height,
            boolean effectiveMinmax) {
        VmaVulkanRuntime.GpuBuffer[] bufs = new VmaVulkanRuntime.GpuBuffer[EngineGraphResource.COUNT];
        VmaVulkanRuntime.GpuBuffer[] visRing = new VmaVulkanRuntime.GpuBuffer[VIS_BUFFER_RING_SLOTS];
        VmaVulkanRuntime.GpuImage[] imgs = new VmaVulkanRuntime.GpuImage[EngineGraphResource.COUNT];
        for (EngineGraphResource res : EngineGraphResource.values()) {
            if (res.storageClass() == EngineGraphResource.StorageClass.VIEWPORT_BUFFER) {
                VmaVulkanRuntime.GpuBuffer primary = runtime.createDeviceBuffer(
                        res.computeByteSize(ssboSizing), res.vkBufferUsageFlags());
                bufs[res.ordinal()] = primary;
                if (res == EngineGraphResource.VIS_BUFFER) {
                    visRing[0] = primary;
                    visRing[1] = runtime.createDeviceBuffer(
                            res.computeByteSize(ssboSizing), res.vkBufferUsageFlags());
                }
            }
        }
        allocateViewportImages(runtime, viewSizing, width, height, effectiveMinmax, imgs);

        int uniformAndSsbo = EngineGraphResource.U_FRAME.vkBufferUsageFlags();
        int sectionOrderFlags = EngineGraphResource.SECTION_ORDER.vkBufferUsageFlags();
        FrameRings rings = new FrameRings(
                runtime.createBarPreferredRing(ssboSizing.sectionOrderBytes(), sectionOrderFlags),
                runtime.createBarPreferredRing(FrameUniformsLayout.BYTE_SIZE, uniformAndSsbo),
                runtime.createBarPreferredRing(ShadingUniformsLayout.BYTE_SIZE, uniformAndSsbo));
        SkyAndHandRings skyHand = new SkyAndHandRings(
                runtime.createBarPreferredRing(SkyAndCloudUniformsLayout.BYTE_SIZE, uniformAndSsbo),
                runtime.createBarPreferredRing(FrameUniformsLayout.BYTE_SIZE, uniformAndSsbo),
                runtime.createBarPreferredRing(ShadingUniformsLayout.BYTE_SIZE, uniformAndSsbo));
        return new ViewportResourceSet(viewSizing, bufs, visRing, imgs, rings, skyHand);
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
                dstImages[res.ordinal()] = runtime.createImageWithViews(
                        res.defaultFormat(),
                        width,
                        height,
                        res.computeMipCount(viewSizing),
                        res.supportsMinmax() && effectiveMinmax);
            }
        }
    }

    /** Creates an internal VMA fallback {@link ComputeOutputTarget} from this viewport resource set. */
    public ComputeOutputTarget toComputeOutputTarget(
            boolean imagesInitialized,
            ComputeOutputTarget.ColorPrecision colorPrecision) {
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
        if (vr.visBufferRing.length > 1 && vr.visBufferRing[1] != null
                && vr.visBufferRing[1] != vr.buffers[EngineGraphResource.VIS_BUFFER.ordinal()]) {
            runtime.destroyBuffer(vr.visBufferRing[1]);
        }
        FrameRings fr = vr.frameRings;
        destroyBufferRing(runtime, fr.sectionOrderRing());
        destroyBufferRing(runtime, fr.frameUniformsRing());
        destroyBufferRing(runtime, fr.shadingUniformsRing());
        SkyAndHandRings shr = vr.skyAndHandRings;
        destroyBufferRing(runtime, shr.skyCloudUniformsRing());
        destroyBufferRing(runtime, shr.handFrameUniformsRing());
        destroyBufferRing(runtime, shr.handShadingUniformsRing());
    }

    private static void destroyBufferRing(VmaVulkanRuntime runtime, VmaVulkanRuntime.GpuBuffer[] ring) {
        if (ring == null) {
            return;
        }
        for (VmaVulkanRuntime.GpuBuffer buf : ring) {
            runtime.destroyBuffer(buf);
        }
    }
}
