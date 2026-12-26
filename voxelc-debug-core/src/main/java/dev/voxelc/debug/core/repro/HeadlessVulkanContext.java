package dev.voxelc.debug.core.repro;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.api.VirtualShaderOverlay;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.runtime.ComputePipelineCompilePlan;
import dev.voxelc.core.vulkan.runtime.SpecializationConstants;
import dev.voxelc.core.vulkan.runtime.ViewportResourceSet;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import dev.voxelc.core.vulkan.runtime.VulkanBindlessDescriptorSet;
import dev.voxelc.core.vulkan.runtime.VulkanComputePipelineSet;
import dev.voxelc.core.vulkan.runtime.VulkanSync2;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.util.vma.VmaAllocationInfo;
import org.lwjgl.util.vma.VmaTotalStatistics;
import org.lwjgl.vulkan.EXTDebugUtils;
import org.lwjgl.vulkan.EXTValidationFeatures;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkApplicationInfo;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkDebugUtilsMessengerCallbackDataEXT;
import org.lwjgl.vulkan.VkDebugUtilsMessengerCallbackEXT;
import org.lwjgl.vulkan.VkDebugUtilsMessengerCreateInfoEXT;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkDeviceCreateInfo;
import org.lwjgl.vulkan.VkDeviceQueueCreateInfo;
import org.lwjgl.vulkan.VkExtensionProperties;
import org.lwjgl.vulkan.VkFenceCreateInfo;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkInstance;
import org.lwjgl.vulkan.VkInstanceCreateInfo;
import org.lwjgl.vulkan.VkLayerProperties;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2;
import org.lwjgl.vulkan.VkPhysicalDeviceSynchronization2FeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkQueueFamilyProperties;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkSubmitInfo;
import org.lwjgl.vulkan.VkValidationFeaturesEXT;

/**
 * Reusable headless Vulkan 1.2 + {@code VK_KHR_synchronization2} + {@code
 * VK_LAYER_KHRONOS_validation} compute runtime shared by {@link HeadlessReproRunner} and {@code
 * voxelc-debug-core} GPU smoke tests.
 */
public final class HeadlessVulkanContext implements AutoCloseable {

    private static final String VVL_LAYER = "VK_LAYER_KHRONOS_validation";

    /** Thrown when no Vulkan 1.2 compute-capable GPU is available in the current environment. */
    public static final class UnavailableException extends RuntimeException {
        public UnavailableException(String message) {
            super(message);
        }
    }

    /** Owned RGBA8 2D sampled texture kept in {@code VK_IMAGE_LAYOUT_GENERAL}. */
    public record SampledTexture2D(long image, long allocation, long view, long sampler) {}

    private final List<String> vvlErrors;
    private final VkInstance instance;
    private final long debugMessenger;
    private final VkDebugUtilsMessengerCallbackEXT debugCallback;
    private final VkDevice device;
    private final VkQueue queue;
    private final long commandPool;
    private final VkCommandBuffer commandBuffer;
    private final long fence;
    private final VulkanBindlessDescriptorSet bindless;
    private final VulkanComputePipelineSet pipelineSet;
    private final VmaVulkanRuntime runtime;
    private final ViewportResourceSet viewportResources;
    private final VmaVulkanRuntime.GpuBuffer dummyDynBuf;
    private boolean closed;

    private HeadlessVulkanContext(
            List<String> vvlErrors,
            VkInstance instance,
            long debugMessenger,
            VkDebugUtilsMessengerCallbackEXT debugCallback,
            VkDevice device,
            VkQueue queue,
            long commandPool,
            VkCommandBuffer commandBuffer,
            long fence,
            VulkanBindlessDescriptorSet bindless,
            VulkanComputePipelineSet pipelineSet,
            VmaVulkanRuntime runtime,
            ViewportResourceSet viewportResources,
            VmaVulkanRuntime.GpuBuffer dummyDynBuf) {
        this.vvlErrors = vvlErrors;
        this.instance = instance;
        this.debugMessenger = debugMessenger;
        this.debugCallback = debugCallback;
        this.device = device;
        this.queue = queue;
        this.commandPool = commandPool;
        this.commandBuffer = commandBuffer;
        this.fence = fence;
        this.bindless = bindless;
        this.pipelineSet = pipelineSet;
        this.runtime = runtime;
        this.viewportResources = viewportResources;
        this.dummyDynBuf = dummyDynBuf;
    }

    /** Creates a headless Vulkan 1.2 + VVL compute device with default repro capacities. */
    public static HeadlessVulkanContext create(
            String appName, int width, int height, ShaderCompilerBackend compiler) {
        return create(appName, width, height, 4096, 65_536, compiler);
    }

