package dev.voxelc.core.vulkan.compute;

import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceAccessMode;
import java.util.Map;

/**
 * Declarative table of all VoxelC compute passes and their authoritative Set 1 push {@link
 * DescriptorPlan} contracts (read-only global resources live in fixed Set 0 via {@link
 * EngineGraphResource#bySet0Binding(int)}; selective bindless arrays live in Set 2).
 */
public enum ComputePassId {
    CLEAR(
            "passes/clear.slang",
            "clearMain",
            false,
            DescriptorPlan.builder()
                    .ssbo(EngineGraphResource.VIS_BUFFER, ResourceAccessMode.WRITE_STORAGE)
                    .ssbo(EngineGraphResource.TILE_COUNTS, ResourceAccessMode.WRITE_STORAGE)
                    .ssbo(EngineGraphResource.DIAG_COUNTERS, ResourceAccessMode.WRITE_STORAGE)
                    .ssbo(EngineGraphResource.SETUP_COUNT_BUF, ResourceAccessMode.WRITE_STORAGE)
                    .ssbo(EngineGraphResource.INDIRECT_ARGS, ResourceAccessMode.WRITE_STORAGE)
                    .ssbo(EngineGraphResource.TILE_TOTAL_COUNTS, ResourceAccessMode.WRITE_STORAGE)
                    .ssbo(EngineGraphResource.OCCLUDED_QUADS, ResourceAccessMode.WRITE_STORAGE)
                    .pushConstants(0)
                    .bindless(false)
                    .build()),

