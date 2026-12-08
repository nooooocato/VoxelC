package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.lod.ClipmapVolume3DManager;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaTotalStatistics;
import org.lwjgl.vulkan.EXTDebugUtils;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkApplicationInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkDebugUtilsMessengerCallbackDataEXT;
import org.lwjgl.vulkan.VkDebugUtilsMessengerCallbackEXT;
import org.lwjgl.vulkan.VkDebugUtilsMessengerCreateInfoEXT;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkDeviceCreateInfo;
import org.lwjgl.vulkan.VkDeviceQueueCreateInfo;
import org.lwjgl.vulkan.VkInstance;
import org.lwjgl.vulkan.VkInstanceCreateInfo;
import org.lwjgl.vulkan.VkLayerProperties;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2;
import org.lwjgl.vulkan.VkPhysicalDeviceSynchronization2FeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkQueueFamilyProperties;
import org.lwjgl.vulkan.VkSubmitInfo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Live headless Vulkan + {@code VK_LAYER_KHRONOS_validation} stress test for Phase 2 Task 2:
 * allocates the real 24 MiB 3D {@code ClipmapVolume3D} (dual {@code LINEAR}/{@code MAX} samplers
 * sharing 1 {@code VkImageView}) and executes rapid Nether/Overworld portal switches under active
 * {@link AsyncTransferUploadDispatcher} {@code timelineSemaphore} + {@link VulkanSync2} QFOT DMA
 * asserting {@code 0} VVL errors and {@code 0} VMA leaks.
 */
@Tag("gpu")
final class AsyncTransferAndVolume3DGpuSmokeTest {

