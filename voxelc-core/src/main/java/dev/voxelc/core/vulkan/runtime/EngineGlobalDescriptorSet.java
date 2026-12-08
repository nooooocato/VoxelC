package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceKind;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

    /**
     * Pure-Java Set 0 binding specification for headless contract verification.
     *
     * @param binding        zero-based Set 0 binding index in {@code [0, 17]}
     * @param descriptorType Vulkan {@code VkDescriptorType} constant
     * @param stageFlags     Vulkan {@code VkShaderStageFlags} mask
     * @param resource       canonical {@link EngineGraphResource} bound at this slot
     */
    public record BindingSpec(
            int binding,
            int descriptorType,
            int stageFlags,
            EngineGraphResource resource
    ) {
    }

    /**
     * Pure-Java {@code VkDescriptorPoolSize} specification emitted only for descriptor types with
     * strictly positive {@code descriptorCount > 0}.
     */
    public record PoolSizeSpec(int descriptorType, int descriptorCount) {
        public PoolSizeSpec {
            if (descriptorCount <= 0) {
                throw new IllegalArgumentException("VkDescriptorPoolSize descriptorCount must be > 0, got " + descriptorCount);
            }
        }
    }

    /** Abstraction over native Set 0 Vulkan operations for GPU-free unit testing. */
    interface DescriptorOps {
        long createLayout();

        long createPool();

        long[] allocateSets(long pool, long layout);

        void updateDescriptors(
                long dstSet,
                int dirtyMask,
                int dirtyBufCount,
                int dirtyImgCount,
                long[] handles,
                long[] samplers,
                int[] layouts);

        void bindSet0(VkCommandBuffer cmd, long pipelineLayout, long set0);

        void destroy(long pool, long layout);
    }

    private final DescriptorOps ops;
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
        this(new LwjglDescriptorOps(Objects.requireNonNull(device, "device")));
    }

    EngineGlobalDescriptorSet(DescriptorOps ops) {
        this.ops = Objects.requireNonNull(ops, "ops");
        long layoutHandle = 0L;
        long poolHandle = 0L;
        long[] allocatedSets;
        try {
            layoutHandle = ops.createLayout();
            poolHandle = ops.createPool();
            allocatedSets = ops.allocateSets(poolHandle, layoutHandle);
        } catch (RuntimeException ex) {
            ops.destroy(poolHandle, layoutHandle);
            throw ex;
        }
        this.descriptorSetLayout = layoutHandle;
        this.descriptorPool = poolHandle;
        this.sets = allocatedSets;
    }

    /** Returns the deterministic Set 0 specification derived from {@link EngineGraphResource}. */
    public static List<BindingSpec> describeBindings() {
        List<BindingSpec> specs = new ArrayList<>(BINDING_COUNT);
        for (int i = 0; i < BINDING_COUNT; i++) {
            EngineGraphResource res = EngineGraphResource.bySet0Binding(i);
            specs.add(new BindingSpec(i, res.set0VkDescriptorType(), VK10.VK_SHADER_STAGE_COMPUTE_BIT, res));
        }
        return List.copyOf(specs);
    }

    /** Computes dynamic {@code count > 0} {@link PoolSizeSpec} entries for the live Set 0 layout. */
    public static List<PoolSizeSpec> describePoolSizes() {
        return describePoolSizes(describeBindings());
    }

    /**
     * Dynamically counts each Vulkan descriptor type present in {@code bindings} across
     * {@link #TOTAL_SET_SLOTS} sets, emitting only entries with {@code descriptorCount > 0}
     * (satisfying Vulkan VUID-VkDescriptorPoolSize-descriptorCount-00302 across SSBO/UBO/Sampler evolutions).
     */
    public static List<PoolSizeSpec> describePoolSizes(List<BindingSpec> bindings) {
        Objects.requireNonNull(bindings, "bindings");
        Map<Integer, Integer> counts = new LinkedHashMap<>();
        for (BindingSpec spec : bindings) {
            counts.merge(spec.descriptorType(), TOTAL_SET_SLOTS, Integer::sum);
        }
        List<PoolSizeSpec> sizes = new ArrayList<>(counts.size());
        for (Map.Entry<Integer, Integer> entry : counts.entrySet()) {
            if (entry.getValue() > 0) {
                sizes.add(new PoolSizeSpec(entry.getKey(), entry.getValue()));
            }
        }
        return List.copyOf(sizes);
    }

    /**
     * Exhaustively resolves a Set 0 sampled image resource to {@code [imageView, sampler, layout]},
     * rejecting any non-Set-0 or non-image resource instead of silently falling back to lightmap.
     */
    static long[] resolveSet0SamplerHandle(
            EngineGraphResource res,
            long atlasView,
            long atlasSmp,
            long lmView,
            long lmSmp
    ) {
        Objects.requireNonNull(res, "res");
        return switch (res) {
            case BLOCK_ATLAS -> new long[] { atlasView, atlasSmp, VK10.VK_IMAGE_LAYOUT_GENERAL };
            case LIGHTMAP -> new long[] { lmView, lmSmp, VK10.VK_IMAGE_LAYOUT_GENERAL };
            default -> throw new IllegalArgumentException(
                    "Unexpected non-Set-0 sampled image resource in EngineGlobalDescriptorSet: " + res);
        };
    }

    /**
     * Creates a deterministic, Vulkan Spec 14.2.2 layout-compatible Set 0
     * {@code VkDescriptorSetLayout} owned by the caller.
     */
    public static long createLayout(VkDevice device) {
        Objects.requireNonNull(device, "device");
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer bindings =
                    VkDescriptorSetLayoutBinding.calloc(BINDING_COUNT, stack);
            for (int i = 0; i < BINDING_COUNT; i++) {
                EngineGraphResource res = EngineGraphResource.bySet0Binding(i);
                bindings.get(i)
                        .binding(i)
                        .descriptorType(res.set0VkDescriptorType())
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
     * {@code set=0} once for the frame (remaining undisturbed across all 15 compute pipelines per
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
        for (int b = 0; b < BINDING_COUNT; b++) {
            EngineGraphResource res = EngineGraphResource.bySet0Binding(b);
            switch (res) {
                case U_FRAME, U_SHADING, U_SKY_CLOUD, SECTION_ORDER,
                        DYNAMIC_GENERAL_QUADS,
                        QUADS, STATIC_GENERAL_QUADS, STATIC_GENERAL_LOD_SIDECARS,
                        SECTION_METAS, RESERVED_SLOT_9, LIGHT_GRID_WORDS,
                        BIOME_PALETTES, MATERIALS, MATERIAL_VARIANTS,
                        CUTOUT_ALPHA_MASKS, DYNAMIC_ANIM_FRAMES -> {
                    scratchHandles[b] = VulkanFrameDescriptorBinder.resolveBufferHandle(res, ctx, true);
                    scratchSamplers[b] = 0L;
                    scratchLayouts[b] = 0;
                }
                case BLOCK_ATLAS -> {
                    scratchHandles[b] = ctx.atlasView();
                    scratchSamplers[b] = ctx.atlasSmp();
                    scratchLayouts[b] = VK10.VK_IMAGE_LAYOUT_GENERAL;
                }
                case LIGHTMAP -> {
                    scratchHandles[b] = ctx.lmView();
                    scratchSamplers[b] = ctx.lmSmp();
                    scratchLayouts[b] = VK10.VK_IMAGE_LAYOUT_GENERAL;
                }
                case VIS_BUFFER, TILE_COUNTS, TILE_OFFSETS, TILE_CURSORS,
                        TILE_TOTAL_COUNTS, TILE_QUAD_INDICES, ACTIVE_TILE_WORK_LIST, TILE_META,
                        RASTER_QUADS, QUAD_TILE_RECTS, SETUP_COUNT_BUF, INDIRECT_ARGS,
                        OCCLUDED_LIST, OCCLUDED_QUADS, DIAG_COUNTERS,
                        HIZ_PYRAMID, CLOUD_LAYER, OUT_COLOR, OUT_DEPTH,
                        VANILLA_SOLID_COLOR, VANILLA_SOLID_DEPTH ->
                        throw new IllegalStateException("Non-Set-0 resource registered in Set 0 catalog: " + res);
            }
        }
        applyDirtyTrackingAndBind(
                cmd, pipelineLayout, uniformSlot, isHand, scratchHandles, scratchSamplers, scratchLayouts);
    }

    int applyDirtyTrackingAndBind(
            VkCommandBuffer cmd,
            long pipelineLayout,
            int uniformSlot,
            boolean isHand,
            long[] handles,
            long[] samplers,
            int[] layouts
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
            if (prevHandles[b] != handles[b] || prevSamplers[b] != samplers[b] || prevLayouts[b] != layouts[b]) {
                dirtyMask |= (1 << b);
                if (res.kind() == ResourceKind.BUFFER) {
                    dirtyBufCount++;
                } else {
                    dirtyImgCount++;
                }
            }
        }

        long set0 = sets[slotIdx];
        if (dirtyMask != 0) {
            ops.updateDescriptors(set0, dirtyMask, dirtyBufCount, dirtyImgCount, handles, samplers, layouts);
            for (int b = 0; b < BINDING_COUNT; b++) {
                if ((dirtyMask & (1 << b)) != 0) {
                    prevHandles[b] = handles[b];
                    prevSamplers[b] = samplers[b];
                    prevLayouts[b] = layouts[b];
                }
            }
        }
        ops.bindSet0(cmd, pipelineLayout, set0);
        return dirtyMask;
    }

    private static long createPool(VkDevice device) {
        List<PoolSizeSpec> specs = describePoolSizes();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(specs.size(), stack);
            for (int i = 0; i < specs.size(); i++) {
                PoolSizeSpec spec = specs.get(i);
                poolSizes.get(i)
                        .type(spec.descriptorType())
                        .descriptorCount(spec.descriptorCount());
            }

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

    private static final class LwjglDescriptorOps implements DescriptorOps {
        private final VkDevice device;

        private LwjglDescriptorOps(VkDevice device) {
            this.device = device;
        }

        @Override
        public long createLayout() {
            return EngineGlobalDescriptorSet.createLayout(device);
        }

        @Override
        public long createPool() {
            return EngineGlobalDescriptorSet.createPool(device);
        }

        @Override
        public long[] allocateSets(long pool, long layout) {
            return EngineGlobalDescriptorSet.allocateSets(device, pool, layout);
        }

        @Override
        public void updateDescriptors(
                long dstSet,
                int dirtyMask,
                int dirtyBufCount,
                int dirtyImgCount,
                long[] handles,
                long[] samplers,
                int[] layouts
        ) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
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
                    if (res.kind() == ResourceKind.BUFFER) {
                        bufInfos.get(bufCursor).set(handles[b], 0L, VK10.VK_WHOLE_SIZE);
                        writes.get(wIdx)
                                .sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                                .dstSet(dstSet)
                                .dstBinding(b)
                                .descriptorCount(1)
                                .descriptorType(res.set0VkDescriptorType())
                                .pBufferInfo(bufInfos.slice(bufCursor, 1));
                        bufCursor++;
                    } else {
                        imgInfos.get(imgCursor).set(samplers[b], handles[b], layouts[b]);
                        writes.get(wIdx)
                                .sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                                .dstSet(dstSet)
                                .dstBinding(b)
                                .descriptorCount(1)
                                .descriptorType(res.set0VkDescriptorType())
                                .pImageInfo(imgInfos.slice(imgCursor, 1));
                        imgCursor++;
                    }
                    wIdx++;
                }
                VK10.vkUpdateDescriptorSets(device, writes, null);
            }
        }

        @Override
        public void bindSet0(VkCommandBuffer cmd, long pipelineLayout, long set0) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VK10.vkCmdBindDescriptorSets(
                        cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0, stack.longs(set0), null);
            }
        }

        @Override
        public void destroy(long pool, long layout) {
            if (pool != 0L) {
                VK10.vkDestroyDescriptorPool(device, pool, null);
            }
            if (layout != 0L) {
                VK10.vkDestroyDescriptorSetLayout(device, layout, null);
            }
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
        ops.destroy(descriptorPool, descriptorSetLayout);
    }
}
