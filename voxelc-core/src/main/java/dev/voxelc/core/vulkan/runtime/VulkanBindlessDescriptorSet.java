package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.material.BindlessTextureRegistry;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBindingFlagsCreateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.List;
import java.util.Objects;

/**
 * Owns the Vulkan 1.2 Dual-Tier bindless descriptor set ({@code set=2}) with
 * {@code UPDATE_AFTER_BIND} and {@code PARTIALLY_BOUND} flags across three compute bindings:
 * <ul>
 *   <li>{@code binding=0}: {@code Sampler2D<float4> g_Tex2D[4096]} (Tier B fallback)</li>
 *   <li>{@code binding=1}: {@code Sampler2DArray<float4> g_ColorArrays[64]} (Tier A color pools)</li>
 *   <li>{@code binding=2}: {@code Sampler2DArray<float> g_AlphaArrays[64]} (Tier A alpha pools)</li>
 * </ul>
 */
public final class VulkanBindlessDescriptorSet implements BindlessTextureRegistry.BindlessBackend, AutoCloseable {

    /**
     * Pure-Java descriptor binding specification for headless contract verification.
     *
     * @param binding         zero-based binding index within {@code set=2}
     * @param descriptorType  Vulkan {@code VkDescriptorType} constant
     * @param descriptorCount descriptor array element count
     * @param stageFlags      Vulkan {@code VkShaderStageFlags} mask
     * @param bindingFlags    Vulkan {@code VkDescriptorBindingFlags} mask
     */
    public record BindingSpec(int binding, int descriptorType, int descriptorCount, int stageFlags, int bindingFlags) {
    }

    private final VkDevice device;
    private final int maxSlots;
    private final int maxTierAPools;
    private final long descriptorSetLayout;
    private final long descriptorPool;
    private final long descriptorSet;
    private boolean closed;

    /**
     * Creates a Dual-Tier bindless descriptor set with default capacities
     * ({@code 4,096} Tier B 2D slots, {@code 64} Tier A color pools, {@code 64} Tier A alpha pools).
     *
     * @param device active Vulkan 1.2+ logical device with descriptor indexing enabled
     */
    public VulkanBindlessDescriptorSet(VkDevice device) {
        this(device, BindlessTextureRegistry.MAX_SLOTS, BindlessTextureRegistry.MAX_TIER_A_POOLS);
    }

    /**
     * Creates a Dual-Tier bindless descriptor set with custom Tier B slot capacity and default 64 Tier A pools.
     *
     * @param device   active Vulkan 1.2+ logical device
     * @param maxSlots Tier B descriptor array capacity in {@code [1, BindlessTextureRegistry.MAX_SLOTS]}
     */
    public VulkanBindlessDescriptorSet(VkDevice device, int maxSlots) {
        this(device, maxSlots, BindlessTextureRegistry.MAX_TIER_A_POOLS);
    }

    /**
     * Creates a Dual-Tier bindless descriptor set with explicit Tier B and Tier A pool capacities.
     *
     * @param device        active Vulkan 1.2+ logical device
     * @param maxSlots      Tier B descriptor array capacity in {@code [1, 4_096]}
     * @param maxTierAPools Tier A descriptor array capacity per binding in {@code [1, 64]}
     */
    public VulkanBindlessDescriptorSet(VkDevice device, int maxSlots, int maxTierAPools) {
        this.device = Objects.requireNonNull(device, "device");
        if (maxSlots < 1 || maxSlots > BindlessTextureRegistry.MAX_SLOTS) {
            throw new IllegalArgumentException(
                    "maxSlots must be in [1, " + BindlessTextureRegistry.MAX_SLOTS + "], got " + maxSlots);
        }
        if (maxTierAPools < 1 || maxTierAPools > BindlessTextureRegistry.MAX_TIER_A_POOLS) {
            throw new IllegalArgumentException(
                    "maxTierAPools must be in [1, " + BindlessTextureRegistry.MAX_TIER_A_POOLS + "], got " + maxTierAPools);
        }
        this.maxSlots = maxSlots;
        this.maxTierAPools = maxTierAPools;

        long layoutHandle = 0L;
        long poolHandle = 0L;
        long setHandle;
        try {
            layoutHandle = createLayout(device, maxSlots, maxTierAPools);
            poolHandle = createPool(device, maxSlots, maxTierAPools);
            setHandle = allocateSet(device, poolHandle, layoutHandle);
        } catch (RuntimeException ex) {
            if (poolHandle != 0L) {
                VK10.vkDestroyDescriptorPool(device, poolHandle, null);
            }
            if (layoutHandle != 0L) {
                VK10.vkDestroyDescriptorSetLayout(device, layoutHandle, null);
            }
            throw ex;
        }
        this.descriptorSetLayout = layoutHandle;
        this.descriptorPool = poolHandle;
        this.descriptorSet = setHandle;
    }