    /**
     * Creates a headless Vulkan 1.2 + VVL compute device with explicit viewport setup/index
     * capacities and all VoxelC compute pipelines compiled.
     */
    public static HeadlessVulkanContext create(
            String appName,
            int width,
            int height,
            int maxSetupQuads,
            int maxIndicesPerBin,
            ShaderCompilerBackend compiler) {
        Objects.requireNonNull(appName, "appName");
        Objects.requireNonNull(compiler, "compiler");
        List<String> errors = new CopyOnWriteArrayList<>();
        VkInstance instance = null;
        VkDebugUtilsMessengerCallbackEXT cb = null;
        long messenger = VK10.VK_NULL_HANDLE;
        VkDevice device = null;
        VkQueue queue;
        long pool = VK10.VK_NULL_HANDLE;
        VkCommandBuffer cmd;
        long fence = VK10.VK_NULL_HANDLE;
        VulkanBindlessDescriptorSet bindless = null;
        VulkanComputePipelineSet pipelines = null;
        VmaVulkanRuntime runtime = null;
        VmaVulkanRuntime.GpuBuffer dynBuf = null;
        try {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                IntBuffer ver = stack.ints(0);
                int instApi =
                        VK11.vkEnumerateInstanceVersion(ver) == VK10.VK_SUCCESS
                                ? ver.get(0)
                                : VK10.VK_API_VERSION_1_0;
                if (instApi < VK12.VK_API_VERSION_1_2) {
                    throw new UnavailableException("Vulkan 1.2 loader unavailable");
                }

                boolean hasVvl = hasInstanceLayer(VVL_LAYER);
                boolean hasDebug =
                        hasInstanceExtension(null, EXTDebugUtils.VK_EXT_DEBUG_UTILS_EXTENSION_NAME)
                                || (hasVvl
                                        && hasInstanceExtension(
                                                VVL_LAYER,
                                                EXTDebugUtils.VK_EXT_DEBUG_UTILS_EXTENSION_NAME));
                boolean hasValFeats =
                        hasVvl
                                && (hasInstanceExtension(
                                                null,
                                                EXTValidationFeatures
                                                        .VK_EXT_VALIDATION_FEATURES_EXTENSION_NAME)
                                        || hasInstanceExtension(
                                                VVL_LAYER,
                                                EXTValidationFeatures
                                                        .VK_EXT_VALIDATION_FEATURES_EXTENSION_NAME));
                VkApplicationInfo appInfo =
                        VkApplicationInfo.calloc(stack)
                                .sType(VK10.VK_STRUCTURE_TYPE_APPLICATION_INFO)
                                .pApplicationName(stack.UTF8(appName))
                                .pEngineName(stack.UTF8("VoxelC"))
                                .apiVersion(VK12.VK_API_VERSION_1_2);
                VkInstanceCreateInfo instInfo =
                        VkInstanceCreateInfo.calloc(stack)
                                .sType(VK10.VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO)
                                .pApplicationInfo(appInfo);
                if (hasVvl) {
                    instInfo.ppEnabledLayerNames(stack.pointers(stack.UTF8(VVL_LAYER)));
                }
                if (hasDebug && hasValFeats) {
                    instInfo.ppEnabledExtensionNames(
                            stack.pointers(
                                    stack.UTF8(EXTDebugUtils.VK_EXT_DEBUG_UTILS_EXTENSION_NAME),
                                    stack.UTF8(
                                            EXTValidationFeatures
                                                    .VK_EXT_VALIDATION_FEATURES_EXTENSION_NAME)));
                } else if (hasDebug) {
                    instInfo.ppEnabledExtensionNames(
                            stack.pointers(
                                    stack.UTF8(EXTDebugUtils.VK_EXT_DEBUG_UTILS_EXTENSION_NAME)));
                } else if (hasValFeats) {
                    instInfo.ppEnabledExtensionNames(
                            stack.pointers(
                                    stack.UTF8(
                                            EXTValidationFeatures
                                                    .VK_EXT_VALIDATION_FEATURES_EXTENSION_NAME)));
                }
                if (hasValFeats) {
                    VkValidationFeaturesEXT valFeats =
                            VkValidationFeaturesEXT.calloc(stack)
                                    .sType(
                                            EXTValidationFeatures
                                                    .VK_STRUCTURE_TYPE_VALIDATION_FEATURES_EXT)
                                    .pEnabledValidationFeatures(
                                            stack.ints(
                                                    EXTValidationFeatures
                                                            .VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT));
                    instInfo.pNext(valFeats.address());
                }
                PointerBuffer pInst = stack.mallocPointer(1);
                if (VK10.vkCreateInstance(instInfo, null, pInst) != VK10.VK_SUCCESS) {
                    throw new UnavailableException("vkCreateInstance failed");
                }
                instance = new VkInstance(pInst.get(0), instInfo);
                if (hasDebug && hasVvl) {
                    cb =
                            VkDebugUtilsMessengerCallbackEXT.create((sev, _, dataPtr, _) -> {
                                if ((sev
                                                & EXTDebugUtils
                                                        .VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT)
                                        != 0) {
                                    errors.add(
                                            VkDebugUtilsMessengerCallbackDataEXT.create(dataPtr)
                                                    .pMessageString());
                                }
                                return VK10.VK_FALSE;
                            });
                    VkDebugUtilsMessengerCreateInfoEXT mInfo =
                            VkDebugUtilsMessengerCreateInfoEXT.calloc(stack)
                                    .sType(
                                            EXTDebugUtils
                                                    .VK_STRUCTURE_TYPE_DEBUG_UTILS_MESSENGER_CREATE_INFO_EXT)
                                    .messageSeverity(
                                            EXTDebugUtils
                                                    .VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT)
                                    .messageType(
                                            EXTDebugUtils
                                                            .VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT
                                                    | EXTDebugUtils
                                                            .VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT)
                                    .pfnUserCallback(cb);
                    LongBuffer pMsg = stack.mallocLong(1);
                    if (EXTDebugUtils.vkCreateDebugUtilsMessengerEXT(instance, mInfo, null, pMsg)
                            == VK10.VK_SUCCESS) {
                        messenger = pMsg.get(0);
                    }
                }

                IntBuffer gpuCount = stack.ints(0);
                VK10.vkEnumeratePhysicalDevices(instance, gpuCount, null);
                if (gpuCount.get(0) <= 0) {
                    throw new UnavailableException("No Vulkan physical device available");
                }
                PointerBuffer gpus = stack.mallocPointer(gpuCount.get(0));
                VK10.vkEnumeratePhysicalDevices(instance, gpuCount, gpus);
                VkPhysicalDevice phys = new VkPhysicalDevice(gpus.get(0), instance);

                int queueFamily = findComputeQueueFamily(phys, stack);
                if (queueFamily < 0) {
                    throw new UnavailableException("No compute queue family available");
                }

                VkDeviceQueueCreateInfo.Buffer qInfo =
                        VkDeviceQueueCreateInfo.calloc(1, stack)
                                .sType(VK10.VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO)
                                .queueFamilyIndex(queueFamily)
                                .pQueuePriorities(stack.floats(1.0f));
                VkPhysicalDeviceSynchronization2FeaturesKHR sync2 =
                        VkPhysicalDeviceSynchronization2FeaturesKHR.calloc(stack)
                                .sType(
                                        KHRSynchronization2
                                                .VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SYNCHRONIZATION_2_FEATURES_KHR)
                                .synchronization2(true);
                VkPhysicalDeviceVulkan12Features vk12 =
                        VkPhysicalDeviceVulkan12Features.calloc(stack)
                                .sType(VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES)
                                .pNext(sync2.address())
                                .shaderBufferInt64Atomics(true)
                                .descriptorIndexing(true)
                                .descriptorBindingPartiallyBound(true)
                                .descriptorBindingUpdateUnusedWhilePending(true)
                                .descriptorBindingSampledImageUpdateAfterBind(true)
                                .runtimeDescriptorArray(true)
                                .shaderSampledImageArrayNonUniformIndexing(true)
                                .samplerFilterMinmax(true);
                VkPhysicalDeviceFeatures2 feats2 =
                        VkPhysicalDeviceFeatures2.calloc(stack)
                                .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2)
                                .pNext(vk12.address());
                feats2.features()
                        .shaderInt64(true)
                        .shaderStorageImageReadWithoutFormat(true)
                        .shaderStorageImageWriteWithoutFormat(true);

                PointerBuffer exts =
                        stack.pointers(
                                stack.UTF8(KHRPushDescriptor.VK_KHR_PUSH_DESCRIPTOR_EXTENSION_NAME),
                                stack.UTF8(
                                        KHRSynchronization2
                                                .VK_KHR_SYNCHRONIZATION_2_EXTENSION_NAME));
                VkDeviceCreateInfo devInfo =
                        VkDeviceCreateInfo.calloc(stack)
                                .sType(VK10.VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO)
                                .pNext(feats2.address())
                                .pQueueCreateInfos(qInfo)
                                .ppEnabledExtensionNames(exts);
                PointerBuffer pDev = stack.mallocPointer(1);
                checkVk(VK10.vkCreateDevice(phys, devInfo, null, pDev), "vkCreateDevice");
                device = new VkDevice(pDev.get(0), phys, devInfo);

                PointerBuffer pQueue = stack.mallocPointer(1);
                VK10.vkGetDeviceQueue(device, queueFamily, 0, pQueue);
                queue = new VkQueue(pQueue.get(0), device);

                LongBuffer pPool = stack.mallocLong(1);
                checkVk(
                        VK10.vkCreateCommandPool(
                                device,
                                VkCommandPoolCreateInfo.calloc(stack)
                                        .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                                        .flags(VK10.VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                                        .queueFamilyIndex(queueFamily),
                                null,
                                pPool),
                        "vkCreateCommandPool");
                pool = pPool.get(0);

                PointerBuffer pCmd = stack.mallocPointer(1);
                checkVk(
                        VK10.vkAllocateCommandBuffers(
                                device,
                                VkCommandBufferAllocateInfo.calloc(stack)
                                        .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                                        .commandPool(pool)
                                        .level(VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                                        .commandBufferCount(1),
                                pCmd),
                        "vkAllocateCommandBuffers");
                cmd = new VkCommandBuffer(pCmd.get(0), device);

                LongBuffer pFence = stack.mallocLong(1);
                checkVk(
                        VK10.vkCreateFence(
                                device,
                                VkFenceCreateInfo.calloc(stack)
                                        .sType(VK10.VK_STRUCTURE_TYPE_FENCE_CREATE_INFO),
                                null,
                                pFence),
                        "vkCreateFence");
                fence = pFence.get(0);
            }

            bindless = new VulkanBindlessDescriptorSet(device);
            Map<ComputePassId, byte[]> spirv = compileAllPasses(compiler);
            pipelines =
                    new VulkanComputePipelineSet(
                            device, spirv, bindless.descriptorSetLayout(), false, 0, 0);
            runtime = new VmaVulkanRuntime(device);
            ViewportResourceSet vr =
                    runtime.allocateViewportResources(
                            width,
                            height,
                            Math.max(64, maxSetupQuads),
                            Math.max(64, maxIndicesPerBin),
                            0L);
            vr = runtime.ensureInternalOverlayTargets();
            dynBuf =
                    runtime.createBarPreferredBuffer(
                            256L,
                            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
                                    | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT
                                    | VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT);

            return new HeadlessVulkanContext(
                    errors, instance, messenger, cb, device, queue, pool, cmd, fence, bindless,
                    pipelines, runtime, vr, dynBuf);
        } catch (Throwable t) {
            cleanupPartial(
                    instance, messenger, cb, device, pool, fence, bindless, pipelines, runtime,
                    dynBuf);
            throw t;
        }
    }

