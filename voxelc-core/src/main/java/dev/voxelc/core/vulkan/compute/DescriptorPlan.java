package dev.voxelc.core.vulkan.compute;

import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceAccessMode;
import java.util.List;
import java.util.Objects;
import org.lwjgl.vulkan.VK10;

/**
 * Immutable descriptor layout contract for a Vulkan compute pass per Spec Section 3.4.
 *
 * <p>Enforces the strict contiguous binding ordering: {@code [0..S-1] STORAGE_BUFFER}, {@code
 * [S..S+T-1] COMBINED_IMAGE_SAMPLER}, {@code [S+T..S+T+I-1] STORAGE_IMAGE}, with every binding
 * typed to its canonical {@link EngineGraphResource} and {@link ResourceAccessMode}.
 *
 * @param bindings ordered contiguous descriptor bindings
 * @param ssboCount number of {@link BindingType#STORAGE_BUFFER} bindings ({@code S})
 * @param samplerCount number of {@link BindingType#COMBINED_IMAGE_SAMPLER} bindings ({@code T})
 * @param storageImageCount number of {@link BindingType#STORAGE_IMAGE} bindings ({@code I})
 * @param pushConstantBytes push constant block size in bytes ({@code >= 0}, multiple of 4)
 * @param usesBindless whether this pass binds the Vulkan 1.2 bindless texture array at {@code
 *     set=2}
 */
public record DescriptorPlan(
        List<DescriptorBinding> bindings,
        int ssboCount,
        int samplerCount,
        int storageImageCount,
        int pushConstantBytes,
        boolean usesBindless) {

    /** Supported descriptor binding categories in strict order. */
    public enum BindingType {
        STORAGE_BUFFER(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER),
        COMBINED_IMAGE_SAMPLER(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
        STORAGE_IMAGE(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE);

        private final int vkDescriptorType;

        BindingType(int vkDescriptorType) {
            this.vkDescriptorType = vkDescriptorType;
        }

        /** Returns the corresponding Vulkan {@code VkDescriptorType} constant. */
        public int vkDescriptorType() {
            return vkDescriptorType;
        }
    }

    /**
     * Subresource slot selector for multi-mip storage image bindings (e.g. merged SPD {@code
     * HIZ_BUILD}).
     */
    public enum SubresourceSlot {
        FULL(-1, -1, null),
        HIZ_SRC_MIP(0, 4, "uSrcMip"),
        HIZ_DST_MIP_0(0, 5, "uDstMip0"),
        HIZ_DST_MIP_1(1, 6, "uDstMip1"),
        HIZ_DST_MIP_2(2, 7, "uDstMip2"),
        HIZ_DST_MIP_3(3, 8, "uDstMip3"),
        HIZ_DST_MIP_4(4, 9, "uDstMip4"),
        HIZ_DST_MIP_5(4, 10, "uDstMip5"),
        HIZ_DST_MIP_6(4, 11, "uDstMip6");

        private final int stage0Mip;
        private final int stage1Mip;
        private final String slangName;

        SubresourceSlot(int stage0Mip, int stage1Mip, String slangName) {
            this.stage0Mip = stage0Mip;
            this.stage1Mip = stage1Mip;
            this.slangName = slangName;
        }

        /**
         * @return {@code true} if this slot selects an explicit Hi-Z mip view.
         */
        public boolean isHiZMip() {
            return stage0Mip >= 0;
        }

        /**
         * Resolves the target mip level for merged SPD Hi-Z stage {@code hiZStage} ({@code 0} or
         * {@code 1}).
         */
        public int resolveHiZMip(int hiZStage) {
            return hiZStage == 1 ? stage1Mip : stage0Mip;
        }

        /**
         * @return exact Slang binding identifier for Hi-Z mip slots, or {@code null} for {@link
         *     #FULL}.
         */
        public String slangName() {
            return slangName;
        }
    }

    /**
     * Single typed descriptor binding slot linked directly to its {@link EngineGraphResource} and
     * {@link ResourceAccessMode}.
     *
     * @param binding zero-based binding index within the descriptor set
     * @param type Vulkan descriptor type category
     * @param name exact Slang shader binding name (matching SPIR-V {@code OpName})
     * @param resource cataloged {@link EngineGraphResource} backing this binding
     * @param accessMode RenderGraph synchronization access mode for this binding
     * @param subresourceSlot optional subresource selector ({@link SubresourceSlot#FULL} for whole
     *     resources)
     */
    public record DescriptorBinding(
            int binding,
            BindingType type,
            String name,
            EngineGraphResource resource,
            ResourceAccessMode accessMode,
            SubresourceSlot subresourceSlot) {
        public DescriptorBinding {
            if (binding < 0) {
                throw new IllegalArgumentException("binding must be >= 0, got " + binding);
            }
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(name, "name");
            if (name.isBlank()) {
                throw new IllegalArgumentException("binding name must not be blank");
            }
            Objects.requireNonNull(resource, "resource");
            Objects.requireNonNull(accessMode, "accessMode");
            Objects.requireNonNull(subresourceSlot, "subresourceSlot");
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
                    "Binding list size ("
                            + bindings.size()
                            + ") does not match S+T+I ("
                            + expectedTotal
                            + ")");
        }
        if (pushConstantBytes < 0 || (pushConstantBytes % 4) != 0) {
            throw new IllegalArgumentException(
                    "pushConstantBytes must be >= 0 and a multiple of 4, got " + pushConstantBytes);
        }
        validateStrictOrdering(bindings, ssboCount, samplerCount, storageImageCount);
    }

    /** Returns the total number of descriptor bindings ({@code S + T + I}). */
    public int totalBindings() {
        return bindings.size();
    }

    /** Creates a new {@link DescriptorPlanBuilder}. */
    public static DescriptorPlanBuilder builder() {
        return new DescriptorPlanBuilder();
    }

    private static void validateStrictOrdering(
            List<DescriptorBinding> bindings,
            int ssboCount,
            int samplerCount,
            int storageImageCount) {
        int samplerEnd = ssboCount + samplerCount;
        int imageEnd = samplerEnd + storageImageCount;
        for (int i = 0; i < bindings.size(); i++) {
            DescriptorBinding b = bindings.get(i);
            if (b.binding() != i) {
                throw new IllegalArgumentException(
                        "Expected contiguous binding index "
                                + i
                                + ", got "
                                + b.binding()
                                + " ("
                                + b.name()
                                + ")");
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
                        "Strict ordering violated at binding "
                                + i
                                + " ("
                                + b.name()
                                + "): expected "
                                + expected
                                + ", got "
                                + b.type());
            }
        }
    }
}