    /**
     * Returns the declarative 3-binding layout for {@code set=2} ({@code g_Tex2D}, {@code g_ColorArrays},
     * {@code g_AlphaArrays}).
     */
    public static List<BindingSpec> describeBindings(int maxTex2DSlots, int maxTierAPools) {
        int flags = VK12.VK_DESCRIPTOR_BINDING_PARTIALLY_BOUND_BIT
                | VK12.VK_DESCRIPTOR_BINDING_UPDATE_AFTER_BIND_BIT;
        return List.of(
                new BindingSpec(
                        BindlessTextureRegistry.BINDING_TEX_2D,
                        VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                        maxTex2DSlots,
                        VK10.VK_SHADER_STAGE_COMPUTE_BIT,
                        flags),
                new BindingSpec(
                        BindlessTextureRegistry.BINDING_COLOR_ARRAYS,
                        VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                        maxTierAPools,
                        VK10.VK_SHADER_STAGE_COMPUTE_BIT,
                        flags),
                new BindingSpec(
                        BindlessTextureRegistry.BINDING_ALPHA_ARRAYS,
                        VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                        maxTierAPools,
                        VK10.VK_SHADER_STAGE_COMPUTE_BIT,
                        flags)
        );
    }

    /** Returns the total {@code VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER} count required by the pool. */
    public static int totalPoolDescriptorCount(int maxTex2DSlots, int maxTierAPools) {
        return maxTex2DSlots + maxTierAPools * 2;
    }

    @Override
    public void updateDescriptorSlot(int slot, long imageViewHandle, long samplerHandle) {
        ensureOpen();
        if (slot < 0 || slot >= maxSlots) {
            throw new IllegalArgumentException("slot must be in [0, " + (maxSlots - 1) + "], got " + slot);
        }
        writeCombinedImageSampler(BindlessTextureRegistry.BINDING_TEX_2D, slot, imageViewHandle, samplerHandle);
    }

    @Override
    public void updateColorArrayPool(int poolId, long imageViewHandle, long samplerHandle) {
        ensureOpen();
        if (poolId < 0 || poolId >= maxTierAPools) {
            throw new IllegalArgumentException("poolId must be in [0, " + (maxTierAPools - 1) + "], got " + poolId);
        }
        writeCombinedImageSampler(BindlessTextureRegistry.BINDING_COLOR_ARRAYS, poolId, imageViewHandle, samplerHandle);
    }

    @Override
    public void updateAlphaArrayPool(int poolId, long imageViewHandle, long samplerHandle) {
        ensureOpen();
        if (poolId < 0 || poolId >= maxTierAPools) {
            throw new IllegalArgumentException("poolId must be in [0, " + (maxTierAPools - 1) + "], got " + poolId);
        }
        writeCombinedImageSampler(BindlessTextureRegistry.BINDING_ALPHA_ARRAYS, poolId, imageViewHandle, samplerHandle);
    }

    /**
     * Returns the Vulkan image layout matching descriptors bound to {@code binding} on {@code set=2}:
     * Renderpearl-owned 2D textures ({@code g_Tex2D}) stay in {@code VK_IMAGE_LAYOUT_GENERAL},
     * while VoxelC-owned Tier A texture arrays use {@code VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL}.
     */
    public static int imageLayoutForBinding(int binding) {
        return binding == BindlessTextureRegistry.BINDING_TEX_2D
                ? VK10.VK_IMAGE_LAYOUT_GENERAL
                : VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    }

