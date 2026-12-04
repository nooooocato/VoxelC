package dev.voxelc.adapter.dynamic;

import dev.voxelc.core.material.BindlessTextureRegistry;

import java.util.List;
import java.util.Objects;

/**
 * Resolves bindless texture slots for Stream 2 dynamic submissions (Spec Sections 4.3 & 5.3).
 *
 * <p>Explicitly locates {@code "Sampler0"} (never calling {@code getFirst()}, which returns
 * {@code "Sampler1"} overlay in Minecraft 26.3), and rejects {@code 0L} Vulkan view/sampler
 * handles without poisoning the bindless cache, falling back to slot {@code 0} ({@code uBlockAtlas}).
 */
public final class DynamicTextureResolver {

    /** Canonical albedo sampler name in Minecraft 26.3 {@code PreparedRenderType}. */
    public static final String SAMPLER_0_NAME = "Sampler0";

    /**
     * Pure DTO representing one named sampler entry from a render type's texture list.
     *
     * @param samplerName     shader sampler uniform name (e.g. {@code "Sampler0"}, {@code "Sampler1"})
     * @param textureKey      logical resource/texture key
     * @param imageViewHandle Vulkan {@code VkImageView} handle ({@code 0L} if uninitialized)
     * @param samplerHandle   Vulkan {@code VkSampler} handle ({@code 0L} if uninitialized)
     */
    public record SamplerBinding(
            String samplerName,
            String textureKey,
            long imageViewHandle,
            long samplerHandle
    ) {
        public SamplerBinding {
            Objects.requireNonNull(samplerName, "samplerName");
            Objects.requireNonNull(textureKey, "textureKey");
        }
    }

    private final BindlessTextureRegistry registry;

    /**
     * Creates a resolver backed by {@code registry}.
     *
     * @param registry bindless texture registry
     */
    public DynamicTextureResolver(BindlessTextureRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry");
    }

    /**
     * Locates {@code "Sampler0"} explicitly in {@code bindings} and registers or updates its
     * bindless slot. Returns {@link BindlessTextureRegistry#INVALID_SLOT} ({@code -1}) if
     * {@code Sampler0} is absent, carries a {@code 0L} view/sampler handle, or slots are exhausted.
     *
     * @param bindings ordered sampler bindings from a render type (may place {@code Sampler1} first)
     * @return assigned bindless slot, or {@link BindlessTextureRegistry#INVALID_SLOT} ({@code -1})
     */
    public int resolveSampler0Slot(List<SamplerBinding> bindings) {
        Objects.requireNonNull(bindings, "bindings");
        for (SamplerBinding binding : bindings) {
            if (SAMPLER_0_NAME.equals(binding.samplerName())) {
                if (binding.imageViewHandle() == 0L || binding.samplerHandle() == 0L) {
                    return BindlessTextureRegistry.INVALID_SLOT;
                }
                return registry.registerOrUpdate(
                        binding.textureKey(),
                        binding.imageViewHandle(),
                        binding.samplerHandle());
            }
        }
        return BindlessTextureRegistry.INVALID_SLOT;
    }
}
