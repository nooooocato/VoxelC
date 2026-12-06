package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceKind;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

/**
 * Owns the persistent read-only global descriptor set ({@code set=0}, 18 fixed bindings derived
 * from {@link EngineGraphResource#bySet0Binding(int)}):
 * <ul>
 *   <li>{@code 0..3}: Triple-buffered per-frame rings ({@code uFrame}, {@code uShading},
 *       {@code uSkyCloud}, {@code uSectionOrder})</li>
 *   <li>{@code 4}: Stream 2 dynamic quads ({@code uDynamicGeneralQuads})</li>
 *   <li>{@code 5..15}: 11 persistent {@code ArenaPoolId} SSBOs</li>
 *   <li>{@code 16..17}: Global external samplers ({@code uBlockAtlas}, {@code uLightmap})</li>
 * </ul>
 *
 * <p>Allocates triple-buffered {@code worldSets[3]} and {@code handSets[3]} from a dedicated
 * {@code VkDescriptorPool}. Per-slot dirty tracking issues a single batched
 * {@code vkUpdateDescriptorSets} only when backing handles change, achieving zero host descriptor
 * updates and zero heap allocations in steady state.
 */
public final class EngineGlobalDescriptorSet implements AutoCloseable {

    /** Number of fixed Set 0 bindings ({@code 0..17}). */
    public static final int BINDING_COUNT = EngineGraphResource.SET0_BINDING_COUNT;

    /** Total pre-allocated sets: 3 world ring slots + 3 hand ring slots. */
    public static final int TOTAL_SET_SLOTS = VmaVulkanRuntime.BAR_RING_SLOTS * 2;

    /** Pure-Java Set 0 binding specification for headless contract verification. */
    public record BindingSpec(
            int binding,
            int descriptorType,
            int stageFlags,
            EngineGraphResource resource
    ) {
    }

    private final VkDevice device;
    private final long descriptorSetLayout;
    private final long descriptorPool;
    private final long[] sets;
    private final long[][] cachedHandles = new long[TOTAL_SET_SLOTS][BINDING_COUNT];
    private final long[][] cachedSamplers = new long[TOTAL_SET_SLOTS][BINDING_COUNT];
    private final int[][] cachedLayouts = new int[TOTAL_SET_SLOTS][BINDING_COUNT];
    private final long[] scratchHandles = new long[BINDING_COUNT];
    private final long[] scratchSamplers = new long[BINDING_COUNT];
    private final int[] scratchLayouts = new int[BINDING_COUNT];
    private boolean closed;

