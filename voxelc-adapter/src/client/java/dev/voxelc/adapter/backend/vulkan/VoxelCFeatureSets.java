package dev.voxelc.adapter.backend.vulkan;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct;
import dev.voxelc.api.DiagnosticsSpi;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import org.lwjgl.vulkan.EXTSubgroupSizeControl;
import org.lwjgl.vulkan.KHRPipelineExecutableProperties;
import org.lwjgl.vulkan.KHRShaderIntegerDotProduct;
import org.lwjgl.vulkan.VkPhysicalDevicePipelineExecutablePropertiesFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceShaderIntegerDotProductFeatures;
import org.lwjgl.vulkan.VkPhysicalDeviceSubgroupSizeControlFeatures;

/**
 * VoxelC optional {@link FeatureSet} definitions registered into Renderpearl's {@link
 * VulkanFeatureSets#optionalFeatureSets()} via {@code VulkanFeatureSetsMixin} (Spec Section 3.7).
 */
public final class VoxelCFeatureSets {

    /** {@code VkPhysicalDeviceSubgroupSizeControlFeatures} pNext descriptor. */
    public static final VulkanPNextStruct SUBGROUP_SIZE_CONTROL_FEATURES_STRUCT =
            new VulkanPNextStruct(VkPhysicalDeviceSubgroupSizeControlFeatures.class);

    /** {@code VkPhysicalDeviceShaderIntegerDotProductFeatures} pNext descriptor. */
    public static final VulkanPNextStruct SHADER_INTEGER_DOT_PRODUCT_FEATURES_STRUCT =
            new VulkanPNextStruct(VkPhysicalDeviceShaderIntegerDotProductFeatures.class);

    /** {@code VkPhysicalDevicePipelineExecutablePropertiesFeaturesKHR} pNext descriptor. */
    public static final VulkanPNextStruct PIPELINE_EXECUTABLE_FEATURES_STRUCT =
            new VulkanPNextStruct(VkPhysicalDevicePipelineExecutablePropertiesFeaturesKHR.class);

