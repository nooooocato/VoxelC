package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.compute.DescriptorPlan;
import org.lwjgl.vulkan.VK10;

/**
 * Resolves and pushes descriptor bindings for {@link VulkanFrameExecutor} and
 * {@link dev.voxelc.core.rendergraph.RenderGraphExecutor} compute passes, including
 * two-stage merged SPD {@code HIZ_BUILD} multi-mip storage images and per-binding sampler layouts.
 */
final class VulkanFrameDescriptorBinder {

    private VulkanFrameDescriptorBinder() {
    }

    static void pushPlanDescriptors(
            VulkanFrameExecutor.FrameRecordContext ctx,
            ComputePassId passId,
            boolean imageSamplersAreReadOnly) {
        int hiZLayout = imageSamplersAreReadOnly
                ? VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL
                : VK10.VK_IMAGE_LAYOUT_GENERAL;
        pushPlanDescriptors(ctx, passId, -1, hiZLayout);
    }

    static void pushPlanDescriptors(
            VulkanFrameExecutor.FrameRecordContext ctx,
            ComputePassId passId,
            int hiZStage,
            int hiZSamplerLayout) {
        DescriptorPlan plan = passId.descriptorPlan();
        PushDescriptorWriter.DescriptorScratch scratch = PushDescriptorWriter.scratch();
        for (DescriptorPlan.DescriptorBinding binding : plan.bindings()) {
            switch (binding.type()) {
                case STORAGE_BUFFER -> scratch.ssbo(resolveSsbo(binding.name(), ctx));
                case COMBINED_IMAGE_SAMPLER -> resolveSampler(binding.name(), ctx, scratch, hiZSamplerLayout);
                case STORAGE_IMAGE -> scratch.storageImg(resolveStorageImage(binding.name(), ctx, hiZStage));
            }
        }
        long bindlessSet = plan.usesBindlessSet1() ? ctx.bindlessDescriptorSet() : 0L;
        PushDescriptorWriter.pushDescriptors(ctx.cmd(), ctx.pipelines().get(passId), scratch, bindlessSet);
    }

    static boolean isKnownDescriptorBinding(DescriptorPlan.BindingType type, String name) {
        return switch (type) {
            case STORAGE_BUFFER -> ArenaPoolId.fromShaderBindingName(name) != null || switch (name) {
                case "uFrame", "uShading", "uSkyCloud", "visBuffer", "tileCounts", "diagCounters",
                     "setupCountBuf", "indirectArgs", "tileTotalCounts", "occludedQuads",
                     "sectionOrder", "rasterQuads", "quadTileRects", "occludedList",
                     "dynamicGeneralQuads", "tileOffsets", "tileCursors", "activeTileWorkList",
                     "tileQuadIndices" -> true;
                default -> false;
            };
            case COMBINED_IMAGE_SAMPLER -> switch (name) {
                case "hiZSampler", "uBlockAtlas", "uLightmap", "g_Lightmap" -> true;
                default -> false;
            };
            case STORAGE_IMAGE -> switch (name) {
                case "uOutColor", "g_SceneColor", "uOutDepth", "g_SceneDepth", "uCloudLayer", "g_CloudLayer",
                     "srcMip", "dstMip0", "dstMip1", "dstMip2", "dstMip3", "dstMip4", "dstMip5", "dstMip6" -> true;
                default -> false;
            };
        };
    }

