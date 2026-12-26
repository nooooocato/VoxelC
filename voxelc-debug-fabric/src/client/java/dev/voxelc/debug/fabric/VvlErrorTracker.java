package dev.voxelc.debug.fabric;

import dev.voxelc.core.vulkan.runtime.VulkanDebugUtils;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTDebugUtils;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDebugUtilsLabelEXT;
import org.lwjgl.vulkan.VkDebugUtilsMessengerCallbackDataEXT;
import org.lwjgl.vulkan.VkDebugUtilsMessengerCallbackEXT;
import org.lwjgl.vulkan.VkDebugUtilsMessengerCreateInfoEXT;
import org.lwjgl.vulkan.VkDebugUtilsObjectNameInfoEXT;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkInstance;

/**
 * Captures {@code VK_LAYER_KHRONOS_validation} errors and fatal render exceptions via both an
 * optional {@code VK_EXT_debug_utils} messenger hook and an incremental byte-offset scanner over
 * {@code <gameDir>/logs/latest.log}.
 */
public final class VvlErrorTracker implements AutoCloseable {

    private static final int MAX_RECENT_ERRORS = 32;
    private static final int MAX_RETAINED_ERRORS = 512;

    private final Path latestLogPath;
    private final Object errorLock = new Object();
    private final Object logReadLock = new Object();
    private final List<String> retainedErrors = new ArrayList<>();
    private final List<String> retainedExternalWarnings = new ArrayList<>();
    private int totalErrorCount;
    private int externalHostWarningCount;
    private int retainedBaseIndex;
    private long logByteOffset;
    private String partialLine = "";

    private VkInstance messengerInstance;
    private VkDebugUtilsMessengerCallbackEXT messengerCallback;
    private long messengerHandle;
    private boolean messengerProbed;
    private volatile boolean debugUtilsNamingAvailable;

    /**
     * Creates a tracker scanning {@code latestLogPath} (nullable in in-memory unit tests).
     *
     * @param latestLogPath path to {@code logs/latest.log}, or {@code null}
     */
    public VvlErrorTracker(Path latestLogPath) {
        this.latestLogPath = latestLogPath;
    }

