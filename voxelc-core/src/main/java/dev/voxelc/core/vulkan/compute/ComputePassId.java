package dev.voxelc.core.vulkan.compute;

import java.util.Map;

/**
 * Declarative table of all VoxelC compute passes and their authoritative Set 0 / Set 1
 * descriptor contracts matching Spec Section 3.4.
 */
public enum ComputePassId {

    CLEAR(
            "passes/clear.slang",
            "clearMain",
            false,
            DescriptorPlan.builder()
                    .ssbo("uFrame")
                    .ssbo("visBuffer")
                    .ssbo("tileCounts")
                    .ssbo("diagCounters")
                    .ssbo("setupCountBuf")
                    .ssbo("indirectArgs")
                    .ssbo("tileTotalCounts")
                    .ssbo("occludedQuads")
                    .pushConstants(0)
                    .bindlessSet1(false)
                    .build()
    ),

    QUAD_SETUP(
            "passes/quad_setup.slang",
            "quadSetupMain",
            false,
            DescriptorPlan.builder()
                    .ssbo("uFrame")
                    .ssbo("sectionMetas")
                    .ssbo("quads")
                    .ssbo("sectionOrder")
                    .ssbo("rasterQuads")
                    .ssbo("quadTileRects")
                    .ssbo("setupCountBuf")
                    .ssbo("tileCounts")
                    .ssbo("occludedList")
                    .ssbo("diagCounters")
                    .ssbo("visBuffer")
                    .ssbo("tileTotalCounts")
                    .ssbo("occludedQuads")
                    .sampler("hiZSampler")
                    .pushConstants(0)
                    .bindlessSet1(false)
                    .build()
    ),

    QUAD_SETUP_GENERAL(
            "passes/quad_setup_general.slang",
            "quadSetupGeneralMain",
            false,
            DescriptorPlan.builder()
                    .ssbo("uFrame")
                    .ssbo("sectionMetas")
                    .ssbo("sectionOrder")
                    .ssbo("rasterQuads")
                    .ssbo("quadTileRects")
                    .ssbo("setupCountBuf")
                    .ssbo("tileCounts")
                    .ssbo("occludedList")
                    .ssbo("diagCounters")
                    .ssbo("staticGeneralQuads")
                    .ssbo("visBuffer")
                    .ssbo("tileTotalCounts")
                    .ssbo("materials")
                    .ssbo("cutoutAlphaMasks")
                    .ssbo("occludedQuads")
                    .ssbo("staticGeneralLodSidecars")
                    .sampler("hiZSampler")
                    .sampler("uBlockAtlas")
                    .pushConstants(0)
                    .bindlessSet1(true)
                    .build()
    ),

    QUAD_SETUP_DYNAMIC(
            "passes/quad_setup_dynamic.slang",
            "quadSetupDynamicMain",
            false,
            DescriptorPlan.builder()
                    .ssbo("uFrame")
                    .ssbo("dynamicGeneralQuads")
                    .ssbo("rasterQuads")
                    .ssbo("quadTileRects")
                    .ssbo("setupCountBuf")
                    .ssbo("tileCounts")
                    .ssbo("diagCounters")
                    .ssbo("visBuffer")
                    .ssbo("tileTotalCounts")
                    .ssbo("materials")
                    .ssbo("cutoutAlphaMasks")
                    .sampler("uBlockAtlas")
                    .pushConstants(8)
                    .bindlessSet1(true)
                    .build()
    ),

    TILE_PREFIX_SUM(
            "passes/tile_prefix_sum.slang",
            "tilePrefixSumMain",
            false,
            DescriptorPlan.builder()
                    .ssbo("uFrame")
                    .ssbo("tileCounts")
                    .ssbo("tileOffsets")
                    .ssbo("tileCursors")
                    .ssbo("activeTileWorkList")
                    .ssbo("indirectArgs")
                    .ssbo("diagCounters")
                    .ssbo("setupCountBuf")
                    .ssbo("occludedList")
                    .ssbo("tileTotalCounts")
                    .ssbo("occludedQuads")
                    .pushConstants(0)
                    .bindlessSet1(false)
                    .build()
    ),

