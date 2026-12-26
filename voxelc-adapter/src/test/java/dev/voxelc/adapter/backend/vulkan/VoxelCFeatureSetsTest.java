package dev.voxelc.adapter.backend.vulkan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceInfo;
import dev.voxelc.testutil.HardwareProbeFixtures;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.EXTSubgroupSizeControl;

class VoxelCFeatureSetsTest {

    @Test
    void definesAllOptionalFeatureSetsWithExpectedFeaturesAndExtensions() {
        Set<FeatureSet> all = VoxelCFeatureSets.allOptionalFeatureSets(false);
        assertEquals(9, all.size());
        assertTrue(all.contains(VoxelCFeatureSets.INT64_ATOMICS));
        assertTrue(all.contains(VoxelCFeatureSets.SHARED_INT64_ATOMICS));
        assertTrue(all.contains(VoxelCFeatureSets.BINDLESS_TEXTURES));
        assertTrue(all.contains(VoxelCFeatureSets.SUBGROUP_SIZE_CONTROL));
        assertTrue(all.contains(VoxelCFeatureSets.FORMATLESS_STORAGE_IMAGES));
        assertTrue(all.contains(VoxelCFeatureSets.SAMPLER_FILTER_MINMAX));
        assertTrue(all.contains(VoxelCFeatureSets.SHADER_FLOAT16));
        assertTrue(all.contains(VoxelCFeatureSets.SHADER_INTEGER_DOT_PRODUCT));
        assertTrue(all.contains(VoxelCFeatureSets.SAMPLER_ANISOTROPY));

        List<String> int64Names =
                VoxelCFeatureSets.INT64_ATOMICS.features().stream()
                        .map(VulkanFeature::name)
                        .toList();
        assertTrue(int64Names.contains("shaderInt64"));
        assertTrue(int64Names.contains("shaderBufferInt64Atomics"));

        List<String> sharedNames =
                VoxelCFeatureSets.SHARED_INT64_ATOMICS.features().stream()
                        .map(VulkanFeature::name)
                        .toList();
        assertEquals(List.of("shaderSharedInt64Atomics"), sharedNames);

        List<String> bindlessNames =
                VoxelCFeatureSets.BINDLESS_TEXTURES.features().stream()
                        .map(VulkanFeature::name)
                        .toList();
        assertTrue(bindlessNames.contains("descriptorBindingPartiallyBound"));
        assertTrue(bindlessNames.contains("descriptorBindingSampledImageUpdateAfterBind"));
        assertTrue(bindlessNames.contains("runtimeDescriptorArray"));

        assertTrue(
                VoxelCFeatureSets.SUBGROUP_SIZE_CONTROL
                        .extensions()
                        .contains(
                                EXTSubgroupSizeControl
                                        .VK_EXT_SUBGROUP_SIZE_CONTROL_EXTENSION_NAME));
        assertEquals(
                List.of("subgroupSizeControl"),
                VoxelCFeatureSets.SUBGROUP_SIZE_CONTROL.features().stream()
                        .map(VulkanFeature::name)
                        .toList());
        assertEquals(
                VulkanFeatureSets.VK10_FEATURES_STRUCT,
                VoxelCFeatureSets.INT64_ATOMICS.features().stream()
                        .filter(f -> f.name().equals("shaderInt64"))
                        .findFirst()
                        .orElseThrow()
                        .struct());

        List<VulkanFeature> formatlessFeatures =
                List.copyOf(VoxelCFeatureSets.FORMATLESS_STORAGE_IMAGES.features());
        assertEquals(2, formatlessFeatures.size());
        assertEquals(
                Set.of(
                        "shaderStorageImageReadWithoutFormat",
                        "shaderStorageImageWriteWithoutFormat"),
                formatlessFeatures.stream().map(VulkanFeature::name).collect(Collectors.toSet()));
        for (VulkanFeature f : formatlessFeatures) {
            assertEquals(VulkanFeatureSets.VK10_FEATURES_STRUCT, f.struct());
            assertTrue(f.offset() >= 0L, "Expected resolved VK10 offset for " + f.name());
        }

        VulkanFeature minmaxFeature =
                VoxelCFeatureSets.SAMPLER_FILTER_MINMAX.features().stream()
                        .findFirst()
                        .orElseThrow();
        assertEquals("samplerFilterMinmax", minmaxFeature.name());
        assertEquals(VulkanFeatureSets.VK12_FEATURES_STRUCT, minmaxFeature.struct());
        assertTrue(
                minmaxFeature.offset() >= 0L,
                "Expected resolved VK12 offset for samplerFilterMinmax");

        VulkanFeature fp16Feature =
                VoxelCFeatureSets.SHADER_FLOAT16.features().stream().findFirst().orElseThrow();
        assertEquals("shaderFloat16", fp16Feature.name());
        assertEquals(VulkanFeatureSets.VK12_FEATURES_STRUCT, fp16Feature.struct());
        assertTrue(fp16Feature.offset() >= 0L, "Expected resolved VK12 offset for shaderFloat16");

        VulkanFeature dp4aFeature =
                VoxelCFeatureSets.SHADER_INTEGER_DOT_PRODUCT.features().stream()
                        .findFirst()
                        .orElseThrow();
        assertEquals("shaderIntegerDotProduct", dp4aFeature.name());
        assertEquals(
                VoxelCFeatureSets.SHADER_INTEGER_DOT_PRODUCT_FEATURES_STRUCT, dp4aFeature.struct());
        assertTrue(
                dp4aFeature.offset() >= 0L, "Expected resolved offset for shaderIntegerDotProduct");

        VulkanFeature anisoFeature =
                VoxelCFeatureSets.SAMPLER_ANISOTROPY.features().stream().findFirst().orElseThrow();
        assertEquals("samplerAnisotropy", anisoFeature.name());
        assertEquals(VulkanFeatureSets.VK10_FEATURES_STRUCT, anisoFeature.struct());
        assertTrue(
                anisoFeature.offset() >= 0L, "Expected resolved VK10 offset for samplerAnisotropy");

        Set<FeatureSet> withIsa = VoxelCFeatureSets.allOptionalFeatureSets(true);
        assertEquals(10, withIsa.size());
        assertTrue(withIsa.contains(VoxelCFeatureSets.PIPELINE_EXECUTABLE_PROPERTIES));
    }

