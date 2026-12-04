package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.compute.DescriptorPlan;

/**
 * Resolves and pushes descriptor bindings for {@link VulkanFrameExecutor} compute passes.
 */
final class VulkanFrameDescriptorBinder {

    private VulkanFrameDescriptorBinder() {
    }

    static void pushPlanDescriptors(
            VulkanFrameExecutor.FrameRecordContext ctx,
            ComputePassId passId,
            boolean imageSamplersAreReadOnly) {
        DescriptorPlan plan = passId.descriptorPlan();
        PushDescriptorWriter.DescriptorScratch scratch = PushDescriptorWriter.scratch();
        for (DescriptorPlan.DescriptorBinding binding : plan.bindings()) {
            switch (binding.type()) {
                case STORAGE_BUFFER -> scratch.ssbo(resolveSsbo(binding.name(), ctx));
                case COMBINED_IMAGE_SAMPLER -> resolveSampler(binding.name(), ctx, scratch);
                case STORAGE_IMAGE -> scratch.storageImg(resolveStorageImage(binding.name(), ctx));
            }
        }
        long bindlessSet = plan.usesBindlessSet1() ? ctx.bindlessDescriptorSet() : 0L;
        PushDescriptorWriter.pushDescriptors(
                ctx.cmd(), ctx.pipelines().get(passId), scratch, imageSamplersAreReadOnly, bindlessSet);
    }

    static boolean isKnownDescriptorBinding(DescriptorPlan.BindingType type, String name) {
        return switch (type) {
            case STORAGE_BUFFER -> switch (name) {
                case "uFrame", "uShading", "uSkyCloud", "visBuffer", "tileCounts", "diagCounters",
                     "setupCountBuf", "indirectArgs", "tileTotalCounts", "occludedQuads",
                     "sectionMetas", "quads", "sectionOrder", "rasterQuads", "quadTileRects",
                     "occludedList", "staticGeneralQuads", "staticGeneralLodSidecars", "dynamicGeneralQuads", "materials",
                     "cutoutAlphaMasks", "tileOffsets", "tileCursors", "activeTileWorkList",
                     "tileQuadIndices", "biomePalettes", "lightGridWords", "materialVariants",
                     "dynamicAnimFrames" -> true;
                default -> false;
            };
            case COMBINED_IMAGE_SAMPLER -> switch (name) {
                case "hiZSampler", "uBlockAtlas", "uLightmap", "g_Lightmap" -> true;
                default -> false;
            };
            case STORAGE_IMAGE -> switch (name) {
                case "uOutColor", "g_SceneColor", "uOutDepth", "g_SceneDepth",
                     "srcMip", "dstMip0", "dstMip1", "dstMip2", "dstMip3", "dstMip4", "dstMip5", "dstMip6" -> true;
                default -> false;
            };
        };
    }

    static long resolveSsbo(String name, VulkanFrameExecutor.FrameRecordContext ctx) {
        VmaVulkanRuntime runtime = ctx.runtime();
        ViewportResourceSet vr = ctx.vr();
        long fallback = vr.visBuffer().buffer();
        return switch (name) {
            case "uFrame" -> ctx.frameUniformsBuffer();
            case "uShading" -> ctx.shadingUniformsBuffer();
            case "uSkyCloud" -> runtime.activeSkyCloudUniforms().buffer();
            case "visBuffer" -> fallback;
            case "tileCounts" -> vr.tileCounts().buffer();
            case "diagCounters" -> vr.diagCounters().buffer();
            case "setupCountBuf" -> vr.setupCountBuf().buffer();
            case "indirectArgs" -> vr.indirectDispatchArgs().buffer();
            case "tileTotalCounts" -> vr.tileTotalCounts().buffer();
            case "occludedQuads" -> vr.occludedQuads().buffer();
            case "sectionMetas" -> poolOrFallback(runtime, ArenaPoolId.SECTION_META, fallback);
            case "quads" -> poolOrFallback(runtime, ArenaPoolId.QUAD_DATA, fallback);
            case "sectionOrder" -> runtime.activeSectionOrder().buffer();
            case "rasterQuads" -> vr.rasterQuads().buffer();
            case "quadTileRects" -> vr.quadTileRects().buffer();
            case "occludedList" -> vr.occludedSectionList().buffer();
            case "staticGeneralQuads" -> poolOrFallback(runtime, ArenaPoolId.STATIC_GENERAL_QUAD, fallback);
            case "staticGeneralLodSidecars" -> poolOrFallback(runtime, ArenaPoolId.STATIC_GENERAL_LOD_SIDECAR, fallback);
            case "dynamicGeneralQuads" -> ctx.dynBuf();
            case "materials" -> poolOrFallback(runtime, ArenaPoolId.MATERIAL_TABLE, fallback);
            case "cutoutAlphaMasks" -> poolOrFallback(runtime, ArenaPoolId.CUTOUT_ALPHA_MASK, fallback);
            case "tileOffsets" -> vr.tileOffsets().buffer();
            case "tileCursors" -> vr.tileCursors().buffer();
            case "activeTileWorkList" -> vr.activeTileWorkList().buffer();
            case "tileQuadIndices" -> vr.tileQuadIndices().buffer();
            case "biomePalettes" -> poolOrFallback(runtime, ArenaPoolId.BIOME_PALETTE, fallback);
            case "lightGridWords" -> poolOrFallback(runtime, ArenaPoolId.LIGHT_GRID, fallback);
            case "materialVariants" -> poolOrFallback(runtime, ArenaPoolId.MATERIAL_VARIANTS, fallback);
            case "dynamicAnimFrames" -> poolOrFallback(runtime, ArenaPoolId.DYNAMIC_ANIM_FRAME, fallback);
            default -> throw new IllegalArgumentException("Unknown SSBO descriptor binding: " + name);
        };
    }

    private static void resolveSampler(
            String name,
            VulkanFrameExecutor.FrameRecordContext ctx,
            PushDescriptorWriter.DescriptorScratch scratch) {
        switch (name) {
            case "hiZSampler" -> scratch.sampler(ctx.vr().hizPyramid().fullView(), ctx.vr().hizPyramid().sampler());
            case "uBlockAtlas" -> scratch.sampler(ctx.atlasView(), ctx.atlasSmp());
            case "uLightmap", "g_Lightmap" -> scratch.sampler(ctx.lmView(), ctx.lmSmp());
            default -> throw new IllegalArgumentException("Unknown sampler descriptor binding: " + name);
        }
    }

    private static long resolveStorageImage(String name, VulkanFrameExecutor.FrameRecordContext ctx) {
        return switch (name) {
            case "uOutColor", "g_SceneColor" -> ctx.target().colorView();
            case "uOutDepth", "g_SceneDepth" -> ctx.target().depthView();
            default -> throw new IllegalArgumentException("Unknown storage image descriptor binding: " + name);
        };
    }

    static long poolOrFallback(VmaVulkanRuntime runtime, ArenaPoolId pool, long fallback) {
        long h = runtime.poolBufferHandle(pool);
        return h != 0L ? h : fallback;
    }
}
