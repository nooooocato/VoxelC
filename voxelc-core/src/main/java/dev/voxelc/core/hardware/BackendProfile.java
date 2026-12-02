package dev.voxelc.core.hardware;

import java.util.Set;

/**
 * Discrete hardware specialization profile selected once at initialization time.
 *
 * <p>Collapses fragmented capability booleans into a bounded set of coherent compile-time and
 * strategy configurations, while keeping {@link #BASELINE_SSBO} as the overridable golden
 * reference.
 */
public enum BackendProfile {

    /**
     * Golden reference Vulkan 1.2 profile: 1D SSBO visibility buffer, manual 4-tap Hi-Z,
     * generic subgroup math, and full FP32 precision.
     */
    BASELINE_SSBO(false, false, false, false, false, Set.of()),

    /**
     * Desktop IMR SSBO profile: 1D SSBO visibility buffer with hardware {@code samplerFilterMinmax}
     * 1-tap Hi-Z reduction and Wave32 subgroup fast-path (zero {@code VK_EXT_shader_image_atomic_int64}
     * requirement).
     */
    IMR_SSBO_MINMAX(false, true, true, false, false, Set.of()),

    /**
     * Desktop IMR profile using {@code R64_UINT} storage image visibility buffer and
     * {@code samplerFilterMinmax} hardware Hi-Z reduction.
     */
    IMR_IMAGE64_MINMAX(true, true, false, false, false,
            Set.of("VK_EXT_shader_image_atomic_int64")),

    /**
     * Modern desktop IMR profile enabling {@code R64_UINT} visibility image,
     * {@code samplerFilterMinmax}, Wave32 fast-path, FP16 math, and shared 64-bit atomics.
     */
    IMR_MODERN_FP16(true, true, true, true, true,
            Set.of("VK_EXT_shader_image_atomic_int64")),

    /**
     * Mobile TBDR low-bandwidth profile: keeps 1D SSBO visibility buffer (avoiding expensive
     * image64 atomics on tile memory) and enables FP16 arithmetic.
     */
    TBDR_LOW_BANDWIDTH(false, false, false, true, false, Set.of());

    private final boolean usesImage64VisBuffer;
    private final boolean usesSamplerFilterMinmax;
    private final boolean usesWave32FastPath;
    private final boolean usesFastHalf;
    private final boolean usesSharedInt64Atomics;
    private final Set<String> requiredDeviceExtensions;

    BackendProfile(
            boolean usesImage64VisBuffer,
            boolean usesSamplerFilterMinmax,
            boolean usesWave32FastPath,
            boolean usesFastHalf,
            boolean usesSharedInt64Atomics,
            Set<String> requiredDeviceExtensions) {
        this.usesImage64VisBuffer = usesImage64VisBuffer;
        this.usesSamplerFilterMinmax = usesSamplerFilterMinmax;
        this.usesWave32FastPath = usesWave32FastPath;
        this.usesFastHalf = usesFastHalf;
        this.usesSharedInt64Atomics = usesSharedInt64Atomics;
        this.requiredDeviceExtensions = Set.copyOf(requiredDeviceExtensions);
    }

    /** @return {@code true} if visibility buffer uses {@code R64_UINT} storage image instead of SSBO. */
    public boolean usesImage64VisBuffer() {
        return usesImage64VisBuffer;
    }

    /** @return {@code true} if Hi-Z queries use hardware {@code samplerFilterMinmax} reduction. */
    public boolean usesSamplerFilterMinmax() {
        return usesSamplerFilterMinmax;
    }

    /** @return {@code true} if Wave32 subgroup fast path is active. */
    public boolean usesWave32FastPath() {
        return usesWave32FastPath;
    }

    /** @return {@code true} if {@code fast_half} resolves to {@code half} (FP16). */
    public boolean usesFastHalf() {
        return usesFastHalf;
    }

    /** @return {@code true} if {@code shaderSharedInt64Atomics} is enabled. */
    public boolean usesSharedInt64Atomics() {
        return usesSharedInt64Atomics;
    }

    /**
     * Returns Vulkan device extensions explicitly required by this profile beyond baseline
     * Vulkan 1.2 core features.
     *
     * @return immutable set of required Vulkan extension names
     */
    public Set<String> requiredDeviceExtensions() {
        return requiredDeviceExtensions;
    }
}