    @Test
    void backendPortDetectsCapabilitiesViaCompositeFeatureSet() {
        FeatureSet composite =
                new FeatureSet(
                        "Composite",
                        List.of(
                                VoxelCFeatureSets.INT64_ATOMICS,
                                VoxelCFeatureSets.BINDLESS_TEXTURES));
        RenderpearlVulkanBackendPort port =
                new RenderpearlVulkanBackendPort(
                        new RenderpearlVulkanBackendPort.BackendProbeSource() {
                            @Override
                            public boolean isVulkanBackendActive() {
                                return true;
                            }

                            @Override
                            public long physicalDeviceHandle() {
                                return 1L;
                            }

                            @Override
                            public long deviceHandle() {
                                return 2L;
                            }

                            @Override
                            public long currentCommandBufferHandle() {
                                return 3L;
                            }

                            @Override
                            public Set<String> enabledFeatures() {
                                return Set.of();
                            }

                            @Override
                            public Optional<FeatureSet> enabledFeatureSet() {
                                return Optional.of(composite);
                            }

                            @Override
                            public Optional<VulkanPhysicalDeviceInfo> probeVulkanPhysicalDevice(
                                    boolean shaderInt64,
                                    boolean shaderBufferInt64Atomics,
                                    boolean shaderSharedInt64Atomics,
                                    boolean bindlessTextures,
                                    boolean subgroupSizeControl) {
                                return Optional.of(HardwareProbeFixtures.pascal1070());
                            }
                        });

        assertTrue(port.isBufferInt64AtomicsEnabled());
        assertFalse(port.isSharedInt64AtomicsEnabled());
        assertTrue(port.isBindlessTexturesEnabled());
        assertFalse(port.isSubgroupSizeControlEnabled());

        RenderpearlVulkanBackendPort.ProbeResult result = port.probeIfNeeded(true);
        assertEquals(CapabilityEvaluator.BackendStatus.ACTIVE, result.decision().status());
        assertTrue(result.decision().bindlessTextures());
        assertFalse(result.decision().shaderSharedInt64Atomics());
    }

    @Test
    void allBackendProfileRequiredExtensionsAreDeclaredInVoxelCFeatureSets() {
        Set<String> declaredExtensions =
                VoxelCFeatureSets.allOptionalFeatureSets().stream()
                        .flatMap(fs -> fs.extensions().stream())
                        .collect(Collectors.toUnmodifiableSet());
        for (BackendProfile profile : BackendProfile.values()) {
            for (String requiredExt : profile.requiredDeviceExtensions()) {
                assertTrue(
                        declaredExtensions.contains(requiredExt),
                        "BackendProfile."
                                + profile.name()
                                + " requires extension "
                                + requiredExt
                                + " which is missing from VoxelCFeatureSets");
            }
        }
        assertFalse(
                VoxelCFeatureSets.allOptionalFeatureSets(false)
                        .contains(VoxelCFeatureSets.PIPELINE_EXECUTABLE_PROPERTIES));
        assertTrue(
                VoxelCFeatureSets.allOptionalFeatureSets(true)
                        .contains(VoxelCFeatureSets.PIPELINE_EXECUTABLE_PROPERTIES));
    }
}
