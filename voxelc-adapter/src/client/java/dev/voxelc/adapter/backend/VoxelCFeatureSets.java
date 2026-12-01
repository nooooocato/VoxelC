package dev.voxelc.adapter.backend;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import org.lwjgl.vulkan.EXTShaderImageAtomicInt64;
import org.lwjgl.vulkan.EXTSubgroupSizeControl;
import org.lwjgl.vulkan.VkPhysicalDeviceShaderImageAtomicInt64FeaturesEXT;
import org.lwjgl.vulkan.VkPhysicalDeviceSubgroupSizeControlFeatures;

/**
 * VoxelC optional {@link FeatureSet} definitions registered into Renderpearl's
 * {@link VulkanFeatureSets#optionalFeatureSets()} via {@code VulkanFeatureSetsMixin}
 * (Spec Section 3.7).
 */
public final class VoxelCFeatureSets {

    /** {@code VkPhysicalDeviceSubgroupSizeControlFeatures} pNext descriptor. */
    public static final VulkanPNextStruct SUBGROUP_SIZE_CONTROL_FEATURES_STRUCT =
            new VulkanPNextStruct(VkPhysicalDeviceSubgroupSizeControlFeatures.class);

    /** {@code VkPhysicalDeviceShaderImageAtomicInt64FeaturesEXT} pNext descriptor. */
    public static final VulkanPNextStruct IMAGE_INT64_ATOMICS_FEATURES_STRUCT =
            new VulkanPNextStruct(VkPhysicalDeviceShaderImageAtomicInt64FeaturesEXT.class);

    /** Mandatory 64-bit buffer atomics required for unified 64-bit {@code visBuffer}. */
    public static final FeatureSet INT64_ATOMICS = new FeatureSet(
            "VoxelC Int64 Atomics",
            Set.of(),
            Set.of(
                    new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderInt64"),
                    new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "shaderBufferInt64Atomics")
            )
    );

    /** Optional 64-bit shared-memory atomics for lock-free Larrabee tile rasterization. */
    public static final FeatureSet SHARED_INT64_ATOMICS = new FeatureSet(
            "VoxelC Shared Int64 Atomics",
            Set.of(),
            Set.of(new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "shaderSharedInt64Atomics"))
    );

    /** Optional Vulkan 1.2 descriptor indexing features for bindless {@code set=1} textures. */
    public static final FeatureSet BINDLESS_TEXTURES = new FeatureSet(
            "VoxelC Bindless Textures",
            Set.of(),
            Set.of(
                    new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "descriptorBindingPartiallyBound"),
                    new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "descriptorBindingSampledImageUpdateAfterBind"),
                    new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "runtimeDescriptorArray"),
                    new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "shaderSampledImageArrayNonUniformIndexing")
            )
    );

    /** Optional subgroup size control extension and feature for Wave32 pinning. */
    public static final FeatureSet SUBGROUP_SIZE_CONTROL = new FeatureSet(
            "VoxelC Subgroup Size Control",
            Set.of(EXTSubgroupSizeControl.VK_EXT_SUBGROUP_SIZE_CONTROL_EXTENSION_NAME),
            Set.of(new VulkanFeature(SUBGROUP_SIZE_CONTROL_FEATURES_STRUCT, "subgroupSizeControl"))
    );

    /** Optional 64-bit storage image atomics extension for {@code R64_UINT} visibility buffer. */
    public static final FeatureSet IMAGE_INT64_ATOMICS = new FeatureSet(
            "VoxelC Image Int64 Atomics",
            Set.of(EXTShaderImageAtomicInt64.VK_EXT_SHADER_IMAGE_ATOMIC_INT64_EXTENSION_NAME),
            Set.of(new VulkanFeature(IMAGE_INT64_ATOMICS_FEATURES_STRUCT, "shaderImageInt64Atomics"))
    );

    private static final Set<FeatureSet> ALL_OPTIONAL;

    static {
        Set<FeatureSet> sets = new LinkedHashSet<>(5);
        sets.add(INT64_ATOMICS);
        sets.add(SHARED_INT64_ATOMICS);
        sets.add(BINDLESS_TEXTURES);
        sets.add(SUBGROUP_SIZE_CONTROL);
        sets.add(IMAGE_INT64_ATOMICS);
        ALL_OPTIONAL = Collections.unmodifiableSet(sets);
    }

    private VoxelCFeatureSets() {
    }

    /**
     * Returns all VoxelC optional {@link FeatureSet}s in deterministic registration order.
     *
     * @return immutable set of VoxelC feature sets
     */
    public static Set<FeatureSet> allOptionalFeatureSets() {
        return ALL_OPTIONAL;
    }
}
