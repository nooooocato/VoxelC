package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.hardware.BackendProfile;
import java.util.Objects;
import org.lwjgl.vulkan.EXTSamplerFilterMinmax;

/**
 * Initialization-time strategy encapsulating Hi-Z sampler reduction mode for a {@link
 * BackendProfile}.
 */
public sealed interface HiZSamplingStrategy
        permits HiZSamplingStrategy.Manual4Tap, HiZSamplingStrategy.SamplerMinmax {

    /**
     * Returns whether hardware {@code samplerFilterMinmax} reduction is active.
     *
     * @return {@code true} if hardware MIN/MAX sampler reduction is used
     */
    boolean usesSamplerFilterMinmax();

    /**
     * Returns the Vulkan {@code VkSamplerReductionMode} value, or {@code 0} when disabled.
     *
     * @return Vulkan reduction mode enum value
     */
    int samplerReductionModeVk();

    /**
     * Assembles the {@link HiZSamplingStrategy} for {@code profile}.
     *
     * @param profile active backend profile
     * @return matching Hi-Z sampling strategy
     */
    static HiZSamplingStrategy forProfile(BackendProfile profile) {
        Objects.requireNonNull(profile, "profile");
        return profile.usesSamplerFilterMinmax() ? SamplerMinmax.INSTANCE : Manual4Tap.INSTANCE;
    }

    /** Manual 4-tap software min reduction strategy. */
    record Manual4Tap() implements HiZSamplingStrategy {
        static final Manual4Tap INSTANCE = new Manual4Tap();

        @Override
        public boolean usesSamplerFilterMinmax() {
            return false;
        }

        @Override
        public int samplerReductionModeVk() {
            return 0;
        }
    }

    /** Hardware {@code VK_SAMPLER_REDUCTION_MODE_MIN_EXT} sampler reduction strategy. */
    record SamplerMinmax() implements HiZSamplingStrategy {
        static final SamplerMinmax INSTANCE = new SamplerMinmax();

        @Override
        public boolean usesSamplerFilterMinmax() {
            return true;
        }

        @Override
        public int samplerReductionModeVk() {
            return EXTSamplerFilterMinmax.VK_SAMPLER_REDUCTION_MODE_MIN_EXT;
        }
    }
}
