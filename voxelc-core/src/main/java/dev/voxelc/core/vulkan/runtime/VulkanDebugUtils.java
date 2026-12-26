package dev.voxelc.core.vulkan.runtime;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTDebugUtils;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDebugUtilsLabelEXT;
import org.lwjgl.vulkan.VkDebugUtilsObjectNameInfoEXT;
import org.lwjgl.vulkan.VkDevice;

/**
 * Lightweight gated {@code VK_EXT_debug_utils} helper tagging all VoxelC-owned Vulkan objects and
 * command scopes with the {@value #PREFIX} namespace for SyncVal / VVL firewall isolation.
 */
public final class VulkanDebugUtils {

    /** Canonical namespace prefix for VoxelC-owned Vulkan debug names and command labels. */
    public static final String PREFIX = "VoxelC::";

    private VulkanDebugUtils() {}

    /**
     * Returns {@code true} when {@code VK_EXT_debug_utils} object naming is active on {@code
     * device}.
     */
    public static boolean isNamingSupported(VkDevice device) {
        if (device == null
                || device.getPhysicalDevice() == null
                || device.getPhysicalDevice().getInstance() == null) {
            return false;
        }
        var caps = device.getPhysicalDevice().getInstance().getCapabilities();
        return caps.VK_EXT_debug_utils && caps.vkSetDebugUtilsObjectNameEXT != 0L;
    }

    /**
     * Returns {@code true} when {@code VK_EXT_debug_utils} command labeling is active on {@code
     * cmd}.
     */
    public static boolean isLabelSupported(VkCommandBuffer cmd) {
        if (cmd == null || !isNamingSupported(cmd.getDevice())) {
            return false;
        }
        var caps = cmd.getDevice().getPhysicalDevice().getInstance().getCapabilities();
        return caps.vkCmdBeginDebugUtilsLabelEXT != 0L && caps.vkCmdEndDebugUtilsLabelEXT != 0L;
    }

    /** Assigns a {@code VoxelC::*} debug name to a Vulkan object handle when supported. */
    public static void nameObject(VkDevice device, int objectType, long handle, String localName) {
        if (handle == VK10.VK_NULL_HANDLE
                || localName == null
                || localName.isBlank()
                || !isNamingSupported(device)) {
            return;
        }
        String fullName = localName.startsWith(PREFIX) ? localName : PREFIX + localName;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDebugUtilsObjectNameInfoEXT info =
                    VkDebugUtilsObjectNameInfoEXT.calloc(stack)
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

    private static final ConcurrentHashMap<String, byte[]> LABEL_UTF8_CACHE =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, byte[]> PASS_LABEL_UTF8_CACHE =
            new ConcurrentHashMap<>();

    private static byte[] toUtf8NullTerminated(String fullName) {
        byte[] raw = fullName.getBytes(StandardCharsets.UTF_8);
        byte[] nt = new byte[raw.length + 1];
        System.arraycopy(raw, 0, nt, 0, raw.length);
        return nt;
    }

    /**
     * Opens a {@code VoxelC::pass/<passId>} command-buffer label scope with zero per-call
     * allocation.
     */
    public static boolean beginPassLabel(VkCommandBuffer cmd, String passId) {
        if (passId == null || passId.isBlank() || !isLabelSupported(cmd)) {
            return false;
        }
        byte[] ntBytes = PASS_LABEL_UTF8_CACHE.get(passId);
        if (ntBytes == null) {
            ntBytes =
                    PASS_LABEL_UTF8_CACHE.computeIfAbsent(
                            passId, id -> toUtf8NullTerminated(PREFIX + "pass/" + id));
        }
        return emitBeginLabel(cmd, ntBytes);
    }

    /**
     * Opens a {@code VoxelC::*} command-buffer label scope when supported (zero steady-state
     * alloc).
     */
    public static boolean beginLabel(VkCommandBuffer cmd, String localScope) {
        if (localScope == null || localScope.isBlank() || !isLabelSupported(cmd)) {
            return false;
        }
        byte[] ntBytes = LABEL_UTF8_CACHE.get(localScope);
        if (ntBytes == null) {
            ntBytes =
                    LABEL_UTF8_CACHE.computeIfAbsent(
                            localScope,
                            key ->
                                    toUtf8NullTerminated(
                                            key.startsWith(PREFIX) ? key : PREFIX + key));
        }
        return emitBeginLabel(cmd, ntBytes);
    }

    private static boolean emitBeginLabel(VkCommandBuffer cmd, byte[] ntBytes) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long nameAddr = stack.nmalloc(1, ntBytes.length);
            for (int i = 0; i < ntBytes.length; i++) {
                MemoryUtil.memPutByte(nameAddr + i, ntBytes[i]);
            }
            long labelAddr =
                    stack.ncalloc(VkDebugUtilsLabelEXT.ALIGNOF, 1, VkDebugUtilsLabelEXT.SIZEOF);
            VkDebugUtilsLabelEXT.nsType(
                    labelAddr, EXTDebugUtils.VK_STRUCTURE_TYPE_DEBUG_UTILS_LABEL_EXT);
            MemoryUtil.memPutAddress(labelAddr + VkDebugUtilsLabelEXT.PLABELNAME, nameAddr);
            EXTDebugUtils.nvkCmdBeginDebugUtilsLabelEXT(cmd, labelAddr);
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
