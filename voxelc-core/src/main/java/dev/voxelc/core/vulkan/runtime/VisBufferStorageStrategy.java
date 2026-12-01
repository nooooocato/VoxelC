package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.vulkan.compute.DescriptorPlan;
import org.lwjgl.vulkan.VK13;

import java.util.Objects;

/**
 * Initialization-time strategy encapsulating visibility-buffer storage layout, descriptor type,
 * and synchronization barrier metadata for a {@link BackendProfile}.
 */
public sealed interface VisBufferStorageStrategy
        permits VisBufferStorageStrategy.Ssbo, VisBufferStorageStrategy.ImageR64 {

    /**
     * Returns whether this strategy stores the visibility buffer in an {@code R64_UINT} storage image.
     *
     * @return {@code true} for {@code R64_UINT} storage image, {@code false} for 1D SSBO
     */
    boolean usesStorageImage();

    /**
     * Returns the Set 0 descriptor binding type for {@code visBuffer}.
     *
     * @return {@link DescriptorPlan.BindingType#STORAGE_IMAGE} or {@link DescriptorPlan.BindingType#STORAGE_BUFFER}
     */
    DescriptorPlan.BindingType descriptorBindingType();

    /**
     * Returns the Vulkan Sync2 access mask used after clearing the visibility buffer.
     *
     * @return Vulkan Sync2 access mask bits
     */
    long clearWriteAccessMask();

    /**
     * Assembles the {@link VisBufferStorageStrategy} for {@code profile}.
     *
     * @param profile active backend profile
     * @return matching visibility buffer strategy
     */
    static VisBufferStorageStrategy forProfile(BackendProfile profile) {
        Objects.requireNonNull(profile, "profile");
        return profile.usesImage64VisBuffer() ? ImageR64.INSTANCE : Ssbo.INSTANCE;
    }

    /** 1D SSBO ({@code RWStructuredBuffer<uint64_t>}) visibility buffer strategy. */
    record Ssbo() implements VisBufferStorageStrategy {
        static final Ssbo INSTANCE = new Ssbo();

        @Override
        public boolean usesStorageImage() {
            return false;
        }

        @Override
        public DescriptorPlan.BindingType descriptorBindingType() {
            return DescriptorPlan.BindingType.STORAGE_BUFFER;
        }

        @Override
        public long clearWriteAccessMask() {
            return VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT;
        }
    }

    /** 2D {@code R64_UINT} storage image visibility buffer strategy. */
    record ImageR64() implements VisBufferStorageStrategy {
        static final ImageR64 INSTANCE = new ImageR64();

        @Override
        public boolean usesStorageImage() {
            return true;
        }

        @Override
        public DescriptorPlan.BindingType descriptorBindingType() {
            return DescriptorPlan.BindingType.STORAGE_IMAGE;
        }

        @Override
        public long clearWriteAccessMask() {
            return VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT;
        }
    }
}
