package dev.voxelc.core.vulkan.runtime;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.EXTDebugUtils;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDebugUtilsLabelEXT;
import org.lwjgl.vulkan.VkDebugUtilsObjectNameInfoEXT;
import org.lwjgl.vulkan.VkDevice;

/**
 * Lightweight gated {@code VK_EXT_debug_utils} helper tagging all VoxelC-owned Vulkan objects
 * and command scopes with the {@value #PREFIX} namespace for SyncVal / VVL firewall isolation.
 */
public final class VulkanDebugUtils {

    /** Canonical namespace prefix for VoxelC-owned Vulkan debug names and command labels. */
    public static final String PREFIX = "VoxelC::";

    private VulkanDebugUtils() {
    }

    /** Returns {@code true} when {@code VK_EXT_debug_utils} object naming is active on {@code device}. */
    public static boolean isNamingSupported(VkDevice device) {
        if (device == null || device.getPhysicalDevice() == null || device.getPhysicalDevice().getInstance() == null) {
            return false;
        }
        var caps = device.getPhysicalDevice().getInstance().getCapabilities();
        return caps.VK_EXT_debug_utils && caps.vkSetDebugUtilsObjectNameEXT != 0L;
    }

    /** Returns {@code true} when {@code VK_EXT_debug_utils} command labeling is active on {@code cmd}. */
    public static boolean isLabelSupported(VkCommandBuffer cmd) {
        if (cmd == null || !isNamingSupported(cmd.getDevice())) {
            return false;
        }
        var caps = cmd.getDevice().getPhysicalDevice().getInstance().getCapabilities();
        return caps.vkCmdBeginDebugUtilsLabelEXT != 0L && caps.vkCmdEndDebugUtilsLabelEXT != 0L;
    }

    /** Assigns a {@code VoxelC::*} debug name to a Vulkan object handle when supported. */
    public static void nameObject(VkDevice device, int objectType, long handle, String localName) {
        if (handle == VK10.VK_NULL_HANDLE || localName == null || localName.isBlank() || !isNamingSupported(device)) {
            return;
        }
        String fullName = localName.startsWith(PREFIX) ? localName : PREFIX + localName;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDebugUtilsObjectNameInfoEXT info = VkDebugUtilsObjectNameInfoEXT.calloc(stack)
                    .sType(EXTDebugUtils.VK_STRUCTURE_TYPE_DEBUG_UTILS_OBJECT_NAME_INFO_EXT)
                    .objectType(objectType)
                    .objectHandle(handle)
                    .pObjectName(stack.UTF8(fullName));
            EXTDebugUtils.vkSetDebugUtilsObjectNameEXT(device, info);
        }
    }

    /** Assigns a {@code VoxelC::*} debug name to a {@code VkBuffer}. */
    public static void nameBuffer(VkDevice device, long buffer, String localName) {
        nameObject(device, VK10.VK_OBJECT_TYPE_BUFFER, buffer, localName);
    }

    /** Assigns a {@code VoxelC::*} debug name to a {@code VkImage}. */
    public static void nameImage(VkDevice device, long image, String localName) {
        nameObject(device, VK10.VK_OBJECT_TYPE_IMAGE, image, localName);
    }

    /** Assigns a {@code VoxelC::*} debug name to a {@code VkPipeline}. */
    public static void namePipeline(VkDevice device, long pipeline, String localName) {
        nameObject(device, VK10.VK_OBJECT_TYPE_PIPELINE, pipeline, localName);
    }

    /** Opens a {@code VoxelC::*} command-buffer label scope when supported. */
    public static boolean beginLabel(VkCommandBuffer cmd, String localScope) {
        if (localScope == null || localScope.isBlank() || !isLabelSupported(cmd)) {
            return false;
        }
        String fullName = localScope.startsWith(PREFIX) ? localScope : PREFIX + localScope;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDebugUtilsLabelEXT label = VkDebugUtilsLabelEXT.calloc(stack)
                    .sType(EXTDebugUtils.VK_STRUCTURE_TYPE_DEBUG_UTILS_LABEL_EXT)
                    .pLabelName(stack.UTF8(fullName));
            EXTDebugUtils.vkCmdBeginDebugUtilsLabelEXT(cmd, label);
        }
        return true;
    }

    /** Closes a previously opened command-buffer label scope. */
    public static void endLabel(VkCommandBuffer cmd, boolean opened) {
        if (opened && isLabelSupported(cmd)) {
            EXTDebugUtils.vkCmdEndDebugUtilsLabelEXT(cmd);
        }
    }
}