    static long resolveSsbo(String name, VulkanFrameExecutor.FrameRecordContext ctx) {
        VmaVulkanRuntime runtime = ctx.runtime();
        ViewportResourceSet vr = ctx.vr();
        ViewportResourceSet.WorldComputeBuffers wb = vr.worldBuffers();
        long fallback = wb.visBuffer().buffer();
        ArenaPoolId arenaPool = ArenaPoolId.fromShaderBindingName(name);
        if (arenaPool != null) {
            return poolOrFallback(runtime, arenaPool, fallback);
        }
        return switch (name) {
            case "uFrame" -> ctx.frameUniformsBuffer();
            case "uShading" -> ctx.shadingUniformsBuffer();
            case "uSkyCloud" -> runtime.activeSkyCloudUniforms().buffer();
            case "visBuffer" -> fallback;
            case "tileCounts" -> wb.tileCounts().buffer();
            case "diagCounters" -> wb.diagCounters().buffer();
            case "setupCountBuf" -> wb.setupCountBuf().buffer();
            case "indirectArgs" -> wb.indirectDispatchArgs().buffer();
            case "tileTotalCounts" -> wb.tileTotalCounts().buffer();
            case "occludedQuads" -> wb.occludedQuads().buffer();
            case "sectionOrder" -> runtime.activeSectionOrder().buffer();
            case "rasterQuads" -> wb.rasterQuads().buffer();
            case "quadTileRects" -> wb.quadTileRects().buffer();
            case "occludedList" -> wb.occludedSectionList().buffer();
            case "dynamicGeneralQuads" -> ctx.dynBuf();
            case "tileOffsets" -> wb.tileOffsets().buffer();
            case "tileCursors" -> wb.tileCursors().buffer();
            case "activeTileWorkList" -> wb.activeTileWorkList().buffer();
            case "tileQuadIndices" -> wb.tileQuadIndices().buffer();
            default -> throw new IllegalArgumentException("Unknown SSBO descriptor binding: " + name);
        };
    }

    static int externalSamplerLayout(boolean usesHiZFallback, int hiZSamplerLayout) {
        return usesHiZFallback ? hiZSamplerLayout : VK10.VK_IMAGE_LAYOUT_GENERAL;
    }

    private static void resolveSampler(
            String name,
            VulkanFrameExecutor.FrameRecordContext ctx,
            PushDescriptorWriter.DescriptorScratch scratch,
            int hiZSamplerLayout) {
        switch (name) {
            case "hiZSampler" -> scratch.sampler(
                    ctx.vr().images().hizPyramid().fullView(),
                    ctx.vr().images().hizPyramid().sampler(),
                    hiZSamplerLayout);
            case "uBlockAtlas" -> scratch.sampler(
                    ctx.atlasView(),
                    ctx.atlasSmp(),
                    externalSamplerLayout(ctx.atlasUsesHiZFallback(), hiZSamplerLayout));
            case "uLightmap", "g_Lightmap" -> scratch.sampler(
                    ctx.lmView(),
                    ctx.lmSmp(),
                    externalSamplerLayout(ctx.lightmapUsesHiZFallback(), hiZSamplerLayout));
            default -> throw new IllegalArgumentException("Unknown sampler descriptor binding: " + name);
        }
    }

    private static long resolveStorageImage(
            String name, VulkanFrameExecutor.FrameRecordContext ctx, int hiZStage) {
        return switch (name) {
            case "uOutColor", "g_SceneColor" -> ctx.target().colorView();
            case "uOutDepth", "g_SceneDepth" -> ctx.target().depthView();
            case "uCloudLayer", "g_CloudLayer" -> ctx.vr().images().cloudLayer().fullView();
            case "srcMip" -> hiZMipView(ctx, hiZStage == 1 ? 4 : 0);
            case "dstMip0" -> hiZMipView(ctx, hiZStage == 1 ? 5 : 0);
            case "dstMip1" -> hiZMipView(ctx, hiZStage == 1 ? 6 : 1);
            case "dstMip2" -> hiZMipView(ctx, hiZStage == 1 ? 7 : 2);
            case "dstMip3" -> hiZMipView(ctx, hiZStage == 1 ? 8 : 3);
            case "dstMip4" -> hiZMipView(ctx, hiZStage == 1 ? 9 : 4);
            case "dstMip5" -> hiZMipView(ctx, hiZStage == 1 ? 10 : 4);
            case "dstMip6" -> hiZMipView(ctx, hiZStage == 1 ? 11 : 4);
            default -> throw new IllegalArgumentException("Unknown storage image descriptor binding: " + name);
        };
    }

    private static long hiZMipView(VulkanFrameExecutor.FrameRecordContext ctx, int mip) {
        long[] mipViews = ctx.vr().images().hizPyramid().mipViews();
        int lastMip = Math.max(0, mipViews.length - 1);
        return mipViews[Math.min(mip, lastMip)];
    }

    static long poolOrFallback(VmaVulkanRuntime runtime, ArenaPoolId pool, long fallback) {
        long h = runtime.poolBufferHandle(pool);
        return h != 0L ? h : fallback;
    }
}