    /** Creates the Set 0 layout, dedicated descriptor pool, and 6 triple-buffered sets (world + hand). */
    public EngineGlobalDescriptorSet(VkDevice device) {
        this.device = Objects.requireNonNull(device, "device");
        long layoutHandle = 0L;
        long poolHandle = 0L;
        long[] allocatedSets;
        try {
            layoutHandle = createLayout(device);
            poolHandle = createPool(device);
            allocatedSets = allocateSets(device, poolHandle, layoutHandle);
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
        this.sets = allocatedSets;
    }

    /** Returns the deterministic 18-binding Set 0 specification derived from {@link EngineGraphResource}. */
    public static List<BindingSpec> describeBindings() {
        List<BindingSpec> specs = new ArrayList<>(BINDING_COUNT);
        for (int i = 0; i < BINDING_COUNT; i++) {
            EngineGraphResource res = EngineGraphResource.bySet0Binding(i);
            int vkType = res.kind() == ResourceKind.BUFFER
                    ? VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
                    : VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
            specs.add(new BindingSpec(i, vkType, VK10.VK_SHADER_STAGE_COMPUTE_BIT, res));
        }
        return List.copyOf(specs);
    }

    /**
     * Creates a deterministic, Vulkan Spec 14.2.2 layout-compatible 18-binding Set 0
     * {@code VkDescriptorSetLayout} owned by the caller.
     */
    public static long createLayout(VkDevice device) {
        Objects.requireNonNull(device, "device");
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer bindings =
                    VkDescriptorSetLayoutBinding.calloc(BINDING_COUNT, stack);
            for (int i = 0; i < BINDING_COUNT; i++) {
                EngineGraphResource res = EngineGraphResource.bySet0Binding(i);
                int vkType = res.kind() == ResourceKind.BUFFER
                        ? VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
                        : VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
                bindings.get(i)
                        .binding(i)
                        .descriptorType(vkType)
                        .descriptorCount(1)
                        .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            }
            VkDescriptorSetLayoutCreateInfo info = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO)
                    .pBindings(bindings);
            LongBuffer pLayout = stack.mallocLong(1);
            int err = VK10.vkCreateDescriptorSetLayout(device, info, null, pLayout);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException(
                        "vkCreateDescriptorSetLayout (global set=0) failed with VkResult " + err);
            }
            return pLayout.get(0);
        }
    }

    /** @return native {@code VkDescriptorSetLayout} handle for {@code set=0}. */
    public long descriptorSetLayout() {
        ensureOpen();
        return descriptorSetLayout;
    }

    /**
     * Performs zero-allocation dirty checking against the cached descriptors for {@code (isHand, slot)},
     * issues a single batched {@code vkUpdateDescriptorSets} if any binding changed, and binds
     * {@code set=0} once for the frame (remaining undisturbed across all 14 compute pipelines per
     * Vulkan Spec 14.2.2).
     */
    void updateAndBind(
            VkCommandBuffer cmd,
            long pipelineLayout,
            int uniformSlot,
            boolean isHand,
            VulkanFrameExecutor.FrameRecordContext ctx
    ) {
        ensureOpen();
        int slotIdx = (isHand ? VmaVulkanRuntime.BAR_RING_SLOTS : 0)
                + Math.floorMod(uniformSlot, VmaVulkanRuntime.BAR_RING_SLOTS);
        long[] prevHandles = cachedHandles[slotIdx];
        long[] prevSamplers = cachedSamplers[slotIdx];
        int[] prevLayouts = cachedLayouts[slotIdx];

        int dirtyMask = 0;
        int dirtyBufCount = 0;
        int dirtyImgCount = 0;
        for (int b = 0; b < BINDING_COUNT; b++) {
            EngineGraphResource res = EngineGraphResource.bySet0Binding(b);
            long handle;
            long sampler = 0L;
            int layout = 0;
            if (res.kind() == ResourceKind.BUFFER) {
                handle = VulkanFrameDescriptorBinder.resolveBufferHandle(res, ctx, true);
            } else if (res == EngineGraphResource.BLOCK_ATLAS) {
                handle = ctx.atlasView();
                sampler = ctx.atlasSmp();
                layout = VulkanFrameDescriptorBinder.externalSamplerLayout(
                        ctx.atlasUsesHiZFallback(), VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            } else {
                handle = ctx.lmView();
                sampler = ctx.lmSmp();
                layout = VulkanFrameDescriptorBinder.externalSamplerLayout(
                        ctx.lightmapUsesHiZFallback(), VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            }
            scratchHandles[b] = handle;
            scratchSamplers[b] = sampler;
            scratchLayouts[b] = layout;
            if (prevHandles[b] != handle || prevSamplers[b] != sampler || prevLayouts[b] != layout) {
                dirtyMask |= (1 << b);
                if (res.kind() == ResourceKind.BUFFER) {
                    dirtyBufCount++;
                } else {
                    dirtyImgCount++;
                }
            }
        }

        long set0 = sets[slotIdx];
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (dirtyMask != 0) {
                int totalDirty = dirtyBufCount + dirtyImgCount;
                VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(totalDirty, stack);
                VkDescriptorBufferInfo.Buffer bufInfos = dirtyBufCount > 0
                        ? VkDescriptorBufferInfo.calloc(dirtyBufCount, stack) : null;
                VkDescriptorImageInfo.Buffer imgInfos = dirtyImgCount > 0
                        ? VkDescriptorImageInfo.calloc(dirtyImgCount, stack) : null;

                int wIdx = 0;
                int bufCursor = 0;
                int imgCursor = 0;
                for (int b = 0; b < BINDING_COUNT; b++) {
                    if ((dirtyMask & (1 << b)) == 0) {
                        continue;
                    }
                    EngineGraphResource res = EngineGraphResource.bySet0Binding(b);
                    long h = scratchHandles[b];
                    long smp = scratchSamplers[b];
                    int lay = scratchLayouts[b];
                    if (res.kind() == ResourceKind.BUFFER) {
                        bufInfos.get(bufCursor).set(h, 0L, VK10.VK_WHOLE_SIZE);
                        writes.get(wIdx)
                                .sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                                .dstSet(set0)
                                .dstBinding(b)
                                .descriptorCount(1)
                                .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                                .pBufferInfo(bufInfos.slice(bufCursor, 1));
                        bufCursor++;
                    } else {
                        imgInfos.get(imgCursor).set(smp, h, lay);
                        writes.get(wIdx)
                                .sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                                .dstSet(set0)
                                .dstBinding(b)
                                .descriptorCount(1)
                                .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                                .pImageInfo(imgInfos.slice(imgCursor, 1));
                        imgCursor++;
                    }
                    prevHandles[b] = h;
                    prevSamplers[b] = smp;
                    prevLayouts[b] = lay;
                    wIdx++;
                }
                VK10.vkUpdateDescriptorSets(device, writes, null);
            }

            VK10.vkCmdBindDescriptorSets(
                    cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0, stack.longs(set0), null);
        }
    }

    private static long createPool(VkDevice device) {
        int ssboPerSet = 0;
        int samplerPerSet = 0;
        for (int i = 0; i < BINDING_COUNT; i++) {
            if (EngineGraphResource.bySet0Binding(i).kind() == ResourceKind.BUFFER) {
                ssboPerSet++;
            } else {
                samplerPerSet++;
            }
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(2, stack);
            poolSizes.get(0)
                    .type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                    .descriptorCount(ssboPerSet * TOTAL_SET_SLOTS);
            poolSizes.get(1)
                    .type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(samplerPerSet * TOTAL_SET_SLOTS);

            VkDescriptorPoolCreateInfo info = VkDescriptorPoolCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO)
                    .maxSets(TOTAL_SET_SLOTS)
                    .pPoolSizes(poolSizes);
            LongBuffer pPool = stack.mallocLong(1);
            int err = VK10.vkCreateDescriptorPool(device, info, null, pPool);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException(
                        "vkCreateDescriptorPool (global set=0) failed with VkResult " + err);
            }
            return pPool.get(0);
        }
    }

    private static long[] allocateSets(VkDevice device, long pool, long layout) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer layouts = stack.mallocLong(TOTAL_SET_SLOTS);
            for (int i = 0; i < TOTAL_SET_SLOTS; i++) {
                layouts.put(i, layout);
            }
            VkDescriptorSetAllocateInfo info = VkDescriptorSetAllocateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                    .descriptorPool(pool)
                    .pSetLayouts(layouts);
            LongBuffer pSets = stack.mallocLong(TOTAL_SET_SLOTS);
            int err = VK10.vkAllocateDescriptorSets(device, info, pSets);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException(
                        "vkAllocateDescriptorSets (global set=0) failed with VkResult " + err);
            }
            long[] out = new long[TOTAL_SET_SLOTS];
            for (int i = 0; i < TOTAL_SET_SLOTS; i++) {
                out[i] = pSets.get(i);
            }
            return out;
        }
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("EngineGlobalDescriptorSet is closed");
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
