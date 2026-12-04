package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import java.util.Objects;
import org.lwjgl.vulkan.VK10;

/**
 * Complete per-viewport Vulkan buffer and image set organized into cohesive sub-records.
 *
 * <p>Note: {@code occludedQuads} remains a transitional top-level record component until Track E
 * updates {@code PerQuadHiZCullingContractTest} beyond record-component reflection.
 */
public record ViewportResourceSet(
        ViewportSizing sizing,
        WorldComputeBuffers worldBuffers,
        FrameRings frameRings,
        SkyAndHandRings skyAndHandRings,
        ViewportImages images,
        @Deprecated(forRemoval = true) VmaVulkanRuntime.GpuBuffer occludedQuads
) {

    /** Intermediate world compute SSBOs and indirect dispatch buffers. */
    public record WorldComputeBuffers(
            VmaVulkanRuntime.GpuBuffer visBuffer,
            VmaVulkanRuntime.GpuBuffer tileCounts,
            VmaVulkanRuntime.GpuBuffer tileOffsets,
            VmaVulkanRuntime.GpuBuffer tileCursors,
            VmaVulkanRuntime.GpuBuffer tileTotalCounts,
            VmaVulkanRuntime.GpuBuffer tileQuadIndices,
            VmaVulkanRuntime.GpuBuffer activeTileWorkList,
            VmaVulkanRuntime.GpuBuffer rasterQuads,
            VmaVulkanRuntime.GpuBuffer quadTileRects,
            VmaVulkanRuntime.GpuBuffer setupCountBuf,
            VmaVulkanRuntime.GpuBuffer occludedSectionList,
            VmaVulkanRuntime.GpuBuffer occludedQuads,
            VmaVulkanRuntime.GpuBuffer indirectDispatchArgs,
            VmaVulkanRuntime.GpuBuffer diagCounters
    ) {
        public static final WorldComputeBuffers EMPTY = new WorldComputeBuffers(
                null, null, null, null, null, null, null,
                null, null, null, null, null, null, null);
    }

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

    /** Per-viewport images (persistent Hi-Z pyramid and optional internal fallback overlay targets). */
    public record ViewportImages(
            VmaVulkanRuntime.GpuImage hizPyramid,
            VmaVulkanRuntime.GpuImage overlayColor,
            VmaVulkanRuntime.GpuImage overlayDepth
    ) {
        public boolean hasInternalOverlayImages() {
            return overlayColor != null && overlayDepth != null;
        }
    }

    /** Primary 5-component constructor grouping all 24 viewport resources into nested sub-records. */
    public ViewportResourceSet(
            ViewportSizing sizing,
            WorldComputeBuffers worldBuffers,
            FrameRings frameRings,
            SkyAndHandRings skyAndHandRings,
            ViewportImages images
    ) {
        this(sizing, worldBuffers, frameRings, skyAndHandRings, images,
                Objects.requireNonNull(worldBuffers, "worldBuffers").occludedQuads());
    }

    public ViewportResourceSet {
        Objects.requireNonNull(sizing, "sizing");
        Objects.requireNonNull(worldBuffers, "worldBuffers");
        Objects.requireNonNull(frameRings, "frameRings");
        Objects.requireNonNull(skyAndHandRings, "skyAndHandRings");
        Objects.requireNonNull(images, "images");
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
        return images.hasInternalOverlayImages();
    }

    /** Returns a copy with updated internal overlay images. */
    public ViewportResourceSet withOverlayImages(
            VmaVulkanRuntime.GpuImage newOverlayColor,
            VmaVulkanRuntime.GpuImage newOverlayDepth) {
        return new ViewportResourceSet(
                sizing, worldBuffers, frameRings, skyAndHandRings,
                new ViewportImages(images.hizPyramid(), newOverlayColor, newOverlayDepth));
    }

    ViewportResourceSet withResizedView(ViewportSizing newSizing, VmaVulkanRuntime.GpuImage newHizPyramid) {
        return new ViewportResourceSet(
                newSizing, worldBuffers, frameRings, skyAndHandRings,
                new ViewportImages(newHizPyramid, null, null));
    }

    // ---- Transitional @Deprecated(forRemoval = true) delegating getters for voxelc-adapter until Track E ----

    @Deprecated(forRemoval = true)
    public VmaVulkanRuntime.GpuBuffer visBuffer() {
        return worldBuffers.visBuffer();
    }

    @Deprecated(forRemoval = true)
    public VmaVulkanRuntime.GpuBuffer tileCounts() {
        return worldBuffers.tileCounts();
    }

    @Deprecated(forRemoval = true)
    public VmaVulkanRuntime.GpuBuffer tileOffsets() {
        return worldBuffers.tileOffsets();
    }

    @Deprecated(forRemoval = true)
    public VmaVulkanRuntime.GpuBuffer tileCursors() {
        return worldBuffers.tileCursors();
    }

    @Deprecated(forRemoval = true)
    public VmaVulkanRuntime.GpuBuffer tileTotalCounts() {
        return worldBuffers.tileTotalCounts();
    }

    @Deprecated(forRemoval = true)
    public VmaVulkanRuntime.GpuBuffer tileQuadIndices() {
        return worldBuffers.tileQuadIndices();
    }

    @Deprecated(forRemoval = true)
    public VmaVulkanRuntime.GpuBuffer activeTileWorkList() {
        return worldBuffers.activeTileWorkList();
    }

    @Deprecated(forRemoval = true)
    public VmaVulkanRuntime.GpuBuffer rasterQuads() {
        return worldBuffers.rasterQuads();
    }

    @Deprecated(forRemoval = true)
    public VmaVulkanRuntime.GpuBuffer quadTileRects() {
        return worldBuffers.quadTileRects();
    }

    @Deprecated(forRemoval = true)
    public VmaVulkanRuntime.GpuBuffer setupCountBuf() {
        return worldBuffers.setupCountBuf();
    }

    @Deprecated(forRemoval = true)
    public VmaVulkanRuntime.GpuBuffer occludedSectionList() {
        return worldBuffers.occludedSectionList();
    }

    @Deprecated(forRemoval = true)
    public VmaVulkanRuntime.GpuBuffer indirectDispatchArgs() {
        return worldBuffers.indirectDispatchArgs();
    }

    @Deprecated(forRemoval = true)
    public VmaVulkanRuntime.GpuBuffer diagCounters() {
        return worldBuffers.diagCounters();
    }

    @Deprecated(forRemoval = true)
    public VmaVulkanRuntime.GpuImage hizPyramid() {
        return images.hizPyramid();
    }

    @Deprecated(forRemoval = true)
    public VmaVulkanRuntime.GpuImage overlayColor() {
        return images.overlayColor();
    }

    @Deprecated(forRemoval = true)
    public VmaVulkanRuntime.GpuImage overlayDepth() {
        return images.overlayDepth();
    }

    static ViewportResourceSet allocate(
            VmaVulkanRuntime runtime,
            ViewportSizing viewSizing,
            ViewportSizing ssboSizing,
            int width,
            int height,
            boolean effectiveMinmax,
            int storageSsboFlags) {
        int uniformAndSsbo = storageSsboFlags | VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT;
        int indirectAndSsbo = storageSsboFlags | VK10.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT;
        int diagFlags = storageSsboFlags | VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT;

        return new ViewportResourceSet(
                viewSizing,
                new WorldComputeBuffers(
                        runtime.createDeviceBuffer(ssboSizing.visBufferBytes(), storageSsboFlags),
                        runtime.createDeviceBuffer(ssboSizing.tileCountsBytes(), storageSsboFlags),
                        runtime.createDeviceBuffer(ssboSizing.tileOffsetsBytes(), storageSsboFlags),
                        runtime.createDeviceBuffer(ssboSizing.tileCursorsBytes(), storageSsboFlags),
                        runtime.createDeviceBuffer(ssboSizing.tileTotalCountsBytes(), storageSsboFlags),
                        runtime.createDeviceBuffer(ssboSizing.tileQuadIndicesBytes(), storageSsboFlags),
                        runtime.createDeviceBuffer(ssboSizing.activeTileWorkListBytes(), storageSsboFlags),
                        runtime.createDeviceBuffer(ssboSizing.rasterQuadsBytes(), storageSsboFlags),
                        runtime.createDeviceBuffer(ssboSizing.quadTileRectsBytes(), storageSsboFlags),
                        runtime.createDeviceBuffer(ssboSizing.setupCountBufBytes(), storageSsboFlags),
                        runtime.createDeviceBuffer(ssboSizing.occludedSectionListBytes(), storageSsboFlags),
                        runtime.createDeviceBuffer(ssboSizing.occludedQuadsBytes(), storageSsboFlags),
                        runtime.createDeviceBuffer(ssboSizing.indirectDispatchArgsBytes(), indirectAndSsbo),
                        runtime.createDeviceBuffer(ssboSizing.diagCountersBytes(), diagFlags)),
                new FrameRings(
                        runtime.createBarPreferredRing(ssboSizing.sectionOrderBytes(), storageSsboFlags),
                        runtime.createBarPreferredRing(ssboSizing.frameUniformsBytes(), uniformAndSsbo),
                        runtime.createBarPreferredRing(ssboSizing.shadingUniformsBytes(), uniformAndSsbo)),
                new SkyAndHandRings(
                        runtime.createBarPreferredRing(SkyAndCloudUniformsLayout.BYTE_SIZE, uniformAndSsbo),
                        runtime.createBarPreferredRing(FrameUniformsLayout.BYTE_SIZE, uniformAndSsbo),
                        runtime.createBarPreferredRing(ShadingUniformsLayout.BYTE_SIZE, uniformAndSsbo)),
                new ViewportImages(
                        runtime.createImageWithViews(
                                VK10.VK_FORMAT_R32_SFLOAT, width, height, viewSizing.hiZMipCount(), effectiveMinmax),
                        null,
                        null));
    }

    static void destroy(VmaVulkanRuntime runtime, ViewportResourceSet vr) {
        if (vr == null) {
            return;
        }
        ViewportImages imgs = vr.images();
        runtime.destroyImage(imgs.hizPyramid());
        runtime.destroyImage(imgs.overlayColor());
        runtime.destroyImage(imgs.overlayDepth());
        WorldComputeBuffers wb = vr.worldBuffers();
        runtime.destroyBuffer(wb.visBuffer());
        runtime.destroyBuffer(wb.tileCounts());
        runtime.destroyBuffer(wb.tileOffsets());
        runtime.destroyBuffer(wb.tileCursors());
        runtime.destroyBuffer(wb.tileTotalCounts());
        runtime.destroyBuffer(wb.tileQuadIndices());
        runtime.destroyBuffer(wb.activeTileWorkList());
        runtime.destroyBuffer(wb.rasterQuads());
        runtime.destroyBuffer(wb.quadTileRects());
        runtime.destroyBuffer(wb.setupCountBuf());
        runtime.destroyBuffer(wb.occludedSectionList());
        runtime.destroyBuffer(wb.occludedQuads());
        runtime.destroyBuffer(wb.indirectDispatchArgs());
        runtime.destroyBuffer(wb.diagCounters());
        FrameRings fr = vr.frameRings();
        destroyBufferRing(runtime, fr.sectionOrderRing());
        destroyBufferRing(runtime, fr.frameUniformsRing());
        destroyBufferRing(runtime, fr.shadingUniformsRing());
        SkyAndHandRings shr = vr.skyAndHandRings();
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
