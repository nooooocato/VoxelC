package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.PipelineExecutableReport;
import dev.voxelc.compiler.cache.ShaderArtifactCache;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceProber;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.compute.DescriptorPlan;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongConsumer;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPipelineCacheCreateInfo;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageRequiredSubgroupSizeCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkSpecializationInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Builds and owns native Vulkan compute pipelines ({@code VkShaderModule}, Set 1 push-descriptor
 * {@code VkDescriptorSetLayout}, 2/3-Set {@code VkPipelineLayout}, and {@code VkPipeline}) for all
 * 17 {@link ComputePassId}s from compiled SPIR-V 1.5 bytecode.
 *
 * <p>All 17 pipeline layouts share identically defined Set 0 ({@link EngineGlobalDescriptorSet})
 * and a uniform {@value #CANONICAL_PUSH_CONSTANT_BYTES}-byte {@code VkPushConstantRange} so binding
 * Set 0 once per frame remains valid across all compute pipeline switches per Vulkan Spec 14.2.2.
 * Per-pass transient push descriptors live at Set 1 (unpolluted by {@code UPDATE_AFTER_BIND}),
 * while Set 2 ({@link VulkanBindlessDescriptorSet}) is attached selectively only to passes where
 * {@link DescriptorPlan#usesBindless()} is {@code true}.
 */
public final class VulkanComputePipelineSet implements AutoCloseable {

    /**
     * Canonical push constant range size shared by all compute pipeline layouts for Set 0
     * compatibility.
     */
    public static final int CANONICAL_PUSH_CONSTANT_BYTES = 24;

    private static final Logger LOGGER = LoggerFactory.getLogger("voxelc");

    /** Abstraction over {@code VkPipelineCache} native calls for headless unit testing. */
    interface PipelineCacheOps {
        long createPipelineCache(byte[] initialData);

        byte[] getPipelineCacheData(long cacheHandle);

        void destroyPipelineCache(long cacheHandle);
    }

    /**
     * Native Vulkan {@link PassPipeline} handles for one compiled compute pass.
     *
     * @param passId compute pass identifier
     * @param shaderModule native {@code VkShaderModule} handle
     * @param descriptorSetLayout native Set 1 push-descriptor {@code VkDescriptorSetLayout} handle
     * @param pipelineLayout native {@code VkPipelineLayout} handle
     * @param pipeline native {@code VkPipeline} handle
     */
    public record PassPipeline(
            ComputePassId passId,
            long shaderModule,
            long descriptorSetLayout,
            long pipelineLayout,
            long pipeline) {}

    private final VkDevice device;
    private final Map<ComputePassId, PassPipeline> pipelines = new EnumMap<>(ComputePassId.class);
    private final Map<Integer, PassPipeline> translucentDebugModeVariants = new HashMap<>();
    private final SpecializationConstants baseSpecializationConstants;
    private final boolean subgroupSizeControlEnabled;
    private final int minSubgroupSize;
    private final int maxSubgroupSize;
    private final long ownedSet0Layout;
    private String translucentEntryPoint;
    private int publishedIsaPassCount;
    private boolean closed;

    /**
     * Compiles native Vulkan compute pipelines for every pass in {@code spirvByPass}.
     *
     * @param device active Vulkan 1.2+ logical device
     * @param spirvByPass map containing SPIR-V 1.5 bytecode for all 17 {@link ComputePassId}s
     * @param bindlessSet2Layout optional {@code set=2} bindless {@code VkDescriptorSetLayout}
     *     ({@code 0L} if unused)
     * @param subgroupSizeControlEnabled whether Wave32 subgroup size control is enabled on the
     *     device
     */
    public VulkanComputePipelineSet(
            VkDevice device,
            Map<ComputePassId, byte[]> spirvByPass,
            long bindlessSet2Layout,
            boolean subgroupSizeControlEnabled) {
        this(device, spirvByPass, bindlessSet2Layout, subgroupSizeControlEnabled, 32, 32);
    }

    /**
     * Compiles native Vulkan compute pipelines for every pass in {@code spirvByPass}, gating {@code
     * requiredSubgroupSize(32)} by the physical device's {@code [minSubgroupSize,
     * maxSubgroupSize]}.
     *
     * @param device active Vulkan 1.2+ logical device
     * @param spirvByPass map containing SPIR-V 1.5 bytecode for all 17 {@link ComputePassId}s
     * @param bindlessSet2Layout optional {@code set=2} bindless {@code VkDescriptorSetLayout}
     *     ({@code 0L} if unused)
     * @param subgroupSizeControlEnabled whether subgroup size control is enabled on the device
     * @param minSubgroupSize minimum supported subgroup size from device properties
     * @param maxSubgroupSize maximum supported subgroup size from device properties
     */
    public VulkanComputePipelineSet(
            VkDevice device,
            Map<ComputePassId, byte[]> spirvByPass,
            long bindlessSet2Layout,
            boolean subgroupSizeControlEnabled,
            int minSubgroupSize,
            int maxSubgroupSize) {
        this(
                device,
                spirvByPass,
                bindlessSet2Layout,
                subgroupSizeControlEnabled,
                minSubgroupSize,
                maxSubgroupSize,
                null,
                null);
    }

    /**
     * Compiles native Vulkan compute pipelines for every pass in {@code spirvByPass}, optionally
     * warming and persisting a Vulkan {@code VkPipelineCache} via {@code artifactCache}.
     *
     * @param device active Vulkan 1.2+ logical device
     * @param spirvByPass map containing SPIR-V 1.5 bytecode for all 17 {@link ComputePassId}s
     * @param bindlessSet2Layout optional {@code set=2} bindless {@code VkDescriptorSetLayout}
     *     ({@code 0L} if unused)
     * @param subgroupSizeControlEnabled whether subgroup size control is enabled on the device
     * @param minSubgroupSize minimum supported subgroup size from device properties
     * @param maxSubgroupSize maximum supported subgroup size from device properties
     * @param artifactCache optional disk cache for {@code VkPipelineCache} persistence
     * @param pipelineCacheKey hardware/driver identity key for {@code artifactCache}
     */
    public VulkanComputePipelineSet(
            VkDevice device,
            Map<ComputePassId, byte[]> spirvByPass,
            long bindlessSet2Layout,
            boolean subgroupSizeControlEnabled,
            int minSubgroupSize,
            int maxSubgroupSize,
            ShaderArtifactCache artifactCache,
            String pipelineCacheKey) {
        this(
                device,
                spirvByPass,
                bindlessSet2Layout,
                subgroupSizeControlEnabled,
                minSubgroupSize,
                maxSubgroupSize,
                artifactCache,
                pipelineCacheKey,
                SpecializationConstants.DEFAULT);
    }

    /**
     * Compiles native Vulkan compute pipelines for every pass in {@code spirvByPass}, optionally
     * warming and persisting a Vulkan {@code VkPipelineCache} via {@code artifactCache} and binding
     * Tier B {@link SpecializationConstants}.
     *
     * @param device active Vulkan 1.2+ logical device
     * @param spirvByPass map containing SPIR-V 1.5 bytecode for all 17 {@link ComputePassId}s
     * @param bindlessSet2Layout optional {@code set=2} bindless {@code VkDescriptorSetLayout}
     *     ({@code 0L} if unused)
     * @param subgroupSizeControlEnabled whether subgroup size control is enabled on the device
     * @param minSubgroupSize minimum supported subgroup size from device properties
     * @param maxSubgroupSize maximum supported subgroup size from device properties
     * @param artifactCache optional disk cache for {@code VkPipelineCache} persistence
     * @param pipelineCacheKey hardware/driver identity key for {@code artifactCache}
     * @param specializationConstants Tier B scalar specialization constants
     */
    public VulkanComputePipelineSet(
            VkDevice device,
            Map<ComputePassId, byte[]> spirvByPass,
            long bindlessSet2Layout,
            boolean subgroupSizeControlEnabled,
            int minSubgroupSize,
            int maxSubgroupSize,
            ShaderArtifactCache artifactCache,
            String pipelineCacheKey,
            SpecializationConstants specializationConstants) {
        this(
                device,
                spirvByPass,
                0L,
                bindlessSet2Layout,
                subgroupSizeControlEnabled,
                minSubgroupSize,
                maxSubgroupSize,
                artifactCache,
                pipelineCacheKey,
                specializationConstants);
    }

    /**
     * Compiles native Vulkan compute pipelines for all 17 {@link ComputePassId}s using the
     * descriptor layout {@code [set0GlobalLayout, set1PushLayout]} (or {@code [set0GlobalLayout,
     * set1PushLayout, bindlessSet2Layout]} when {@link DescriptorPlan#usesBindless()} is {@code
     * true}).
     *
     * @param set0GlobalLayout optional shared Set 0 layout ({@code 0L} creates an owned
     *     layout-compatible copy)
     */
    public VulkanComputePipelineSet(
            VkDevice device,
            Map<ComputePassId, byte[]> spirvByPass,
            long set0GlobalLayout,
            long bindlessSet2Layout,
            boolean subgroupSizeControlEnabled,
            int minSubgroupSize,
            int maxSubgroupSize,
            ShaderArtifactCache artifactCache,
            String pipelineCacheKey,
            SpecializationConstants specializationConstants) {
        this.device = Objects.requireNonNull(device, "device");
        Objects.requireNonNull(spirvByPass, "spirvByPass");
        SpecializationConstants resolvedSpec =
                specializationConstants != null
                        ? specializationConstants
                        : SpecializationConstants.DEFAULT;
        this.baseSpecializationConstants = resolvedSpec;
        this.subgroupSizeControlEnabled = subgroupSizeControlEnabled;
        this.minSubgroupSize = minSubgroupSize;
        this.maxSubgroupSize = maxSubgroupSize;

        long createdSet0 =
                set0GlobalLayout == 0L ? EngineGlobalDescriptorSet.createLayout(device) : 0L;
        this.ownedSet0Layout = createdSet0;
        final long finalSet0 = set0GlobalLayout != 0L ? set0GlobalLayout : createdSet0;

        List<PipelineExecutableReport> collectedIsaReports = new ArrayList<>();
        try {
            withPipelineCache(
                    artifactCache,
                    pipelineCacheKey,
                    new LwjglPipelineCacheOps(device),
                    pipelineCache -> {
                        for (ComputePassId passId : ComputePassId.values()) {
                            byte[] spirv = spirvByPass.get(passId);
                            if (spirv == null || spirv.length == 0) {
                                throw new IllegalArgumentException(
                                        "Missing SPIR-V bytecode for pass " + passId);
                            }
                            pipelines.put(
                                    passId,
                                    createPassPipeline(
                                            passId,
                                            spirv,
                                            finalSet0,
                                            bindlessSet2Layout,
                                            subgroupSizeControlEnabled,
                                            minSubgroupSize,
                                            maxSubgroupSize,
                                            pipelineCache,
                                            resolvedSpec,
                                            collectedIsaReports));
                        }
                    });
            if (DiagnosticsSpi.isShaderIsaInspectionEnabled()) {
                var sink = DiagnosticsSpi.shaderInspectionSink();
                sink.clearReports();
                for (PipelineExecutableReport report : collectedIsaReports) {
                    sink.publishReport(report);
                }
            }
        } catch (RuntimeException ex) {
            close();
            throw ex;
        }
    }

    /**
     * Returns a {@code VkPipelineLayout} compatible with all 17 compute passes for Set 0, used for
     * binding {@link EngineGlobalDescriptorSet} once per frame.
     */
    public long globalPipelineLayout() {
        return get(ComputePassId.CLEAR).pipelineLayout();
    }

    /**
     * Returns the number of compute passes whose ISA/statistics reports were published during this
     * pipeline set's construction ({@code 0} when shader ISA inspection is disabled or
     * unsupported).
     *
     * @return refreshed ISA pass count
     */
    public int publishedIsaPassCount() {
        return publishedIsaPassCount;
    }

    /**
     * Returns the compiled {@link PassPipeline} for {@code passId}.
     *
     * @param passId compute pass identifier
     * @return compiled {@link PassPipeline}
     */
    public PassPipeline get(ComputePassId passId) {
        if (closed) {
            throw new IllegalStateException("VulkanComputePipelineSet is closed");
        }
        PassPipeline p = pipelines.get(passId);
        if (p == null) {
            throw new IllegalStateException("Pipeline not built for " + passId);
        }
        return p;
    }

    /**
     * Returns the compiled {@link PassPipeline} for {@code passId} specialized for {@code
     * effectiveShaderModeId}.
     *
     * <p>Zero-allocation O(1) fast-path for all production {@code SHADED (5)} frames and all passes
     * other than {@link ComputePassId#RASTER_TRANSLUCENT}; lazily specializes and caches F8
     * debug-mode variants of {@code RASTER_TRANSLUCENT} directly from its existing {@code
     * VkShaderModule} with zero Slang recompile.
     */
    public PassPipeline getForMode(ComputePassId passId, int effectiveShaderModeId) {
        PassPipeline base = get(passId);
        if (passId != ComputePassId.RASTER_TRANSLUCENT
                || effectiveShaderModeId == baseSpecializationConstants.debugViewMode()
                || translucentEntryPoint == null) {
            return base;
        }
        synchronized (translucentDebugModeVariants) {
            PassPipeline cached = translucentDebugModeVariants.get(effectiveShaderModeId);
            if (cached != null) {
                return cached;
            }
            SpecializationConstants modeSpec =
                    baseSpecializationConstants.withDebugViewMode(effectiveShaderModeId);
            long specializedPipeline =
                    createComputePipeline(
                            ComputePassId.RASTER_TRANSLUCENT,
                            translucentEntryPoint,
                            base.shaderModule(),
                            base.pipelineLayout(),
                            null,
                            subgroupSizeControlEnabled,
                            minSubgroupSize,
                            maxSubgroupSize,
                            VK10.VK_NULL_HANDLE,
                            modeSpec,
                            null);
            PassPipeline variant =
                    new PassPipeline(
                            ComputePassId.RASTER_TRANSLUCENT,
                            base.shaderModule(),
                            base.descriptorSetLayout(),
                            base.pipelineLayout(),
                            specializedPipeline);
            translucentDebugModeVariants.put(effectiveShaderModeId, variant);
            return variant;
        }
    }

    private PassPipeline createPassPipeline(
            ComputePassId passId,
            byte[] spirv,
            long set0GlobalLayout,
            long bindlessSet2Layout,
            boolean subgroupSizeControlEnabled,
            int minSubgroupSize,
            int maxSubgroupSize,
            long pipelineCache,
            SpecializationConstants specializationConstants,
            List<PipelineExecutableReport> collectedIsaReports) {
        String spirvEntryPoint = extractSpirvEntryPointName(spirv, passId.entryPoint());
        if (passId == ComputePassId.RASTER_TRANSLUCENT) {
            this.translucentEntryPoint = spirvEntryPoint;
        }
        DescriptorPlan plan = passId.descriptorPlan();
        long shaderModule = 0L;
        long set1PushLayout = 0L;
        long pipelineLayout = 0L;
        try {
            shaderModule = createShaderModule(spirv);
            set1PushLayout = createPushDescriptorSetLayout(plan);
            pipelineLayout =
                    createPipelineLayout(
                            plan, set0GlobalLayout, set1PushLayout, bindlessSet2Layout);
            long pipeline =
                    createComputePipeline(
                            passId,
                            spirvEntryPoint,
                            shaderModule,
                            pipelineLayout,
                            spirv,
                            subgroupSizeControlEnabled,
                            minSubgroupSize,
                            maxSubgroupSize,
                            pipelineCache,
                            specializationConstants,
                            collectedIsaReports);
            return new PassPipeline(passId, shaderModule, set1PushLayout, pipelineLayout, pipeline);
        } catch (RuntimeException ex) {
            if (pipelineLayout != 0L) {
                VK10.vkDestroyPipelineLayout(device, pipelineLayout, null);
            }
            if (set1PushLayout != 0L) {
                VK10.vkDestroyDescriptorSetLayout(device, set1PushLayout, null);
            }
            if (shaderModule != 0L) {
                VK10.vkDestroyShaderModule(device, shaderModule, null);
            }
            throw ex;
        }
    }

    private long createShaderModule(byte[] spirv) {
        ByteBuffer code = MemoryUtil.memAlloc(spirv.length);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            code.put(spirv).flip();
            VkShaderModuleCreateInfo info =
                    VkShaderModuleCreateInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO)
                            .pCode(code);
            LongBuffer pModule = stack.mallocLong(1);
            int err = VK10.vkCreateShaderModule(device, info, null, pModule);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vkCreateShaderModule failed with VkResult " + err);
            }
            return pModule.get(0);
        } finally {
            MemoryUtil.memFree(code);
        }
    }

    private long createPushDescriptorSetLayout(DescriptorPlan plan) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            List<DescriptorPlan.DescriptorBinding> bindings = plan.bindings();
            VkDescriptorSetLayoutBinding.Buffer vkBindings =
                    VkDescriptorSetLayoutBinding.calloc(bindings.size(), stack);
            for (int i = 0; i < bindings.size(); i++) {
                DescriptorPlan.DescriptorBinding b = bindings.get(i);
                vkBindings
                        .get(i)
                        .binding(b.binding())
                        .descriptorType(b.type().vkDescriptorType())
                        .descriptorCount(1)
                        .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
            }
            VkDescriptorSetLayoutCreateInfo info =
                    VkDescriptorSetLayoutCreateInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO)
                            .flags(
                                    KHRPushDescriptor
                                            .VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR)
                            .pBindings(vkBindings);
            LongBuffer pLayout = stack.mallocLong(1);
            int err = VK10.vkCreateDescriptorSetLayout(device, info, null, pLayout);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException(
                        "vkCreateDescriptorSetLayout failed with VkResult " + err);
            }
            return pLayout.get(0);
        }
    }

    private long createPipelineLayout(
            DescriptorPlan plan,
            long set0GlobalLayout,
            long set1PushLayout,
            long bindlessSet2Layout) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            boolean attachBindlessSet2 = plan.usesBindless() && bindlessSet2Layout != 0L;
            LongBuffer pSetLayouts =
                    attachBindlessSet2
                            ? stack.longs(set0GlobalLayout, set1PushLayout, bindlessSet2Layout)
                            : stack.longs(set0GlobalLayout, set1PushLayout);
            VkPushConstantRange.Buffer pushRanges =
                    VkPushConstantRange.calloc(1, stack)
                            .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                            .offset(0)
                            .size(CANONICAL_PUSH_CONSTANT_BYTES);

            VkPipelineLayoutCreateInfo info =
                    VkPipelineLayoutCreateInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
                            .pSetLayouts(pSetLayouts)
                            .pPushConstantRanges(pushRanges);
            LongBuffer pLayout = stack.mallocLong(1);
            int err = VK10.vkCreatePipelineLayout(device, info, null, pLayout);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException(
                        "vkCreatePipelineLayout failed with VkResult " + err);
            }
            return pLayout.get(0);
        }
    }

    private long createComputePipeline(
            ComputePassId passId,
            String entryPointName,
            long shaderModule,
            long pipelineLayout,
            byte[] spirv,
            boolean subgroupSizeControlEnabled,
            int minSubgroupSize,
            int maxSubgroupSize,
            long pipelineCache,
            SpecializationConstants specializationConstants,
            List<PipelineExecutableReport> collectedIsaReports) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSpecializationInfo specInfo = specializationConstants.toVkSpecializationInfo(stack);
            VkPipelineShaderStageCreateInfo stage =
                    VkPipelineShaderStageCreateInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                            .stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                            .module(shaderModule)
                            .pName(stack.UTF8(entryPointName))
                            .pSpecializationInfo(specInfo);

            if (shouldRequireSubgroupSize32(
                    passId, subgroupSizeControlEnabled, minSubgroupSize, maxSubgroupSize)) {
                VkPipelineShaderStageRequiredSubgroupSizeCreateInfo subgroupInfo =
                        VkPipelineShaderStageRequiredSubgroupSizeCreateInfo.calloc(stack)
                                .sType(
                                        VK13.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_REQUIRED_SUBGROUP_SIZE_CREATE_INFO)
                                .requiredSubgroupSize(32);
                stage.pNext(subgroupInfo);
            }

            boolean isaEnabled = DiagnosticsSpi.isShaderIsaInspectionEnabled();
            boolean isaExtSupported =
                    device.getCapabilities().VK_KHR_pipeline_executable_properties;
            int createFlags =
                    PipelineExecutableInspector.resolvePipelineCreateFlags(
                            isaEnabled, isaExtSupported);

            VkComputePipelineCreateInfo.Buffer info =
                    VkComputePipelineCreateInfo.calloc(1, stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO)
                            .flags(createFlags)
                            .stage(stage)
                            .layout(pipelineLayout);

            long effectiveCache = createFlags != 0 ? VK10.VK_NULL_HANDLE : pipelineCache;
            LongBuffer pPipeline = stack.mallocLong(1);
            int err = VK10.vkCreateComputePipelines(device, effectiveCache, info, null, pPipeline);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException(
                        "vkCreateComputePipelines failed for " + passId + " with VkResult " + err);
            }
            long pipeline = pPipeline.get(0);
            VulkanDebugUtils.namePipeline(device, pipeline, "pipeline/" + passId.name());
            if (collectedIsaReports != null && spirv != null) {
                try {
                    List<PipelineExecutableReport> passReports =
                            PipelineExecutableInspector.captureReportsIfEnabled(
                                    device, passId, pipeline, spirv, isaExtSupported);
                    if (!passReports.isEmpty()) {
                        collectedIsaReports.addAll(passReports);
                        publishedIsaPassCount++;
                    }
                } catch (RuntimeException ex) {
                    VK10.vkDestroyPipeline(device, pipeline, null);
                    throw ex;
                }
            }
            return pipeline;
        }
    }

    static long withPipelineCache(
            ShaderArtifactCache artifactCache,
            String pipelineCacheKey,
            PipelineCacheOps ops,
            LongConsumer pipelineBuilder) {
        Objects.requireNonNull(ops, "ops");
        Objects.requireNonNull(pipelineBuilder, "pipelineBuilder");
        if (artifactCache == null || pipelineCacheKey == null || pipelineCacheKey.isBlank()) {
            pipelineBuilder.accept(VK10.VK_NULL_HANDLE);
            return VK10.VK_NULL_HANDLE;
        }
        byte[] initialData = artifactCache.loadPipelineCache(pipelineCacheKey).orElse(null);
        long cacheHandle = VK10.VK_NULL_HANDLE;
        try {
            cacheHandle = createPipelineCacheWithFallback(ops, initialData);
            pipelineBuilder.accept(cacheHandle);
            if (cacheHandle != VK10.VK_NULL_HANDLE) {
                byte[] updated = ops.getPipelineCacheData(cacheHandle);
                if (updated != null && updated.length > 0) {
                    try {
                        artifactCache.storePipelineCache(pipelineCacheKey, updated);
                    } catch (IOException ex) {
                        LOGGER.warn(
                                "VoxelC failed to persist VkPipelineCache blob for {}: {}",
                                pipelineCacheKey,
                                ex.getMessage());
                    }
                }
            }
            return cacheHandle;
        } finally {
            if (cacheHandle != VK10.VK_NULL_HANDLE) {
                ops.destroyPipelineCache(cacheHandle);
            }
        }
    }

    private static long createPipelineCacheWithFallback(PipelineCacheOps ops, byte[] initialData) {
        if (initialData != null && initialData.length > 0) {
            try {
                return ops.createPipelineCache(initialData);
            } catch (RuntimeException ex) {
                LOGGER.warn(
                        "VoxelC stale/corrupt VkPipelineCache rejected; rebuilding fresh cache: {}",
                        ex.getMessage());
            }
        }
        return ops.createPipelineCache(null);
    }

    private static final class LwjglPipelineCacheOps implements PipelineCacheOps {
        private final VkDevice device;

        private LwjglPipelineCacheOps(VkDevice device) {
            this.device = device;
        }

        @Override
        public long createPipelineCache(byte[] initialData) {
            ByteBuffer nativeInitial = null;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkPipelineCacheCreateInfo info =
                        VkPipelineCacheCreateInfo.calloc(stack)
                                .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO);
                if (initialData != null && initialData.length > 0) {
                    nativeInitial = MemoryUtil.memAlloc(initialData.length);
                    nativeInitial.put(initialData).flip();
                    info.pInitialData(nativeInitial);
                }
                LongBuffer pCache = stack.mallocLong(1);
                int err = VK10.vkCreatePipelineCache(device, info, null, pCache);
                if (err != VK10.VK_SUCCESS) {
                    throw new IllegalStateException(
                            "vkCreatePipelineCache failed with VkResult " + err);
                }
                return pCache.get(0);
            } finally {
                if (nativeInitial != null) {
                    MemoryUtil.memFree(nativeInitial);
                }
            }
        }

        @Override
        public byte[] getPipelineCacheData(long cacheHandle) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                PointerBuffer pSize = stack.mallocPointer(1);
                int err = VK10.vkGetPipelineCacheData(device, cacheHandle, pSize, null);
                if (err != VK10.VK_SUCCESS) {
                    return null;
                }
                int size = Math.toIntExact(pSize.get(0));
                if (size <= 0) {
                    return null;
                }
                ByteBuffer data = MemoryUtil.memAlloc(size);
                try {
                    err = VK10.vkGetPipelineCacheData(device, cacheHandle, pSize, data);
                    if (err != VK10.VK_SUCCESS) {
                        return null;
                    }
                    int actual = Math.toIntExact(pSize.get(0));
                    byte[] out = new byte[actual];
                    data.limit(actual);
                    data.get(out);
                    return out;
                } finally {
                    MemoryUtil.memFree(data);
                }
            }
        }

        @Override
        public void destroyPipelineCache(long cacheHandle) {
            VK10.vkDestroyPipelineCache(device, cacheHandle, null);
        }
    }

    /**
     * Returns whether {@code VkPipelineShaderStageRequiredSubgroupSizeCreateInfo(32)} should be
     * attached for {@code passId} on a device with the given subgroup-size range.
     */
    public static boolean shouldRequireSubgroupSize32(
            ComputePassId passId,
            boolean subgroupSizeControlEnabled,
            int minSubgroupSize,
            int maxSubgroupSize) {
        return passId.requireSubgroupSize32()
                && VulkanPhysicalDeviceProber.supportsSubgroupSize32(
                        minSubgroupSize, maxSubgroupSize, subgroupSizeControlEnabled);
    }

    /**
     * Reads the first {@code OpEntryPoint} (opcode 15) name from a little-endian SPIR-V binary.
     * Slang's SPIR-V emitter renames entry points to {@code "main"} by default.
     */
    static String extractSpirvEntryPointName(byte[] spirv, String fallback) {
        if (spirv == null || spirv.length < 20) {
            return fallback;
        }
        ByteBuffer buf = ByteBuffer.wrap(spirv).order(ByteOrder.LITTLE_ENDIAN);
        int wordCountTotal = spirv.length / Integer.BYTES;
        int idx = 5;
        while (idx < wordCountTotal) {
            int word0 = buf.getInt(idx * Integer.BYTES);
            int wc = word0 >>> 16;
            int opcode = word0 & 0xFFFF;
            if (wc < 1 || idx + wc > wordCountTotal) {
                break;
            }
            if (opcode == 15 && wc >= 4) {
                byte[] raw = new byte[(wc - 3) * Integer.BYTES];
                int len = 0;
                outer:
                for (int w = 3; w < wc; w++) {
                    int val = buf.getInt((idx + w) * Integer.BYTES);
                    for (int b = 0; b < 4; b++) {
                        byte ch = (byte) ((val >>> (b * 8)) & 0xFF);
                        if (ch == 0) {
                            break outer;
                        }
                        raw[len++] = ch;
                    }
                }
                if (len > 0) {
                    return new String(raw, 0, len, StandardCharsets.UTF_8);
                }
            }
            idx += wc;
        }
        return fallback;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        synchronized (translucentDebugModeVariants) {
            for (PassPipeline v : translucentDebugModeVariants.values()) {
                if (v.pipeline() != 0L) {
                    VK10.vkDestroyPipeline(device, v.pipeline(), null);
                }
            }
            translucentDebugModeVariants.clear();
        }
        for (PassPipeline p : pipelines.values()) {
            if (p.pipeline() != 0L) {
                VK10.vkDestroyPipeline(device, p.pipeline(), null);
            }
            if (p.pipelineLayout() != 0L) {
                VK10.vkDestroyPipelineLayout(device, p.pipelineLayout(), null);
            }
            if (p.descriptorSetLayout() != 0L) {
                VK10.vkDestroyDescriptorSetLayout(device, p.descriptorSetLayout(), null);
            }
            if (p.shaderModule() != 0L) {
                VK10.vkDestroyShaderModule(device, p.shaderModule(), null);
            }
        }
        pipelines.clear();
        if (ownedSet0Layout != 0L) {
            VK10.vkDestroyDescriptorSetLayout(device, ownedSet0Layout, null);
        }
    }
}
