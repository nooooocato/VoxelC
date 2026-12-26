package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceKind;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.compute.DescriptorPlan;
import org.lwjgl.vulkan.VK10;

/**
 * Direct {@link FrameResourceTable}-backed Set 1 push descriptor binder for {@link
 * VulkanFrameExecutor} and {@link VulkanRenderGraphCommandSink}.
 */
final class VulkanFrameDescriptorBinder {

    private VulkanFrameDescriptorBinder() {}

    static void pushPlanDescriptors(
            VulkanFrameExecutor.FrameRecordContext ctx,
            ComputePassId passId,
            int hiZStage,
            int hiZSamplerLayout) {
        DescriptorPlan plan = passId.descriptorPlan();
        FrameResourceTable table = ctx.table();
        PushDescriptorWriter.DescriptorScratch scratch = PushDescriptorWriter.scratch();
        for (DescriptorPlan.DescriptorBinding binding : plan.bindings()) {
            int ord = binding.resource().ordinal();
            switch (binding.type()) {
                case STORAGE_BUFFER -> scratch.ssbo(table.bufferHandle(ord));
                case COMBINED_IMAGE_SAMPLER -> {
                    if (binding.subresourceSlot().isHiZMip()) {
                        long mipView =
                                table.hiZMipView(binding.subresourceSlot().resolveHiZMip(hiZStage));
                        scratch.sampler(mipView, table.sampler(ord), VK10.VK_IMAGE_LAYOUT_GENERAL);
                    } else {
                        int layout =
                                binding.resource() == EngineGraphResource.HIZ_PYRAMID
                                        ? hiZSamplerLayout
                                        : table.imageLayout(ord);
                        scratch.sampler(table.imageView(ord), table.sampler(ord), layout);
                    }
                }
                case STORAGE_IMAGE -> {
                    long view =
                            binding.subresourceSlot().isHiZMip()
                                    ? table.hiZMipView(
                                            binding.subresourceSlot().resolveHiZMip(hiZStage))
                                    : table.imageView(ord);
                    scratch.storageImg(view);
                }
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
            case COMBINED_IMAGE_SAMPLER ->
                    res == EngineGraphResource.HIZ_PYRAMID
                            || res == EngineGraphResource.VANILLA_SOLID_COLOR
                            || res == EngineGraphResource.VANILLA_SOLID_DEPTH
                            || res == EngineGraphResource.OUT_DEPTH
                            || res == EngineGraphResource.CLOUD_LAYER;
            case STORAGE_IMAGE ->
                    binding.subresourceSlot().isHiZMip()
                            ? res == EngineGraphResource.HIZ_PYRAMID
                            : (res == EngineGraphResource.OUT_COLOR
                                    || res == EngineGraphResource.OUT_DEPTH
                                    || res == EngineGraphResource.CLOUD_LAYER);
        };
    }
}
