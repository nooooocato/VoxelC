package dev.voxelc.core.vulkan.compute;

import java.util.List;
import java.util.Objects;
import org.lwjgl.vulkan.VK10;

/**
 * Immutable Set 0 descriptor layout contract for a Vulkan compute pass per Spec Section 3.4.
 *
 * <p>Enforces the strict contiguous Set 0 binding ordering:
 * {@code [0..S-1] STORAGE_BUFFER}, {@code [S..S+T-1] COMBINED_IMAGE_SAMPLER},
 * {@code [S+T..S+T+I-1] STORAGE_IMAGE}.
 *
 * @param bindings          ordered contiguous Set 0 bindings
 * @param ssboCount         number of {@link BindingType#STORAGE_BUFFER} bindings ({@code S})
 * @param samplerCount      number of {@link BindingType#COMBINED_IMAGE_SAMPLER} bindings ({@code T})
 * @param storageImageCount number of {@link BindingType#STORAGE_IMAGE} bindings ({@code I})
 * @param pushConstantBytes push constant block size in bytes ({@code >= 0}, multiple of 4)
 * @param usesBindlessSet1  whether this pass binds the Vulkan 1.2 bindless texture array at {@code set=1, binding=0}
 */
public record DescriptorPlan(
        List<DescriptorBinding> bindings,
        int ssboCount,
        int samplerCount,
        int storageImageCount,
        int pushConstantBytes,
        boolean usesBindlessSet1
) {

    /**
     * Supported Set 0 descriptor binding categories in strict order.
     */
    public enum BindingType {
        STORAGE_BUFFER(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER),
        COMBINED_IMAGE_SAMPLER(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
        STORAGE_IMAGE(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE);

        private final int vkDescriptorType;

        BindingType(int vkDescriptorType) {
            this.vkDescriptorType = vkDescriptorType;
        }

        /**
         * Returns the corresponding Vulkan {@code VkDescriptorType} constant.
         *
         * @return Vulkan descriptor type
         */
        public int vkDescriptorType() {
            return vkDescriptorType;
        }
    }

    /**
     * Single typed Set 0 descriptor binding slot.
     *
     * @param binding zero-based Set 0 binding index
     * @param type    descriptor type
     * @param name    logical binding name matching the Slang shader declaration
     */
    public record DescriptorBinding(int binding, BindingType type, String name) {
        public DescriptorBinding {
            if (binding < 0) {
                throw new IllegalArgumentException("binding must be >= 0, got " + binding);
            }
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(name, "name");
            if (name.isBlank()) {
                throw new IllegalArgumentException("binding name must not be blank");
            }
        }
    }

    public DescriptorPlan {
        bindings = List.copyOf(Objects.requireNonNull(bindings, "bindings"));
        if (ssboCount < 0 || samplerCount < 0 || storageImageCount < 0) {
            throw new IllegalArgumentException("Binding counts must be non-negative");
        }
        int expectedTotal = ssboCount + samplerCount + storageImageCount;
        if (bindings.size() != expectedTotal) {
            throw new IllegalArgumentException(
                    "Binding list size (" + bindings.size() + ") does not match S+T+I (" + expectedTotal + ")"
            );
        }
        if (pushConstantBytes < 0 || (pushConstantBytes % 4) != 0) {
            throw new IllegalArgumentException(
                    "pushConstantBytes must be >= 0 and a multiple of 4, got " + pushConstantBytes
            );
        }
        validateStrictOrdering(bindings, ssboCount, samplerCount, storageImageCount);
    }

    /**
     * Returns the total number of Set 0 descriptor bindings ({@code S + T + I}).
     *
     * @return total binding count
     */
    public int totalBindings() {
        return bindings.size();
    }

    /**
     * Creates a new {@link DescriptorPlanBuilder}.
     *
     * @return builder instance
     */
    public static DescriptorPlanBuilder builder() {
        return new DescriptorPlanBuilder();
    }

    private static void validateStrictOrdering(
            List<DescriptorBinding> bindings,
            int ssboCount,
            int samplerCount,
            int storageImageCount
    ) {
        int samplerEnd = ssboCount + samplerCount;
        int imageEnd = samplerEnd + storageImageCount;
        for (int i = 0; i < bindings.size(); i++) {
            DescriptorBinding b = bindings.get(i);
            if (b.binding() != i) {
                throw new IllegalArgumentException(
                        "Expected contiguous binding index " + i + ", got " + b.binding() + " (" + b.name() + ")"
                );
            }
            BindingType expected;
            if (i < ssboCount) {
                expected = BindingType.STORAGE_BUFFER;
            } else if (i < samplerEnd) {
                expected = BindingType.COMBINED_IMAGE_SAMPLER;
            } else if (i < imageEnd) {
                expected = BindingType.STORAGE_IMAGE;
            } else {
                throw new IllegalStateException("Unexpected binding index " + i);
            }
            if (b.type() != expected) {
                throw new IllegalArgumentException(
                        "Strict Set 0 ordering violated at binding " + i + " (" + b.name()
                                + "): expected " + expected + ", got " + b.type()
                );
            }
        }
    }
}
