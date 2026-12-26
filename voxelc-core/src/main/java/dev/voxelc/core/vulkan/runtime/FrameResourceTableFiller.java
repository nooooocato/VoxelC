package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import org.lwjgl.vulkan.VK10;

/**
 * Single {@code default}-free Java 25 exhaustive filler populating {@link FrameResourceTable} from
 * {@link ViewportResourceSet}, {@link SlotSource}, and per-frame dispatch inputs at {@link
 * VulkanFrameExecutor} entry.
 *
 * <p>Adding a new {@link EngineGraphResource} constant causes an immediate {@code javac} compile
 * error here until its World/Hand handle resolution or explicit {@code absent(res)} contract is
 * defined.
 */
final class FrameResourceTableFiller {

    /** Zero-allocation host runtime lookup interface implemented by {@link VmaVulkanRuntime}. */
    interface SlotSource {
        long ringBufferHandle(EngineGraphResource res, boolean isHand);

        long poolBufferHandle(ArenaPoolId pool);

        long fallbackStorageBufferHandle();

        default long sectionVisibleBitsBufferHandle() {
            return 0L;
        }

        VmaVulkanRuntime.GpuImage fallbackSampledImage();

        default VmaVulkanRuntime.GpuImage3D clipmapVolume3D() {
            return null;
        }
    }

    private static final EngineGraphResource[] RESOURCES = EngineGraphResource.values();

    private FrameResourceTableFiller() {}

    static void fill(
            FrameResourceTable table,
            SlotSource source,
            ViewportResourceSet vr,
            ComputeOutputTarget target,
            long activeVisBuffer,
            long dynamicQuadsBuffer,
            FrameDispatchRequest.ExternalTextures textures,
            FrameDispatchRequest.VanillaSolidSeedInput vanillaSeed,
            boolean isHand) {
        if (table.slotCount() == EngineGraphResource.COUNT) {
            table.resetMasks();
        } else {
            table.reset();
        }
        for (EngineGraphResource res : RESOURCES) {
            boolean _ =
                    switch (res) {
                        case VIS_BUFFER -> bindBuffer(table, res, activeVisBuffer);
                        case TILE_COUNTS -> bindViewportBuffer(table, vr, res);
                        case TILE_OFFSETS -> bindViewportBuffer(table, vr, res);
                        case TILE_CURSORS -> bindViewportBuffer(table, vr, res);
                        case TILE_TOTAL_COUNTS -> bindViewportBuffer(table, vr, res);
                        case TILE_QUAD_INDICES -> bindViewportBuffer(table, vr, res);
                        case ACTIVE_TILE_WORK_LIST -> bindViewportBuffer(table, vr, res);
                        case TILE_META -> bindViewportBuffer(table, vr, res);
                        case RASTER_QUADS -> bindViewportBuffer(table, vr, res);
                        case QUAD_TILE_RECTS -> bindViewportBuffer(table, vr, res);
                        case SETUP_COUNT_BUF -> bindViewportBuffer(table, vr, res);
                        case INDIRECT_ARGS -> bindViewportBuffer(table, vr, res);
                        case OCCLUDED_LIST -> bindViewportBuffer(table, vr, res);
                        case OCCLUDED_QUADS -> bindViewportBuffer(table, vr, res);
                        case DIAG_COUNTERS -> bindViewportBuffer(table, vr, res);
                        case U_FRAME -> bindRing(table, source, res, isHand);
                        case U_SHADING -> bindRing(table, source, res, isHand);
                        case U_SKY_CLOUD -> bindRing(table, source, res, false);
                        case SECTION_ORDER -> bindRing(table, source, res, false);
                        case DYNAMIC_GENERAL_QUADS ->
                                bindDynamicGeneralQuads(
                                        table, source, res, dynamicQuadsBuffer, activeVisBuffer);
                        case QUADS -> bindArenaPool(table, source, res, activeVisBuffer);
                        case STATIC_GENERAL_QUADS ->
                                bindArenaPool(table, source, res, activeVisBuffer);
                        case SECTION_VISIBLE_BITS ->
                                bindSectionVisibleBits(table, source, res, activeVisBuffer);
                        case SECTION_METAS -> bindArenaPool(table, source, res, activeVisBuffer);
                        case MACRO_MASK_WORDS -> bindArenaPool(table, source, res, activeVisBuffer);
                        case LIGHT_GRID_WORDS -> bindArenaPool(table, source, res, activeVisBuffer);
                        case BIOME_PALETTES -> bindArenaPool(table, source, res, activeVisBuffer);
                        case MATERIALS -> bindArenaPool(table, source, res, activeVisBuffer);
                        case MATERIAL_VARIANTS ->
                                bindArenaPool(table, source, res, activeVisBuffer);
                        case MACRO_MASK_HEADERS ->
                                bindArenaPool(table, source, res, activeVisBuffer);
                        case DYNAMIC_ANIM_FRAMES ->
                                bindArenaPool(table, source, res, activeVisBuffer);
                        case HIZ_PYRAMID -> bindHiZ(table, vr);
                        case CLOUD_LAYER -> bindCloudLayer(table, vr);
                        case OUT_COLOR -> bindOutColor(table, target);
                        case OUT_DEPTH -> bindOutDepth(table, target, vr);
                        case BLOCK_ATLAS ->
                                bindExternalSampled(
                                        table,
                                        source,
                                        res,
                                        textures.blockAtlasView(),
                                        textures.blockAtlasSampler());
                        case LIGHTMAP ->
                                bindExternalSampled(
                                        table,
                                        source,
                                        res,
                                        textures.lightmapView(),
                                        textures.lightmapSampler());
                        case CLIPMAP_VOLUME_3D -> bindClipmapVolume3D(table, source, res, false);
                        case CLIPMAP_VOLUME_3D_MAX -> bindClipmapVolume3D(table, source, res, true);
                        case VANILLA_SOLID_COLOR ->
                                bindVanillaSeed(
                                        table, res, vanillaSeed.colorView(), vanillaSeed.sampler());
                        case VANILLA_SOLID_DEPTH ->
                                bindVanillaSeed(
                                        table, res, vanillaSeed.depthView(), vanillaSeed.sampler());
                    };
        }
        table.validateAllEngineSlotsPopulated();
    }

