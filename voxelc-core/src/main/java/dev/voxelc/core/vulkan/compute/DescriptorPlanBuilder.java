package dev.voxelc.core.vulkan.compute;

import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceAccessMode;
import dev.voxelc.core.rendergraph.resource.ResourceKind;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Fluent builder for Set 1 per-pass push {@link DescriptorPlan} contracts enforcing Spec Section
 * 3.4's strict binding ordering: {@code [0..S-1] STORAGE_BUFFER}, {@code [S..S+T-1]
 * COMBINED_IMAGE_SAMPLER}, {@code [S+T..S+T+I-1] STORAGE_IMAGE}.
 *
 * <p>Read-only Set 0 global resources ({@link EngineGraphResource#isSet0Global()}) are rejected so
 * Set 1 push descriptors hold strictly transient pass-local SSBOs and dynamic-layout images.
 */
public final class DescriptorPlanBuilder {

    private record PendingEntry(
            String name,
            EngineGraphResource resource,
            ResourceAccessMode accessMode,
            DescriptorPlan.SubresourceSlot subresourceSlot) {}

    private final List<PendingEntry> ssbos = new ArrayList<>();
    private final List<PendingEntry> samplers = new ArrayList<>();
    private final List<PendingEntry> storageImages = new ArrayList<>();
    private final Set<String> seenNames = new HashSet<>();
    private int pushConstantBytes;
    private boolean usesBindless;

    /** Appends a read-only {@link DescriptorPlan.BindingType#STORAGE_BUFFER} binding. */
    public DescriptorPlanBuilder ssbo(EngineGraphResource resource) {
        return ssbo(resource, ResourceAccessMode.READ_STORAGE);
    }

    /**
     * Appends a {@link DescriptorPlan.BindingType#STORAGE_BUFFER} binding with explicit access
     * mode.
     */
    public DescriptorPlanBuilder ssbo(EngineGraphResource resource, ResourceAccessMode accessMode) {
        Objects.requireNonNull(resource, "resource");
        Objects.requireNonNull(accessMode, "accessMode");
        if (resource.kind() != ResourceKind.BUFFER) {
            throw new IllegalArgumentException(
                    "SSBO binding requires a BUFFER resource, got " + resource);
        }
        if (resource.isSet0Global()) {
            throw new IllegalArgumentException(
                    "Set 0 global resource must not be declared in Set 1 push DescriptorPlan: "
                            + resource);
        }
        if (!samplers.isEmpty() || !storageImages.isEmpty()) {
            throw new IllegalStateException(
                    "Strict descriptor order violation: SSBO '"
                            + resource.slangName()
                            + "' must precede samplers and storage images");
        }
        String name = resource.slangName();
        registerName(name);
        ssbos.add(
                new PendingEntry(name, resource, accessMode, DescriptorPlan.SubresourceSlot.FULL));
        return this;
    }

    /**
     * Appends a {@link DescriptorPlan.BindingType#COMBINED_IMAGE_SAMPLER} binding ({@code
     * READ_SAMPLED}).
     */
    public DescriptorPlanBuilder sampler(EngineGraphResource resource) {
        return sampler(resource, ResourceAccessMode.READ_SAMPLED);
    }

    /**
     * Appends a {@link DescriptorPlan.BindingType#COMBINED_IMAGE_SAMPLER} binding with explicit
     * access mode.
     */
    public DescriptorPlanBuilder sampler(
            EngineGraphResource resource, ResourceAccessMode accessMode) {
        Objects.requireNonNull(resource, "resource");
        Objects.requireNonNull(accessMode, "accessMode");
        if (resource.kind() != ResourceKind.IMAGE) {
            throw new IllegalArgumentException(
                    "Sampler binding requires an IMAGE resource, got " + resource);
        }
        if (resource.isSet0Global()) {
            throw new IllegalArgumentException(
                    "Set 0 global resource must not be declared in Set 1 push DescriptorPlan: "
                            + resource);
        }
        if (!storageImages.isEmpty()) {
            throw new IllegalStateException(
                    "Strict descriptor order violation: sampler '"
                            + resource.slangName()
                            + "' must precede storage images");
        }
        String name = resource.slangName();
        registerName(name);
        samplers.add(
                new PendingEntry(name, resource, accessMode, DescriptorPlan.SubresourceSlot.FULL));
        return this;
    }

    /**
     * Appends a {@link DescriptorPlan.BindingType#STORAGE_IMAGE} binding with explicit access mode.
     */
    public DescriptorPlanBuilder storageImage(
            EngineGraphResource resource, ResourceAccessMode accessMode) {
        Objects.requireNonNull(resource, "resource");
        Objects.requireNonNull(accessMode, "accessMode");
        if (resource.kind() != ResourceKind.IMAGE) {
            throw new IllegalArgumentException(
                    "Storage image binding requires an IMAGE resource, got " + resource);
        }
        if (resource.isSet0Global()) {
            throw new IllegalArgumentException(
                    "Set 0 global resource must not be declared in Set 1 push DescriptorPlan: "
                            + resource);
        }
        String name = resource.slangName();
        registerName(name);
        storageImages.add(
                new PendingEntry(name, resource, accessMode, DescriptorPlan.SubresourceSlot.FULL));
        return this;
    }

    /**
     * Appends a Hi-Z mip subresource {@link DescriptorPlan.BindingType#COMBINED_IMAGE_SAMPLER}
     * binding.
     */
    public DescriptorPlanBuilder hiZMipSampler(
            DescriptorPlan.SubresourceSlot mipSlot, ResourceAccessMode accessMode) {
        Objects.requireNonNull(mipSlot, "mipSlot");
        Objects.requireNonNull(accessMode, "accessMode");
        if (!mipSlot.isHiZMip()) {
            throw new IllegalArgumentException(
                    "Expected a Hi-Z mip SubresourceSlot, got " + mipSlot);
        }
        if (!storageImages.isEmpty()) {
            throw new IllegalStateException(
                    "Strict descriptor order violation: sampler '"
                            + mipSlot.slangName()
                            + "' must precede storage images");
        }
        String name = mipSlot.slangName();
        registerName(name);
        samplers.add(new PendingEntry(name, EngineGraphResource.HIZ_PYRAMID, accessMode, mipSlot));
        return this;
    }

    /** Appends a Hi-Z mip subresource {@link DescriptorPlan.BindingType#STORAGE_IMAGE} binding. */
    public DescriptorPlanBuilder hiZMipStorageImage(
            DescriptorPlan.SubresourceSlot mipSlot, ResourceAccessMode accessMode) {
        Objects.requireNonNull(mipSlot, "mipSlot");
        Objects.requireNonNull(accessMode, "accessMode");
        if (!mipSlot.isHiZMip()) {
            throw new IllegalArgumentException(
                    "Expected a Hi-Z mip SubresourceSlot, got " + mipSlot);
        }
        String name = mipSlot.slangName();
        registerName(name);
        storageImages.add(
                new PendingEntry(name, EngineGraphResource.HIZ_PYRAMID, accessMode, mipSlot));
        return this;
    }

    /** Configures the push constant byte size (must be {@code >= 0} and a multiple of 4). */
    public DescriptorPlanBuilder pushConstants(int bytes) {
        if (bytes < 0 || (bytes % 4) != 0) {
            throw new IllegalArgumentException(
                    "pushConstantBytes must be >= 0 and multiple of 4, got " + bytes);
        }
        this.pushConstantBytes = bytes;
        return this;
    }

    /** Enables or disables the Vulkan 1.2 bindless texture descriptor set at {@code set=2}. */
    public DescriptorPlanBuilder bindless(boolean usesBindless) {
        this.usesBindless = usesBindless;
        return this;
    }

    /** Builds the immutable {@link DescriptorPlan}. */
    public DescriptorPlan build() {
        int total = ssbos.size() + samplers.size() + storageImages.size();
        List<DescriptorPlan.DescriptorBinding> bindings = new ArrayList<>(total);
        int idx = 0;
        for (PendingEntry e : ssbos) {
            bindings.add(
                    new DescriptorPlan.DescriptorBinding(
                            idx++,
                            DescriptorPlan.BindingType.STORAGE_BUFFER,
                            e.name,
                            e.resource,
                            e.accessMode,
                            e.subresourceSlot));
        }
        for (PendingEntry e : samplers) {
            bindings.add(
                    new DescriptorPlan.DescriptorBinding(
                            idx++,
                            DescriptorPlan.BindingType.COMBINED_IMAGE_SAMPLER,
                            e.name,
                            e.resource,
                            e.accessMode,
                            e.subresourceSlot));
        }
        for (PendingEntry e : storageImages) {
            bindings.add(
                    new DescriptorPlan.DescriptorBinding(
                            idx++,
                            DescriptorPlan.BindingType.STORAGE_IMAGE,
                            e.name,
                            e.resource,
                            e.accessMode,
                            e.subresourceSlot));
        }
        return new DescriptorPlan(
                bindings,
                ssbos.size(),
                samplers.size(),
                storageImages.size(),
                pushConstantBytes,
                usesBindless);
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
