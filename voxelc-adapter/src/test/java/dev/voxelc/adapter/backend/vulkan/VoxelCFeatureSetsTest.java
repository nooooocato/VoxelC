package dev.voxelc.adapter.backend.vulkan;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import dev.voxelc.core.hardware.OpenClDeviceInfo;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceInfo;
import dev.voxelc.testutil.HardwareProbeFixtures;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.EXTSubgroupSizeControl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VoxelCFeatureSetsTest {

    @Test
    void definesAllFiveFeatureSetsWithExpectedFeaturesAndExtensions() {
        Set<FeatureSet> all = VoxelCFeatureSets.allOptionalFeatureSets();
        assertEquals(5, all.size());
        assertTrue(all.contains(VoxelCFeatureSets.INT64_ATOMICS));
        assertTrue(all.contains(VoxelCFeatureSets.SHARED_INT64_ATOMICS));
        assertTrue(all.contains(VoxelCFeatureSets.BINDLESS_TEXTURES));
        assertTrue(all.contains(VoxelCFeatureSets.SUBGROUP_SIZE_CONTROL));
        assertTrue(all.contains(VoxelCFeatureSets.IMAGE_INT64_ATOMICS));

        List<String> int64Names = VoxelCFeatureSets.INT64_ATOMICS.features().stream()
                .map(VulkanFeature::name)
                .toList();
        assertTrue(int64Names.contains("shaderInt64"));
        assertTrue(int64Names.contains("shaderBufferInt64Atomics"));

        List<String> sharedNames = VoxelCFeatureSets.SHARED_INT64_ATOMICS.features().stream()
                .map(VulkanFeature::name)
                .toList();
        assertEquals(List.of("shaderSharedInt64Atomics"), sharedNames);

        List<String> bindlessNames = VoxelCFeatureSets.BINDLESS_TEXTURES.features().stream()
                .map(VulkanFeature::name)
                .toList();
        assertTrue(bindlessNames.contains("descriptorBindingPartiallyBound"));
        assertTrue(bindlessNames.contains("descriptorBindingSampledImageUpdateAfterBind"));
        assertTrue(bindlessNames.contains("runtimeDescriptorArray"));

        assertTrue(VoxelCFeatureSets.SUBGROUP_SIZE_CONTROL.extensions()
                .contains(EXTSubgroupSizeControl.VK_EXT_SUBGROUP_SIZE_CONTROL_EXTENSION_NAME));
        assertEquals(
                List.of("subgroupSizeControl"),
                VoxelCFeatureSets.SUBGROUP_SIZE_CONTROL.features().stream().map(VulkanFeature::name).toList()
        );
        assertEquals(VulkanFeatureSets.VK10_FEATURES_STRUCT,
                VoxelCFeatureSets.INT64_ATOMICS.features().stream()
                        .filter(f -> f.name().equals("shaderInt64"))
                        .findFirst()
                        .orElseThrow()
                        .struct());
    }

    @Test
    void backendPortDetectsCapabilitiesViaCompositeFeatureSet() {
        FeatureSet composite = new FeatureSet(
                "Composite",
                List.of(VoxelCFeatureSets.INT64_ATOMICS, VoxelCFeatureSets.BINDLESS_TEXTURES)
        );
        RenderpearlVulkanBackendPort port = new RenderpearlVulkanBackendPort(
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
                            boolean subgroupSizeControl
                    ) {
                        return Optional.of(HardwareProbeFixtures.pascal1070());
                    }

                    @Override
                    public List<OpenClDeviceInfo> probeOpenClDevices() {
                        return List.of();
                    }
                }
        );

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
        Set<String> declaredExtensions = VoxelCFeatureSets.allOptionalFeatureSets().stream()
                .flatMap(fs -> fs.extensions().stream())
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        for (BackendProfile profile : BackendProfile.values()) {
            for (String requiredExt : profile.requiredDeviceExtensions()) {
                assertTrue(declaredExtensions.contains(requiredExt),
                        "BackendProfile." + profile.name() + " requires extension " + requiredExt
                                + " which is missing from VoxelCFeatureSets");
            }
        }
        assertFalse(VoxelCFeatureSets.allOptionalFeatureSets(false)
                .contains(VoxelCFeatureSets.PIPELINE_EXECUTABLE_PROPERTIES));
        assertTrue(VoxelCFeatureSets.allOptionalFeatureSets(true)
                .contains(VoxelCFeatureSets.PIPELINE_EXECUTABLE_PROPERTIES));
    }
}