    private static boolean bindBuffer(
            FrameResourceTable table, EngineGraphResource res, long handle) {
        if (handle != 0L) {
            table.bindBuffer(res, handle);
            return true;
        }
        table.absent(res);
        return false;
    }

    private static boolean bindViewportBuffer(
            FrameResourceTable table, ViewportResourceSet vr, EngineGraphResource res) {
        VmaVulkanRuntime.GpuBuffer buf = vr.buffer(res);
        if (buf != null && buf.buffer() != 0L) {
            table.bindBuffer(res, buf.buffer());
            return true;
        }
        table.absent(res);
        return false;
    }

    private static boolean bindRing(
            FrameResourceTable table, SlotSource source, EngineGraphResource res, boolean isHand) {
        long handle = source.ringBufferHandle(res, isHand);
        if (handle != 0L) {
            table.bindBuffer(res, handle);
            return true;
        }
        table.absent(res);
        return false;
    }

    private static boolean bindDynamicGeneralQuads(
            FrameResourceTable table,
            SlotSource source,
            EngineGraphResource res,
            long dynamicQuadsBuffer,
            long activeVisBuffer) {
        if (dynamicQuadsBuffer != 0L) {
            table.bindBuffer(res, dynamicQuadsBuffer);
            return true;
        }
        long poolHandle = source.poolBufferHandle(ArenaPoolId.STATIC_GENERAL_QUAD);
        long fallbackHandle = poolHandle != 0L ? poolHandle : activeVisBuffer;
        if (fallbackHandle != 0L) {
            table.bindBuffer(res, fallbackHandle, 0L);
            return true;
        }
        table.absent(res);
        return false;
    }

    private static boolean bindSectionVisibleBits(
            FrameResourceTable table,
            SlotSource source,
            EngineGraphResource res,
            long activeVisBuffer) {
        long handle = source.sectionVisibleBitsBufferHandle();
        if (handle != 0L) {
            table.bindBuffer(res, handle);
            return true;
        }
        return bindFallbackStorageOnly(table, source, res, activeVisBuffer);
    }

    private static boolean bindFallbackStorageOnly(
            FrameResourceTable table,
            SlotSource source,
            EngineGraphResource res,
            long activeVisBuffer) {
        long fallback = source.fallbackStorageBufferHandle();
        if (fallback != 0L) {
            table.bindBuffer(res, fallback, 0L);
            return true;
        }
        if (activeVisBuffer != 0L) {
            table.bindBuffer(res, activeVisBuffer, 0L);
            return true;
        }
        table.absent(res);
        return false;
    }