    @Test
    void liveVulkanClipmapVolume3DAndPortalSwitchDmaStressPassesWithZeroVvlErrorsAndZeroLeaks() {
        List<String> vvlErrors = new CopyOnWriteArrayList<>();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            boolean hasVvl = hasValidationLayer(stack);
            VkApplicationInfo appInfo = VkApplicationInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_APPLICATION_INFO)
                    .apiVersion(VK12.VK_API_VERSION_1_2);
            VkInstanceCreateInfo instInfo = VkInstanceCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO)
                    .pApplicationInfo(appInfo);
            if (hasVvl) {
                instInfo.ppEnabledLayerNames(stack.pointers(stack.UTF8("VK_LAYER_KHRONOS_validation")));
                instInfo.ppEnabledExtensionNames(stack.pointers(stack.UTF8(EXTDebugUtils.VK_EXT_DEBUG_UTILS_EXTENSION_NAME)));
            }
            PointerBuffer pInst = stack.mallocPointer(1);
            Assumptions.assumeTrue(VK10.vkCreateInstance(instInfo, null, pInst) == VK10.VK_SUCCESS,
                    "Headless environment without Vulkan ICD");
            VkInstance instance = new VkInstance(pInst.get(0), instInfo);
            long messenger = 0L;
            VkDebugUtilsMessengerCallbackEXT cb = null;
            VkDevice device = null;
            long gfxPool = 0L;
            try {
                if (hasVvl) {
                    cb = VkDebugUtilsMessengerCallbackEXT.create((severity, type, data, user) -> {
                        if ((severity & EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT) != 0) {
                            vvlErrors.add(VkDebugUtilsMessengerCallbackDataEXT.create(data).pMessageString());
                        }
                        return VK10.VK_FALSE;
                    });
                    VkDebugUtilsMessengerCreateInfoEXT mInfo = VkDebugUtilsMessengerCreateInfoEXT.calloc(stack)
                            .sType(EXTDebugUtils.VK_STRUCTURE_TYPE_DEBUG_UTILS_MESSENGER_CREATE_INFO_EXT)
                            .messageSeverity(EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT)
                            .messageType(EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT
                                    | EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT)
                            .pfnUserCallback(cb);
                    LongBuffer pM = stack.mallocLong(1);
                    if (EXTDebugUtils.vkCreateDebugUtilsMessengerEXT(instance, mInfo, null, pM) == VK10.VK_SUCCESS) {
                        messenger = pM.get(0);
                    }
                }

                IntBuffer pCount = stack.mallocInt(1);
                VK10.vkEnumeratePhysicalDevices(instance, pCount, null);
                Assumptions.assumeTrue(pCount.get(0) > 0, "No Vulkan physical devices available");
                PointerBuffer pDevs = stack.mallocPointer(pCount.get(0));
                VK10.vkEnumeratePhysicalDevices(instance, pCount, pDevs);
                VkPhysicalDevice phys = null;
                for (int i = 0; i < pCount.get(0); i++) {
                    VkPhysicalDevice cand = new VkPhysicalDevice(pDevs.get(i), instance);
                    org.lwjgl.vulkan.VkPhysicalDeviceProperties props =
                            org.lwjgl.vulkan.VkPhysicalDeviceProperties.calloc(stack);
                    VK10.vkGetPhysicalDeviceProperties(cand, props);
                    if (phys == null || props.deviceType() == VK10.VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) {
                        phys = cand;
                        if (props.deviceType() == VK10.VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) {
                            break;
                        }
                    }
                }
                Assumptions.assumeTrue(phys != null, "No suitable Vulkan physical device found");

                IntBuffer qCount = stack.mallocInt(1);
                VK10.vkGetPhysicalDeviceQueueFamilyProperties(phys, qCount, null);
                VkQueueFamilyProperties.Buffer qProps = VkQueueFamilyProperties.calloc(qCount.get(0), stack);
                VK10.vkGetPhysicalDeviceQueueFamilyProperties(phys, qCount, qProps);

                int gfxFamily = -1;
                int xferFamily = -1;
                for (int i = 0; i < qProps.capacity(); i++) {
                    int flags = qProps.get(i).queueFlags();
                    if (gfxFamily < 0 && (flags & (VK10.VK_QUEUE_GRAPHICS_BIT | VK10.VK_QUEUE_COMPUTE_BIT))
                            == (VK10.VK_QUEUE_GRAPHICS_BIT | VK10.VK_QUEUE_COMPUTE_BIT)) {
                        gfxFamily = i;
                    }
                    if (xferFamily < 0 && (flags & VK10.VK_QUEUE_TRANSFER_BIT) != 0
                            && (flags & VK10.VK_QUEUE_GRAPHICS_BIT) == 0) {
                        xferFamily = i;
                    }
                }
                assertTrue(gfxFamily >= 0, "Expected graphics+compute queue family");
                boolean distinctTransferFamily = xferFamily >= 0 && xferFamily != gfxFamily;
                int actualXferFamily = distinctTransferFamily ? xferFamily : gfxFamily;

                VkDeviceQueueCreateInfo.Buffer qInfos = VkDeviceQueueCreateInfo.calloc(distinctTransferFamily ? 2 : 1, stack);
                qInfos.get(0)
                        .sType(VK10.VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO)
                        .queueFamilyIndex(gfxFamily)
                        .pQueuePriorities(stack.floats(1.0f));
                if (distinctTransferFamily) {
                    qInfos.get(1)
                            .sType(VK10.VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO)
                            .queueFamilyIndex(actualXferFamily)
                            .pQueuePriorities(stack.floats(1.0f));
                }

                VkPhysicalDeviceSynchronization2FeaturesKHR sync2Feat = VkPhysicalDeviceSynchronization2FeaturesKHR.calloc(stack)
                        .sType(KHRSynchronization2.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SYNCHRONIZATION_2_FEATURES_KHR)
                        .synchronization2(true);
                VkPhysicalDeviceVulkan12Features vk12Feat = VkPhysicalDeviceVulkan12Features.calloc(stack)
                        .sType(VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES)
                        .pNext(sync2Feat.address())
                        .timelineSemaphore(true)
                        .samplerFilterMinmax(true);
                VkPhysicalDeviceFeatures2 feat2 = VkPhysicalDeviceFeatures2.calloc(stack)
                        .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2)
                        .pNext(vk12Feat.address());

                VkDeviceCreateInfo devInfo = VkDeviceCreateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO)
                        .pNext(feat2.address())
                        .pQueueCreateInfos(qInfos)
                        .ppEnabledExtensionNames(stack.pointers(
                                stack.UTF8(KHRSynchronization2.VK_KHR_SYNCHRONIZATION_2_EXTENSION_NAME)));
                PointerBuffer pDev = stack.mallocPointer(1);
                assertEquals(VK10.VK_SUCCESS, VK10.vkCreateDevice(phys, devInfo, null, pDev));
                device = new VkDevice(pDev.get(0), phys, devInfo);

                PointerBuffer pGfxQ = stack.mallocPointer(1);
                VK10.vkGetDeviceQueue(device, gfxFamily, 0, pGfxQ);
                VkQueue gfxQueue = new VkQueue(pGfxQ.get(0), device);

                VkQueue xferQueue = gfxQueue;
                if (distinctTransferFamily) {
                    PointerBuffer pXferQ = stack.mallocPointer(1);
                    VK10.vkGetDeviceQueue(device, actualXferFamily, 0, pXferQ);
                    xferQueue = new VkQueue(pXferQ.get(0), device);
                }

                VkCommandPoolCreateInfo gpInfo = VkCommandPoolCreateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                        .flags(VK10.VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                        .queueFamilyIndex(gfxFamily);
                LongBuffer pGp = stack.mallocLong(1);
                assertEquals(VK10.VK_SUCCESS, VK10.vkCreateCommandPool(device, gpInfo, null, pGp));
                gfxPool = pGp.get(0);

                VkCommandBufferAllocateInfo caInfo = VkCommandBufferAllocateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                        .commandPool(gfxPool)
                        .level(VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                        .commandBufferCount(1);
                PointerBuffer pGfxCmd = stack.mallocPointer(1);
                assertEquals(VK10.VK_SUCCESS, VK10.vkAllocateCommandBuffers(device, caInfo, pGfxCmd));
                VkCommandBuffer gfxCmd = new VkCommandBuffer(pGfxCmd.get(0), device);

                try (VmaVulkanRuntime runtime = new VmaVulkanRuntime(device);
                     AsyncTransferUploadDispatcher dispatcher = new AsyncTransferUploadDispatcher(
                             runtime, xferQueue, actualXferFamily, gfxQueue, gfxFamily)) {

                    // 1. Allocate real 24 MiB ClipmapVolume3D with shared VkImageView & dual LINEAR/MAX samplers
                    VmaVulkanRuntime.GpuImage3D vol = runtime.allocateFullClipmapVolume3D();
                    assertEquals(ClipmapVolume3DManager.DIM_XZ, vol.width());
                    assertEquals(ClipmapVolume3DManager.STACKED_DIM_Y, vol.height());
                    assertEquals(ClipmapVolume3DManager.DIM_XZ, vol.depth());
                    assertNotEquals(0L, vol.imageView());
                    assertNotEquals(vol.linearSampler(), vol.maxSampler());

                    // 1b. Live VulkanSync2 + vkCmdCopyBufferToImage sub-region upload into ClipmapVolume3D (VVL=0, VMA=0 leaks)
                    runtime.beginFrameSlots(1L);
                    ByteBuffer volSlice = ByteBuffer.allocate(8 * 8 * 8 * 4).order(ByteOrder.LITTLE_ENDIAN);
                    for (int i = 0; i < 8 * 8 * 8; i++) {
                        volSlice.putInt(i * 4, 0xFF33AA44);
                    }
                    try (MemoryStack volStack = MemoryStack.stackPush()) {
                        VK10.vkResetCommandBuffer(gfxCmd, 0);
                        VK10.vkBeginCommandBuffer(gfxCmd, VkCommandBufferBeginInfo.calloc(volStack)
                                .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                                .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT));
                        assertTrue(runtime.recordClipmapVolume3DUpload(gfxCmd, 0, 0, 0, 0, 8, 8, 8, volSlice.duplicate()));
                        assertTrue(runtime.recordClipmapVolume3DUpload(gfxCmd, 2, 4, 4, 4, 8, 8, 8, volSlice.duplicate()));
                        VK10.vkEndCommandBuffer(gfxCmd);
                        assertEquals(VK10.VK_SUCCESS, VK10.vkQueueSubmit(gfxQueue,
                                VkSubmitInfo.calloc(volStack).sType(VK10.VK_STRUCTURE_TYPE_SUBMIT_INFO)
                                        .pCommandBuffers(volStack.pointers(gfxCmd)),
                                VK10.VK_NULL_HANDLE));
                        VK10.vkQueueWaitIdle(gfxQueue);
                    }

                    // 2. Allocate device-local buffer and stress rapid Nether/Overworld portal switches under DMA
                    runtime.allocatePool(ArenaPoolId.QUAD_DATA, 65_536L,
                            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT);
                    long dstBuf = runtime.poolBufferHandle(ArenaPoolId.QUAD_DATA);
                    ByteBuffer payload = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN);
                    for (int i = 0; i < 256; i++) {
                        payload.putInt(i * 4, 0xCAFE0000 | i);
                    }

                    for (int cycle = 0; cycle < 10; cycle++) {
                        long ep = dispatcher.currentWorldEpoch();
                        if (dispatcher.isAsyncTransferActive()) {
                            assertTrue(dispatcher.enqueue(ep, dstBuf, (cycle & 7) * 1024L, payload.duplicate()));
                            assertEquals(1, dispatcher.flushTransferQueue());

                            // Exercise both normal (acquire-before-reset) and un-acquired portal-switch race
                            // (fenceForWorldReset BEFORE recordPendingGraphicsAcquires -> Acquire still runs cleanly!)
                            boolean resetBeforeAcquire = (cycle & 1) == 1;
                            if (resetBeforeAcquire) {
                                long nextEp = dispatcher.fenceForWorldReset();
                                assertEquals(ep + 1, nextEp);
                            }

                            // Submit Graphics Acquire barrier on graphicsQueue
                            try (MemoryStack iterStack = MemoryStack.stackPush()) {
                                VK10.vkResetCommandBuffer(gfxCmd, 0);
                                VK10.vkBeginCommandBuffer(gfxCmd, VkCommandBufferBeginInfo.calloc(iterStack)
                                        .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                                        .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT));
                                int acq = dispatcher.recordPendingGraphicsAcquires(gfxCmd);
                                assertEquals(1, acq, "Released QFOT range must still be acquired even after world reset");
                                VK10.vkEndCommandBuffer(gfxCmd);
                                assertEquals(VK10.VK_SUCCESS, VK10.vkQueueSubmit(gfxQueue,
                                        VkSubmitInfo.calloc(iterStack).sType(VK10.VK_STRUCTURE_TYPE_SUBMIT_INFO)
                                                .pCommandBuffers(iterStack.pointers(gfxCmd)),
                                        VK10.VK_NULL_HANDLE));
                                VK10.vkQueueWaitIdle(gfxQueue);
                            }

                            if (!resetBeforeAcquire) {
                                long nextEp = dispatcher.fenceForWorldReset();
                                assertEquals(ep + 1, nextEp);
                            }
                            dispatcher.enqueue(ep, dstBuf, 0L, payload.duplicate());
                            assertEquals(0, dispatcher.flushTransferQueue());
                        }
                    }

                    VK10.vkDeviceWaitIdle(device);
                    // Verify VMA zero leaks after destroying runtime pools
                    runtime.destroyAll();
                    try (VmaTotalStatistics stats = VmaTotalStatistics.calloc()) {
                        Vma.vmaCalculateStatistics(runtime.allocatorHandle(), stats);
                        assertEquals(0, stats.total().statistics().allocationCount(),
                                "Expected 0 residual VMA allocations after destroyAll");
                    }
                }
                assertTrue(vvlErrors.isEmpty(), "Expected 0 VVL errors, got: " + vvlErrors);
            } finally {
                if (device != null && gfxPool != 0L) {
                    VK10.vkDestroyCommandPool(device, gfxPool, null);
                }
                if (device != null) {
                    VK10.vkDestroyDevice(device, null);
                }
                if (messenger != 0L) {
                    EXTDebugUtils.vkDestroyDebugUtilsMessengerEXT(instance, messenger, null);
                }
                if (cb != null) {
                    cb.free();
                }
                VK10.vkDestroyInstance(instance, null);
            }
        }
    }

    private static boolean hasValidationLayer(MemoryStack stack) {
        IntBuffer count = stack.mallocInt(1);
        VK10.vkEnumerateInstanceLayerProperties(count, null);
        if (count.get(0) <= 0) {
            return false;
        }
        try (VkLayerProperties.Buffer layers = VkLayerProperties.calloc(count.get(0))) {
            VK10.vkEnumerateInstanceLayerProperties(count, layers);
            for (int i = 0; i < layers.capacity(); i++) {
                if ("VK_LAYER_KHRONOS_validation".equals(layers.get(i).layerNameString())) {
                    return true;
                }
            }
            return false;
        }
    }
}
