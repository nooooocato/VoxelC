package dev.voxelc.core.vulkan.compute;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Fluent builder for {@link DescriptorPlan} enforcing Spec Section 3.4's strict Set 0 ordering:
 * {@code [0..S-1] STORAGE_BUFFER}, {@code [S..S+T-1] COMBINED_IMAGE_SAMPLER},
 * {@code [S+T..S+T+I-1] STORAGE_IMAGE}.
 */
public final class DescriptorPlanBuilder {

    private final List<String> ssbos = new ArrayList<>();
    private final List<String> samplers = new ArrayList<>();
    private final List<String> storageImages = new ArrayList<>();
    private final Set<String> seenNames = new HashSet<>();
    private int pushConstantBytes;
    private boolean usesBindlessSet1;

    /**
     * Appends a {@link DescriptorPlan.BindingType#STORAGE_BUFFER} binding.
     * Must be called before any sampler or storage image bindings.
     *
     * @param name logical binding name
     * @return this builder
     * @throws IllegalStateException if a sampler or storage image has already been declared
     */
    public DescriptorPlanBuilder ssbo(String name) {
        if (!samplers.isEmpty() || !storageImages.isEmpty()) {
            throw new IllegalStateException(
                    "Strict Set 0 order violation: SSBO '" + name + "' must precede samplers and storage images"
            );
        }
        registerName(name);
        ssbos.add(name);
        return this;
    }

    /**
     * Appends a {@link DescriptorPlan.BindingType#COMBINED_IMAGE_SAMPLER} binding.
     * Must be called before any storage image bindings.
     *
     * @param name logical binding name
     * @return this builder
     * @throws IllegalStateException if a storage image has already been declared
     */
    public DescriptorPlanBuilder sampler(String name) {
        if (!storageImages.isEmpty()) {
            throw new IllegalStateException(
                    "Strict Set 0 order violation: sampler '" + name + "' must precede storage images"
            );
        }
        registerName(name);
        samplers.add(name);
        return this;
    }

    /**
     * Appends a {@link DescriptorPlan.BindingType#STORAGE_IMAGE} binding.
     *
     * @param name logical binding name
     * @return this builder
     */
    public DescriptorPlanBuilder storageImage(String name) {
        registerName(name);
        storageImages.add(name);
        return this;
    }

    /**
     * Configures the push constant byte size (must be {@code >= 0} and a multiple of 4).
     *
     * @param bytes push constant size in bytes
     * @return this builder
     */
    public DescriptorPlanBuilder pushConstants(int bytes) {
        if (bytes < 0 || (bytes % 4) != 0) {
            throw new IllegalArgumentException("pushConstantBytes must be >= 0 and multiple of 4, got " + bytes);
        }
        this.pushConstantBytes = bytes;
        return this;
    }

    /**
     * Enables or disables the Vulkan 1.2 bindless texture descriptor set at {@code set=1, binding=0}.
     *
     * @param usesBindlessSet1 {@code true} if the pass accesses bindless textures
     * @return this builder
     */
    public DescriptorPlanBuilder bindlessSet1(boolean usesBindlessSet1) {
        this.usesBindlessSet1 = usesBindlessSet1;
        return this;
    }

    /**
     * Builds the immutable {@link DescriptorPlan}.
     *
     * @return validated descriptor plan
     */
    public DescriptorPlan build() {
        int total = ssbos.size() + samplers.size() + storageImages.size();
        List<DescriptorPlan.DescriptorBinding> bindings = new ArrayList<>(total);
        int idx = 0;
        for (String name : ssbos) {
            bindings.add(new DescriptorPlan.DescriptorBinding(
                    idx++, DescriptorPlan.BindingType.STORAGE_BUFFER, name
            ));
        }
        for (String name : samplers) {
            bindings.add(new DescriptorPlan.DescriptorBinding(
                    idx++, DescriptorPlan.BindingType.COMBINED_IMAGE_SAMPLER, name
            ));
        }
        for (String name : storageImages) {
            bindings.add(new DescriptorPlan.DescriptorBinding(
                    idx++, DescriptorPlan.BindingType.STORAGE_IMAGE, name
            ));
        }
        return new DescriptorPlan(
                bindings,
                ssbos.size(),
                samplers.size(),
                storageImages.size(),
                pushConstantBytes,
                usesBindlessSet1
        );
    }

    private void registerName(String name) {
        Objects.requireNonNull(name, "name");
        if (name.isBlank()) {
            throw new IllegalArgumentException("Descriptor binding name must not be blank");
        }
        if (!seenNames.add(name)) {
            throw new IllegalArgumentException("Duplicate descriptor binding name: " + name);
        }
    }
}
