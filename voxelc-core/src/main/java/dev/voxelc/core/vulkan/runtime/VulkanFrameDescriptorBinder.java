package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceKind;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.compute.DescriptorPlan;
import org.lwjgl.vulkan.VK10;

/**
 * Single table-driven GPU resource resolver and descriptor binder indexed directly by
 * {@link EngineGraphResource} (shared by {@link VulkanFrameExecutor} and
 * {@link VulkanRenderGraphCommandSink}).
 */
final class VulkanFrameDescriptorBinder {

    private VulkanFrameDescriptorBinder() {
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
                case STORAGE_BUFFER -> scratch.ssbo(resolveBufferHandle(binding.resource(), ctx, true));
                case COMBINED_IMAGE_SAMPLER -> bindSampler(binding, ctx, scratch, hiZStage, hiZSamplerLayout);
                case STORAGE_IMAGE -> scratch.storageImg(resolveStorageImageView(binding, ctx, hiZStage));
            }
        }
        long bindlessSet = plan.usesBindless() ? ctx.bindlessDescriptorSet() : 0L;
        PushDescriptorWriter.pushDescriptors(
                ctx.cmd(),
                ctx.pipelines().getForMode(passId, ctx.effectiveShaderModeId()),
                scratch,
                bindlessSet);
    }

    static boolean isKnownDescriptorBinding(DescriptorPlan.DescriptorBinding binding) {
        if (binding == null || binding.resource() == null || binding.resource().isSet0Global()) {
            return false;
        }
        EngineGraphResource res = binding.resource();
        return switch (binding.type()) {
            case STORAGE_BUFFER -> res.kind() == ResourceKind.BUFFER;
            case COMBINED_IMAGE_SAMPLER -> res == EngineGraphResource.HIZ_PYRAMID
                    || res == EngineGraphResource.VANILLA_SOLID_COLOR
                    || res == EngineGraphResource.VANILLA_SOLID_DEPTH
                    || res == EngineGraphResource.OUT_DEPTH
                    || res == EngineGraphResource.CLOUD_LAYER;
            case STORAGE_IMAGE -> binding.subresourceSlot().isHiZMip()
                    ? res == EngineGraphResource.HIZ_PYRAMID
                    : (res == EngineGraphResource.OUT_COLOR
                            || res == EngineGraphResource.OUT_DEPTH
                            || res == EngineGraphResource.CLOUD_LAYER);
        };
    }

    /**
     * Resolves the native Vulkan {@code VkBuffer} or {@code VkImage} handle for barrier emission in
     * {@link VulkanRenderGraphCommandSink} (without fallback substitution for unallocated pools).
     */
    static long resolveBarrierHandle(EngineGraphResource res, VulkanFrameExecutor.FrameRecordContext ctx) {
        if (res.kind() == ResourceKind.BUFFER) {
            return resolveBufferHandle(res, ctx, false);
        }
        return switch (res.storageClass()) {
            case VIEWPORT_IMAGE -> {
                VmaVulkanRuntime.GpuImage img = ctx.vr().image(res);
                yield img != null ? img.image() : 0L;
            }
            case OUTPUT_TARGET -> res == EngineGraphResource.OUT_COLOR
                    ? ctx.target().colorImage()
                    : ctx.target().depthImage();
            default -> 0L;
        };
    }

    /**
     * Resolves a {@code VkBuffer} handle for any buffer {@link EngineGraphResource}.
     *
     * @param useFallback when {@code true}, substitutes {@code visBuffer} for unallocated arena pools
     */
    static long resolveBufferHandle(
            EngineGraphResource res,
            VulkanFrameExecutor.FrameRecordContext ctx,
            boolean useFallback) {
        return switch (res.storageClass()) {
            case VIEWPORT_BUFFER -> res == EngineGraphResource.VIS_BUFFER
                    ? ctx.activeVisBuffer()
                    : ctx.vr().buffer(res).buffer();
            case ARENA_POOL -> {
                long h = ctx.runtime().poolBufferHandle(res.arenaPoolId());
                yield (h != 0L || !useFallback) ? h : ctx.activeVisBuffer();
            }
            case FRAME_RING -> switch (res) {
                case U_FRAME -> ctx.frameUniformsBuffer();
                case U_SHADING -> ctx.shadingUniformsBuffer();
                case U_SKY_CLOUD -> ctx.runtime().activeSkyCloudUniforms().buffer();
                case SECTION_ORDER -> ctx.runtime().activeSectionOrder().buffer();
                default -> throw new IllegalArgumentException("Unexpected FRAME_RING resource: " + res);
            };
            case GLOBAL_EXTERNAL -> switch (res) {
                case DYNAMIC_GENERAL_QUADS -> ctx.dynBuf();
                case RESERVED_SLOT_9 -> ctx.runtime().fallbackStorageBuffer().buffer();
                default -> throw new IllegalArgumentException("Unexpected GLOBAL_EXTERNAL buffer: " + res);
            };
            default -> throw new IllegalArgumentException("Resource is not a buffer: " + res);
        };
    }

    static long poolOrFallback(VmaVulkanRuntime runtime, ArenaPoolId pool, long fallback) {
        long h = runtime.poolBufferHandle(pool);
        return h != 0L ? h : fallback;
    }

    private static void bindSampler(
            DescriptorPlan.DescriptorBinding binding,
            VulkanFrameExecutor.FrameRecordContext ctx,
            PushDescriptorWriter.DescriptorScratch scratch,
            int hiZStage,
            int hiZSamplerLayout) {
        EngineGraphResource res = binding.resource();
        switch (res) {
            case HIZ_PYRAMID -> {
                VmaVulkanRuntime.GpuImage hiz = ctx.vr().hizPyramid();
                if (binding.subresourceSlot().isHiZMip()) {
                    long mipView = hiZMipView(ctx, binding.subresourceSlot().resolveHiZMip(hiZStage));
                    scratch.sampler(mipView, hiz.sampler(), VK10.VK_IMAGE_LAYOUT_GENERAL);
                } else {
                    scratch.sampler(hiz.fullView(), hiz.sampler(), hiZSamplerLayout);
                }
            }
            case VANILLA_SOLID_COLOR -> scratch.sampler(
                    ctx.vanillaSolidColorView(), ctx.vanillaSolidSampler(), VK10.VK_IMAGE_LAYOUT_GENERAL);
            case VANILLA_SOLID_DEPTH -> scratch.sampler(
                    ctx.vanillaSolidDepthView(), ctx.vanillaSolidSampler(), VK10.VK_IMAGE_LAYOUT_GENERAL);
            case OUT_DEPTH -> scratch.sampler(
                    ctx.target().depthView(),
                    ctx.vr().cloudLayer().sampler(),
                    VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            case CLOUD_LAYER -> {
                VmaVulkanRuntime.GpuImage cloud = ctx.vr().cloudLayer();
                scratch.sampler(cloud.fullView(), cloud.sampler(), VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            }
            default -> throw new IllegalArgumentException("Unexpected Set 1 sampler resource: " + res);
        }
    }

    private static long resolveStorageImageView(
            DescriptorPlan.DescriptorBinding binding,
            VulkanFrameExecutor.FrameRecordContext ctx,
            int hiZStage) {
        if (binding.subresourceSlot().isHiZMip()) {
            return hiZMipView(ctx, binding.subresourceSlot().resolveHiZMip(hiZStage));
        }
        return switch (binding.resource()) {
            case OUT_COLOR -> ctx.target().colorView();
            case OUT_DEPTH -> ctx.target().depthView();
            case CLOUD_LAYER -> ctx.vr().cloudLayer().fullView();
            default -> throw new IllegalArgumentException("Unexpected storage image binding: " + binding);
        };
    }

    private static long hiZMipView(VulkanFrameExecutor.FrameRecordContext ctx, int mip) {
        long[] mipViews = ctx.vr().hizPyramid().mipViews();
        int lastMip = Math.max(0, mipViews.length - 1);
        return mipViews[Math.min(mip, lastMip)];
    }
}