    /** Mandatory 64-bit buffer atomics required for unified 64-bit {@code visBuffer}. */
    public static final FeatureSet INT64_ATOMICS =
            new FeatureSet(
                    "VoxelC Int64 Atomics",
                    Set.of(),
                    Set.of(
                            new VulkanFeature(
                                    VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderInt64"),
                            new VulkanFeature(
                                    VulkanFeatureSets.VK12_FEATURES_STRUCT,
                                    "shaderBufferInt64Atomics")));

    /** Optional 64-bit shared-memory atomics for lock-free Larrabee tile rasterization. */
    public static final FeatureSet SHARED_INT64_ATOMICS =
            new FeatureSet(
                    "VoxelC Shared Int64 Atomics",
                    Set.of(),
                    Set.of(
                            new VulkanFeature(
                                    VulkanFeatureSets.VK12_FEATURES_STRUCT,
                                    "shaderSharedInt64Atomics")));

    /** Optional Vulkan 1.2 descriptor indexing features for bindless {@code set=1} textures. */
    public static final FeatureSet BINDLESS_TEXTURES =
            new FeatureSet(
                    "VoxelC Bindless Textures",
                    Set.of(),
                    Set.of(
                            new VulkanFeature(
                                    VulkanFeatureSets.VK12_FEATURES_STRUCT,
                                    "descriptorBindingPartiallyBound"),
                            new VulkanFeature(
                                    VulkanFeatureSets.VK12_FEATURES_STRUCT,
                                    "descriptorBindingSampledImageUpdateAfterBind"),
                            new VulkanFeature(
                                    VulkanFeatureSets.VK12_FEATURES_STRUCT,
                                    "runtimeDescriptorArray"),
                            new VulkanFeature(
                                    VulkanFeatureSets.VK12_FEATURES_STRUCT,
                                    "shaderSampledImageArrayNonUniformIndexing")));

    /** Optional subgroup size control extension and feature for Wave32 pinning. */
    public static final FeatureSet SUBGROUP_SIZE_CONTROL =
            new FeatureSet(
                    "VoxelC Subgroup Size Control",
                    Set.of(EXTSubgroupSizeControl.VK_EXT_SUBGROUP_SIZE_CONTROL_EXTENSION_NAME),
                    Set.of(
                            new VulkanFeature(
                                    SUBGROUP_SIZE_CONTROL_FEATURES_STRUCT, "subgroupSizeControl")));

    /**
     * Storage image read/write without format required by Vulkan 1.2 VVL for formatless {@code
     * RWTexture2D}.
     */
    public static final FeatureSet FORMATLESS_STORAGE_IMAGES =
            new FeatureSet(
                    "VoxelC Formatless Storage Images",
                    Set.of(),
                    Set.of(
                            new VulkanFeature(
                                    VulkanFeatureSets.VK10_FEATURES_STRUCT,
                                    "shaderStorageImageReadWithoutFormat"),
                            new VulkanFeature(
                                    VulkanFeatureSets.VK10_FEATURES_STRUCT,
                                    "shaderStorageImageWriteWithoutFormat")));

    /** Optional Vulkan 1.2 hardware MIN/MAX sampler reduction for single-tap Hi-Z culling. */
    public static final FeatureSet SAMPLER_FILTER_MINMAX =
            new FeatureSet(
                    "VoxelC Sampler Filter Minmax",
                    Set.of(),
                    Set.of(
                            new VulkanFeature(
                                    VulkanFeatureSets.VK12_FEATURES_STRUCT,
                                    "samplerFilterMinmax")));

    /**
     * Optional Vulkan 1.2 16-bit floating-point shader arithmetic ({@code OpCapability Float16}).
     */
    public static final FeatureSet SHADER_FLOAT16 =
            new FeatureSet(
                    "VoxelC Shader Float16",
                    Set.of(),
                    Set.of(
                            new VulkanFeature(
                                    VulkanFeatureSets.VK12_FEATURES_STRUCT, "shaderFloat16")));

    /** Optional {@code VK_KHR_shader_integer_dot_product} for 4x8-bit packed hardware DP4A. */
    public static final FeatureSet SHADER_INTEGER_DOT_PRODUCT =
            new FeatureSet(
                    "VoxelC Shader Integer Dot Product",
                    Set.of(
                            KHRShaderIntegerDotProduct
                                    .VK_KHR_SHADER_INTEGER_DOT_PRODUCT_EXTENSION_NAME),
                    Set.of(
                            new VulkanFeature(
                                    SHADER_INTEGER_DOT_PRODUCT_FEATURES_STRUCT,
                                    "shaderIntegerDotProduct")));

    /** Optional Vulkan 1.0 hardware anisotropic texture filtering for Tier A array samplers. */
    public static final FeatureSet SAMPLER_ANISOTROPY =
            new FeatureSet(
                    "VoxelC Sampler Anisotropy",
                    Set.of(),
                    Set.of(
                            new VulkanFeature(
                                    VulkanFeatureSets.VK10_FEATURES_STRUCT, "samplerAnisotropy")));

    /**
     * Agent-gated {@code VK_KHR_pipeline_executable_properties} for runtime ISA/statistics capture.
     */
    public static final FeatureSet PIPELINE_EXECUTABLE_PROPERTIES =
            new FeatureSet(
                    "VoxelC Pipeline Executable Properties",
                    Set.of(
                            KHRPipelineExecutableProperties
                                    .VK_KHR_PIPELINE_EXECUTABLE_PROPERTIES_EXTENSION_NAME),
                    Set.of(
                            new VulkanFeature(
                                    PIPELINE_EXECUTABLE_FEATURES_STRUCT,
                                    "pipelineExecutableInfo")));

    private static final Set<FeatureSet> ALL_OPTIONAL;
    private static final Set<FeatureSet> ALL_OPTIONAL_WITH_ISA;

    static {
        Set<FeatureSet> sets = new LinkedHashSet<>(10);
        sets.add(INT64_ATOMICS);
        sets.add(SHARED_INT64_ATOMICS);
        sets.add(BINDLESS_TEXTURES);
        sets.add(SUBGROUP_SIZE_CONTROL);
        sets.add(FORMATLESS_STORAGE_IMAGES);
        sets.add(SAMPLER_FILTER_MINMAX);
        sets.add(SHADER_FLOAT16);
        sets.add(SHADER_INTEGER_DOT_PRODUCT);
        sets.add(SAMPLER_ANISOTROPY);
        ALL_OPTIONAL = Collections.unmodifiableSet(sets);

        Set<FeatureSet> withIsa = new LinkedHashSet<>(sets);
        withIsa.add(PIPELINE_EXECUTABLE_PROPERTIES);
        ALL_OPTIONAL_WITH_ISA = Collections.unmodifiableSet(withIsa);
    }

    private VoxelCFeatureSets() {}

    /**
     * Returns all VoxelC optional {@link FeatureSet}s in deterministic registration order,
     * including {@link #PIPELINE_EXECUTABLE_PROPERTIES} only when {@code voxelc-agent} shader ISA
     * inspection is active.
     *
     * @return immutable set of VoxelC feature sets
     */
    public static Set<FeatureSet> allOptionalFeatureSets() {
        return allOptionalFeatureSets(DiagnosticsSpi.isShaderIsaInspectionEnabled());
    }

    /**
     * Returns VoxelC optional {@link FeatureSet}s with explicit ISA inspection gating.
     *
     * @param includePipelineExecutableProperties whether to include {@link
     *     #PIPELINE_EXECUTABLE_PROPERTIES}
     * @return immutable set of VoxelC feature sets
     */
    public static Set<FeatureSet> allOptionalFeatureSets(
            boolean includePipelineExecutableProperties) {
        return includePipelineExecutableProperties ? ALL_OPTIONAL_WITH_ISA : ALL_OPTIONAL;
    }
}