    private static boolean bindArenaPool(
            FrameResourceTable table,
            SlotSource source,
            EngineGraphResource res,
            long activeVisBuffer) {
        long h = source.poolBufferHandle(res.arenaPoolId());
        if (h != 0L) {
            table.bindBuffer(res, h);
            return true;
        }
        long fallback = source.fallbackStorageBufferHandle();
        if (fallback != 0L) {
            table.bindBuffer(res, fallback, 0L);
            return true;
        }
        if (activeVisBuffer != 0L) {
            table.bindBuffer(res, activeVisBuffer, 0L);
            return true;
        }
        table.absent(res);
        return false;
    }

    private static boolean bindHiZ(FrameResourceTable table, ViewportResourceSet vr) {
        VmaVulkanRuntime.GpuImage hiz = vr.hizPyramid();
        if (hiz != null && hiz.image() != 0L && hiz.fullView() != 0L) {
            table.bindHiZPyramid(
                    hiz.image(), hiz.fullView(), hiz.mipViews(), hiz.sampler(), hiz.mipLevels());
            return true;
        }
        table.absent(EngineGraphResource.HIZ_PYRAMID);
        return false;
    }

    private static boolean bindCloudLayer(FrameResourceTable table, ViewportResourceSet vr) {
        VmaVulkanRuntime.GpuImage cloud = vr.cloudLayer();
        if (cloud != null && cloud.image() != 0L && cloud.fullView() != 0L) {
            table.bindImage(
                    EngineGraphResource.CLOUD_LAYER,
                    cloud.image(),
                    cloud.fullView(),
                    cloud.sampler(),
                    VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                    1,
                    VK10.VK_IMAGE_ASPECT_COLOR_BIT);
            return true;
        }
        table.absent(EngineGraphResource.CLOUD_LAYER);
        return false;
    }

    private static boolean bindOutColor(FrameResourceTable table, ComputeOutputTarget target) {
        table.bindImage(
                EngineGraphResource.OUT_COLOR,
                target.colorImage(),
                target.colorView(),
                0L,
                target.initialColorLayout(),
                1,
                VK10.VK_IMAGE_ASPECT_COLOR_BIT);
        return true;
    }

    private static boolean bindOutDepth(
            FrameResourceTable table, ComputeOutputTarget target, ViewportResourceSet vr) {
        VmaVulkanRuntime.GpuImage cloud = vr.cloudLayer();
        long depthSampler = cloud != null ? cloud.sampler() : 0L;
        table.bindImage(
                EngineGraphResource.OUT_DEPTH,
                target.depthImage(),
                target.depthView(),
                depthSampler,
                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                1,
                VK10.VK_IMAGE_ASPECT_COLOR_BIT);
        return true;
    }

    private static boolean bindExternalSampled(
            FrameResourceTable table,
            SlotSource source,
            EngineGraphResource res,
            long view,
            long sampler) {
        if (view != 0L && sampler != 0L) {
            table.bindImage(
                    res,
                    0L,
                    view,
                    sampler,
                    VK10.VK_IMAGE_LAYOUT_GENERAL,
                    1,
                    VK10.VK_IMAGE_ASPECT_COLOR_BIT);
            return true;
        }
        VmaVulkanRuntime.GpuImage fallback = source.fallbackSampledImage();
        table.bindFallbackImage(
                res, fallback.fullView(), fallback.sampler(), VK10.VK_IMAGE_LAYOUT_GENERAL);
        return true;
    }

    private static boolean bindClipmapVolume3D(
            FrameResourceTable table,
            SlotSource source,
            EngineGraphResource res,
            boolean maxSampler) {
        VmaVulkanRuntime.GpuImage3D vol = source.clipmapVolume3D();
        if (vol != null && vol.imageView() != 0L) {
            long sampler = maxSampler ? vol.maxSampler() : vol.linearSampler();
            table.bindFallbackImage(res, vol.imageView(), sampler, VK10.VK_IMAGE_LAYOUT_GENERAL);
            return true;
        }
        VmaVulkanRuntime.GpuImage fallback = source.fallbackSampledImage();
        table.bindFallbackImage(
                res, fallback.fullView(), fallback.sampler(), VK10.VK_IMAGE_LAYOUT_GENERAL);
        return true;
    }

    private static boolean bindVanillaSeed(
            FrameResourceTable table, EngineGraphResource res, long view, long sampler) {
        if (view != 0L && sampler != 0L) {
            table.bindImage(
                    res,
                    0L,
                    view,
                    sampler,
                    VK10.VK_IMAGE_LAYOUT_GENERAL,
                    1,
                    VK10.VK_IMAGE_ASPECT_COLOR_BIT);
            return true;
        }
        table.absent(res);
        return false;
    }
}
