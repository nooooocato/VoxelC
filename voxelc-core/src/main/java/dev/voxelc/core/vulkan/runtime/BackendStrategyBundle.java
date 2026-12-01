package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.hardware.BackendProfile;

import java.util.Objects;

/**
 * Immutable bundle of initialization-time backend strategies assembled once from a
 * {@link BackendProfile} and passed into {@link VulkanFrameExecutor#recordFrame}.
 *
 * @param profile           active discrete backend profile
 * @param visBufferStrategy visibility buffer storage strategy
 * @param hiZStrategy       Hi-Z sampling strategy
 */
public record BackendStrategyBundle(
        BackendProfile profile,
        VisBufferStorageStrategy visBufferStrategy,
        HiZSamplingStrategy hiZStrategy
) {

    /** Golden reference strategy bundle for {@link BackendProfile#BASELINE_SSBO}. */
    public static final BackendStrategyBundle BASELINE = assemble(BackendProfile.BASELINE_SSBO);

    public BackendStrategyBundle {
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(visBufferStrategy, "visBufferStrategy");
        Objects.requireNonNull(hiZStrategy, "hiZStrategy");
    }

    /**
     * Assembles the complete strategy bundle for {@code profile}.
     *
     * @param profile active backend profile
     * @return assembled strategy bundle
     */
    public static BackendStrategyBundle assemble(BackendProfile profile) {
        Objects.requireNonNull(profile, "profile");
        return new BackendStrategyBundle(
                profile,
                VisBufferStorageStrategy.forProfile(profile),
                HiZSamplingStrategy.forProfile(profile)
        );
    }
}
