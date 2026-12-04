package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import org.lwjgl.vulkan.VK10;

/**
 * Complete per-viewport Vulkan buffer and image set.
 */
public record ViewportResourceSet(
        ViewportSizing sizing,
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
        VmaVulkanRuntime.GpuBuffer[] sectionOrderRing,
        VmaVulkanRuntime.GpuBuffer indirectDispatchArgs,
        VmaVulkanRuntime.GpuBuffer[] frameUniformsRing,
        VmaVulkanRuntime.GpuBuffer[] shadingUniformsRing,
        VmaVulkanRuntime.GpuBuffer[] skyCloudUniformsRing,
        VmaVulkanRuntime.GpuBuffer[] handFrameUniformsRing,
        VmaVulkanRuntime.GpuBuffer[] handShadingUniformsRing,
        VmaVulkanRuntime.GpuBuffer diagCounters,
        VmaVulkanRuntime.GpuImage hizPyramid,
        VmaVulkanRuntime.GpuImage overlayColor,
        VmaVulkanRuntime.GpuImage overlayDepth
) {
    /** Backward-compatible 21-component constructor used by lazy-target unit tests. */
    public ViewportResourceSet(
            ViewportSizing sizing,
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
            VmaVulkanRuntime.GpuBuffer[] sectionOrderRing,
            VmaVulkanRuntime.GpuBuffer indirectDispatchArgs,
            VmaVulkanRuntime.GpuBuffer[] frameUniformsRing,
            VmaVulkanRuntime.GpuBuffer[] shadingUniformsRing,
            VmaVulkanRuntime.GpuBuffer diagCounters,
            VmaVulkanRuntime.GpuImage hizPyramid,
            VmaVulkanRuntime.GpuImage overlayColor,
            VmaVulkanRuntime.GpuImage overlayDepth
    ) {
        this(sizing, visBuffer, tileCounts, tileOffsets, tileCursors, tileTotalCounts,
                tileQuadIndices, activeTileWorkList, rasterQuads, quadTileRects, setupCountBuf,
                occludedSectionList, occludedQuads, sectionOrderRing, indirectDispatchArgs,
                frameUniformsRing, shadingUniformsRing, null, null, null,
                diagCounters, hizPyramid, overlayColor, overlayDepth);
    }
    /** Returns the default (slot 0) {@code sectionOrder} buffer. */
    public VmaVulkanRuntime.GpuBuffer sectionOrder() {
        return sectionOrderRing[0];
    }

    /** Returns the {@code sectionOrder} buffer for the given frame ring slot. */
    public VmaVulkanRuntime.GpuBuffer sectionOrder(int slot) {
        return sectionOrderRing[Math.floorMod(slot, sectionOrderRing.length)];
    }

    /** Returns the default (slot 0) {@code frameUniforms} buffer. */
    public VmaVulkanRuntime.GpuBuffer frameUniforms() {
        return frameUniformsRing[0];
    }

    /** Returns the {@code frameUniforms} buffer for the given frame ring slot. */
    public VmaVulkanRuntime.GpuBuffer frameUniforms(int slot) {
        return frameUniformsRing[Math.floorMod(slot, frameUniformsRing.length)];
    }

    /** Returns the default (slot 0) {@code shadingUniforms} buffer. */
    public VmaVulkanRuntime.GpuBuffer shadingUniforms() {
        return shadingUniformsRing[0];
    }

    /** Returns the {@code shadingUniforms} buffer for the given frame ring slot. */
    public VmaVulkanRuntime.GpuBuffer shadingUniforms(int slot) {
        return shadingUniformsRing[Math.floorMod(slot, shadingUniformsRing.length)];
    }

    /** Returns the {@code skyCloudUniforms} buffer for the given frame ring slot. */
    public VmaVulkanRuntime.GpuBuffer skyCloudUniforms(int slot) {
        return skyCloudUniformsRing[Math.floorMod(slot, skyCloudUniformsRing.length)];
    }

    /** Returns the {@code handFrameUniforms} buffer for the given frame ring slot. */
    public VmaVulkanRuntime.GpuBuffer handFrameUniforms(int slot) {
        return handFrameUniformsRing[Math.floorMod(slot, handFrameUniformsRing.length)];
    }

    /** Returns the {@code handShadingUniforms} buffer for the given frame ring slot. */
    public VmaVulkanRuntime.GpuBuffer handShadingUniforms(int slot) {
        return handShadingUniformsRing[Math.floorMod(slot, handShadingUniformsRing.length)];
    }

    /** Returns whether both lazy internal overlay images have been allocated. */
    public boolean hasInternalOverlayImages() {
        return overlayColor != null && overlayDepth != null;
    }

    /** Returns a copy with updated internal overlay images. */
    public ViewportResourceSet withOverlayImages(
            VmaVulkanRuntime.GpuImage newOverlayColor,
            VmaVulkanRuntime.GpuImage newOverlayDepth) {
        return new ViewportResourceSet(
                sizing, visBuffer, tileCounts, tileOffsets, tileCursors, tileTotalCounts,
                tileQuadIndices, activeTileWorkList, rasterQuads, quadTileRects, setupCountBuf,
                occludedSectionList, occludedQuads, sectionOrderRing, indirectDispatchArgs,
                frameUniformsRing, shadingUniformsRing, skyCloudUniformsRing,
                handFrameUniformsRing, handShadingUniformsRing, diagCounters, hizPyramid,
                newOverlayColor, newOverlayDepth);
    }

    ViewportResourceSet withResizedView(ViewportSizing newSizing, VmaVulkanRuntime.GpuImage newHizPyramid) {
        return new ViewportResourceSet(
                newSizing, visBuffer, tileCounts, tileOffsets, tileCursors, tileTotalCounts,
                tileQuadIndices, activeTileWorkList, rasterQuads, quadTileRects, setupCountBuf,
                occludedSectionList, occludedQuads, sectionOrderRing, indirectDispatchArgs,
                frameUniformsRing, shadingUniformsRing, skyCloudUniformsRing,
                handFrameUniformsRing, handShadingUniformsRing, diagCounters, newHizPyramid,
                null, null);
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
                runtime.createBarPreferredRing(ssboSizing.sectionOrderBytes(), storageSsboFlags),
                runtime.createDeviceBuffer(ssboSizing.indirectDispatchArgsBytes(), indirectAndSsbo),
                runtime.createBarPreferredRing(ssboSizing.frameUniformsBytes(), uniformAndSsbo),
                runtime.createBarPreferredRing(ssboSizing.shadingUniformsBytes(), uniformAndSsbo),
                runtime.createBarPreferredRing(SkyAndCloudUniformsLayout.BYTE_SIZE, uniformAndSsbo),
                runtime.createBarPreferredRing(FrameUniformsLayout.BYTE_SIZE, uniformAndSsbo),
                runtime.createBarPreferredRing(ShadingUniformsLayout.BYTE_SIZE, uniformAndSsbo),
                runtime.createDeviceBuffer(ssboSizing.diagCountersBytes(), diagFlags),
                runtime.createImageWithViews(
                        VK10.VK_FORMAT_R32_SFLOAT, width, height, viewSizing.hiZMipCount(), effectiveMinmax),
                null,
                null);
    }

    static void destroy(VmaVulkanRuntime runtime, ViewportResourceSet vr) {
        if (vr == null) {
            return;
        }
        runtime.destroyImage(vr.hizPyramid());
        runtime.destroyImage(vr.overlayColor());
        runtime.destroyImage(vr.overlayDepth());
        runtime.destroyBuffer(vr.visBuffer());
        runtime.destroyBuffer(vr.tileCounts());
        runtime.destroyBuffer(vr.tileOffsets());
        runtime.destroyBuffer(vr.tileCursors());
        runtime.destroyBuffer(vr.tileTotalCounts());
        runtime.destroyBuffer(vr.tileQuadIndices());
        runtime.destroyBuffer(vr.activeTileWorkList());
        runtime.destroyBuffer(vr.rasterQuads());
        runtime.destroyBuffer(vr.quadTileRects());
        runtime.destroyBuffer(vr.setupCountBuf());
        runtime.destroyBuffer(vr.occludedSectionList());
        runtime.destroyBuffer(vr.occludedQuads());
        destroyBufferRing(runtime, vr.sectionOrderRing());
        runtime.destroyBuffer(vr.indirectDispatchArgs());
        destroyBufferRing(runtime, vr.frameUniformsRing());
        destroyBufferRing(runtime, vr.shadingUniformsRing());
        destroyBufferRing(runtime, vr.skyCloudUniformsRing());
        destroyBufferRing(runtime, vr.handFrameUniformsRing());
        destroyBufferRing(runtime, vr.handShadingUniformsRing());
        runtime.destroyBuffer(vr.diagCounters());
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