    private static void cleanupPartial(
            VkInstance instance,
            long messenger,
            VkDebugUtilsMessengerCallbackEXT cb,
            VkDevice device,
            long pool,
            long fence,
            VulkanBindlessDescriptorSet bindless,
            VulkanComputePipelineSet pipelines,
            VmaVulkanRuntime runtime,
            VmaVulkanRuntime.GpuBuffer dynBuf) {
        if (device != null) {
            try {
                VK10.vkDeviceWaitIdle(device);
            } catch (RuntimeException _) {
                // Best-effort idle before rollback destroy.
            }
        }
        if (dynBuf != null && runtime != null) {
            Vma.vmaDestroyBuffer(runtime.allocatorHandle(), dynBuf.buffer(), dynBuf.allocation());
        }
        if (runtime != null) {
            runtime.close();
        }
        if (pipelines != null) {
            pipelines.close();
        }
        if (bindless != null) {
            bindless.close();
        }
        if (device != null) {
            if (fence != VK10.VK_NULL_HANDLE) {
                VK10.vkDestroyFence(device, fence, null);
            }
            if (pool != VK10.VK_NULL_HANDLE) {
                VK10.vkDestroyCommandPool(device, pool, null);
            }
            VK10.vkDestroyDevice(device, null);
        }
        if (instance != null && messenger != VK10.VK_NULL_HANDLE) {
            EXTDebugUtils.vkDestroyDebugUtilsMessengerEXT(instance, messenger, null);
        }
        if (cb != null) {
            cb.free();
        }
        if (instance != null) {
            VK10.vkDestroyInstance(instance, null);
        }
    }

