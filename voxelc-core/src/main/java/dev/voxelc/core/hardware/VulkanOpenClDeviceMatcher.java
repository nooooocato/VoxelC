package dev.voxelc.core.hardware;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Pairs a Vulkan physical device with an OpenCL GPU device using strict Spec Section 4.1 priority:
 * {@code UUID (16B) -> LUID (8B) -> PCI BDF (4-tuple) -> Vendor ID + normalized name substring}.
 */
public final class VulkanOpenClDeviceMatcher {

    private static final int UUID_LENGTH = 16;
    private static final int LUID_LENGTH = 8;

    private VulkanOpenClDeviceMatcher() {
    }

    /**
     * Strategy that produced a device match.
     */
    public enum MatchStrategy {
        UUID,
        LUID,
        PCI_BDF,
        VENDOR_AND_NAME,
        NONE
    }

    /**
     * Result of matching a Vulkan device against OpenCL candidates.
     *
     * @param matchedDevice matched OpenCL device, if any
     * @param strategy      strategy used to match
     */
    public record MatchResult(Optional<OpenClDeviceInfo> matchedDevice, MatchStrategy strategy) {
        public MatchResult {
            Objects.requireNonNull(matchedDevice, "matchedDevice");
            Objects.requireNonNull(strategy, "strategy");
        }
    }

    /**
     * Finds the best matching OpenCL device for {@code vkDevice}.
     *
     * @param vkDevice  probed Vulkan physical device
     * @param clDevices probed OpenCL GPU candidates
     * @return match result with winning strategy
     */
    public static MatchResult match(VulkanPhysicalDeviceInfo vkDevice, List<OpenClDeviceInfo> clDevices) {
        Objects.requireNonNull(vkDevice, "vkDevice");
        if (clDevices == null || clDevices.isEmpty()) {
            return new MatchResult(Optional.empty(), MatchStrategy.NONE);
        }

        byte[] vkUuid = vkDevice.deviceUuid();
        if (isNonZeroBytes(vkUuid, UUID_LENGTH)) {
            for (OpenClDeviceInfo cl : clDevices) {
                if (isNonZeroBytes(cl.deviceUuid(), UUID_LENGTH) && Arrays.equals(vkUuid, cl.deviceUuid())) {
                    return new MatchResult(Optional.of(cl), MatchStrategy.UUID);
                }
            }
        }

        byte[] vkLuid = vkDevice.deviceLuid();
        if (isNonZeroBytes(vkLuid, LUID_LENGTH)) {
            for (OpenClDeviceInfo cl : clDevices) {
                if (isNonZeroBytes(cl.deviceLuid(), LUID_LENGTH) && Arrays.equals(vkLuid, cl.deviceLuid())) {
                    return new MatchResult(Optional.of(cl), MatchStrategy.LUID);
                }
            }
        }

        PciBusInfo vkBdf = vkDevice.pciBusInfo();
        if (vkBdf != null) {
            for (OpenClDeviceInfo cl : clDevices) {
                if (vkBdf.equals(cl.pciBusInfo())) {
                    return new MatchResult(Optional.of(cl), MatchStrategy.PCI_BDF);
                }
            }
        }

        String normalizedVkName = normalizeName(vkDevice.deviceName());
        if (!normalizedVkName.isEmpty()) {
            for (OpenClDeviceInfo cl : clDevices) {
                if (cl.vendorId() != vkDevice.vendorId()) {
                    continue;
                }
                String normalizedClName = normalizeName(cl.deviceName());
                if (!normalizedClName.isEmpty()
                        && (normalizedVkName.contains(normalizedClName)
                                || normalizedClName.contains(normalizedVkName))) {
                    return new MatchResult(Optional.of(cl), MatchStrategy.VENDOR_AND_NAME);
                }
            }
        }

        return new MatchResult(Optional.empty(), MatchStrategy.NONE);
    }

    private static boolean isNonZeroBytes(byte[] bytes, int expectedLength) {
        if (bytes == null || bytes.length != expectedLength) {
            return false;
        }
        for (byte b : bytes) {
            if (b != 0) {
                return true;
            }
        }
        return false;
    }

    static String normalizeName(String name) {
        if (name == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = Character.toLowerCase(name.charAt(i));
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sb.append(c);
            }
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }
}
