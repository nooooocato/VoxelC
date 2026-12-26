package dev.voxelc.core.hardware;

import java.util.Set;

/**
 * Discrete hardware specialization profile selected once at initialization time ({@code
 * [DEC-20261207-06]}).
 *
 * <p>Converged to 3 100%-wired SSBO profiles backed by the {@code 8x4}-swizzled {@code
 * VisBufferSsbo}, while keeping {@link #BASELINE_SSBO} as the overridable golden reference.
 */
public enum BackendProfile {

    /**
     * Golden reference Vulkan 1.2 profile: 1D SSBO visibility buffer, manual 4-tap Hi-Z, generic
     * subgroup math, and full FP32 precision.
     */
    BASELINE_SSBO(false, false, false),

    /**
     * Hardware-accelerated SSBO profile: 1D SSBO visibility buffer with hardware {@code
     * samplerFilterMinmax} 1-tap Hi-Z reduction, Wave32 fast-path (when supported), and full FP32
     * precision (ideal for Pascal {@code GP104} with 1:64 FP16).
     */
    IMR_SSBO_MINMAX(true, true, false),

    /**
     * Modern hardware-accelerated SSBO profile: 1D SSBO visibility buffer with hardware {@code
     * samplerFilterMinmax}, Wave32 fast-path (when supported), and native FP16 ({@code fast_half})
     * arithmetic.
     */
    IMR_SSBO_MODERN_FP16(true, true, true);

    private final boolean usesSamplerFilterMinmax;
    private final boolean usesWave32FastPath;
    private final boolean usesFastHalf;

    BackendProfile(
            boolean usesSamplerFilterMinmax, boolean usesWave32FastPath, boolean usesFastHalf) {
        this.usesSamplerFilterMinmax = usesSamplerFilterMinmax;
        this.usesWave32FastPath = usesWave32FastPath;
        this.usesFastHalf = usesFastHalf;
    }

    /**
     * @return {@code true} if Hi-Z queries use hardware {@code samplerFilterMinmax} reduction.
     */
    public boolean usesSamplerFilterMinmax() {
        return usesSamplerFilterMinmax;
    }

    /**
     * @return {@code true} if Wave32 subgroup fast path is enabled when supported by the device.
     */
    public boolean usesWave32FastPath() {
        return usesWave32FastPath;
    }

    /**
     * @return {@code true} if {@code fast_half} resolves to {@code half} (FP16).
     */
    public boolean usesFastHalf() {
        return usesFastHalf;
    }

    /**
     * Returns Vulkan device extensions explicitly required by this profile beyond baseline Vulkan
     * 1.2 core features (always empty for the 3 SSBO profiles).
     *
     * @return immutable set of required Vulkan extension names
     */
    public Set<String> requiredDeviceExtensions() {
        return Set.of();
    }
}