    QUAD_SETUP(
            "passes/quad_setup.slang",
            "quadSetupMain",
            false,
            DescriptorPlan.builder()
                    .ssbo(
                            EngineGraphResource.RASTER_QUADS,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .ssbo(
                            EngineGraphResource.QUAD_TILE_RECTS,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .ssbo(
                            EngineGraphResource.SETUP_COUNT_BUF,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .ssbo(
                            EngineGraphResource.TILE_COUNTS,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .ssbo(
                            EngineGraphResource.OCCLUDED_LIST,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .ssbo(
                            EngineGraphResource.DIAG_COUNTERS,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .ssbo(
                            EngineGraphResource.VIS_BUFFER,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .ssbo(
                            EngineGraphResource.TILE_TOTAL_COUNTS,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .ssbo(
                            EngineGraphResource.OCCLUDED_QUADS,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .sampler(EngineGraphResource.HIZ_PYRAMID)
                    .pushConstants(0)
                    .bindless(false)
                    .build()),

    QUAD_SETUP_GENERAL(
            "passes/quad_setup_general.slang",
            "quadSetupGeneralMain",
            false,
            DescriptorPlan.builder()
                    .ssbo(
                            EngineGraphResource.RASTER_QUADS,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .ssbo(
                            EngineGraphResource.QUAD_TILE_RECTS,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .ssbo(
                            EngineGraphResource.SETUP_COUNT_BUF,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .ssbo(
                            EngineGraphResource.DIAG_COUNTERS,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .ssbo(
                            EngineGraphResource.VIS_BUFFER,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .ssbo(
                            EngineGraphResource.TILE_TOTAL_COUNTS,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .ssbo(
                            EngineGraphResource.TILE_COUNTS,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .ssbo(
                            EngineGraphResource.OCCLUDED_LIST,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .ssbo(
                            EngineGraphResource.OCCLUDED_QUADS,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .sampler(EngineGraphResource.HIZ_PYRAMID)
                    .pushConstants(0)
                    .bindless(false)
                    .build()),

    RASTER_MICRO_CUTOUT(
            "passes/quad_setup_general.slang",
            "rasterMicroCutoutMain",
            false,
            DescriptorPlan.builder()
                    .ssbo(EngineGraphResource.RASTER_QUADS)
                    .ssbo(EngineGraphResource.QUAD_TILE_RECTS)
                    .ssbo(EngineGraphResource.SETUP_COUNT_BUF)
                    .ssbo(
                            EngineGraphResource.DIAG_COUNTERS,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .ssbo(
                            EngineGraphResource.VIS_BUFFER,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .ssbo(
                            EngineGraphResource.TILE_TOTAL_COUNTS,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .pushConstants(0)
                    .bindless(true)
                    .build()),

    QUAD_SETUP_DYNAMIC(
            "passes/quad_setup_dynamic.slang",
            "quadSetupDynamicMain",
            false,
            DescriptorPlan.builder()
                    .ssbo(
                            EngineGraphResource.RASTER_QUADS,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .ssbo(
                            EngineGraphResource.QUAD_TILE_RECTS,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .ssbo(
                            EngineGraphResource.SETUP_COUNT_BUF,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .ssbo(
                            EngineGraphResource.TILE_COUNTS,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .ssbo(
                            EngineGraphResource.DIAG_COUNTERS,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .ssbo(
                            EngineGraphResource.VIS_BUFFER,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .ssbo(
                            EngineGraphResource.TILE_TOTAL_COUNTS,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .pushConstants(8)
                    .bindless(true)
                    .build()),

    TILE_PREFIX_SUM(
            "passes/tile_prefix_sum.slang",
            "tilePrefixSumMain",
            false,
            DescriptorPlan.builder()
                    .ssbo(EngineGraphResource.TILE_COUNTS)
                    .ssbo(EngineGraphResource.TILE_OFFSETS, ResourceAccessMode.WRITE_STORAGE)
                    .ssbo(EngineGraphResource.TILE_CURSORS, ResourceAccessMode.WRITE_STORAGE)
                    .ssbo(
                            EngineGraphResource.ACTIVE_TILE_WORK_LIST,
                            ResourceAccessMode.WRITE_STORAGE)
                    .ssbo(EngineGraphResource.INDIRECT_ARGS, ResourceAccessMode.WRITE_STORAGE)
                    .ssbo(EngineGraphResource.DIAG_COUNTERS, ResourceAccessMode.WRITE_STORAGE)
                    .ssbo(EngineGraphResource.SETUP_COUNT_BUF)
                    .ssbo(EngineGraphResource.OCCLUDED_LIST)
                    .ssbo(
                            EngineGraphResource.TILE_TOTAL_COUNTS,
                            ResourceAccessMode.READ_WRITE_STORAGE)
                    .ssbo(EngineGraphResource.OCCLUDED_QUADS)
                    .pushConstants(0)
                    .bindless(false)
                    .build()),

    TILE_SCATTER(
            "passes/tile_scatter.slang",
            "tileScatterMain",
            false,
            DescriptorPlan.builder()
                    .ssbo(EngineGraphResource.QUAD_TILE_RECTS)
                    .ssbo(EngineGraphResource.SETUP_COUNT_BUF)
                    .ssbo(EngineGraphResource.TILE_CURSORS, ResourceAccessMode.READ_WRITE_STORAGE)
                    .ssbo(EngineGraphResource.TILE_QUAD_INDICES, ResourceAccessMode.WRITE_STORAGE)
                    .pushConstants(0)
                    .bindless(false)
                    .build()),

    RASTER_LARRABEE(
            "passes/raster_larrabee.slang",
            "rasterLarrabeeMain",
            true,
            DescriptorPlan.builder()
                    .ssbo(EngineGraphResource.RASTER_QUADS)
                    .ssbo(EngineGraphResource.TILE_OFFSETS)
                    .ssbo(EngineGraphResource.TILE_COUNTS)
                    .ssbo(EngineGraphResource.TILE_QUAD_INDICES)
                    .ssbo(EngineGraphResource.ACTIVE_TILE_WORK_LIST)
                    .ssbo(EngineGraphResource.VIS_BUFFER, ResourceAccessMode.DISJOINT_STORAGE_WRITE)
                    .ssbo(
                            EngineGraphResource.DIAG_COUNTERS,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .pushConstants(0)
                    .bindless(false)
                    .build()),

    RASTER_LARRABEE_CUTOUT(
            "passes/raster_larrabee.slang",
            "rasterLarrabeeCutoutMain",
            true,
            DescriptorPlan.builder()
                    .ssbo(EngineGraphResource.RASTER_QUADS)
                    .ssbo(EngineGraphResource.TILE_OFFSETS)
                    .ssbo(EngineGraphResource.TILE_COUNTS)
                    .ssbo(EngineGraphResource.TILE_QUAD_INDICES)
                    .ssbo(EngineGraphResource.ACTIVE_TILE_WORK_LIST)
                    .ssbo(EngineGraphResource.VIS_BUFFER, ResourceAccessMode.DISJOINT_STORAGE_WRITE)
                    .ssbo(
                            EngineGraphResource.DIAG_COUNTERS,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .pushConstants(0)
                    .bindless(true)
                    .build()),

    HIZ_BUILD_PASS_A(
            "passes/hiz_build_pass_a.slang",
            "hiZBuildPassAMain",
            true,
            DescriptorPlan.builder()
                    .ssbo(EngineGraphResource.VIS_BUFFER)
                    .hiZMipStorageImage(
                            DescriptorPlan.SubresourceSlot.HIZ_DST_MIP_0,
                            ResourceAccessMode.WRITE_STORAGE)
                    .hiZMipStorageImage(
                            DescriptorPlan.SubresourceSlot.HIZ_DST_MIP_1,
                            ResourceAccessMode.WRITE_STORAGE)
                    .hiZMipStorageImage(
                            DescriptorPlan.SubresourceSlot.HIZ_DST_MIP_2,
                            ResourceAccessMode.WRITE_STORAGE)
                    .hiZMipStorageImage(
                            DescriptorPlan.SubresourceSlot.HIZ_DST_MIP_3,
                            ResourceAccessMode.WRITE_STORAGE)
                    .hiZMipStorageImage(
                            DescriptorPlan.SubresourceSlot.HIZ_DST_MIP_4,
                            ResourceAccessMode.WRITE_STORAGE)
                    .pushConstants(24)
                    .bindless(false)
                    .build()),

    HIZ_BUILD_PASS_B(
            "passes/hiz_build_pass_b.slang",
            "hiZBuildPassBMain",
            false,
            DescriptorPlan.builder()
                    .hiZMipSampler(
                            DescriptorPlan.SubresourceSlot.HIZ_SRC_MIP,
                            ResourceAccessMode.READ_SAMPLED_GENERAL)
                    .hiZMipStorageImage(
                            DescriptorPlan.SubresourceSlot.HIZ_DST_MIP_0,
                            ResourceAccessMode.WRITE_STORAGE)
                    .hiZMipStorageImage(
                            DescriptorPlan.SubresourceSlot.HIZ_DST_MIP_1,
                            ResourceAccessMode.WRITE_STORAGE)
                    .hiZMipStorageImage(
                            DescriptorPlan.SubresourceSlot.HIZ_DST_MIP_2,
                            ResourceAccessMode.WRITE_STORAGE)
                    .hiZMipStorageImage(
                            DescriptorPlan.SubresourceSlot.HIZ_DST_MIP_3,
                            ResourceAccessMode.WRITE_STORAGE)
                    .hiZMipStorageImage(
                            DescriptorPlan.SubresourceSlot.HIZ_DST_MIP_4,
                            ResourceAccessMode.WRITE_STORAGE)
                    .hiZMipStorageImage(
                            DescriptorPlan.SubresourceSlot.HIZ_DST_MIP_5,
                            ResourceAccessMode.WRITE_STORAGE)
                    .hiZMipStorageImage(
                            DescriptorPlan.SubresourceSlot.HIZ_DST_MIP_6,
                            ResourceAccessMode.WRITE_STORAGE)
                    .pushConstants(24)
                    .bindless(false)
                    .build()),

    SEED_VANILLA_SOLID(
            "passes/seed_vanilla_solid.slang",
            "seedVanillaSolidMain",
            false,
            DescriptorPlan.builder()
                    .sampler(
                            EngineGraphResource.VANILLA_SOLID_COLOR,
                            ResourceAccessMode.READ_SAMPLED_GENERAL)
                    .sampler(
                            EngineGraphResource.VANILLA_SOLID_DEPTH,
                            ResourceAccessMode.READ_SAMPLED_GENERAL)
                    .storageImage(EngineGraphResource.OUT_COLOR, ResourceAccessMode.WRITE_STORAGE)
                    .storageImage(EngineGraphResource.OUT_DEPTH, ResourceAccessMode.WRITE_STORAGE)
                    .pushConstants(0)
                    .bindless(false)
                    .build()),

    TILE_CLASSIFY(
            "passes/tile_classify.slang",
            "tileClassifyMain",
            false,
            DescriptorPlan.builder()
                    .ssbo(EngineGraphResource.VIS_BUFFER)
                    .ssbo(EngineGraphResource.TILE_TOTAL_COUNTS)
                    .ssbo(EngineGraphResource.TILE_META, ResourceAccessMode.WRITE_STORAGE)
                    .ssbo(EngineGraphResource.INDIRECT_ARGS, ResourceAccessMode.READ_WRITE_STORAGE)
                    .pushConstants(0)
                    .bindless(false)
                    .build()),

    BLIT_VOXEL(
            "passes/blit_voxel.slang",
            "blitVoxelMain",
            false,
            DescriptorPlan.builder()
                    .ssbo(EngineGraphResource.VIS_BUFFER)
                    .ssbo(EngineGraphResource.TILE_META)
                    .storageImage(
                            EngineGraphResource.OUT_COLOR,
                            ResourceAccessMode.DISJOINT_STORAGE_WRITE)
                    .storageImage(
                            EngineGraphResource.OUT_DEPTH,
                            ResourceAccessMode.DISJOINT_STORAGE_READ_WRITE)
                    .pushConstants(0)
                    .bindless(true)
                    .build()),

    BLIT_GENERAL(
            "passes/blit_general.slang",
            "blitGeneralMain",
            false,
            DescriptorPlan.builder()
                    .ssbo(EngineGraphResource.VIS_BUFFER)
                    .ssbo(EngineGraphResource.TILE_TOTAL_COUNTS)
                    .ssbo(EngineGraphResource.TILE_META)
                    .storageImage(
                            EngineGraphResource.OUT_COLOR,
                            ResourceAccessMode.DISJOINT_STORAGE_WRITE)
                    .storageImage(
                            EngineGraphResource.OUT_DEPTH,
                            ResourceAccessMode.DISJOINT_STORAGE_READ_WRITE)
                    .pushConstants(0)
                    .bindless(true)
                    .build()),

    ENV_SKY_CLOUDS(
            "passes/sky_and_clouds.slang",
            "skyAndCloudsMain",
            false,
            DescriptorPlan.builder()
                    .ssbo(EngineGraphResource.TILE_COUNTS)
                    .sampler(EngineGraphResource.OUT_DEPTH)
                    .storageImage(
                            EngineGraphResource.OUT_COLOR, ResourceAccessMode.READ_WRITE_STORAGE)
                    .storageImage(EngineGraphResource.CLOUD_LAYER, ResourceAccessMode.WRITE_STORAGE)
                    .pushConstants(0)
                    .bindless(true)
                    .build()),

    DEBUG_BLIT(
            "passes/debug_blit.slang",
            "debugBlitMain",
            false,
            DescriptorPlan.builder()
                    .ssbo(EngineGraphResource.VIS_BUFFER)
                    .ssbo(EngineGraphResource.TILE_TOTAL_COUNTS)
                    .sampler(EngineGraphResource.HIZ_PYRAMID)
                    .storageImage(EngineGraphResource.OUT_COLOR, ResourceAccessMode.WRITE_STORAGE)
                    .storageImage(EngineGraphResource.OUT_DEPTH, ResourceAccessMode.WRITE_STORAGE)
                    .pushConstants(0)
                    .bindless(true)
                    .build()),

    RASTER_TRANSLUCENT(
            "passes/raster_translucent.slang",
            "rasterTranslucentMain",
            true,
            DescriptorPlan.builder()
                    .ssbo(EngineGraphResource.RASTER_QUADS)
                    .ssbo(EngineGraphResource.TILE_OFFSETS)
                    .ssbo(EngineGraphResource.TILE_COUNTS)
                    .ssbo(EngineGraphResource.TILE_QUAD_INDICES)
                    .ssbo(EngineGraphResource.ACTIVE_TILE_WORK_LIST)
                    .ssbo(
                            EngineGraphResource.DIAG_COUNTERS,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE)
                    .sampler(EngineGraphResource.CLOUD_LAYER)
                    .storageImage(
                            EngineGraphResource.OUT_DEPTH, ResourceAccessMode.READ_WRITE_STORAGE)
                    .storageImage(
                            EngineGraphResource.OUT_COLOR, ResourceAccessMode.READ_WRITE_STORAGE)
                    .pushConstants(0)
                    .bindless(true)
                    .build());

    /** Total number of compute passes (including Stream 0 / Stream 1 split setup). */
    public static final int PASS_COUNT = values().length;

    private final String shaderPath;
    private final String entryPoint;
    private final boolean requireSubgroupSize32;
    private final DescriptorPlan descriptorPlan;
    private final Map<String, String> compileMacros;

    ComputePassId(
            String shaderPath,
            String entryPoint,
            boolean requireSubgroupSize32,
            DescriptorPlan descriptorPlan) {
        this(shaderPath, entryPoint, requireSubgroupSize32, descriptorPlan, Map.of());
    }

    ComputePassId(
            String shaderPath,
            String entryPoint,
            boolean requireSubgroupSize32,
            DescriptorPlan descriptorPlan,
            Map<String, String> compileMacros) {
        this.shaderPath = shaderPath;
        this.entryPoint = entryPoint;
        this.requireSubgroupSize32 = requireSubgroupSize32;
        this.descriptorPlan = descriptorPlan;
        this.compileMacros = Map.copyOf(compileMacros);
    }

    /** Returns the classpath-relative Slang shader path (e.g. {@code "passes/clear.slang"}). */
    public String shaderPath() {
        return shaderPath;
    }

    /** Returns the Slang compute entry point function name. */
    public String entryPoint() {
        return entryPoint;
    }

    /**
     * Returns whether this pass requests Wave32 subgroup size control ({@code
     * VK_EXT_subgroup_size_control}).
     */
    public boolean requireSubgroupSize32() {
        return requireSubgroupSize32;
    }

    /** Returns the authoritative Set 1 push {@link DescriptorPlan} for this compute pass. */
    public DescriptorPlan descriptorPlan() {
        return descriptorPlan;
    }

    /** Returns per-pass Slang compile-time preprocessor macros. */
    public Map<String, String> compileMacros() {
        return compileMacros;
    }
}