    /**
     * @return active headless {@link VkDevice}.
     */
    public VkDevice device() {
        return device;
    }

    /**
     * @return active compute {@link VkQueue}.
     */
    public VkQueue queue() {
        return queue;
    }

    /**
     * @return reusable primary {@link VkCommandBuffer}.
     */
    public VkCommandBuffer commandBuffer() {
        return commandBuffer;
    }

    /**
     * @return Set 2 bindless descriptor set.
     */
    public VulkanBindlessDescriptorSet bindless() {
        return bindless;
    }

    /**
     * @return compiled compute pipeline set.
     */
    public VulkanComputePipelineSet pipelines() {
        return pipelineSet;
    }

    /**
     * @return underlying {@link VmaVulkanRuntime}.
     */
    public VmaVulkanRuntime runtime() {
        return runtime;
    }

    /**
     * @return allocated {@link ViewportResourceSet}.
     */
    public ViewportResourceSet viewportResources() {
        return viewportResources;
    }

    /**
     * @return fallback zeroed dynamic quad buffer.
     */
    public VmaVulkanRuntime.GpuBuffer dummyDynBuf() {
        return dummyDynBuf;
    }

    /**
     * @return immutable snapshot of captured VVL validation errors.
     */
    public List<String> vvlErrors() {
        return List.copyOf(vvlErrors);
    }