    TILE_SCATTER(
            "passes/tile_scatter.slang",
            "tileScatterMain",
            false,
            DescriptorPlan.builder()
                    .ssbo("uFrame")
                    .ssbo("quadTileRects")
                    .ssbo("setupCountBuf")
                    .ssbo("tileCursors")
                    .ssbo("tileQuadIndices")
                    .pushConstants(0)
                    .bindlessSet1(false)
                    .build()
    ),

    RASTER_LARRABEE(
            "passes/raster_larrabee.slang",
            "rasterLarrabeeMain",
            true,
            DescriptorPlan.builder()
                    .ssbo("uFrame")
                    .ssbo("rasterQuads")
                    .ssbo("tileOffsets")
                    .ssbo("tileCounts")
                    .ssbo("tileQuadIndices")
                    .ssbo("activeTileWorkList")
                    .ssbo("visBuffer")
                    .ssbo("diagCounters")
                    .pushConstants(0)
                    .bindlessSet1(false)
                    .build()
    ),

    RASTER_LARRABEE_CUTOUT(
            "passes/raster_larrabee.slang",
            "rasterLarrabeeCutoutMain",
            true,
            DescriptorPlan.builder()
                    .ssbo("uFrame")
                    .ssbo("rasterQuads")
                    .ssbo("tileOffsets")
                    .ssbo("tileCounts")
                    .ssbo("tileQuadIndices")
                    .ssbo("activeTileWorkList")
                    .ssbo("visBuffer")
                    .ssbo("diagCounters")
                    .ssbo("sectionMetas")
                    .ssbo("staticGeneralQuads")
                    .ssbo("dynamicGeneralQuads")
                    .ssbo("materials")
                    .ssbo("cutoutAlphaMasks")
                    .sampler("uBlockAtlas")
                    .pushConstants(0)
                    .bindlessSet1(true)
                    .build()
    ),

    HIZ_BUILD(
            "passes/hiz_build.slang",
            "hiZBuildMain",
            false,
            DescriptorPlan.builder()
                    .ssbo("visBuffer")
                    .storageImage("srcMip")
                    .storageImage("dstMip0")
                    .storageImage("dstMip1")
                    .storageImage("dstMip2")
                    .storageImage("dstMip3")
                    .storageImage("dstMip4")
                    .storageImage("dstMip5")
                    .storageImage("dstMip6")
                    .pushConstants(24)
                    .bindlessSet1(false)
                    .build()
    ),

    BLIT_VOXEL(
            "passes/blit_voxel.slang",
            "blitVoxelMain",
            false,
            DescriptorPlan.builder()
                    .ssbo("uFrame")
                    .ssbo("uShading")
                    .ssbo("sectionMetas")
                    .ssbo("quads")
                    .ssbo("materials")
                    .ssbo("biomePalettes")
                    .ssbo("visBuffer")
                    .ssbo("lightGridWords")
                    .ssbo("tileTotalCounts")
                    .ssbo("materialVariants")
                    .ssbo("dynamicAnimFrames")
                    .sampler("uBlockAtlas")
                    .sampler("uLightmap")
                    .storageImage("uOutColor")
                    .storageImage("uOutDepth")
                    .pushConstants(0)
                    .bindlessSet1(true)
                    .build()
    ),

    BLIT_GENERAL(
            "passes/blit_general.slang",
            "blitGeneralMain",
            false,
            DescriptorPlan.builder()
                    .ssbo("uFrame")
                    .ssbo("uShading")
                    .ssbo("sectionMetas")
                    .ssbo("visBuffer")
                    .ssbo("lightGridWords")
                    .ssbo("tileTotalCounts")
                    .ssbo("staticGeneralQuads")
                    .ssbo("dynamicGeneralQuads")
                    .ssbo("materials")
                    .ssbo("dynamicAnimFrames")
                    .ssbo("staticGeneralLodSidecars")
                    .sampler("uBlockAtlas")
                    .sampler("uLightmap")
                    .storageImage("uOutColor")
                    .storageImage("uOutDepth")
                    .pushConstants(0)
                    .bindlessSet1(true)
                    .build()
    ),