    private void writeCombinedImageSampler(int binding, int arrayElement, long imageViewHandle, long samplerHandle) {
        if (imageViewHandle == 0L || samplerHandle == 0L) {
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorImageInfo.Buffer imgInfo = VkDescriptorImageInfo.calloc(1, stack)
                    .imageView(imageViewHandle)
                    .sampler(samplerHandle)
                    .imageLayout(imageLayoutForBinding(binding));
            VkWriteDescriptorSet.Buffer write = VkWriteDescriptorSet.calloc(1, stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                    .dstSet(descriptorSet)
                    .dstBinding(binding)
                    .dstArrayElement(arrayElement)
                    .descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(imgInfo);
            VK10.vkUpdateDescriptorSets(device, write, null);
        }
    }

    /** @return native {@code VkDescriptorSetLayout} handle for {@code set=2}. */
    public long descriptorSetLayout() {
        ensureOpen();
        return descriptorSetLayout;
    }

    /** @return native {@code VkDescriptorSet} handle for {@code set=2}. */
    public long descriptorSet() {
        ensureOpen();
        return descriptorSet;
    }

    /** @return configured Tier B {@code g_Tex2D} slot capacity. */
    public int maxSlots() {
        return maxSlots;
    }

    /** @return configured Tier A {@code Sampler2DArray} pool capacity per binding. */
    public int maxTierAPools() {
        return maxTierAPools;
    }

    private static long createLayout(VkDevice device, int maxSlots, int maxTierAPools) {
        List<BindingSpec> specs = describeBindings(maxSlots, maxTierAPools);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer bindings =
                    VkDescriptorSetLayoutBinding.calloc(specs.size(), stack);
            IntBuffer bindingFlags = stack.mallocInt(specs.size());
            for (int i = 0; i < specs.size(); i++) {
                BindingSpec spec = specs.get(i);
                bindings.get(i)
                        .binding(spec.binding())
                        .descriptorType(spec.descriptorType())
                        .descriptorCount(spec.descriptorCount())
                        .stageFlags(spec.stageFlags());
                bindingFlags.put(i, spec.bindingFlags());
            }

            VkDescriptorSetLayoutBindingFlagsCreateInfo flagsInfo =
                    VkDescriptorSetLayoutBindingFlagsCreateInfo.calloc(stack)
                            .sType(VK12.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_BINDING_FLAGS_CREATE_INFO)
                            .pBindingFlags(bindingFlags);

            VkDescriptorSetLayoutCreateInfo info = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO)
                    .pNext(flagsInfo)
                    .flags(VK12.VK_DESCRIPTOR_SET_LAYOUT_CREATE_UPDATE_AFTER_BIND_POOL_BIT)
                    .pBindings(bindings);

            LongBuffer pLayout = stack.mallocLong(1);
            int err = VK10.vkCreateDescriptorSetLayout(device, info, null, pLayout);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vkCreateDescriptorSetLayout (bindless set=2) failed with VkResult " + err);
            }
            return pLayout.get(0);
        }
    }

    private static long createPool(VkDevice device, int maxSlots, int maxTierAPools) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorPoolSize.Buffer poolSize = VkDescriptorPoolSize.calloc(1, stack)
                    .type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(totalPoolDescriptorCount(maxSlots, maxTierAPools));
            VkDescriptorPoolCreateInfo info = VkDescriptorPoolCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO)
                    .flags(VK12.VK_DESCRIPTOR_POOL_CREATE_UPDATE_AFTER_BIND_BIT)
                    .maxSets(1)
                    .pPoolSizes(poolSize);

            LongBuffer pPool = stack.mallocLong(1);
            int err = VK10.vkCreateDescriptorPool(device, info, null, pPool);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vkCreateDescriptorPool (bindless set=2) failed with VkResult " + err);
            }
            return pPool.get(0);
        }
    }

    private static long allocateSet(VkDevice device, long pool, long layout) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorSetAllocateInfo info = VkDescriptorSetAllocateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                    .descriptorPool(pool)
                    .pSetLayouts(stack.longs(layout));
            LongBuffer pSet = stack.mallocLong(1);
            int err = VK10.vkAllocateDescriptorSets(device, info, pSet);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vkAllocateDescriptorSets (bindless set=2) failed with VkResult " + err);
            }
            return pSet.get(0);
        }
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("VulkanBindlessDescriptorSet is closed");
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (descriptorPool != 0L) {
            VK10.vkDestroyDescriptorPool(device, descriptorPool, null);
        }
        if (descriptorSetLayout != 0L) {
            VK10.vkDestroyDescriptorSetLayout(device, descriptorSetLayout, null);
        }
    }
}
