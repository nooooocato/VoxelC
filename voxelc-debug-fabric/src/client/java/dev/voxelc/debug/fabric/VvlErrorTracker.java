package dev.voxelc.debug.fabric;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTDebugUtils;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDebugUtilsMessengerCallbackDataEXT;
import org.lwjgl.vulkan.VkDebugUtilsMessengerCallbackEXT;
import org.lwjgl.vulkan.VkDebugUtilsMessengerCreateInfoEXT;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkInstance;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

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
    private int totalErrorCount;
    private int retainedBaseIndex;
    private long logByteOffset;
    private String partialLine = "";

    private VkInstance messengerInstance;
    private VkDebugUtilsMessengerCallbackEXT messengerCallback;
    private long messengerHandle;
    private boolean messengerProbed;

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
        VkInstance instance = device.getPhysicalDevice().getInstance();
        if (instance == null || !instance.getCapabilities().VK_EXT_debug_utils) {
            return;
        }
        VkDebugUtilsMessengerCallbackEXT cb = VkDebugUtilsMessengerCallbackEXT.create(
                (severity, _, pCallbackData, _) -> {
                    if ((severity & EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT) != 0
                            && pCallbackData != 0L) {
                        VkDebugUtilsMessengerCallbackDataEXT data =
                                VkDebugUtilsMessengerCallbackDataEXT.create(pCallbackData);
                        String msg = data.pMessageString();
                        if (msg != null && !msg.isBlank()) {
                            recordValidationMessage(msg);
                        }
                    }
                    return VK10.VK_FALSE;
                });
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDebugUtilsMessengerCreateInfoEXT info = VkDebugUtilsMessengerCreateInfoEXT.calloc(stack)
                    .sType(EXTDebugUtils.VK_STRUCTURE_TYPE_DEBUG_UTILS_MESSENGER_CREATE_INFO_EXT)
                    .messageSeverity(EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT)
                    .messageType(EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT
                            | EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT)
                    .pfnUserCallback(cb);
            LongBuffer pMessenger = stack.mallocLong(1);
            int err = EXTDebugUtils.vkCreateDebugUtilsMessengerEXT(instance, info, null, pMessenger);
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
        if (message == null) {
            return;
        }
        String trimmed = message.trim();
        if (trimmed.isEmpty()) {
            return;
        }
        synchronized (errorLock) {
            if (!retainedErrors.isEmpty()) {
                String last = retainedErrors.getLast();
                if (last.equals(trimmed) || last.contains(trimmed) || trimmed.contains(last)) {
                    return;
                }
            }
            retainedErrors.add(trimmed);
            totalErrorCount++;
            if (retainedErrors.size() > MAX_RETAINED_ERRORS) {
                int drop = retainedErrors.size() - MAX_RETAINED_ERRORS;
                retainedErrors.subList(0, drop).clear();
                retainedBaseIndex += drop;
            }
        }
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
                        || line.contains("VK_ERROR_DEVICE_LOST")
                        || line.contains("VoxelC fatal render failure"));
    }

    /** @return cumulative count of unique VVL / fatal render errors captured since startup. */
    public int totalErrorCount() {
        synchronized (errorLock) {
            return totalErrorCount;
        }
    }

    /** @return up to the most recent {@value #MAX_RECENT_ERRORS} captured error lines. */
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
                EXTDebugUtils.vkDestroyDebugUtilsMessengerEXT(messengerInstance, messengerHandle, null);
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