    ENV_SKY_CLOUDS(
            "passes/sky_and_clouds.slang",
            "skyAndCloudsMain",
            false,
            DescriptorPlan.builder()
                    .ssbo("uFrame")
                    .ssbo("uShading")
                    .ssbo("uSkyCloud")
                    .ssbo("tileCounts")
                    .storageImage("uOutColor")
                    .storageImage("uOutDepth")
                    .storageImage("uCloudLayer")
                    .pushConstants(0)
                    .bindlessSet1(true)
                    .build()
    ),

    DEBUG_BLIT(
            "passes/debug_blit.slang",
            "debugBlitMain",
            false,
            DescriptorPlan.builder()
                    .ssbo("uFrame")
                    .ssbo("sectionMetas")
                    .ssbo("quads")
                    .ssbo("visBuffer")
                    .ssbo("tileTotalCounts")
                    .ssbo("staticGeneralQuads")
                    .ssbo("dynamicGeneralQuads")
                    .ssbo("staticGeneralLodSidecars")
                    .sampler("hiZSampler")
                    .storageImage("uOutColor")
                    .storageImage("uOutDepth")
                    .pushConstants(0)
                    .bindlessSet1(false)
                    .build()
    ),

    RASTER_TRANSLUCENT(
            "passes/raster_translucent.slang",
            "rasterTranslucentMain",
            true,
            DescriptorPlan.builder()
                    .ssbo("uFrame")
                    .ssbo("uShading")
                    .ssbo("rasterQuads")
                    .ssbo("tileOffsets")
                    .ssbo("tileCounts")
                    .ssbo("tileQuadIndices")
                    .ssbo("activeTileWorkList")
                    .ssbo("sectionMetas")
                    .ssbo("staticGeneralQuads")
                    .ssbo("dynamicGeneralQuads")
                    .ssbo("lightGridWords")
                    .ssbo("diagCounters")
                    .ssbo("materials")
                    .ssbo("dynamicAnimFrames")
                    .ssbo("staticGeneralLodSidecars")
                    .sampler("uBlockAtlas")
                    .sampler("g_Lightmap")
                    .storageImage("g_SceneDepth")
                    .storageImage("g_SceneColor")
                    .storageImage("g_CloudLayer")
                    .pushConstants(0)
                    .bindlessSet1(true)
                    .build()
    );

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
            DescriptorPlan descriptorPlan
    ) {
        this(shaderPath, entryPoint, requireSubgroupSize32, descriptorPlan, Map.of());
    }

    ComputePassId(
            String shaderPath,
            String entryPoint,
            boolean requireSubgroupSize32,
            DescriptorPlan descriptorPlan,
            Map<String, String> compileMacros
    ) {
        this.shaderPath = shaderPath;
        this.entryPoint = entryPoint;
        this.requireSubgroupSize32 = requireSubgroupSize32;
        this.descriptorPlan = descriptorPlan;
        this.compileMacros = Map.copyOf(compileMacros);
    }

    /**
     * Returns the classpath-relative Slang shader path (e.g. {@code "passes/clear.slang"}).
     *
     * @return Slang shader resource path
     */
    public String shaderPath() {
        return shaderPath;
    }

    /**
     * Returns the Slang compute entry point function name.
     *
     * @return entry point name
     */
    public String entryPoint() {
        return entryPoint;
    }

    /**
     * Returns whether this pass requests Wave32 subgroup size control ({@code VK_EXT_subgroup_size_control}).
     *
     * @return {@code true} if subgroup size 32 is requested
     */
    public boolean requireSubgroupSize32() {
        return requireSubgroupSize32;
    }

    /**
     * Returns the authoritative {@link DescriptorPlan} for this compute pass.
     *
     * @return descriptor plan
     */
    public DescriptorPlan descriptorPlan() {
        return descriptorPlan;
    }

    /**
     * Returns per-pass Slang compile-time preprocessor macros (e.g. {@code LARRABEE_OPAQUE_ONLY}).
     *
     * @return immutable macro map
     */
    public Map<String, String> compileMacros() {
        return compileMacros;
    }
}