    /**
     * Lazily attaches a {@code VK_EXT_debug_utils} validation error messenger to {@code device}'s
     * {@link VkInstance} when {@code VK_EXT_debug_utils} is enabled on the instance.
     *
     * @param device active Vulkan logical device (nullable)
     */
    public synchronized void attachDebugMessengerIfSupported(VkDevice device) {
        if (messengerProbed || device == null || device.getPhysicalDevice() == null) {
            return;
        }
        messengerProbed = true;
        debugUtilsNamingAvailable = VulkanDebugUtils.isNamingSupported(device);
        VkInstance instance = device.getPhysicalDevice().getInstance();
        if (instance == null || !instance.getCapabilities().VK_EXT_debug_utils) {
            return;
        }
        VkDebugUtilsMessengerCallbackEXT cb =
                VkDebugUtilsMessengerCallbackEXT.create((severity, _, pCallbackData, _) -> {
                    if ((severity & EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT)
                                    != 0
                            && pCallbackData != 0L) {
                        VkDebugUtilsMessengerCallbackDataEXT data =
                                VkDebugUtilsMessengerCallbackDataEXT.create(pCallbackData);
                        String msg = data.pMessageString();
                        if (msg != null && !msg.isBlank()) {
                            recordCallbackMessage(
                                    data.pMessageIdNameString(),
                                    msg,
                                    extractObjectNames(data),
                                    extractLabelNames(
                                            data.pCmdBufLabels(), data.cmdBufLabelCount()),
                                    extractLabelNames(data.pQueueLabels(), data.queueLabelCount()));
                        }
                    }
                    return VK10.VK_FALSE;
                });
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDebugUtilsMessengerCreateInfoEXT info =
                    VkDebugUtilsMessengerCreateInfoEXT.calloc(stack)
                            .sType(
                                    EXTDebugUtils
                                            .VK_STRUCTURE_TYPE_DEBUG_UTILS_MESSENGER_CREATE_INFO_EXT)
                            .messageSeverity(
                                    EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT)
                            .messageType(
                                    EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT
                                            | EXTDebugUtils
                                                    .VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT)
                            .pfnUserCallback(cb);
            LongBuffer pMessenger = stack.mallocLong(1);
            int err =
                    EXTDebugUtils.vkCreateDebugUtilsMessengerEXT(instance, info, null, pMessenger);
            if (err == VK10.VK_SUCCESS && pMessenger.get(0) != VK10.VK_NULL_HANDLE) {
                this.messengerInstance = instance;
                this.messengerCallback = cb;
                this.messengerHandle = pMessenger.get(0);
            } else {
                cb.free();
            }
        } catch (Throwable _) {
            cb.free();
        }
    }

    /**
     * Records a validation or render error line, deduplicating exact consecutive duplicates when
     * the same VVL message arrives via both debug messenger and {@code latest.log}.
     *
     * @param message raw validation or exception line
     */
    public void recordValidationMessage(String message) {
        recordCallbackMessage(null, message, List.of(), List.of(), List.of());
    }

    /**
     * Classifies and records a validation callback message with structured {@code
     * VK_EXT_debug_utils} object/label metadata. Fails closed into VoxelC hard errors whenever
     * {@code VK_EXT_debug_utils} naming is unavailable.
     */
    public void recordCallbackMessage(
            String messageIdName,
            String message,
            List<String> objectNames,
            List<String> cmdBufLabels,
            List<String> queueLabels) {
        if (message == null) {
            return;
        }
        String trimmed = message.trim();
        if (trimmed.isEmpty()) {
            return;
        }
        String formatted =
                (messageIdName != null
                                && !messageIdName.isBlank()
                                && !trimmed.contains(messageIdName))
                        ? "[" + messageIdName + "] " + trimmed
                        : trimmed;
        boolean countsAsVoxelC =
                !debugUtilsNamingAvailable
                        || isFatalEngineLine(formatted)
                        || referencesVoxelC(formatted, objectNames, cmdBufLabels, queueLabels);
        synchronized (errorLock) {
            if (countsAsVoxelC) {
                if (appendDeduplicated(retainedErrors, formatted)) {
                    totalErrorCount++;
                    if (retainedErrors.size() > MAX_RETAINED_ERRORS) {
                        int drop = retainedErrors.size() - MAX_RETAINED_ERRORS;
                        retainedErrors.subList(0, drop).clear();
                        retainedBaseIndex += drop;
                    }
                }
            } else if (appendDeduplicated(retainedExternalWarnings, formatted)) {
                externalHostWarningCount++;
                if (retainedExternalWarnings.size() > MAX_RETAINED_ERRORS) {
                    retainedExternalWarnings
                            .subList(0, retainedExternalWarnings.size() - MAX_RETAINED_ERRORS)
                            .clear();
                }
            }
        }
    }

    private static boolean appendDeduplicated(List<String> target, String entry) {
        if (!target.isEmpty()) {
            String last = target.getLast();
            if (last.equals(entry) || last.contains(entry) || entry.contains(last)) {
                return false;
            }
        }
        target.add(entry);
        return true;
    }

    private static boolean isFatalEngineLine(String line) {
        return line.contains("VK_ERROR_DEVICE_LOST")
                || line.contains("VoxelC fatal render failure");
    }

    private static boolean referencesVoxelC(
            String text,
            List<String> objectNames,
            List<String> cmdBufLabels,
            List<String> queueLabels) {
        if (text.contains(VulkanDebugUtils.PREFIX)) {
            return true;
        }
        return containsPrefix(objectNames)
                || containsPrefix(cmdBufLabels)
                || containsPrefix(queueLabels);
    }

    private static boolean containsPrefix(List<String> names) {
        if (names == null) {
            return false;
        }
        for (String name : names) {
            if (name != null && name.contains(VulkanDebugUtils.PREFIX)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> extractObjectNames(VkDebugUtilsMessengerCallbackDataEXT data) {
        int count = data.objectCount();
        VkDebugUtilsObjectNameInfoEXT.Buffer objects = data.pObjects();
        if (count <= 0 || objects == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            String n = objects.get(i).pObjectNameString();
            if (n != null && !n.isBlank()) {
                out.add(n);
            }
        }
        return out;
    }

    private static List<String> extractLabelNames(VkDebugUtilsLabelEXT.Buffer labels, int count) {
        if (count <= 0 || labels == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            String n = labels.get(i).pLabelNameString();
            if (n != null && !n.isBlank()) {
                out.add(n);
            }
        }
        return out;
    }

    /**
     * Incrementally scans any newly appended bytes in {@code logs/latest.log} for Vulkan validation
     * errors ({@code VUID-}, {@code Validation Error:}) or fatal VoxelC render failures.
     *
     * <p>Disk I/O runs under a dedicated {@code logReadLock} so it never blocks the native Vulkan
     * debug messenger callback on {@code errorLock}.
     */
    public void pollLogFile() {
        if (latestLogPath == null || !Files.isRegularFile(latestLogPath)) {
            return;
        }
        List<String> matchedLines = null;
        synchronized (logReadLock) {
            try (RandomAccessFile raf = new RandomAccessFile(latestLogPath.toFile(), "r")) {
                long len = raf.length();
                if (len < logByteOffset) {
                    logByteOffset = 0L;
                    partialLine = "";
                }
                if (len == logByteOffset) {
                    return;
                }
                long toRead = Math.min(len - logByteOffset, 4L * 1024L * 1024L);
                raf.seek(logByteOffset);
                byte[] chunk = new byte[(int) toRead];
                int actual = raf.read(chunk);
                if (actual <= 0) {
                    return;
                }
                logByteOffset += actual;
                String text = partialLine + new String(chunk, 0, actual, StandardCharsets.UTF_8);
                int start = 0;
                int nl;
                while ((nl = text.indexOf('\n', start)) >= 0) {
                    String line = text.substring(start, nl).stripTrailing();
                    if (isValidationLine(line)) {
                        if (matchedLines == null) {
                            matchedLines = new ArrayList<>();
                        }
                        matchedLines.add(line);
                    }
                    start = nl + 1;
                }
                partialLine = start < text.length() ? text.substring(start) : "";
            } catch (IOException _) {
                // Non-fatal if log file is rotated mid-read
            }
        }
        if (matchedLines != null) {
            for (String line : matchedLines) {
                recordValidationMessage(line);
            }
        }
    }

    private static boolean isValidationLine(String line) {
        return !line.isEmpty()
                && (line.contains("Validation Error:")
                        || line.contains("VUID-")
                        || line.contains("SYNC-")
                        || line.contains("VK_ERROR_DEVICE_LOST")
                        || line.contains("VoxelC fatal render failure"));
    }

    /**
     * @return {@code true} when {@code VK_EXT_debug_utils} {@code VoxelC::*} naming is active.
     */
    public boolean isDebugUtilsNamingAvailable() {
        return debugUtilsNamingAvailable;
    }

    void setDebugUtilsNamingAvailableForTest(boolean available) {
        this.debugUtilsNamingAvailable = available;
    }

    /**
     * @return cumulative count of hard VoxelC VVL/SyncVal errors (fail-closed if naming
     *     unavailable).
     */
    public int voxelCErrorCount() {
        synchronized (errorLock) {
            return totalErrorCount;
        }
    }

    /**
     * @return cumulative count of non-VoxelC host Renderpearl/GUI validation warnings when naming
     *     is active.
     */
    public int externalHostWarningCount() {
        synchronized (errorLock) {
            return externalHostWarningCount;
        }
    }

    /**
     * @return up to the most recent {@value #MAX_RECENT_ERRORS} non-VoxelC external host warnings.
     */
    public List<String> recentExternalHostWarnings() {
        synchronized (errorLock) {
            int size = retainedExternalWarnings.size();
            int from = Math.max(0, size - MAX_RECENT_ERRORS);
            return List.copyOf(retainedExternalWarnings.subList(from, size));
        }
    }

    /**
     * @return cumulative count of unique VVL / fatal render errors captured since startup.
     */
    public int totalErrorCount() {
        synchronized (errorLock) {
            return totalErrorCount;
        }
    }

    /**
     * @return up to the most recent {@value #MAX_RECENT_ERRORS} captured error lines.
     */
    public List<String> recentErrors() {
        synchronized (errorLock) {
            int size = retainedErrors.size();
            int from = Math.max(0, size - MAX_RECENT_ERRORS);
            return List.copyOf(retainedErrors.subList(from, size));
        }
    }

    /**
     * Returns all retained errors captured after {@code checkpointCount}.
     *
     * @param checkpointCount previous {@link #totalErrorCount()} snapshot
     * @return newly captured error lines (empty if none)
     */
    public List<String> errorsSince(int checkpointCount) {
        synchronized (errorLock) {
            if (checkpointCount >= totalErrorCount) {
                return List.of();
            }
            int relStart = Math.max(0, checkpointCount - retainedBaseIndex);
            if (relStart >= retainedErrors.size()) {
                return List.of();
            }
            return List.copyOf(retainedErrors.subList(relStart, retainedErrors.size()));
        }
    }

    @Override
    public synchronized void close() {
        if (messengerHandle != MemoryUtil.NULL && messengerInstance != null) {
            try {
                EXTDebugUtils.vkDestroyDebugUtilsMessengerEXT(
                        messengerInstance, messengerHandle, null);
            } catch (Throwable _) {
                // Ignore teardown errors after device/instance close
            }
            messengerHandle = MemoryUtil.NULL;
            messengerInstance = null;
        }
        if (messengerCallback != null) {
            messengerCallback.free();
            messengerCallback = null;
        }
    }
}