    /** Begins one-time command buffer recording after resetting command buffer and fence. */
    public void beginCommands() {
        VK10.vkResetCommandBuffer(commandBuffer, 0);
        VK10.vkResetFences(device, fence);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            checkVk(
                    VK10.vkBeginCommandBuffer(
                            commandBuffer,
                            VkCommandBufferBeginInfo.calloc(stack)
                                    .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                                    .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
                    "vkBeginCommandBuffer");
        }
    }

    /** Ends command buffer, submits to compute queue, and waits for fence completion. */
    public void submitAndWait() {
        checkVk(VK10.vkEndCommandBuffer(commandBuffer), "vkEndCommandBuffer");
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSubmitInfo submit =
                    VkSubmitInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_SUBMIT_INFO)
                            .pCommandBuffers(stack.pointers(commandBuffer.address()));
            checkVk(VK10.vkQueueSubmit(queue, submit, fence), "vkQueueSubmit");
            checkVk(VK10.vkWaitForFences(device, fence, true, Long.MAX_VALUE), "vkWaitForFences");
        }
    }

    /** Returns live VMA allocation count (excluding internal runtime buffers when closed). */
    public int vmaAllocationCount() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VmaTotalStatistics stats = VmaTotalStatistics.calloc(stack);
            Vma.vmaCalculateStatistics(runtime.allocatorHandle(), stats);
            return stats.total().statistics().allocationCount();
        }
    }

    /** Uploads an RGBA8 2D texture and transitions it to {@code VK_IMAGE_LAYOUT_GENERAL}. */
    public SampledTexture2D uploadRgba8TextureGeneral(byte[] rgbaBytes, int width, int height) {
        int w = Math.max(1, width);
        int h = Math.max(1, height);
        int byteLen = Math.toIntExact(Math.multiplyExact(Math.multiplyExact((long) w, h), 4L));
        long byteSize = byteLen;
        long image = VK10.VK_NULL_HANDLE;
        long allocation = 0L;
        long view = VK10.VK_NULL_HANDLE;
        long sampler = VK10.VK_NULL_HANDLE;
        VmaVulkanRuntime.GpuBuffer staging =
                createHostStagingBuffer(byteSize, VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT);
        try {
            ByteBuffer dst = MemoryUtil.memByteBuffer(staging.mappedPtr(), byteLen);
            if (rgbaBytes != null && rgbaBytes.length >= byteLen) {
                dst.put(0, rgbaBytes, 0, byteLen);
            } else {
                for (int i = 0; i < byteLen; i++) {
                    dst.put(i, (byte) 0xFF);
                }
            }
            Vma.vmaFlushAllocation(runtime.allocatorHandle(), staging.allocation(), 0L, byteSize);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkImageCreateInfo imgInfo =
                        VkImageCreateInfo.calloc(stack)
                                .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                                .imageType(VK10.VK_IMAGE_TYPE_2D)
                                .format(VK10.VK_FORMAT_R8G8B8A8_UNORM)
                                .mipLevels(1)
                                .arrayLayers(1)
                                .samples(VK10.VK_SAMPLE_COUNT_1_BIT)
                                .tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
                                .usage(
                                        VK10.VK_IMAGE_USAGE_SAMPLED_BIT
                                                | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT)
                                .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
                                .initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
                imgInfo.extent().set(w, h, 1);
                VmaAllocationCreateInfo allocInfo =
                        VmaAllocationCreateInfo.calloc(stack)
                                .usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE);
                LongBuffer pImg = stack.mallocLong(1);
                PointerBuffer pAlloc = stack.mallocPointer(1);
                checkVk(
                        Vma.vmaCreateImage(
                                runtime.allocatorHandle(), imgInfo, allocInfo, pImg, pAlloc, null),
                        "vmaCreateImage");
                image = pImg.get(0);
                allocation = pAlloc.get(0);

                VkImageViewCreateInfo viewInfo =
                        VkImageViewCreateInfo.calloc(stack)
                                .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                                .image(image)
                                .viewType(VK10.VK_IMAGE_VIEW_TYPE_2D)
                                .format(VK10.VK_FORMAT_R8G8B8A8_UNORM);
                viewInfo.subresourceRange().set(VK10.VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1);
                LongBuffer pView = stack.mallocLong(1);
                checkVk(VK10.vkCreateImageView(device, viewInfo, null, pView), "vkCreateImageView");
                view = pView.get(0);

                VkSamplerCreateInfo smpInfo =
                        VkSamplerCreateInfo.calloc(stack)
                                .sType(VK10.VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO)
                                .magFilter(VK10.VK_FILTER_NEAREST)
                                .minFilter(VK10.VK_FILTER_NEAREST)
                                .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
                                .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                                .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                                .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE);
                LongBuffer pSmp = stack.mallocLong(1);
                checkVk(VK10.vkCreateSampler(device, smpInfo, null, pSmp), "vkCreateSampler");
                sampler = pSmp.get(0);
            }

            beginCommands();
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkImageMemoryBarrier2.Buffer toDst =
                        VkImageMemoryBarrier2.calloc(1, stack)
                                .sType(VK13.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2)
                                .srcStageMask(VK13.VK_PIPELINE_STAGE_2_TOP_OF_PIPE_BIT)
                                .srcAccessMask(0L)
                                .dstStageMask(VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT)
                                .dstAccessMask(VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT)
                                .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
                                .newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                                .image(image);
                toDst.subresourceRange().set(VK10.VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1);
                VulkanSync2.cmdPipelineBarrier2(
                        commandBuffer,
                        VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(toDst));

                VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack);
                region.imageSubresource().set(VK10.VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1);
                region.imageExtent().set(w, h, 1);
                VK10.vkCmdCopyBufferToImage(
                        commandBuffer,
                        staging.buffer(),
                        image,
                        VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                        region);

                VkImageMemoryBarrier2.Buffer toGen =
                        VkImageMemoryBarrier2.calloc(1, stack)
                                .sType(VK13.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2)
                                .srcStageMask(VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT)
                                .srcAccessMask(VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT)
                                .dstStageMask(VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT)
                                .dstAccessMask(VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT)
                                .oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                                .newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                                .image(image);
                toGen.subresourceRange().set(VK10.VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1);
                VulkanSync2.cmdPipelineBarrier2(
                        commandBuffer,
                        VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(toGen));
            }
            submitAndWait();
            return new SampledTexture2D(image, allocation, view, sampler);
        } catch (Throwable t) {
            if (sampler != VK10.VK_NULL_HANDLE) {
                VK10.vkDestroySampler(device, sampler, null);
            }
            if (view != VK10.VK_NULL_HANDLE) {
                VK10.vkDestroyImageView(device, view, null);
            }
            if (image != VK10.VK_NULL_HANDLE) {
                Vma.vmaDestroyImage(runtime.allocatorHandle(), image, allocation);
            }
            throw t;
        } finally {
            Vma.vmaDestroyBuffer(runtime.allocatorHandle(), staging.buffer(), staging.allocation());
        }
    }

    /** Destroys a {@link SampledTexture2D} created by {@link #uploadRgba8TextureGeneral}. */
    public void destroyTexture(SampledTexture2D tex) {
        if (tex == null) {
            return;
        }
        VK10.vkDestroySampler(device, tex.sampler(), null);
        VK10.vkDestroyImageView(device, tex.view(), null);
        Vma.vmaDestroyImage(runtime.allocatorHandle(), tex.image(), tex.allocation());
    }

    /**
     * Synchronously reads back {@code byteLength} bytes from {@code srcBuffer} via a temporary VMA
     * staging buffer.
     */
    public byte[] readBackBufferBytes(long srcBuffer, long byteOffset, int byteLength) {
        if (byteLength <= 0) {
            return new byte[0];
        }
        VmaVulkanRuntime.GpuBuffer staging =
                createHostStagingBuffer(byteLength, VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT);
        try {
            beginCommands();
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkMemoryBarrier2.Buffer pre =
                        VkMemoryBarrier2.calloc(1, stack)
                                .sType(VK13.VK_STRUCTURE_TYPE_MEMORY_BARRIER_2)
                                .srcStageMask(VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT)
                                .srcAccessMask(VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT)
                                .dstStageMask(VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT)
                                .dstAccessMask(VK13.VK_ACCESS_2_TRANSFER_READ_BIT);
                VulkanSync2.cmdPipelineBarrier2(
                        commandBuffer,
                        VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(pre));
                VkBufferCopy.Buffer copy =
                        VkBufferCopy.calloc(1, stack)
                                .srcOffset(byteOffset)
                                .dstOffset(0L)
                                .size(byteLength);
                VK10.vkCmdCopyBuffer(commandBuffer, srcBuffer, staging.buffer(), copy);
                VkMemoryBarrier2.Buffer post =
                        VkMemoryBarrier2.calloc(1, stack)
                                .sType(VK13.VK_STRUCTURE_TYPE_MEMORY_BARRIER_2)
                                .srcStageMask(VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT)
                                .srcAccessMask(VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT)
                                .dstStageMask(VK13.VK_PIPELINE_STAGE_2_HOST_BIT)
                                .dstAccessMask(VK13.VK_ACCESS_2_HOST_READ_BIT);
                VulkanSync2.cmdPipelineBarrier2(
                        commandBuffer,
                        VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(post));
            }
            submitAndWait();
            Vma.vmaInvalidateAllocation(
                    runtime.allocatorHandle(), staging.allocation(), 0L, byteLength);
            byte[] out = new byte[byteLength];
            MemoryUtil.memByteBuffer(staging.mappedPtr(), byteLength).get(0, out);
            return out;
        } finally {
            Vma.vmaDestroyBuffer(runtime.allocatorHandle(), staging.buffer(), staging.allocation());
        }
    }

    /** Builds a valid default {@code FrameUniforms} buffer for headless smoke frames. */
    public static ByteBuffer defaultFrameUniforms(int hiZMipCount, int hiZMode) {
        ByteBuffer bb =
                ByteBuffer.allocateDirect(FrameUniformsLayout.BYTE_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(FrameUniformsLayout.OFFSET_HIZ_PARAMS, hiZMode);
        bb.putInt(FrameUniformsLayout.OFFSET_HIZ_PARAMS + 4, hiZMipCount);
        bb.position(0).limit(FrameUniformsLayout.BYTE_SIZE);
        return bb;
    }

    /** Builds a zeroed valid {@code ShadingUniforms} buffer. */
    public static ByteBuffer defaultShadingUniforms() {
        return ByteBuffer.allocateDirect(ShadingUniformsLayout.BYTE_SIZE)
                .order(ByteOrder.LITTLE_ENDIAN);
    }

    /** Builds a zeroed valid {@code SkyAndCloudUniforms} buffer. */
    public static ByteBuffer defaultSkyCloudUniforms() {
        return ByteBuffer.allocateDirect(SkyAndCloudUniformsLayout.BYTE_SIZE)
                .order(ByteOrder.LITTLE_ENDIAN);
    }

    /** Emits a minimal Sync2 memory barrier ensuring transfer writes are visible to compute. */
    public void emitTransferToComputeBarrier() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkMemoryBarrier2.Buffer mem =
                    VkMemoryBarrier2.calloc(1, stack)
                            .sType(VK13.VK_STRUCTURE_TYPE_MEMORY_BARRIER_2)
                            .srcStageMask(VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT)
                            .srcAccessMask(VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT)
                            .dstStageMask(VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT)
                            .dstAccessMask(
                                    VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT
                                            | VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
            VulkanSync2.cmdPipelineBarrier2(
                    commandBuffer,
                    VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(mem));
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        VK10.vkDeviceWaitIdle(device);
        Vma.vmaDestroyBuffer(
                runtime.allocatorHandle(), dummyDynBuf.buffer(), dummyDynBuf.allocation());
        runtime.close();
        pipelineSet.close();
        bindless.close();
        VK10.vkDestroyFence(device, fence, null);
        VK10.vkDestroyCommandPool(device, commandPool, null);
        VK10.vkDestroyDevice(device, null);
        if (debugMessenger != VK10.VK_NULL_HANDLE) {
            EXTDebugUtils.vkDestroyDebugUtilsMessengerEXT(instance, debugMessenger, null);
        }
        if (debugCallback != null) {
            debugCallback.free();
        }
        VK10.vkDestroyInstance(instance, null);
    }

    private VmaVulkanRuntime.GpuBuffer createHostStagingBuffer(long byteSize, int usage) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferCreateInfo bufInfo =
                    VkBufferCreateInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                            .size(byteSize)
                            .usage(usage)
                            .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            VmaAllocationCreateInfo allocInfo =
                    VmaAllocationCreateInfo.calloc(stack)
                            .usage(Vma.VMA_MEMORY_USAGE_AUTO)
                            .flags(
                                    Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_RANDOM_BIT
                                            | Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT);
            LongBuffer pBuf = stack.mallocLong(1);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            var info = VmaAllocationInfo.calloc(stack);
            checkVk(
                    Vma.vmaCreateBuffer(
                            runtime.allocatorHandle(), bufInfo, allocInfo, pBuf, pAlloc, info),
                    "vmaCreateBuffer(staging)");
            return new VmaVulkanRuntime.GpuBuffer(
                    pBuf.get(0), pAlloc.get(0), byteSize, info.pMappedData());
        }
    }

    private static Map<ComputePassId, byte[]> compileAllPasses(ShaderCompilerBackend compiler) {
        ComputePipelineCompilePlan plan =
                new ComputePipelineCompilePlan(
                        BackendProfile.IMR_SSBO_MINMAX, Map.of(), SpecializationConstants.DEFAULT);
        VirtualShaderOverlay overlay = plan.backendOverlay();
        Map<ComputePassId, byte[]> out = new EnumMap<>(ComputePassId.class);
        for (ComputePassId pass : ComputePassId.values()) {
            String mod =
                    pass.shaderPath().endsWith(".slang")
                            ? pass.shaderPath()
                                    .substring(0, pass.shaderPath().length() - ".slang".length())
                            : pass.shaderPath();
            byte[] spirv =
                    compiler.compile(
                                    CompileRequest.classpath(
                                            mod,
                                            pass.entryPoint(),
                                            ShaderStage.COMPUTE,
                                            ShaderCompileOptions.spirv15(
                                                    plan.macrosForPass(pass), overlay)))
                            .bytecode();
            out.put(pass, spirv);
        }
        return out;
    }

    private static void checkVk(int rc, String op) {
        if (rc != VK10.VK_SUCCESS) {
            throw new IllegalStateException(op + " failed with VkResult=" + rc);
        }
    }

    private static boolean hasInstanceLayer(String layerName) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer count = stack.ints(0);
            VK10.vkEnumerateInstanceLayerProperties(count, null);
            if (count.get(0) <= 0) {
                return false;
            }
            VkLayerProperties.Buffer layers = VkLayerProperties.calloc(count.get(0));
            try {
                VK10.vkEnumerateInstanceLayerProperties(count, layers);
                for (int i = 0; i < count.get(0); i++) {
                    if (layerName.equals(layers.get(i).layerNameString())) {
                        return true;
                    }
                }
                return false;
            } finally {
                layers.free();
            }
        }
    }

    private static boolean hasInstanceExtension(String layerName, String extName) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer count = stack.ints(0);
            VK10.vkEnumerateInstanceExtensionProperties(layerName, count, null);
            if (count.get(0) <= 0) {
                return false;
            }
            VkExtensionProperties.Buffer exts = VkExtensionProperties.calloc(count.get(0));
            try {
                VK10.vkEnumerateInstanceExtensionProperties(layerName, count, exts);
                for (int i = 0; i < count.get(0); i++) {
                    if (extName.equals(exts.get(i).extensionNameString())) {
                        return true;
                    }
                }
                return false;
            } finally {
                exts.free();
            }
        }
    }

    private static int findComputeQueueFamily(VkPhysicalDevice phys, MemoryStack stack) {
        IntBuffer count = stack.ints(0);
        VK10.vkGetPhysicalDeviceQueueFamilyProperties(phys, count, null);
        VkQueueFamilyProperties.Buffer props = VkQueueFamilyProperties.calloc(count.get(0), stack);
        VK10.vkGetPhysicalDeviceQueueFamilyProperties(phys, count, props);
        for (int i = 0; i < count.get(0); i++) {
            if ((props.get(i).queueFlags() & VK10.VK_QUEUE_COMPUTE_BIT) != 0) {
                return i;
            }
        }
        return -1;
    }
}
